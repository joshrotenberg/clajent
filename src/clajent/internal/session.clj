(ns clajent.internal.session
  "Internal owned sessions and native turn operations; no serialized public reference."
  (:require [clajent.internal.session-request :as request]
            [clajent.internal.session-data :as data]
            [clajent.internal.session-capabilities :as capabilities]
            [clajent.internal.turn-request :as turn-request]
            [clajent.internal.codex-experimental :as experimental]
            [clajent.internal.codex-turn :as codex-turn]
            [clajent.internal.claude-turn :as claude-turn]
            [clajent.internal.claude-control :as claude-control]
            [clajent.internal.claude-permission :as claude-permission]
            [clajent.internal.codex-approval :as codex-approval]
            [clajent.internal.codex-initialize :as initialize]
            [clajent.internal.codex-connection :as codex]
            [clajent.internal.codex-thread :as thread]
            [clajent.internal.claude-duplex :as claude]
            [clajent.internal.hermetic :as hermetic]
            [clajent.internal.owned-stdio :as stdio]
            [clajent.internal.process :as process]))

;; Opaque printed value; native resources never belong in shared error data.
;; turns is the local follow-up queue: an atom of {:limit :active :queued :next-id
;; :draining? :closed?}, where :active is the latest started turn's native result.
(deftype OwnedSession [connection plan thread cleanup-ms turns])

(defn- error-summary [data transport fallback]
  (let [code (or (:rpc-code data) (get-in data [:rpc-error "code"]))]
    (cond-> {:kind (if (contains? data/error-kinds (:kind data)) (:kind data) :transport)
             :transport transport
             :reason (if (contains? data/error-reasons (:reason data)) (:reason data) fallback)}
      (and (integer? code) (<= Integer/MIN_VALUE code Integer/MAX_VALUE)) (assoc :rpc-code code))))
(defn- project-connection [state transport]
  (assoc (select-keys state [:connection-id :pid :phase :closed? :alive? :exit-code])
         :close-error (when-let [cause (:close-error state)]
                        (error-summary cause transport :connection-closed))))
(defn- connection-facts [connection]
  (project-connection (stdio/snapshot connection) (:transport connection)))
(defn- cleanup! [connection wait-ms]
  (try
    (stdio/close! connection)
    (let [finished (deref (:done connection) wait-ms ::timeout)]
      (data/validate! data/cleanup
                      (if (= ::timeout finished)
                        {:status :timeout :connection (connection-facts connection)}
                        (cond-> {:status (if (false? (:alive? finished)) :closed :incomplete)
                                 :connection (project-connection finished (:transport connection))}
                          (:codex-home finished) (assoc :codex-home (:codex-home finished))))))
    (catch Throwable _ {:status :failed :error {:kind :transport :reason :cleanup}})))
(defn- wait-for-thread! [operation wait-ms transport]
  (let [result (deref (:result operation) wait-ms ::timeout)]
    (when (= ::timeout result)
      (throw (ex-info "Thread creation wait expired"
                      {:kind :timeout :reason :thread-start-wait})))
    (when-not (= :created (:status result))
      (throw (ex-info "Thread creation failed"
                      (error-summary (:error result) transport :thread-start-rejected))))
    (:thread result)))

