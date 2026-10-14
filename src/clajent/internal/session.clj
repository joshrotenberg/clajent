(ns clajent.internal.session
  "Internal owned sessions and native turn operations; no serialized public reference."
  (:require [clajent.internal.session-request :as request]
            [clajent.internal.session-data :as data]
            [clajent.internal.session-capabilities :as capabilities]
            [clajent.internal.turn-request :as turn-request]
            [clajent.internal.data :as values]
            [clajent.internal.strict-json :as json]
            [clajent.internal.codex-experimental :as experimental]
            [clajent.internal.codex-turn :as codex-turn]
            [clajent.internal.claude-turn :as claude-turn]
            [clajent.internal.claude-control :as claude-control]
            [clajent.internal.codex-initialize :as initialize]
            [clajent.internal.codex-connection :as codex]
            [clajent.internal.codex-thread :as thread]
            [clajent.internal.claude-duplex :as claude]
            [clajent.internal.owned-stdio :as stdio]))

;; Opaque printed value; native resources never belong in shared error data.
(deftype OwnedSession [connection plan thread cleanup-ms])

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
                        {:status (if (false? (:alive? finished)) :closed :incomplete)
                         :connection (project-connection finished (:transport connection))})))
    (catch InterruptedException _
      (.interrupt (Thread/currentThread))
      {:status :failed :error {:kind :transport :reason :cleanup}})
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
  Waits bound local waiting only; setup timeout may have remote effects.
  Setup-wait interruption restores caller flag after the bounded cleanup attempt."
  [opening-request cleanup-timeout-ms]
  (when-not (initialize/timeout? cleanup-timeout-ms)
    (throw (ex-info "A positive bounded cleanup wait is required"
                    {:kind :invalid-input :path [:cleanup-timeout-ms] :reason :invalid-value})))
  (let [p (request/open-plan opening-request)
        {:keys [provider transport process]} p
        owner (atom nil) stage (atom :launch)]
    (try
      (let [options (get opening-request :provider-options {})
            conn (case provider
                   :claude (claude/open! (assoc options :binary (:binary process) :cwd (:cwd process)))
                   :codex (codex/open! process))]
        (reset! owner conn)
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
           :handle (OwnedSession. conn p owned-thread cleanup-timeout-ms)
           :opening-facts (data/validate! data/opening
                                          (cond-> {:provider provider :transport transport :connection facts}
                                            (= provider :codex) (assoc :initialization :completed
                                                                      :thread (assoc owned-thread :status :created))))}))
      (catch Throwable t
        (let [interrupted? (instance? InterruptedException t)]
          ;; Preserve caller intent after owned cleanup has had its bounded chance.
          ;; A native layer may already have restored the flag before rethrowing.
          (when interrupted? (Thread/interrupted))
          (try
            {:status :failed :stage @stage
             :error (error-summary (ex-data t) transport :setup)
             :cleanup (if-let [conn @owner] (cleanup! conn cleanup-timeout-ms)
                        {:status (if (or (= :invalid-input (:kind (ex-data t)))
                                         (and (= :executable (:kind (ex-data t)))
                                              (= :launch (:reason (ex-data t)))))
                                   :not-started :unavailable)})}
            (finally
              (when interrupted? (.interrupt (Thread/currentThread))))))))))

(defn- owned-handle! [handle]
  (when-not (instance? OwnedSession handle)
    (throw (ex-info "An owned managed session handle is required"
                    {:kind :invalid-input :path [:handle] :reason :invalid-value})))
  handle)

