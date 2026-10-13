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

(defn- retain! [trace value]
  (when (>= (count @trace) 2048)
    (throw (ex-info "Claude control observation limit" {:kind :capacity :reason :trace-limit})))
  (swap! trace conj value))
(defn- observe-side! [op trace observed-init]
  (when-let [frame (turn/next-message! op 0)]
    (retain! trace {:stage :side :frame frame})
    (let [native (:native frame)]
      (when (and (= "system" (get native "type")) (= "init" (get native "subtype"))
                 (nil? (get native "parent_tool_use_id")))
        (reset! observed-init (select-keys native ["session_id" "model" "permissionMode" "claude_code_version"]))))))
(defn- await-active! [op timeout trace observed-init]
  (let [deadline (+ (System/nanoTime) (* timeout 1000000))]
    (loop []
      (dotimes [_ 64] (observe-side! op trace observed-init))
      (let [s (turn/snapshot op)]
        (cond
          (realized? (:result op))
          (throw (ex-info "Turn completed before control was exercised" {:kind :not-exercised :reason :turn-already-finished}))
          (and (= :running (:phase s)) (seq (:session-id s)) (seq (:text-preview s))) s
          (>= (System/nanoTime) deadline)
          (throw (ex-info "No active partial response observed" {:kind :harness-timeout :reason :no-active-partial}))
          :else (do (Thread/sleep 5) (recur)))))))
(defn- await-terminal! [op timeout trace observed-init]
  (let [deadline (+ (System/nanoTime) (* timeout 1000000))]
    (loop []
      (dotimes [_ 64] (observe-side! op trace observed-init))
      (let [r (deref (:result op) 20 ::waiting)]
        (cond
          (not= ::waiting r) (do (dotimes [_ 64] (observe-side! op trace observed-init)) r)
          (>= (System/nanoTime) deadline) (throw (ex-info "Claude control terminal expired" {:kind :harness-timeout}))
          :else (recur))))))
(defn- metadata [result]
  (select-keys (get-in result [:native :terminal]) ["usage" "modelUsage" "total_cost_usd"]))