(defn open!
  "Validate complete intent and explicit cleanup wait before launch. Return opening
  facts/opaque handle or sanitized failed stage plus cleanup outcome. No retry/turn.
  Waits bound local waiting only; setup timeout may have remote effects."
  [opening-request cleanup-timeout-ms]
  (when-not (initialize/timeout? cleanup-timeout-ms)
    (throw (ex-info "A positive bounded cleanup wait is required"
                    {:kind :invalid-input :path [:cleanup-timeout-ms] :reason :invalid-value})))
  ;; The plan reads a :context's files and seals the launch before anything starts.
  (let [p (request/open-plan opening-request)
        {:keys [provider transport process launch]} p
        options (get opening-request :provider-options {})
        owner (atom nil) stage (atom :launch) prompt-dir (atom nil)]
    (try
      (let [conn (case provider
                   :claude (let [options (cond-> (or (:options launch) options)
                                           (:prompt launch)
                                           (assoc :append-system-prompt-file
                                                  (str (reset! prompt-dir (hermetic/prompt-dir! (:prompt launch)))
                                                       "/" hermetic/prompt-file-name)))]
                             (claude/open! (cond-> (assoc options :binary (:binary process) :cwd (:cwd process))
                                             launch (assoc :env (:env launch))
                                             @prompt-dir (assoc :context-dir @prompt-dir))))
                   :codex (codex/open! (cond-> process
                                         launch (assoc :env (:env launch) :codex-home (:codex-home launch)))))]
        (reset! owner conn)
        (reset! (:side-overflow conn) (get opening-request :side-overflow :fail))
        (stdio/enable-idle-drain! conn)
        (let [owned-thread
              (when (= provider :codex)
                (reset! stage :initialize)
                (let [{:keys [params timeout-ms]} (:initialization p)]
                  (codex/initialize! conn params timeout-ms))
                (reset! stage :thread-start)
                (wait-for-thread! (thread/start! conn (assoc options :cwd (:cwd process)))
                                  (:thread-timeout-ms opening-request) transport))
              facts (connection-facts conn)]
          (when-not (and (= :ready (:phase facts)) (true? (:alive? facts)))
            (throw (ex-info "Connection closed during setup"
                            {:kind :transport :reason :connection-closed})))
          {:status :opened
           :handle (OwnedSession. conn p owned-thread cleanup-timeout-ms
                                  (atom {:limit (get opening-request :follow-up-limit 0) :active nil
                                         :queued [] :next-id 0 :draining? false :closed? false}))
           :opening-facts (data/validate! data/opening
                                          (cond-> {:provider provider :transport transport :connection facts}
                                            (= provider :codex) (assoc :initialization :completed
                                                                      :thread (assoc owned-thread :status :created))
                                            (:context p) (assoc :context (:context p))))}))
      (catch Throwable t
        ;; Once launched, the connection owns the prompt file; before that, nothing does.
        (when-let [dir (when-not @owner @prompt-dir)]
          (hermetic/delete-tree! (java.io.File. ^String dir)))
        {:status :failed :stage @stage
         :error (error-summary (ex-data t) transport :setup)
         :cleanup (if-let [conn @owner] (cleanup! conn cleanup-timeout-ms)
                      {:status (if (or (= :invalid-input (:kind (ex-data t)))
                                       (and (= :executable (:kind (ex-data t)))
                                            (= :launch (:reason (ex-data t)))))
                                 :not-started :unavailable)})}))))

(defn- owned-handle! [handle]
  (when-not (instance? OwnedSession handle)
    (throw (ex-info "An owned managed session handle is required"
                    {:kind :invalid-input :path [:handle] :reason :invalid-value})))
  handle)

(defn- settle-entry!
  "Caller holds the turns lock, so an entry that has left the queue is always
  settled or started. Settle a follow-up that will never start natively; no input
  was written for it."
  [entry reason]
  (deliver (:started entry) {:status :settled
                             :result {:status :not-started :error {:kind :cancelled :reason reason}}}))

(defn- close-queue!
  "Refuse further follow-ups and settle each still-queued turn as not started.
  A concurrent close! waits on the lock, so it too returns only after they settle."
  [^OwnedSession handle]
  (let [turns (.-turns handle)]
    (locking turns
      (doseq [entry (:queued @turns)]
        (settle-entry! entry :session-closed))
      (swap! turns assoc :closed? true :queued []))))

(defn close!
  "Close admission and wait with the handle's explicit cleanup budget. Repeatable.
  :closed confirms stopped direct child; timeout/incomplete/failed stays explicit.
  Still-queued follow-up turns settle first as :not-started with :session-closed.
  Does not interrupt a native turn or establish descendant termination."
  [handle]
  (owned-handle! handle)
  (close-queue! handle)
  (cleanup! (.-connection ^OwnedSession handle) (.-cleanup-ms ^OwnedSession handle)))

(defn- observed-identity [provider connection owned-thread]
  (let [native-id (case provider :claude (:id @(:session-state connection)) :codex (:id owned-thread))]
    (cond
      (nil? native-id) {:status :unknown}
      (and (string? native-id) (> (count native-id) data/identity-limit))
      {:status :withheld :reason :identity-too-large :observed-length (count native-id)}
      (not (data/identity-text? native-id)) {:status :withheld :reason :identity-invalid}
      :else {:status :known :kind (case provider :claude :session :codex :thread)
             :id native-id :connection-id (:connection-id @(:state connection))
             :source (case provider :claude :managed-init :codex :thread-start)})))

(defn capabilities
  "Static implemented client contract. No server negotiation, state read or grant."
  [handle]
  (owned-handle! handle)
  (capabilities/descriptor (:provider (.-plan ^OwnedSession handle))))

(defn snapshot
  "Current bounded native managed state, not queued-frame consumption or durable
  liveness/capability proof. Requested ID never supplies the observed ID. :queue
  counts follow-up turns waiting locally behind a running one. No mutation."
  [handle]
  (owned-handle! handle)
  (let [conn (.-connection ^OwnedSession handle)
        {:keys [provider transport]} (.-plan ^OwnedSession handle)
        {:keys [limit queued]} @(.-turns ^OwnedSession handle)]
    (locking (:lock conn)
      (data/validate! data/snapshot
                      (merge {:provider provider :transport transport :connection (connection-facts conn)
                              :identity {:requested-id (when (= provider :claude) (:requested-session-id conn))
                                         :observed (observed-identity provider conn (.-thread ^OwnedSession handle))}
                              :queue {:limit limit :queued (count queued)}}
                             (stdio/idle-snapshot conn))))))