(defn close!
  "Close admission and wait with the handle's explicit cleanup budget. Repeatable.
  :closed confirms stopped direct child; timeout/incomplete/failed stays explicit.
  Caller cleanup-wait interruption retains failed report/flag; cleanup continues.
  Does not interrupt a native turn or establish descendant termination."
  [handle]
  (owned-handle! handle)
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
  liveness/capability proof. Requested ID never supplies the observed ID. No mutation."
  [handle]
  (owned-handle! handle)
  (let [conn (.-connection ^OwnedSession handle)
        {:keys [provider transport]} (.-plan ^OwnedSession handle)]
    (locking (:lock conn)
      (data/validate! data/snapshot
                      {:provider provider :transport transport :connection (connection-facts conn)
                       :identity {:requested-id (when (= provider :claude) (:requested-session-id conn))
                                  :observed (observed-identity provider conn (.-thread ^OwnedSession handle))}}))))

(defn turn-plan
  "Read-only literal turn intent plus current local availability checks. No lease,
  RPC, input, worker or identity adoption. This observation reserves nothing;
  native execution must validate ownership/state again at admission/write."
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
    (let [native (turn-request/native-plan provider (:id owned-thread) turn-request-value)]
      (locking (:lock conn)
        (try
          (stdio/validate-message-consumer! @(:state conn) @(:consumer conn))
          (case provider
            :claude (do (claude-control/handover! (:controls conn))
                        (claude-turn/validate-write-state! @(:state conn)))
            :codex (experimental/validate-turn-state! @(:state conn) (experimental/turn-feature (:params native))))
          (catch clojure.lang.ExceptionInfo e
            (turn-request/native-error! (ex-data e)
                                        (if (= :experimental-api-required (:reason (ex-data e))) [:provider-options] [:session])
                                        :connection-not-ready)))
        {:status :planned :provider provider :transport transport :request turn-request-value
         :connection-id (:connection-id @(:state conn)) :native-options native}))))

(deftype OwnedTurn [session plan operation])

(defn start-turn!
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
        (OwnedTurn. handle p operation))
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

(defn- owned-turn! [turn]
  (when-not (instance? OwnedTurn turn)
    (throw (ex-info "An owned managed turn is required"
                    {:kind :invalid-input :path [:turn] :reason :invalid-value})))
  turn)

