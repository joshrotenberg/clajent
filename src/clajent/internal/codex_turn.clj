(ns clajent.internal.codex-turn
  "One managed text or queued turn per connection, with identity-gated completion evidence."
  (:require [clajent.internal.codex-connection :as connection]
            [clajent.internal.owned-stdio :as stdio]
            [clajent.internal.codex-thread :as thread-owner]
            [clajent.internal.codex-id :as id]
            [clajent.internal.codex-policy :as policy]
            [clajent.internal.codex-path :as path]
            [clajent.internal.codex-metadata :as metadata]
            [clajent.internal.codex-experimental :as experimental]
            [clajent.internal.data :as data]
            [clajent.internal.codex-queue :as queue]
            [clajent.internal.codex-approval :as approval]
            [clajent.internal.process :as process]
            [clojure.string :as str])
  (:import (java.util.concurrent ArrayBlockingQueue TimeUnit)))

(defn- issue [kind reason] {:kind kind :transport :codex-app-server :reason reason})
(defn- fail! [reason] (throw (ex-info "Invalid turn evidence" (issue :protocol reason))))
(defn- nonblank? [x] (and (string? x) (not (str/blank? x)) (not (str/includes? x "\u0000"))))
(defn- tail [s n] (subs s (max 0 (- (count s) n))))

(defn snapshot [turn]
  (locking (get-in turn [:connection :lock])
    (let [s @(:state turn)]
      (assoc (dissoc s :last-event-ns :finished-ns)
             :last-event-ms (quot (- (or (:finished-ns s) (System/nanoTime)) (:last-event-ns s)) 1000000)
             :approvals (approval/snapshot (:approvals turn))))))
(defn next-message! [turn timeout-ms]
  (.poll ^ArrayBlockingQueue (:messages turn) timeout-ms TimeUnit/MILLISECONDS))

(def root-limit 256)
(defn next-root-message! [turn timeout-ms]
  (.poll ^ArrayBlockingQueue (:root-messages turn) timeout-ms TimeUnit/MILLISECONDS))

(def side-limit 64)

(defn- side!
  "Queue a side frame. Under :side-overflow :drop a full queue counts the frame as
  dropped, except a server request: that still fails the turn."
  [turn frame]
  (when-not (.offer ^ArrayBlockingQueue (:messages turn) frame)
    (if (and (= :drop (:side-overflow turn)) (not (stdio/server-request? frame)))
      (swap! (:state turn) update :side-dropped-count inc)
      (throw (ex-info "Turn side-message queue overflow" (issue :capacity :turn-message-overflow))))))