(defn- turn-intent
  "Literal turn request mapped onto the owned context, without availability checks."
  [handle turn-request-value]
  (owned-handle! handle)
  (turn-request/validate-envelope! turn-request-value)
  (let [conn (.-connection ^OwnedSession handle)
        owned-thread (.-thread ^OwnedSession handle)
        {:keys [provider transport]} (.-plan ^OwnedSession handle)]
    (when (= provider :codex)
      (locking (:lock conn)
        (try (thread/validate-owned! (:connection-id @(:state conn)) owned-thread)
             (catch clojure.lang.ExceptionInfo e (turn-request/native-error! (ex-data e) [:session] :thread-not-owned)))))
    {:provider provider :transport transport :request turn-request-value
     :connection-id (:connection-id @(:state conn))
     :native-options (turn-request/native-plan provider (:id owned-thread) turn-request-value)}))

(defn- availability-error! [e]
  (turn-request/native-error! (ex-data e)
                              (if (= :experimental-api-required (:reason (ex-data e))) [:provider-options] [:session])
                              :connection-not-ready))

(defn- codex-feature-gate!
  "Caller holds the connection lock."
  [conn intent]
  (experimental/validate-turn-state! @(:state conn) (experimental/turn-feature (get-in intent [:native-options :params]))))

(defn turn-plan
  "Read-only literal turn intent plus current local availability checks. No lease,
  RPC, input, worker or identity adoption. This observation reserves nothing;
  native execution must validate ownership/state again at admission/write."
  [handle turn-request-value]
  (let [intent (turn-intent handle turn-request-value)
        conn (.-connection ^OwnedSession handle)]
    (locking (:lock conn)
      (try
        (stdio/validate-message-consumer! @(:state conn) @(:consumer conn))
        (case (:provider intent)
          :claude (do (claude-control/handover! (:controls conn))
                      (claude-turn/validate-write-state! @(:state conn)))
          :codex (codex-feature-gate! conn intent))
        (catch clojure.lang.ExceptionInfo e (availability-error! e)))
      (into {:status :planned} intent))))

;; queued is nil for a turn started directly, else its follow-up entry
;; {:id :request :started}. A queued turn has no operation of its own: :started
;; delivers {:status :started :operation op} or {:status :settled :result r}.
(deftype OwnedTurn [session plan operation queued])