(defn turn-signals
  "Provider-scoped native promises only. Deref waiting does not cancel a turn.
  Claude session-context is not a start ack; Codex start-ack/observed-turn are not
  terminal completion. Raw native values stay in the explicitly native container."
  [turn]
  (owned-turn! turn)
  (let [p (.-plan ^OwnedTurn turn) op (.-operation ^OwnedTurn turn)]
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

(defn- turn-result-identity [provider result]
  (let [ref (case provider :claude (:session result) :codex (:thread result))]
    {:observed (bounded-id (:id ref)
                           {:kind (case provider :claude :session :codex :thread)
                            :connection-id (:connection-id ref)
                            :source (case provider :claude :managed-init :codex :thread-start)})
     :native-turn-id (bounded-id (when (= provider :codex) (:turn-id result)) {:source :start-ack})
     :local-turn-index (when (= provider :claude) (:turn-index result))}))

(defn- project-turn-result [p result]
  ;; Native result owns correlation. Never consult mutable next-turn/session state,
  ;; another promise, or requested IDs to fill missing terminal observations.
  (let [{:keys [provider transport]} p
        completed? (= :completed (:status result))
        _ (when (and (= provider :claude) completed? (contains? result :data)
                     (not (string? (:text result))))
            (throw (ex-info "Structured-only native completion has no common text answer"
                            {:kind :unsupported-configuration :stage :turn-result
                             :reason :structured-only-result})))]
    (data/validate!
     data/turn-result
     {:provider provider :transport transport :status (:status result)
      :identity (turn-result-identity provider result)
      :answer (when completed? (:text result))
      :partial-text (if completed? (or (get-in result [:native :partial-text]) "")
                       (or (:text result) (get-in result [:native :partial-text]) ""))
      :error (when-let [cause (:error result)] (error-summary cause transport :turn-result))})))

(defn- wait-native-result [result timeout-ms]
  (try
    (deref result timeout-ms ::pending)
    (catch InterruptedException error
      ;; Preserve caller cancellation intent without cancelling native work.
      (.interrupt (Thread/currentThread))
      (throw error))))

(defn await-turn
  "Wait only on this operation's native root result, with an explicit bounded budget.
  :pending/:expired means local waiting expired, never cancellation or completion.
  Successful answer is exact; noncompleted text is partial, never an answer. Raw
  provider evidence/accounting remains accessible through turn-signals, not normalized."
  [turn timeout-ms]
  (owned-turn! turn)
  (when-not (initialize/timeout? timeout-ms)
    (throw (ex-info "A positive bounded turn wait is required"
                    {:kind :invalid-input :path [:timeout-ms] :reason :invalid-value})))
  (let [p (.-plan ^OwnedTurn turn)
        result (wait-native-result (:result (.-operation ^OwnedTurn turn)) timeout-ms)]
    (if (= ::pending result)
      (data/validate! data/turn-result {:provider (:provider p) :transport (:transport p)
                                      :status :pending :wait-status :expired})
      (project-turn-result p result))))

(defn await-structured-turn
  "Internal explicit structured waiter on the original native root promise only.
  Format is :native-structured-output for Claude or :json-document for Codex;
  original supported schema intent is required. Root settlement and local decode
  have separate statuses; no schema validation, worker, send, retry or cancellation."
  [turn format timeout-ms]
  (owned-turn! turn)
  (when-not (initialize/timeout? timeout-ms)
    (throw (ex-info "A positive bounded structured wait is required"
                    {:kind :invalid-input :path [:timeout-ms] :reason :invalid-value})))
  (let [p (.-plan ^OwnedTurn turn) provider (:provider p) transport (:transport p)
        op (.-operation ^OwnedTurn turn)
        conn (.-connection ^OwnedSession (.-session ^OwnedTurn turn))
        expected (case provider :claude :native-structured-output :codex :json-document)]
    (when-not (= expected format)
      (throw (ex-info "Unsupported structured format for this owned provider"
                      {:kind :invalid-input :path [:format] :reason :unsupported-format})))
    (when-not (case provider
                :claude (true? (:structured-output-requested? conn))
                :codex (and (contains? (:start-params op) "outputSchema")
                            (values/json-schema? (get (:start-params op) "outputSchema"))))
      (throw (ex-info "Original supported structured schema intent is required"
                      {:kind :unsupported-configuration :stage :structured-result :reason :schema-not-requested})))
    (let [result (wait-native-result (:result op) timeout-ms)
          base {:provider provider :transport transport :format format}]
      (data/validate!
       data/structured-turn-result
       (if (= ::pending result)
         (assoc base :status :pending :wait-status :expired)
         (let [completed? (= :completed (:status result))
               output (cond
                        (not completed?) {:status :not-evaluated :reason :root-not-completed}
                        (= provider :claude)
                        (if (contains? result :data) {:status :decoded :data (:data result)}
                            {:status :error :reason :missing-structured-output})
                        (not (string? (:text result))) {:status :error :reason :missing-final-answer}
                        :else (try {:status :decoded :data (json/read-document (:text result))}
                                   (catch Exception _ {:status :error :reason :invalid-json-document})))]
           (assoc base :status :settled
                  :root {:status (:status result) :identity (turn-result-identity provider result)
                         :partial-text (or (get-in result [:native :partial-text])
                                           (when-not completed? (:text result)) "")
                         :error (when-let [cause (:error result)] (error-summary cause transport :turn-result))}
                  :output output)))))))

(deftype OwnedControl [turn operation])

(defn interrupt!
  "Request once through this owned turn's native interrupt admission. The returned
  opaque control is not terminal settlement, cancellation proof or host termination.
  No caller IDs, retry, fallback or implicit waiting; caller retains session on error."
  [turn]
  (owned-turn! turn)
  (let [handle (.-session ^OwnedTurn turn)
        conn (.-connection ^OwnedSession handle)
        op (.-operation ^OwnedTurn turn)
        {:keys [provider transport]} (.-plan ^OwnedTurn turn)]
    (try
      (OwnedControl. turn (case provider
                           :claude (claude-turn/interrupt! conn op)
                           :codex (codex-turn/interrupt! conn op)))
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
    {:provider (:provider p) :transport (:transport p) :action :interrupt
     :native {:written (:written op) :reply (:reply op) :acknowledgment (:result op)}}))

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
        result (wait-native-result (:result (.-operation ^OwnedControl control)) timeout-ms)
        base {:provider provider :transport transport :action :interrupt}]
    (data/validate!
     data/control-receipt
     (if (= ::pending result)
       (assoc base :status :pending :wait-status :expired)
       (let [ref (case provider :claude (:session result) :codex (:thread (.-operation ^OwnedTurn turn)))]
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
                :error (when-let [cause (:error result)] (error-summary cause transport :interrupt))))))))

