(ns clajent.control-live-support
  "Separate native Claude interrupt/settlement/reuse probe; at most two turns."
  (:require [clajent.live-support :as live]
            [clajent.managed-live-support :as managed]
            [clajent.internal.claude-duplex :as claude]
            [clajent.internal.claude-turn :as turn]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import (java.nio.file Files)
           (java.nio.file.attribute FileAttribute)))

(def generation-prompt
  "Write the integers 1 through 8000, one per line, without commentary. Do not use tools, read or modify files, access the network, or delegate.")

(defn- await-value! [p timeout]
  (let [r (deref p timeout ::timeout)]
    (when (= ::timeout r) (throw (ex-info "Control wait expired" {:kind :harness-timeout})))
    r))

(defn- await-active! [op timeout]
  (let [deadline (+ (System/nanoTime) (* timeout 1000000))]
    (loop []
      (dotimes [_ 64] (turn/next-message! op 0))
      (let [s (turn/snapshot op)]
        (cond
          (realized? (:result op))
          (throw (ex-info "Turn completed before control was exercised" {:kind :not-exercised :reason :turn-already-finished}))
          (and (= :running (:phase s)) (seq (:session-id s)) (seq (:text-preview s))) s
          (>= (System/nanoTime) deadline)
          (throw (ex-info "No active partial response observed" {:kind :harness-timeout :reason :no-active-partial}))
          :else (do (Thread/sleep 5) (recur)))))))

(defn exercise! [settings timeout]
  (managed/require-live!)
  (let [conn (claude/open! settings) report (atom {:provider :claude :status :failed})
        trace (atom []) closed (atom nil)]
    (try
      (let [op (turn/start! conn generation-prompt)
            active (await-active! op timeout)
            control (turn/interrupt! conn op)
            written (await-value! (:written control) (min timeout 10000))
            ack (await-value! (:result control) (min timeout 10000))]
        (swap! trace into [active written ack])
        (swap! report assoc :partial-observed? true :control-written-status (:status written)
               :control-status (:status ack) :request-id (:request-id ack)
               :session-id (:session-id active))
        (when-not (= :acknowledged (:status ack))
          (throw (ex-info "Interrupt was not acknowledged" (or (:error ack) {:kind :protocol}))))
        ;; Ack alone permits neither a success claim nor a reuse attempt.
        (let [terminal (managed/await-turn! op turn/next-message! timeout)]
          (swap! trace conj terminal)
          (swap! report assoc :terminal-status (:status terminal)
                 :terminal-subtype (get-in terminal [:native :terminal "subtype"])
                 :terminal-is-error? (get-in terminal [:native :terminal "is_error"])
                 :terminal-observed? (map? (get-in terminal [:native :terminal])))
          (when-not (and (map? (get-in terminal [:native :terminal]))
                         (= (:session-id active) (get-in terminal [:session :id])))
            (throw (ex-info "No scoped root terminal after interrupt" {:kind :protocol})))
          (let [reused (managed/await-turn! (turn/start! conn managed/prompt) turn/next-message! timeout)
                marker-ok? (= managed/marker (str/trim (or (:text reused) "")))
                same-session? (= (:session-id active) (get-in reused [:session :id]))]
            (swap! trace conj reused)
            (swap! report assoc :reuse-status (:status reused) :reuse-marker-ok? marker-ok?
                   :reuse-session-matched? same-session? :reuse-turn-index (:turn-index reused)
                   :status (if (and (= :completed (:status reused)) marker-ok? same-session?) :completed :failed)))))
      (catch Throwable t
        (swap! trace conj {:exception (.getName (class t)) :data (ex-data t)})
        (swap! report assoc :status :failed :error (select-keys (ex-data t) [:kind :reason])))
      (finally
        (claude/close! conn)
        (reset! closed (deref (:done conn) 5000 {:phase :cleanup-timeout :alive? true}))))
    (let [r (assoc @report :closed-phase (:phase @closed) :child-alive? (:alive? @closed))]
      (if (and (= :completed (:status r)) (= :closed (:closed-phase r)) (false? (:child-alive? r))) r
          (let [file (io/file "work/live-runs" (str "claude-control-" (java.util.UUID/randomUUID) ".edn"))]
            (.mkdirs (.getParentFile file))
            (spit file (pr-str {:report r :trace @trace :closed @closed}))
            (assoc r :status :failed :diagnostic-file (.getCanonicalPath file)))))))

(defn run-smoke! []
  (managed/require-live!)
  (let [dir (.toFile (Files/createTempDirectory "clajent-control-live-" (make-array FileAttribute 0)))
        cwd (.getCanonicalPath dir)]
    (try
      (assoc (exercise! (assoc (managed/claude-options cwd (str (java.util.UUID/randomUUID)))
                               :include-partial-messages true) 90000)
             :unexpected-files (mapv #(.getName ^java.io.File %) (or (.listFiles dir) [])))
      (finally (live/delete-tree! dir)))))