(defn exercise! [settings timeout]
  (managed/require-live!)
  (let [conn (atom nil) active-op (atom nil) observed-init (atom {})
        report (atom {:provider :claude :status :failed :requested-settings settings
                      :effective-generation-model :unknown})
        trace (atom []) closed (atom {:phase :not-opened :alive? false})]
    (try
      (let [c (claude/open! settings)
            _ (reset! conn c)
            view (claude/snapshot c)
            _ (swap! report assoc :pid (:pid view) :connection-id (:connection-id view))
            _ (retain! trace {:stage :opened :requested-settings settings :pid (:pid view)})
            op (turn/start! c generation-prompt)
            _ (reset! active-op op)
            active (await-active! op timeout trace observed-init)
            _ (retain! trace {:stage :active :snapshot active})
            _ (swap! report assoc :partial-observed? true :session-id (:session-id active)
                     :active-turn-index (:turn-index active))
            control (turn/interrupt! c op)
            written (await-value! (:written control) (min timeout 10000))
            _ (retain! trace {:stage :written :value written})
            ack (await-value! (:result control) (min timeout 10000))
            matched? (and (= (:session-id active) (get-in ack [:session :id]))
                          (= (:turn-index active) (:turn-index ack))
                          (= (:connection-id view) (get-in ack [:session :connection-id])))]
        (retain! trace {:stage :acknowledged :value ack})
        (swap! report assoc :control-written-status (:status written) :control-status (:status ack)
               :request-id (:request-id ack) :control-target-matched? (boolean matched?))
        (when-not (and (= :written (:status written)) (= :acknowledged (:status ack)) matched?)
          (throw (ex-info "Interrupt was not acknowledged for the captured target" (or (:error ack) {:kind :protocol}))))
        ;; Native Claude has a root error result, not a Codex interrupted status.
        (let [terminal (await-terminal! op timeout trace observed-init)
              native (get-in terminal [:native :terminal])
              scoped? (and (= (:session-id active) (get-in terminal [:session :id]))
                           (= (:turn-index active) (:turn-index terminal))
                           (= (:connection-id view) (get-in terminal [:session :connection-id])))
              settled? (and scoped? (= :failed (:status terminal)) (= "result" (get native "type"))
                            (= "error_during_execution" (get native "subtype"))
                            (true? (get native "is_error")) (nil? (get native "parent_tool_use_id")))]
          (retain! trace {:stage :terminal :result terminal})
          (swap! report assoc :terminal-status (:status terminal) :terminal-subtype (get native "subtype")
                 :terminal-is-error? (get native "is_error") :terminal-observed? (map? native)
                 :terminal-scoped? (boolean scoped?) :root-error-settled? (boolean settled?)
                 :terminal-reported-metadata (metadata terminal))
          (when-not settled?
            (throw (ex-info "No matching native root error settlement" {:kind :acceptance :reason :interrupt-terminal})))
          (let [reuse-op (turn/start! c managed/prompt)
                _ (reset! active-op reuse-op)
                reused (await-terminal! reuse-op timeout trace observed-init)
                native (get-in reused [:native :terminal])
                marker-ok? (= managed/marker (str/trim (or (:text reused) "")))
                same-session? (= (:session-id active) (get-in reused [:session :id]))
                same-connection? (= (:connection-id view) (get-in reused [:session :connection-id]))
                next-index? (and (integer? (:turn-index active))
                                 (= (inc (:turn-index active)) (:turn-index reused)))
                root-success? (and (= "result" (get native "type")) (= "success" (get native "subtype"))
                                   (false? (get native "is_error")) (nil? (get native "parent_tool_use_id")))]
            (retain! trace {:stage :reuse :result reused})
            (swap! report assoc :reuse-status (:status reused) :reuse-marker-ok? marker-ok?
                   :reuse-session-matched? same-session? :reuse-connection-matched? same-connection?
                   :reuse-next-index? (boolean next-index?) :reuse-root-success? (boolean root-success?)
                   :reuse-turn-index (:turn-index reused) :reuse-reported-metadata (metadata reused)
                   :status (if (and (= :completed (:status reused)) marker-ok? same-session? same-connection?
                                    next-index? root-success?) :completed :failed)))))
      (catch Throwable t
        (swap! trace conj {:stage :failure :exception (.getName (class t)) :data (ex-data t)
                          :turn-snapshot (when-let [op @active-op] (turn/snapshot op))
                          :settled-result (when (and @active-op (realized? (:result @active-op))) @(:result @active-op))})
        (swap! report assoc :status :failed :error (select-keys (ex-data t) [:kind :reason])))
      (finally
        (when-let [c @conn]
          (claude/close! c)
          (reset! closed (deref (:done c) 5000 {:phase :cleanup-timeout :alive? true})))
        (swap! trace conj {:stage :closed :closed @closed})))
    (let [r (assoc @report :observed-init @observed-init :closed-phase (:phase @closed) :child-alive? (:alive? @closed))
          r (if (and (= :closed (:closed-phase r)) (false? (:child-alive? r))) r (assoc r :status :failed))
          file (io/file "work/live-runs" (str "claude-control-" (java.util.UUID/randomUUID) ".edn"))]
      (.mkdirs (.getParentFile file))
      (spit file (pr-str {:report r :trace @trace :closed @closed}))
      (assoc r :diagnostic-file (.getCanonicalPath file)))))

(defn run-smoke! []
  (managed/require-live!)
  (let [dir (.toFile (Files/createTempDirectory "clajent-control-live-" (make-array FileAttribute 0)))
        cwd (.getCanonicalPath dir)]
    (try
      (assoc (exercise! (assoc (managed/claude-options cwd (str (java.util.UUID/randomUUID)))
                               :include-partial-messages true) 90000)
             :unexpected-files (mapv #(.getName ^java.io.File %) (or (.listFiles dir) [])))
      (finally (live/delete-tree! dir)))))
