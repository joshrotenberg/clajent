(ns clajent.codex-steer-live-support
  "Gated owned app-server probe: two turn starts and one steering input, no retry."
  (:require [clajent.live-support :as live]
            [clajent.managed-live-support :as managed]
            [clajent.internal.codex-connection :as connection]
            [clajent.internal.codex-thread :as thread]
            [clajent.internal.codex-turn :as turn]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import (java.nio.file Files)
           (java.nio.file.attribute FileAttribute)))

(def generation-prompt
  "Write the integers 1 through 800, one per line, without commentary. Do not use tools, read or modify files, access the network, or delegate.")
(defn steer-prompt [marker]
  (str "Stop the previous counting task. Your final answer must be exactly " marker
       ". Do not use tools, read or modify files, access the network, or delegate."))

(defn await!
  "Bounded harness promise wait; never retries or changes native state."
  [value timeout]
  (let [r (deref value timeout ::timeout)]
    (when (= ::timeout r) (throw (ex-info "Codex steer wait expired" {:kind :harness-timeout})))
    r))
(defn await-active!
  "Observe an unfinished managed Codex turn with root partial text before control."
  [op timeout]
  (let [deadline (+ (System/nanoTime) (* timeout 1000000))]
    (loop []
      (dotimes [_ 64] (turn/next-message! op 0))
      (let [s (turn/snapshot op)]
        (cond
          (realized? (:result op))
          (throw (ex-info "Turn finished before control" {:kind :not-exercised :reason :turn-already-finished}))
          (and (= :running (:phase s)) (seq (:turn-id s)) (seq (:text-preview s))) s
          (>= (System/nanoTime) deadline)
          (throw (ex-info "No active Codex partial observed" {:kind :harness-timeout :reason :no-active-partial}))
          :else (do (Thread/sleep 5) (recur)))))))

(defn exercise! [options settings marker timeout]
  (managed/require-live!)
  (let [conn (connection/open! options) report (atom {:provider :codex :status :failed})
        trace (atom []) closed (atom nil)]
    (try
      (let [init (connection/initialize! conn managed/client (min timeout 10000))
            created (await! (:result (thread/start! conn settings)) (min timeout 10000))]
        (swap! trace into [init created])
        (when-not (= :created (:status created))
          (throw (ex-info "Codex thread creation failed" (or (:error created) {:kind :protocol}))))
        (let [ref (:thread created) op (turn/start! conn ref generation-prompt)
              started (await! (:started op) (min timeout 10000))
              active (await-active! op timeout)
              control (turn/steer! conn op (steer-prompt marker))
              written (await! (:written control) (min timeout 10000))
              ack (await! (:result control) (min timeout 10000))]
          (swap! trace into [started active written ack])
          (swap! report assoc :initialized? (= :ok (:status init))
                 :thread-id (:id ref) :turn-id (:turn-id active)
                 :started-status (:status started) :partial-observed? true
                 :control-written-status (:status written) :control-status (:status ack)
                 :control-turn-matched? (= (:turn-id active) (:turn-id ack))
                 :request-id (:request-id ack))
          (when-not (and (= :written (:status written)) (= :acknowledged (:status ack))
                         (= (:turn-id active) (:turn-id ack)))
            (throw (ex-info "Codex steer was not acknowledged" (or (:error ack) {:kind :protocol}))))
          ;; Receipt and final effect are separate checks; neither implies reuse.
          (let [terminal (managed/await-turn! op turn/next-message! timeout)
                marker-ok? (= marker (str/trim (or (:text terminal) "")))
                scoped? (and (= (:id ref) (get-in terminal [:thread :id]))
                             (= (:turn-id active) (:turn-id terminal)))]
            (swap! trace conj terminal)
            (swap! report assoc :terminal-status (:status terminal)
                   :terminal-native-status (get-in terminal [:native :terminal "status"])
                   :terminal-scoped? scoped? :steered-marker-ok? marker-ok?)
            (when-not (and (= :completed (:status terminal)) scoped? marker-ok?)
              (throw (ex-info "Steered final answer did not pass" {:kind :acceptance :reason :steered-answer})))
            (let [reused (managed/await-turn! (turn/start! conn ref managed/prompt) turn/next-message! timeout)
                  reuse-ok? (= managed/marker (str/trim (or (:text reused) "")))
                  same-thread? (= (:id ref) (get-in reused [:thread :id]))
                  distinct-turn? (and (seq (:turn-id reused)) (not= (:turn-id active) (:turn-id reused)))]
              (swap! trace conj reused)
              (swap! report assoc :reuse-status (:status reused) :reuse-marker-ok? reuse-ok?
                     :reuse-thread-matched? same-thread? :reuse-distinct-turn? (boolean distinct-turn?)
                     :reuse-turn-id (:turn-id reused)
                     :status (if (and (= :completed (:status reused)) reuse-ok? same-thread? distinct-turn?)
                               :completed :failed))))))
      (catch Throwable t
        (swap! trace conj {:exception (.getName (class t)) :data (ex-data t)})
        (swap! report assoc :status :failed :error (select-keys (ex-data t) [:kind :reason])))
      (finally
        (connection/close! conn)
        (reset! closed (deref (:done conn) 5000 {:phase :cleanup-timeout :alive? true}))))
    (let [r (assoc @report :closed-phase (:phase @closed) :child-alive? (:alive? @closed))]
      (if (and (= :completed (:status r)) (= :closed (:closed-phase r)) (false? (:child-alive? r))) r
          (let [file (io/file "work/live-runs" (str "codex-steer-" (java.util.UUID/randomUUID) ".edn"))]
            (.mkdirs (.getParentFile file))
            (spit file (pr-str {:report r :trace @trace :closed @closed}))
            (assoc r :status :failed :diagnostic-file (.getCanonicalPath file)))))))

(defn run-smoke! []
  (managed/require-live!)
  (let [dir (.toFile (Files/createTempDirectory "clajent-codex-steer-live-" (make-array FileAttribute 0)))
        cwd (.getCanonicalPath dir) marker (str "CLAJENT_STEER_" (java.util.UUID/randomUUID))]
    (try
      (assoc (exercise! (managed/codex-options cwd) (managed/thread-options cwd) marker 90000)
             :unexpected-files (mapv #(.getName ^java.io.File %) (or (.listFiles dir) [])))
      (finally (live/delete-tree! dir)))))