(defn- sweep!
  "Answer, at settlement, every request still unanswered for this turn or for no turn.
  Reports go to the side queue best-effort: a full queue never loses the answer."
  [turn]
  (approval/sweep! (:connection turn) turn #(.offer ^ArrayBlockingQueue (:messages turn) %)))

(defn- root!
  "Copy a frame already consumed as root evidence. A full root queue only counts
  the frame as dropped; it never fails the turn or changes its evidence."
  [turn frame]
  (when-not (.offer ^ArrayBlockingQueue (:root-messages turn) frame)
    (swap! (:state turn) update :root-dropped-count inc)))

(defn- observe [turn evidence frame turn-id]
  (let [frame (approval/handle! (:connection turn) turn frame)
        p (:params frame) method (:method frame)
        frame-id (if (#{"turn/completed" "turn/started"} method)
                   (get-in p ["turn" "id"]) (get p "turnId"))
        scoped? (and (= :notification (:type frame))
                     (id/same? (get-in turn [:thread :id]) (get p "threadId"))
                     (= turn-id frame-id))]
    (if-not scoped?
      (do (side! turn frame) (update evidence :unrelated-count inc))
      (let [e (update evidence :event-count inc)]
        (case method
          "item/agentMessage/delta"
          (let [delta (get p "delta") item-id (get p "itemId")]
            (when-not (and (string? delta) (string? item-id)) (fail! :invalid-delta))
            (root! turn frame)
            (assoc e :delta-item item-id
                   :partial (tail (str (when (= item-id (:delta-item e)) (:partial e)) delta) 8192)))
          "item/completed"
          (let [item (get p "item")]
            (if (= "agentMessage" (get item "type"))
              (do (when-not (string? (get item "text")) (fail! :invalid-agent-message))
                  (root! turn frame)
                  (if (= "final_answer" (get item "phase"))
                    (assoc e :final-item item)
                    (assoc e :partial (tail (get item "text") 8192))))
              (do (side! turn frame) e)))
          "turn/completed"
          (let [terminal (get p "turn") status (get terminal "status")]
            (when-not (#{"completed" "failed" "interrupted"} status) (fail! :invalid-terminal-status))
            (sweep! turn)
            ;; Serialize observed settlement with the final control admission check.
            (locking (get-in turn [:connection :lock])
              (approval/expire! (:approvals turn))
              (swap! (:state turn) assoc :phase :settling))
            (root! turn frame)
            (assoc e :terminal terminal))
          (do (side! turn frame) e))))))

(defn- finish [turn evidence]
  (let [terminal (:terminal evidence)
        final-item (or (:final-item evidence)
                       (last (filter #(and (= "agentMessage" (get % "type"))
                                           (= "final_answer" (get % "phase"))) (get terminal "items"))))
        final-text (when (string? (get final-item "text")) (get final-item "text"))
        status (get terminal "status")
        error (cond (= status "failed") (assoc (issue :provider :turn-failed) :native-error (get terminal "error"))
                    (and (= status "completed") (not (string? final-text))) (issue :protocol :missing-final-answer))]
    {:status (if error :failed (if (= status "interrupted") :interrupted :completed))
     :thread (:thread turn) :turn-id (:turn-id @(:state turn))
     :text (or final-text (when (not= status "completed") (:partial evidence)) "")
     :usage nil :cost-usd nil :error error
     :native {:terminal terminal :final-item final-item :partial-text (:partial evidence)
              :event-count (:event-count evidence) :unrelated-count (:unrelated-count evidence)}}))

(defn- run-turn [conn turn request requests owner]
  (let [early (loop [frames []]
                (if (realized? (:reply request))
                  ;; The reader queues every frame that came before the reply, then
                  ;; delivers it stamped with that count: take those still queued, so
                  ;; frames sent before the acknowledgement stay this turn's, and
                  ;; leave later ones (which may follow its terminal) to the loop below.
                  (let [before (:queued-before @(:reply request))]
                    (loop [frames frames]
                      (if-let [frame (when (and before (< (count frames) 64)
                                                (< (:taken (connection/queue-counts conn)) before))
                                       (connection/next-message! conn 0 owner))]
                        (recur (conj frames frame))
                        frames)))
                  (if-let [frame (connection/next-message! conn 10 owner)]
                    (if (< (count frames) 64) (recur (conj frames frame))
                        (throw (ex-info "Turn pre-ack buffer overflow" (issue :capacity :turn-pre-ack-overflow))))
                    (recur frames))))
        reply @(:reply request) turn-id (get-in reply [:result "turn" "id"])]
    (if (= :closed (:status reply))
      (do (doseq [frame (concat requests early)] (side! turn (approval/late! conn frame)))
          {:status :closed :thread (:thread turn) :text "" :error (:error reply)})
    (do
    (when-not (= :ok (:status reply))
      (throw (ex-info "Turn start failed"
                      (if (= :rpc-error (:status reply))
                        (assoc (issue :rpc :turn-start) :rpc-error (:error reply)) (:error reply)))))
    (when-not (nonblank? turn-id) (fail! :invalid-turn-id))
    (swap! (:state turn) assoc :phase :running :turn-id turn-id)
    (deliver (:started turn) {:status :started :turn-id turn-id :native (:native reply)})
    (loop [evidence {:partial "" :event-count 0 :unrelated-count 0}
           ;; Server requests that arrived while idle come first, to be answered like any other.
           frames (seq (concat requests early))]
      (cond
        (:terminal evidence) (do (doseq [frame frames] (side! turn (approval/late! conn frame))) (finish turn evidence))
        :else
        (let [frame (or (first frames) (connection/next-message! conn 25 owner)
                        ;; The reader queues its last frames before it marks the
                        ;; connection closed: once closed, take what it left.
                        (when (:closed? (connection/snapshot conn))
                          (connection/next-message! conn 0 owner)))]
          (if frame
            (let [observed (observe turn evidence frame turn-id)]
              (when (> (:event-count observed) (:event-count evidence))
                (swap! (:state turn) assoc :last-event-ns (System/nanoTime)))
              (swap! (:state turn) assoc :event-count (:event-count observed)
                     :text-preview (tail (:partial observed) 240))
              (recur observed (next frames)))
            (if (:closed? (connection/snapshot conn))
              {:status :closed :thread (:thread turn) :turn-id turn-id
               :text (:partial evidence) :error (:close-error @(:state conn))
               :native {:partial-text (:partial evidence) :event-count (:event-count evidence)}}
              (recur evidence nil))))))))))

(defn- require-experimental! [conn feature]
  ;; Caller holds the lock; initialize records an exact boolean opt-in.
  (experimental/validate-turn-state! @(:state conn) feature))

(defn- launch!
  [conn thread method wire server-request-policy]
  (let [owner (Object.) requests (atom []) conn-id (:connection-id (connection/snapshot conn))
        feature (when (= method "turn/start") (experimental/turn-feature wire))]
    (thread-owner/validate-owned! conn-id thread)
    (locking (:lock conn) (require-experimental! conn feature))
    (when (= method "thread/queue/start")
      (locking (:lock conn) (queue/require-ready! conn thread)))
    (connection/claim-messages! conn owner)
    (try
      (let [request (connection/request! conn method wire
                                          (fn []
                                            (when-not (identical? owner (:owner @(:consumer conn)))
                                              (throw (ex-info "Turn consumer changed"
                                                              (issue :invalid-input :turn-not-owned))))
                                            (require-experimental! conn feature)
                                            (when (= method "thread/queue/start")
                                              (queue/require-ready! conn thread))
                                            (reset! requests (stdio/take-requests! conn))))
            turn {:thread thread :connection conn :owner owner
                  :start-method method :start-params wire
                  :server-request-policy server-request-policy
                  :approvals (approval/tracker)
                  :written (:written request) :ack (:reply request)
                  :started (promise) :result (promise)
                  ;; Every request handed over from idle fits, beside the usual side budget.
                  :messages (ArrayBlockingQueue. (+ side-limit (count @requests)))
                  :side-overflow @(:side-overflow conn)
                  :root-messages (ArrayBlockingQueue. root-limit)
                  :state (atom {:last-event-ns (System/nanoTime) :phase :starting :turn-id nil :event-count 0 :text-preview ""
                                :root-dropped-count 0 :side-dropped-count 0})}]
        (approval/raise-limit! (:approvals turn) (count @requests))
        (locking (:lock conn)
          (if (:closed? @(:state conn))
            (approval/expire! (:approvals turn))
            (reset! (:approval-owner conn) (:approvals turn))))
        (process/daemon!
         (str "clajent-turn-" (:id request))
         (fn []
           (let [result (try (run-turn conn turn request @requests owner)
                             (catch Throwable t
                               (let [cause (or (ex-data t) (issue :protocol :turn-projection))]
                                 ;; Unknown active identity/evidence cannot be safely restarted.
                                 (connection/close! conn cause)
                                 {:status :failed :thread thread :error cause
                                  :text (:text-preview @(:state turn))})))]
             (deliver (:started turn) (select-keys result [:status :error]))
             (sweep! turn)
             (locking (:lock conn)
               (approval/expire! (:approvals turn))
               (when (identical? (:approvals turn) @(:approval-owner conn))
                 (reset! (:approval-owner conn) nil))
               (swap! (:state turn) assoc :finished-ns (System/nanoTime)
                      :phase (:status result) :error (:error result))
               (connection/release-messages! conn owner))
             ;; A request received after the first sweep but before the connection took over
             ;; (it declines new ones itself once the turn is closed) is answered here.
             (sweep! turn)
             (deliver (:result turn) (assoc result :start-method method
                                           :start-params wire)))))
        turn)
      (catch Throwable t
        (stdio/return-requests! conn @requests)
        (connection/release-messages! conn owner)
        (throw t)))))


(defn- additional-context? [x]
  ;; Closed supported entry subset; classification does not grant local authority.
  (and (map? x) (not (record? x))
       (every? (fn [[source entry]]
                 (and (string? source) (map? entry) (not (record? entry))
                      (= #{"kind" "value"} (set (keys entry)))
                      (contains? #{"untrusted" "application"} (get entry "kind"))
                      (string? (get entry "value")))) x)))

(defn- collaboration-mode? [x]
  ;; Preserve typed mode intent; native normalization/precedence is server-owned.
  (and (map? x) (not (record? x)) (= #{"mode" "settings"} (set (keys x)))
       (contains? #{"plan" "default"} (get x "mode"))
       (let [settings (get x "settings") model (get settings "model")
             effort (get settings "reasoning_effort") instructions (get settings "developer_instructions")]
         (and (map? settings) (not (record? settings)) (contains? settings "model")
              (every? #{"model" "reasoning_effort" "developer_instructions"} (keys settings))
              (string? model) (not (str/includes? model "\u0000"))
              (or (nil? effort) (and (string? effort) (seq effort) (not (str/includes? effort "\u0000"))))
              (or (nil? instructions) (string? instructions))))))

(defn- environment-text? [x]
  ;; Legacy environment paths may use a foreign convention; do not parse locally.
  (and (string? x) (not (str/includes? x "\u0000"))))

(defn- environments? [x]
  (and (vector? x)
       (every? (fn [entry]
                 (and (map? entry) (not (record? entry))
                      (every? #{"environmentId" "cwd" "runtimeWorkspaceRoots"} (keys entry))
                      (environment-text? (get entry "environmentId"))
                      (environment-text? (get entry "cwd"))
                      (let [roots (get entry "runtimeWorkspaceRoots")]
                        (or (nil? roots) (and (vector? roots) (every? environment-text? roots)))))) x)
       ;; Native validation rejects duplicates; unknown IDs remain server-owned.
       (= (count x) (count (distinct (map #(get % "environmentId") x))))))

(defn params
  "Pure text turn/start mapping. Preserve nullable overrides and literal JSON
  outputSchema; native setting effects and schema semantics remain server-owned."
  ([thread-id prompt] (params thread-id prompt {}))
  ([thread-id prompt options]
   (when-not (nonblank? prompt)
     (throw (ex-info "Nonblank literal prompt required" {:kind :invalid-input})))
   (when-not (id/uuid-string? thread-id)
     (throw (ex-info "Valid thread ID required" {:kind :invalid-input :path [:thread-id] :reason :invalid-value})))
   (when-not (and (map? options) (not (record? options)))
     (throw (ex-info "Turn options must be a map" {:kind :invalid-input :path [:options] :reason :not-a-map})))
   (let [wire
         (reduce-kv
          (fn [wire key value]
            (let [valid? (case key
                           (:model :cwd :service-tier :service-tier-for-turn :permissions
                            :client-user-message-id :turn-trigger :parent-turn-id :root-turn-id)
                           (or (nil? value) (and (string? value) (not (str/includes? value "\u0000"))))
                           ;; Effort is model-advertised text, not a closed local enum.
                           :effort (or (nil? value) (and (string? value) (seq value) (not (str/includes? value "\u0000"))))
                           :summary (or (nil? value) (contains? #{"auto" "concise" "detailed" "none"} value))
                           :runtime-workspace-roots (or (nil? value) (path/absolute-roots? value))
                           :disabled-plugin-ids
                           (or (nil? value)
                               (and (vector? value)
                                    (every? #(and (string? %) (not (str/includes? % "\u0000"))) value)))
                           :responsesapi-client-metadata (or (nil? value) (metadata/client-metadata? value))
                           :cyber-access-program (or (nil? value)
                                                     (contains? #{"standard" "daybreakBlue" "daybreakRed"} value))
                           :personality (or (nil? value) (contains? policy/personalities value))
                           :multi-agent-mode (or (nil? value) (policy/multi-agent-mode? value))
                           :environments (or (nil? value) (environments? value))
                           :collaboration-mode (or (nil? value) (collaboration-mode? value))
                           :additional-context (or (nil? value) (additional-context? value))
                           :server-request-policy (contains? #{:decline :manual} value)
                           :output-schema (data/json-data? value)
                           :sandbox-policy (or (nil? value) (policy/sandbox-policy? value))
                           :approval-policy (or (nil? value) (policy/approval-policy? value))
                           :approvals-reviewer (or (nil? value) (contains? policy/reviewers value))
                           (throw (ex-info "Unsupported turn/start option"
                                           {:kind :invalid-input :path [key] :reason :unsupported-option})))]
              (when-not valid?
                (throw (ex-info "Invalid turn/start option" {:kind :invalid-input :path [key] :reason :invalid-value})))
              (if (= key :server-request-policy) wire
                (assoc wire (case key
                            :responsesapi-client-metadata "responsesapiClientMetadata"
                            :collaboration-mode "collaborationMode"
                            :additional-context "additionalContext"
                            :cyber-access-program "cyberAccessProgram"
                            :multi-agent-mode "multiAgentMode"
                            :parent-turn-id "parentTurnId"
                            :root-turn-id "rootTurnId"
                            :client-user-message-id "clientUserMessageId"
                            :turn-trigger "turnTrigger"
                            :runtime-workspace-roots "runtimeWorkspaceRoots"
                            :disabled-plugin-ids "disabledPluginIds"
                            :sandbox-policy "sandboxPolicy"
                            :output-schema "outputSchema"
                            :service-tier "serviceTier"
                            :service-tier-for-turn "serviceTierForTurn"
                            :approval-policy "approvalPolicy"
                            :approvals-reviewer "approvalsReviewer"
                            (name key)) value))))
          {"threadId" thread-id "input" [{"type" "text" "text" prompt}]} options)]
     ;; Native Option fields conflict only when both selections are non-null.
     (when (and (some? (:permissions options)) (some? (:sandbox-policy options)))
       (throw (ex-info "Permissions profile and inline sandbox conflict"
                       {:kind :invalid-input :path [:permissions :sandbox-policy] :reason :conflicting-options})))
     wire)))

(defn start!
  "Start one explicit text turn with typed nullable overrides and output-schema.
  Overrides may persist natively; retained start-params are intent, not adoption.
  Start acknowledgment is separate from terminal result; timed deref is wait-only."
  ([conn thread prompt]
   ;; Saved legacy functions can run inside a three-arity Var wrapper.
   (launch! conn thread "turn/start" (params (:id thread) prompt {}) :decline))
  ([conn thread prompt options]
   ;; Validate before claiming the message lease or registering an RPC waiter.
   (launch! conn thread "turn/start" (params (:id thread) prompt options) (get options :server-request-policy :decline))))

(defn start-queued!
  "Explicitly start queued work on the opted-in owned endpoint. Optional selection
  is not echoed by the native reply. Observe turn identity and terminal separately;
  no consumption claim, automatic retry, exec or steer fallback."
  ([conn thread] (start-queued! conn thread {}))
  ([conn thread options]
   (when-not (and (map? options) (not (record? options)))
     (throw (ex-info "Start options must be a map" {:kind :invalid-input :path [:options] :reason :not-a-map})))
   (let [policy (get options :server-request-policy :decline)]
     (when-not (contains? #{:decline :manual} policy)
       (throw (ex-info "Invalid start option" {:kind :invalid-input :path [:server-request-policy] :reason :invalid-value})))
     (launch! conn thread "thread/queue/start"
              (queue/start-params (:id thread) (dissoc options :server-request-policy)) policy))))

(def respond-callback! approval/respond!)
(def respond-command-approval! approval/respond!)

(defn- validate-target! [conn turn turn-id]
  ;; Caller holds the connection lock. This is a local lifecycle guard, not a
  ;; substitute for the native expected-turn precondition after queue admission.
  (when-not (and (= :running (:phase @(:state turn)))
                 (= turn-id (:turn-id @(:state turn)))
                 (not (realized? (:result turn)))
                 (identical? (:owner turn) (:owner @(:consumer conn))))
    (throw (ex-info "Control requires the same active observed turn"
                    (issue :invalid-input :turn-not-active)))))

(defn- project-control [request turn-id reply]
  (let [base {:request-id (:id request) :method (:method request)
              :turn-id turn-id :native (:native reply)}
        valid? (if (= "turn/steer" (:method request))
                 (= turn-id (get-in reply [:result "turnId"]))
                 (map? (:result reply)))]
    (case (:status reply)
      :ok (if valid? (assoc base :status :acknowledged)
              (assoc base :status :failed :error (issue :protocol :invalid-control-response)))
      :rpc-error (assoc base :status :failed
                        :error (assoc (issue :rpc :turn-control) :rpc-error (:error reply)))
      (assoc base :status :closed :error (:error reply)))))

(defn- control! [conn turn method prompt]
  (when-not (and (map? turn) (identical? conn (:connection turn))
                 (= (:connection-id (connection/snapshot conn))
                    (get-in turn [:thread :connection-id])))
    (throw (ex-info "Control requires the turn's owned connection"
                    (issue :invalid-input :wrong-connection))))
  (when (and (= method "turn/steer") (not (nonblank? prompt)))
    (throw (ex-info "Steer requires nonblank literal text" (issue :invalid-input :prompt))))
  (let [turn-id (:turn-id @(:state turn))
        admit! #(validate-target! conn turn turn-id)
        _ (locking (:lock conn) (admit!))
        params (if (= method "turn/steer")
                 {"threadId" (get-in turn [:thread :id]) "expectedTurnId" turn-id
                  "input" [{"type" "text" "text" prompt}]}
                 {"threadId" (get-in turn [:thread :id]) "turnId" turn-id})
        request (connection/request! conn method params admit!)
        result (promise)]
    (process/daemon!
     (str "clajent-turn-control-" (:id request))
     (fn []
       (deliver result
                (try (project-control request turn-id @(:reply request))
                     (catch Throwable _
                       {:status :failed :error (issue :protocol :control-projection)})))))
    (assoc request :result result)))

(defn steer!
  "Send literal text to the active observed turn. Control result is RPC acknowledgment,
  not model consumption, a new turn, terminal completion or queued delivery. No retry."
  [conn turn prompt]
  (control! conn turn "turn/steer" prompt))

(defn interrupt!
  "Request native interruption of the active observed turn. Acknowledgment is separate
  from the turn's terminal result; errors do not invoke host termination or retry."
  [conn turn]
  (control! conn turn "turn/interrupt" nil))
