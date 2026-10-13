(ns clajent.codex-interrupt-live-support
  "Gated owned app-server interrupt/settlement/reuse probe: two turn starts, no retry."
  (:require [clajent.live-support :as live]
            [clajent.managed-live-support :as managed]
            [clajent.codex-steer-live-support :as waits]
            [clajent.internal.codex-connection :as connection]
            [clajent.internal.codex-thread :as thread]
            [clajent.internal.codex-turn :as turn]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import (java.nio.file Files)
           (java.nio.file.attribute FileAttribute)))

(defn- retain! [trace value]
  (when (>= (count @trace) 2048)
    (throw (ex-info "Interrupt observation limit" {:kind :capacity :reason :trace-limit})))
  (swap! trace conj value))
(defn- await-terminal! [op timeout trace]
  (let [deadline (+ (System/nanoTime) (* timeout 1000000))]
    (loop []
      (dotimes [_ 64] (when-let [frame (turn/next-message! op 0)] (retain! trace frame)))
      (let [r (deref (:result op) 20 ::waiting)]
        (cond
          (not= ::waiting r) (do (dotimes [_ 64] (when-let [frame (turn/next-message! op 0)] (retain! trace frame))) r)
          (>= (System/nanoTime) deadline) (throw (ex-info "Codex interrupt terminal expired" {:kind :harness-timeout}))
          :else (recur))))))

(defn exercise! [options settings timeout]
  (managed/require-live!)
  (let [conn (connection/open! options)
        report (atom {:provider :codex :status :failed :requested-thread-settings settings
                      :effective-model :unknown :usage :unknown :cost-usd :unknown})
        trace (atom []) active-op (atom nil) closed (atom nil)]
    (try
      (let [init (connection/initialize! conn managed/client (min timeout 10000))
            _ (retain! trace init)
            _ (swap! report assoc :initialized? (= :ok (:status init)))
            created (waits/await! (:result (thread/start! conn settings)) (min timeout 10000))
            _ (retain! trace created)
            _ (swap! report assoc :observed-thread-settings
                     (select-keys (get (:native created) "result")
                                  ["model" "modelProvider" "reasoningEffort" "approvalPolicy"
                                   "approvalsReviewer" "sandbox" "serviceTier"]))]
        (when-not (= :created (:status created))
          (throw (ex-info "Codex thread creation failed" (or (:error created) {:kind :protocol}))))
        (let [ref (:thread created) op (turn/start! conn ref waits/generation-prompt)
              _ (reset! active-op op)
              started (waits/await! (:started op) (min timeout 10000))]
          (retain! trace started)
          (swap! report assoc :thread-id (:id ref) :turn-id (:turn-id started) :started-status (:status started))
          (let [active (waits/await-active! op timeout)
                _ (retain! trace active)
                _ (swap! report assoc :partial-observed? true)
                control (turn/interrupt! conn op)
                written (waits/await! (:written control) (min timeout 10000))
                _ (retain! trace written)
                ack (waits/await! (:result control) (min timeout 10000))]
            (retain! trace ack)
            (swap! report assoc :control-written-status (:status written)
                   :control-status (:status ack) :request-id (:request-id ack)
                   :control-target-matched? (= (:turn-id active) (:turn-id ack)))
            (when-not (and (= :written (:status written)) (= :acknowledged (:status ack))
                           (= (:turn-id active) (:turn-id ack)))
              (throw (ex-info "Codex interrupt was not acknowledged" (or (:error ack) {:kind :protocol}))))
            ;; Acknowledgment is distinct from interrupted root settlement and safe reuse.
            (let [terminal (await-terminal! op timeout trace)
                  scoped? (and (= (:id ref) (get-in terminal [:thread :id]))
                               (= (:turn-id active) (:turn-id terminal)))]
              (retain! trace terminal)
              (swap! report assoc :terminal-status (:status terminal)
                     :terminal-native-status (get-in terminal [:native :terminal "status"])
                     :terminal-scoped? scoped?)
              (when-not (and (= :interrupted (:status terminal)) scoped?
                             (= "interrupted" (get-in terminal [:native :terminal "status"])))
                (throw (ex-info "No matching native interrupted terminal" {:kind :acceptance :reason :interrupt-terminal})))
              (let [reuse-op (turn/start! conn ref managed/prompt)
                    _ (reset! active-op reuse-op)
                    reuse-started (waits/await! (:started reuse-op) (min timeout 10000))
                    _ (retain! trace reuse-started)
                    reused (await-terminal! reuse-op timeout trace)
                    marker-ok? (= managed/marker (str/trim (or (:text reused) "")))
                    same-thread? (= (:id ref) (get-in reused [:thread :id]))
                    distinct-turn? (and (seq (:turn-id reused)) (not= (:turn-id active) (:turn-id reused)))
                    start-matched? (= (:turn-id reuse-started) (:turn-id reused))
                    native-status (get-in reused [:native :terminal "status"])]
                (retain! trace reused)
                (swap! report assoc :reuse-status (:status reused) :reuse-marker-ok? marker-ok?
                       :reuse-thread-matched? same-thread? :reuse-distinct-turn? (boolean distinct-turn?)
                       :reuse-turn-id (:turn-id reused) :reuse-started-status (:status reuse-started)
                       :reuse-start-matched? start-matched? :reuse-native-status native-status
                       :status (if (and (= :completed (:status reused)) marker-ok? same-thread? distinct-turn?
                                        (= :started (:status reuse-started)) start-matched? (= "completed" native-status))
                                 :completed :failed)))))))
      (catch Throwable t
        (when-let [op @active-op]
          (swap! trace conj {:turn-snapshot (turn/snapshot op)
                            :settled-result (when (realized? (:result op)) @(:result op))}))
        (swap! trace conj {:exception (.getName (class t)) :data (ex-data t)})
        (swap! report assoc :status :failed :error (select-keys (ex-data t) [:kind :reason])))
      (finally
        (connection/close! conn)
        (reset! closed (deref (:done conn) 5000 {:phase :cleanup-timeout :alive? true}))))
    (let [r (assoc @report :closed-phase (:phase @closed) :child-alive? (:alive? @closed))
          r (if (and (= :closed (:closed-phase r)) (false? (:child-alive? r))) r (assoc r :status :failed))
          file (io/file "work/live-runs" (str "codex-interrupt-" (java.util.UUID/randomUUID) ".edn"))]
      (.mkdirs (.getParentFile file))
      (spit file (pr-str {:report r :trace @trace :closed @closed}))
      (assoc r :diagnostic-file (.getCanonicalPath file)))))

(defn thread-options [cwd]
  (assoc (managed/thread-options cwd) :approvals-reviewer "user"))

(defn run-smoke! []
  (managed/require-live!)
  (let [dir (.toFile (Files/createTempDirectory "clajent-codex-interrupt-live-" (make-array FileAttribute 0)))
        cwd (.getCanonicalPath dir)]
    (try
      (assoc (exercise! (managed/codex-options cwd) (thread-options cwd) 90000)
             :unexpected-files (mapv #(.getName ^java.io.File %) (or (.listFiles dir) [])))
      (finally (live/delete-tree! dir)))))