(defn next-observation!
  "Poll at most one entry from this operation's native managed side queue. Explicit
  0..Integer/MAX_VALUE local budget; empty is no observation, not root settlement or
  stream closure. Frames retain provider scope and may be unrelated/untrusted. No
  new lease/worker/RPC/replay and no consumption of root or control promises."
  [turn timeout-ms]
  (owned-turn! turn)
  (when-not (data/poll-timeout? timeout-ms)
    (throw (ex-info "A nonnegative bounded observation poll is required"
                    {:kind :invalid-input :path [:timeout-ms] :reason :invalid-value})))
  (let [{:keys [provider transport connection-id]} (.-plan ^OwnedTurn turn)
        operation (.-operation ^OwnedTurn turn)
        frame (try
                ((case provider :claude claude-turn/next-message! :codex codex-turn/next-message!) operation timeout-ms)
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
     (cond-> {:provider provider :transport transport :connection-id connection-id :source :managed-side
              :status (if (nil? frame) :empty :observed)}
       (some? frame) (assoc :native {:frame frame})))))

(defn turn-snapshot
  "Read-only bounded local native state of the original owned operation. Phase,
  partial preview and promise realization are separate observations, not terminal
  proof. Historical turn identity is never filled from requested/newer session IDs.
  No queue/promise consumption, writes, workers, callback responses or permissions."
  [turn]
  (owned-turn! turn)
  (let [{:keys [provider transport connection-id]} (.-plan ^OwnedTurn turn)
        op (.-operation ^OwnedTurn turn)
        conn (.-connection ^OwnedSession (.-session ^OwnedTurn turn))]
    (locking (:lock conn)
      (let [s ((case provider :claude claude-turn/snapshot :codex codex-turn/snapshot) op)
            ref (case provider :claude {:id (:session-id s) :connection-id connection-id} :codex (:thread op))
            callbacks (get s (case provider :claude :permissions :codex :approvals))]
        (data/validate!
         data/turn-snapshot
         {:provider provider :transport transport :source :local-native-state :connection (connection-facts conn)
          :phase (:phase s) :result-realized? (realized? (:result op))
          :text-preview (:text-preview s) :event-count (:event-count s)
          :identity {:observed (bounded-id (:id ref)
                                          {:kind (case provider :claude :session :codex :thread)
                                           :connection-id (:connection-id ref)
                                           :source (case provider :claude :managed-init :codex :thread-start)})
                     :native-turn-id (bounded-id (when (= provider :codex) (:turn-id s)) {:source :start-ack})
                     :local-turn-index (when (= provider :claude) (:turn-index s))}
          :callbacks (assoc (select-keys callbacks [:observed-count :pending-count :encoding-count :admitted-count :closed?])
                            :kind (case provider :claude :claude-permission :codex :codex-command-approval))
          :error (when-let [cause (:error s)] (error-summary cause transport :turn-result))})))))