(defn- start-native!
  "Start once through native admission after read-only preflight. Return an opaque
  native operation, not an acknowledgment/completion. No retry/implicit timeout.
  Unexpected synchronous failures have unknown native effects; caller retains session."
  [handle turn-request-value]
  (let [p (turn-plan handle turn-request-value)
        conn (.-connection ^OwnedSession handle)
        owned-thread (.-thread ^OwnedSession handle)]
    (try
      (let [operation (case (:provider p)
                        :claude (claude-turn/start! conn (:prompt turn-request-value))
                        :codex (if (contains? turn-request-value :provider-options)
                                 (codex-turn/start! conn owned-thread (:prompt turn-request-value) (:provider-options turn-request-value))
                                 (codex-turn/start! conn owned-thread (:prompt turn-request-value))))]
        (OwnedTurn. handle p operation nil))
      (catch clojure.lang.ExceptionInfo e
        (if (contains? #{:invalid-input :busy} (:kind (ex-data e)))
          (turn-request/native-error! (ex-data e)
                                      (if (= :experimental-api-required (:reason (ex-data e))) [:provider-options] [:session])
                                      :turn-start-rejected)
          (throw (ex-info "Native managed turn start failed"
                          (assoc (error-summary (ex-data e) (:transport p) :turn-start)
                                 :stage :turn-start :native-effects :unknown)))))
      (catch Throwable _
        (throw (ex-info "Native managed turn start failed"
                        {:kind :transport :transport (:transport p) :reason :turn-start
                         :stage :turn-start :native-effects :unknown}))))))

(defn- running?
  "Whether the latest turn started through this session has an unsettled root."
  [state]
  (boolean (some-> (:active state) realized? not)))

(def ^:private settle-poll-ms 50)

(defn- start-queued!
  "Start a dequeued follow-up exactly as start-turn! would. A refusal settles the
  entry as :not-started; an unexpected failure as :failed with unknown effects.
  Returns the started turn's native result promise, or nil."
  [^OwnedSession handle entry]
  (try
    (let [op (.-operation ^OwnedTurn (start-native! handle (:request entry)))]
      (deliver (:started entry) {:status :started :operation op})
      (:result op))
    (catch Throwable t
      (let [data (ex-data t)
            refused? (contains? #{:invalid-input :busy} (:kind data))]
        (deliver (:started entry)
                 {:status :settled
                  :result {:status (if refused? :not-started :failed)
                           :error (error-summary data (:transport (.-plan handle))
                                                 (if refused? :turn-start-rejected :turn-start))}}))
      nil)))

(defn- await-settled!
  "Wait until p is delivered or the queue closes."
  [turns p]
  (while (not (or (realized? p) (:closed? @turns)))
    (deref p settle-poll-ms nil)))

(defn- handover-pending
  "Promises a Claude start must wait on: interrupt replies and raw writes still in
  flight, which its handover check refuses. A root result can arrive before either
  settles. Codex has none."
  [^OwnedSession handle]
  (when (= :claude (:provider (.-plan handle)))
    (let [conn (.-connection handle)]
      (into (claude-control/pending-replies (:controls conn)) (stdio/pending-written conn)))))

(defn- drain!
  "Worker body: start each queued follow-up once the turn ahead settles and, on
  Claude, its interrupt replies and raw writes have too; in order, exiting when
  the queue is empty or closed."
  [^OwnedSession handle]
  (let [turns (.-turns handle)]
    (loop []
      (when-let [result (:active @turns)]
        (await-settled! turns result))
      (doseq [p (handover-pending handle)]
        (await-settled! turns p))
      (when (locking turns
              (let [state @turns]
                (cond
                  (or (:closed? state) (empty? (:queued state)))
                  (do (swap! turns assoc :draining? false) false)
                  ;; A direct start won the race to an idle session; wait on it.
                  (running? state) true
                  (seq (handover-pending handle)) true
                  :else (let [entry (first (:queued state))]
                          (swap! turns update :queued subvec 1)
                          (when-let [result (start-queued! handle entry)]
                            (swap! turns assoc :active result))
                          true))))
        (recur)))))

(defn- enqueue!
  "Caller holds the turns lock. Validate the request now; the native start,
  with its availability checks, happens when the turns ahead have settled."
  [^OwnedSession handle turn-request-value]
  (let [intent (turn-intent handle turn-request-value)
        conn (.-connection handle)
        turns (.-turns handle)]
    (when (= :codex (:provider intent))
      (locking (:lock conn)
        (try (codex-feature-gate! conn intent)
             (catch clojure.lang.ExceptionInfo e (availability-error! e)))))
    (let [{:keys [limit queued next-id draining?]} @turns]
      (when (>= (count queued) limit)
        (throw (ex-info "Follow-up queue is full"
                        {:kind :busy :path [:session] :reason :queue-full :limit limit})))
      (let [entry {:id next-id :request turn-request-value :started (promise)}]
        (swap! turns #(-> % (update :queued conj entry) (update :next-id inc) (assoc :draining? true)))
        (when-not draining?
          (process/daemon! (str "clajent-follow-up-" (:connection-id intent)) #(drain! handle)))
        (OwnedTurn. handle intent nil entry)))))

(defn start-turn!
  "Start one native turn, or queue it as a follow-up when the session was opened
  with a positive :follow-up-limit and a turn is running or already queued.
  Either way return an opaque turn. A full queue throws :busy/:queue-full rather
  than blocking. A queued turn starts, through the same native admission, when the
  turns ahead settle. Unexpected synchronous failures have unknown native effects."
  [handle turn-request-value]
  (owned-handle! handle)
  (let [turns (.-turns ^OwnedSession handle)]
    (locking turns
      (let [state @turns]
        (cond
          ;; close! has begun; its cleanup may not have closed the connection yet.
          (:closed? state)
          (throw (ex-info "Session is closed"
                          {:kind :invalid-input :path [:session] :reason :connection-not-ready}))
          (and (pos? (:limit state)) (or (seq (:queued state)) (running? state)))
          (enqueue! handle turn-request-value)
          :else
          (let [turn (start-native! handle turn-request-value)]
            (swap! turns assoc :active (:result (.-operation ^OwnedTurn turn)))
            turn))))))

(defn- owned-turn! [turn]
  (when-not (instance? OwnedTurn turn)
    (throw (ex-info "An owned managed turn is required"
                    {:kind :invalid-input :path [:turn] :reason :invalid-value})))
  turn)

(defn cancel-turn!
  "Remove a queued follow-up turn before it starts; it settles as :not-started
  with :queue-cancelled. Returns {:status :cancelled}, or {:status :not-queued}
  when the turn is not waiting in the queue (started, settled or never queued)."
  [turn]
  (owned-turn! turn)
  (let [entry (.-queued ^OwnedTurn turn)
        turns (.-turns ^OwnedSession (.-session ^OwnedTurn turn))
        removed? (when entry
                   (locking turns
                     (let [queued (:queued @turns)]
                       (when (some #(= (:id entry) (:id %)) queued)
                         (settle-entry! entry :queue-cancelled)
                         (swap! turns assoc :queued (filterv #(not= (:id entry) (:id %)) queued))
                         true))))]
    (if removed? {:status :cancelled} {:status :not-queued})))

(defn- turn-operation
  "The native operation, or nil while a follow-up waits or when it never started."
  [^OwnedTurn turn]
  (or (.-operation turn)
      (let [started (:started (.-queued turn))]
        (when (realized? started) (:operation @started)))))

(defn- started-operation! [turn]
  (or (turn-operation turn)
      (if (realized? (:started (.-queued ^OwnedTurn turn)))
        (throw (ex-info "The queued turn never started"
                        {:kind :invalid-input :path [:turn] :reason :turn-not-started}))
        (throw (ex-info "The turn is still queued"
                        {:kind :busy :path [:turn] :reason :turn-queued})))))

(defn- await-start
  "Wait up to timeout-ms for a queued turn to leave the queue. Returns [outcome
  remaining-ms]: outcome is ::queued or the delivered :started value."
  [^OwnedTurn turn timeout-ms]
  (if-let [entry (.-queued turn)]
    (let [begin (System/nanoTime)
          outcome (deref (:started entry) timeout-ms ::queued)]
      [outcome (max 0 (- timeout-ms (quot (- (System/nanoTime) begin) 1000000)))])
    [{:status :started :operation (.-operation turn)} timeout-ms]))

(defn turn-signals
  "Provider-scoped native promises only. Deref waiting does not cancel a turn.
  Claude session-context is not a start ack; Codex start-ack/observed-turn are not
  terminal completion. Raw native values stay in the explicitly native container.
  A queued turn has none until it starts: :busy/:turn-queued, or
  :turn-not-started once it settled without starting."
  [turn]
  (owned-turn! turn)
  (let [p (.-plan ^OwnedTurn turn) op (started-operation! turn)]
    {:provider (:provider p) :transport (:transport p)
     :native (cond-> {:written (:written op) :result (:result op)}
               (= :claude (:provider p)) (assoc :session-context (:session op))
               (= :codex (:provider p)) (assoc :start-ack (:ack op) :observed-turn (:started op)))}))

(defn- bounded-id [native-id facts]
  (cond
    (nil? native-id) {:status :unknown}
    (and (string? native-id) (> (count native-id) data/identity-limit))
    {:status :withheld :reason :identity-too-large :observed-length (count native-id)}
    (not (data/identity-text? native-id)) {:status :withheld :reason :identity-invalid}
    :else (assoc facts :status :known :id native-id)))

(defn- project-turn-result [p result]
  ;; Native result owns correlation. Never consult mutable next-turn/session state,
  ;; another promise, or requested IDs to fill missing terminal observations.
  (let [{:keys [provider transport]} p
        ref (case provider :claude (:session result) :codex (:thread result))
        completed? (= :completed (:status result))]
    (data/validate!
     data/turn-result
     {:provider provider :transport transport :status (:status result)
      :identity {:observed (bounded-id (:id ref)
                                      {:kind (case provider :claude :session :codex :thread)
                                       :connection-id (:connection-id ref)
                                       :source (case provider :claude :managed-init :codex :thread-start)})
                 :native-turn-id (bounded-id (when (= provider :codex) (:turn-id result)) {:source :start-ack})
                 :local-turn-index (when (= provider :claude) (:turn-index result))}
      :answer (when completed? (:text result))
      :partial-text (if completed? (or (get-in result [:native :partial-text]) "")
                       (or (:text result) (get-in result [:native :partial-text]) ""))
      :error (when-let [cause (:error result)] (error-summary cause transport :turn-result))})))

(defn await-turn
  "Wait only on this operation's native root result, with an explicit bounded budget.
  :pending/:expired means local waiting expired, never cancellation or completion.
  Successful answer is exact; noncompleted text is partial, never an answer. Raw
  provider evidence/accounting remains accessible through turn-signals, not normalized.
  A queued turn's budget covers its time in the queue; one that never started
  settles as :not-started (or :failed when its start failed unexpectedly)."
  [turn timeout-ms]
  (owned-turn! turn)
  (when-not (initialize/timeout? timeout-ms)
    (throw (ex-info "A positive bounded turn wait is required"
                    {:kind :invalid-input :path [:timeout-ms] :reason :invalid-value})))
  (let [p (.-plan ^OwnedTurn turn)
        [outcome remaining] (await-start turn timeout-ms)
        result (case (:status outcome)
                 :started (deref (:result (:operation outcome)) remaining ::pending)
                 :settled (:result outcome)
                 ::pending)]
    (if (= ::pending result)
      (data/validate! data/turn-result {:provider (:provider p) :transport (:transport p)
                                      :status :pending :wait-status :expired})
      (project-turn-result p result))))

(deftype OwnedControl [turn operation action])

(defn interrupt!
  "Request once through this owned turn's native interrupt admission. The returned
  opaque control is not terminal settlement, cancellation proof or host termination.
  No caller IDs, retry, fallback or implicit waiting; caller retains session on error.
  A queued turn is not interruptible; cancel-turn! removes it from the queue."
  [turn]
  (owned-turn! turn)
  (let [handle (.-session ^OwnedTurn turn)
        conn (.-connection ^OwnedSession handle)
        op (started-operation! turn)
        {:keys [provider transport]} (.-plan ^OwnedTurn turn)]
    (try
      (OwnedControl. turn (case provider
                           :claude (claude-turn/interrupt! conn op)
                           :codex (codex-turn/interrupt! conn op))
                     :interrupt)
      (catch clojure.lang.ExceptionInfo e
        (if (contains? #{:invalid-input :busy} (:kind (ex-data e)))
          (turn-request/native-error! (ex-data e) [:turn] :turn-not-active)
          (throw (ex-info "Native managed interrupt failed"
                          (assoc (error-summary (ex-data e) transport :interrupt)
                                 :stage :interrupt :native-effects :unknown)))))
      (catch Throwable _
        (throw (ex-info "Native managed interrupt failed"
                        {:kind :transport :transport transport :reason :interrupt
                         :stage :interrupt :native-effects :unknown}))))))

(defn- owned-control! [control]
  (when-not (instance? OwnedControl control)
    (throw (ex-info "An owned managed control is required"
                    {:kind :invalid-input :path [:control] :reason :invalid-value})))
  control)

(defn control-signals
  "Original provider-native written/raw-reply/projected-acknowledgment promises.
  None is the root result; use await-turn separately. No copied promises/worker.
  Native identity/error/evidence shapes intentionally retain provider scope."
  [control]
  (owned-control! control)
  (let [turn (.-turn ^OwnedControl control)
        p (.-plan ^OwnedTurn turn)
        op (.-operation ^OwnedControl control)]
    (case (.-action ^OwnedControl control)
      :interrupt {:provider (:provider p) :transport (:transport p) :action :interrupt
                  :native {:written (:written op) :reply (:reply op) :acknowledgment (:result op)}}
      :callback-response {:provider (:provider p) :transport (:transport p) :action :callback-response
                          :native {:written (:written op) :result (:result op)}})))

(defn- bounded-request-id [value]
  (if (integer? value)
    (if (<= Long/MIN_VALUE value Long/MAX_VALUE)
      {:status :known :id value :source :native-control}
      {:status :withheld :reason :identity-invalid})
    (bounded-id value {:source :native-control})))

(defn await-control
  "Bounded local wait on this control's native projected receipt only. An
  acknowledged receipt is not root settlement or interruption causality. Raw reply,
  written and root promises never satisfy this wait; no retry/termination/mutation."
  [control timeout-ms]
  (owned-control! control)
  (when-not (initialize/timeout? timeout-ms)
    (throw (ex-info "A positive bounded control wait is required"
                    {:kind :invalid-input :path [:timeout-ms] :reason :invalid-value})))
  (let [turn (.-turn ^OwnedControl control)
        {:keys [provider transport]} (.-plan ^OwnedTurn turn)
        action (.-action ^OwnedControl control)
        result (deref (:result (.-operation ^OwnedControl control)) timeout-ms ::pending)
        base {:provider provider :transport transport :action action}]
    (data/validate!
     (case action :interrupt data/control-receipt :callback-response data/callback-receipt)
     (if (= ::pending result)
       (assoc base :status :pending :wait-status :expired)
       (let [ref (case provider :claude (:session result) :codex (:thread (turn-operation turn)))]
         ;; Codex thread is the immutable creation observation on the original native
         ;; operation. Receipt turn ID/local index comes only from that receipt.
         (assoc base :status (:status result)
                :request-id (bounded-request-id (:request-id result))
                :identity {:observed (bounded-id (:id ref)
                                                {:kind (case provider :claude :session :codex :thread)
                                                 :connection-id (:connection-id ref)
                                                 :source (case provider :claude :managed-init :codex :thread-start)})
                           :native-turn-id (bounded-id (when (= provider :codex) (:turn-id result)) {:source :start-ack})
                           :local-turn-index (when (= provider :claude) (:turn-index result))}
                :error (when-let [cause (:error result)]
                         (error-summary cause transport (case action :interrupt :interrupt :callback-response :connection-closed)))))))))

(defn- poll-observation [turn timeout-ms source]
  (owned-turn! turn)
  (when-not (data/poll-timeout? timeout-ms)
    (throw (ex-info "A nonnegative bounded observation poll is required"
                    {:kind :invalid-input :path [:timeout-ms] :reason :invalid-value})))
  (let [{:keys [provider transport connection-id]} (.-plan ^OwnedTurn turn)
        frame (try
                (let [[outcome remaining] (await-start turn timeout-ms)]
                  (when-let [operation (:operation outcome)]
                    ((case [provider source]
                       [:claude :managed-side] claude-turn/next-message!
                       [:codex :managed-side] codex-turn/next-message!
                       [:claude :managed-root] claude-turn/next-root-message!
                       [:codex :managed-root] codex-turn/next-root-message!) operation remaining)))
                (catch InterruptedException _
                  (.interrupt (Thread/currentThread))
                  (throw (ex-info "Observation poll interrupted"
                                  {:kind :cancelled :transport transport :reason :observation-interrupted})))
                (catch Throwable t
                  (throw (ex-info "Native side observation failed"
                                  (assoc (error-summary (ex-data t) transport :side-observation)
                                         :stage :side-observation :observation-effects :unknown)))))]
    (data/validate!
     data/side-observation
     (cond-> {:provider provider :transport transport :connection-id connection-id :source source
              :status (if (nil? frame) :empty :observed)}
       (some? frame) (assoc :native {:frame frame})))))

(defn next-observation!
  "Poll at most one entry from this operation's native managed side queue. Explicit
  0..Integer/MAX_VALUE local budget; empty is no observation, not root settlement or
  stream closure. Frames retain provider scope and may be unrelated/untrusted. No
  new lease/worker/RPC/replay and no consumption of root or control promises.
  A queued turn's budget covers its time in the queue; until it starts, :empty."
  [turn timeout-ms]
  (poll-observation turn timeout-ms :managed-side))

(defn next-root-observation!
  "Poll at most one copy of a frame this operation consumed as root evidence, with
  the same budget and shape as next-observation! and :source :managed-root. Root
  evidence, the answer and the side queue are unchanged. The queue holds the
  first root-limit frames a caller has not polled; later ones are counted under
  turn-snapshot :root-queue :dropped-count and never fail the turn."
  [turn timeout-ms]
  (poll-observation turn timeout-ms :managed-root))

(defn- root-limit [provider]
  (case provider :claude claude-turn/root-limit :codex codex-turn/root-limit))

(defn- side-limit [provider]
  (case provider :claude claude-turn/side-limit :codex codex-turn/side-limit))

(defn- queued-snapshot
  "A follow-up without a native operation has local queue state only: :queued
  with its :queue-position, :starting while it leaves the queue, or its settled
  :not-started/:failed status."
  [^OwnedTurn turn]
  (let [{:keys [provider transport]} (.-plan turn)
        handle ^OwnedSession (.-session turn)
        entry (.-queued turn)
        conn (.-connection handle)
        settled (let [started (:started entry)] (when (realized? started) (:result @started)))
        position (when-not settled
                   (first (keep-indexed #(when (= (:id entry) (:id %2)) %1) (:queued @(.-turns handle)))))]
    (locking (:lock conn)
      (data/validate!
       data/turn-snapshot
       (cond-> {:provider provider :transport transport :source :local-queue :connection (connection-facts conn)
                :phase (cond settled (:status settled) position :queued :else :starting)
                :result-realized? (some? settled) :text-preview "" :event-count 0
                :identity {:observed {:status :unknown} :native-turn-id {:status :unknown} :local-turn-index nil}
                :callbacks {:kind (case provider :claude :claude-permission :codex :codex-command-approval)
                            :observed-count 0 :pending-count 0 :encoding-count 0 :admitted-count 0
                            :closed? (some? settled)}
                :root-queue {:limit (root-limit provider) :dropped-count 0}
                :side-queue {:limit (side-limit provider) :dropped-count 0
                             :overflow @(:side-overflow conn)}
                :error (when-let [cause (:error settled)] (error-summary cause transport :turn-start))}
         position (assoc :queue-position position))))))

(defn turn-snapshot
  "Read-only bounded local native state of the original owned operation. Phase,
  partial preview and promise realization are separate observations, not terminal
  proof. Historical turn identity is never filled from requested/newer session IDs.
  No queue/promise consumption, writes, workers, callback responses or permissions.
  A follow-up that has not started reports :source :local-queue instead."
  [turn]
  (owned-turn! turn)
  (let [{:keys [provider transport connection-id]} (.-plan ^OwnedTurn turn)
        op (turn-operation turn)
        conn (.-connection ^OwnedSession (.-session ^OwnedTurn turn))]
    (if-not op
      (queued-snapshot turn)
      (locking (:lock conn)
      (let [s ((case provider :claude claude-turn/snapshot :codex codex-turn/snapshot) op)
            ref (case provider :claude {:id (:session-id s) :connection-id connection-id} :codex (:thread op))
            callbacks (get s (case provider :claude :permissions :codex :approvals))]
        (data/validate!
         data/turn-snapshot
         {:provider provider :transport transport :source :local-native-state :connection (connection-facts conn)
          :phase (:phase s) :result-realized? (realized? (:result op))
          :text-preview (:text-preview s) :event-count (:event-count s) :last-event-ms (:last-event-ms s)
          :identity {:observed (bounded-id (:id ref)
                                          {:kind (case provider :claude :session :codex :thread)
                                           :connection-id (:connection-id ref)
                                           :source (case provider :claude :managed-init :codex :thread-start)})
                     :native-turn-id (bounded-id (when (= provider :codex) (:turn-id s)) {:source :start-ack})
                     :local-turn-index (when (= provider :claude) (:turn-index s))}
          :callbacks (assoc (select-keys callbacks [:observed-count :pending-count :encoding-count :admitted-count :closed?])
                            :kind (case provider :claude :claude-permission :codex :codex-command-approval))
          :root-queue {:limit (root-limit provider) :dropped-count (:root-dropped-count s 0)}
          :side-queue {:limit (side-limit provider) :dropped-count (:side-dropped-count s 0)
                       :overflow (:side-overflow op)}
          :error (when-let [cause (:error s)] (error-summary cause transport :turn-result))}))))))

(defn- callback-kind [provider]
  (case provider :claude :claude-permission :codex :codex-command-approval))

(defn- project-callback [provider [id entry]]
  (case provider
    :claude (let [request (:request entry) tool (get request "tool_name")]
              {:request-id id :tool-name (when (string? tool) tool) :input (get request "input")
               :native {:request request}})
    :codex (let [params (:params entry)]
             {:request-id id :method (:method entry)
              :item-id (when (string? (get params "itemId")) (get params "itemId")) :command (get params "command")
              :native {:params params}})))

(defn pending-callbacks
  "Read the owned operation's still-pending native callbacks: Claude can_use_tool
  permission requests or Codex server requests, in observation order.
  Each keeps its exact native request under :native. :closed? is true once the
  turn settled or closed and no request can still be answered. Read-only: no
  queue consumption, write, worker, grant or policy. A follow-up that has not
  started has none."
  [turn]
  (owned-turn! turn)
  (let [{:keys [provider transport]} (.-plan ^OwnedTurn turn)
        op (turn-operation turn)
        conn (.-connection ^OwnedSession (.-session ^OwnedTurn turn))
        base {:provider provider :transport transport :kind (callback-kind provider)}]
    (data/validate!
     data/pending-callbacks
     (if-not op
       (assoc base :closed? (realized? (:started (.-queued ^OwnedTurn turn))) :requests [])
       (locking (:lock conn)
         (let [tracker (case provider :claude (:permissions op) :codex (:approvals op))]
           (assoc base :closed? (boolean (:closed? @tracker))
                  :requests (mapv #(project-callback provider %)
                                  ((case provider :claude claude-permission/pending :codex codex-approval/pending)
                                   tracker)))))))))

(def ^:private callback-paths
  {:request-id [:request-id] :permission-not-pending [:request-id] :approval-not-pending [:request-id]
   :decision [:decision] :behavior [:decision] :allow-input [:decision] :deny-message [:decision]})

(defn respond-callback!
  "Reply once to one pending callback request ID from pending-callbacks, with an
  exact provider-native decision; nothing is mapped or defaulted. Claude takes
  {:behavior \"allow\"}, {:behavior \"allow\" :updated-input map} or
  {:behavior \"deny\" :message text}; Codex takes \"accept\", \"acceptForSession\",
  \"decline\" or \"cancel\"; file changes take accept/decline, and manual unsupported
  requests take {:result json-data} or {:error json-error}. Returns an opaque control for control-signals and
  await-control, whose receipt is local write evidence only. An unknown, answered
  or expired ID, an invalid decision or a turn no longer running throws
  :invalid-input. No retry, fallback or implicit waiting."
  [turn request-id decision]
  (owned-turn! turn)
  (let [handle (.-session ^OwnedTurn turn)
        conn (.-connection ^OwnedSession handle)
        op (started-operation! turn)
        {:keys [provider transport]} (.-plan ^OwnedTurn turn)]
    (try
      (OwnedControl. turn (case provider
                           :claude (claude-turn/respond-permission! conn op request-id decision)
                           :codex (codex-turn/respond-callback! conn op request-id decision))
                     :callback-response)
      (catch clojure.lang.ExceptionInfo e
        (let [data (ex-data e)]
          (if (contains? #{:invalid-input :busy} (:kind data))
            (turn-request/native-error! data (get callback-paths (:reason data) [:turn]) :turn-not-active)
            (throw (ex-info "Native callback reply failed"
                            (assoc (error-summary data transport :connection-closed)
                                   :stage :callback-response :native-effects :unknown))))))
      (catch Throwable _
        (throw (ex-info "Native callback reply failed"
                        {:kind :transport :transport transport :reason :connection-closed
                         :stage :callback-response :native-effects :unknown}))))))
