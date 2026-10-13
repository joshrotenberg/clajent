(ns clajent.internal.session
  "Internal owned opening/closure only. No common turn API or serialized reference."
  (:require [clajent.internal.session-request :as request]
            [clajent.internal.codex-initialize :as initialize]
            [clajent.internal.codex-connection :as codex]
            [clajent.internal.codex-thread :as thread]
            [clajent.internal.claude-duplex :as claude]
            [clajent.internal.owned-stdio :as stdio]))

;; Opaque printed value; native resources never belong in shared error data.
(deftype OwnedSession [connection plan thread cleanup-ms])

(defn- connection-facts [connection]
  (select-keys (stdio/snapshot connection)
               [:connection-id :pid :phase :alive? :exit-code]))
(def ^:private error-kinds
  #{:invalid-input :transport :protocol :rpc :timeout :executable :capacity :output-limit :cancelled})
(def ^:private error-reasons
  #{:initialize-error :initialize-reply :initialize-wait :initialize :stdin :stdout :stderr
    :serialization :frame-too-large :message-overflow :write-overflow :connection-not-ready
    :invalid-thread-id :local-close :eof :launch :thread-projection :cleanup
    :thread-start-rejected :thread-start-wait :connection-closed})
(defn- error-summary [data transport fallback]
  (let [code (or (:rpc-code data) (get-in data [:rpc-error "code"]))]
    (cond-> {:kind (if (contains? error-kinds (:kind data)) (:kind data) :transport)
             :transport transport
             :reason (if (contains? error-reasons (:reason data)) (:reason data) fallback)}
      (and (integer? code) (<= Integer/MIN_VALUE code Integer/MAX_VALUE)) (assoc :rpc-code code))))
(defn- cleanup! [connection wait-ms]
  (try
    (stdio/close! connection)
    (let [finished (deref (:done connection) wait-ms ::timeout)]
      (if (= ::timeout finished)
        {:status :timeout :connection (connection-facts connection)}
        {:status (if (false? (:alive? finished)) :closed :incomplete)
         :connection (select-keys finished [:connection-id :pid :phase :alive? :exit-code])}))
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
           :opening-facts (cond-> {:provider provider :transport transport :connection facts}
                            (= provider :codex) (assoc :initialization :completed
                                                      :thread (assoc owned-thread :status :created)))}))
      (catch Throwable t
        {:status :failed :stage @stage
         :error (error-summary (ex-data t) transport :setup)
         :cleanup (if-let [conn @owner] (cleanup! conn cleanup-timeout-ms)
                      {:status (if (or (= :invalid-input (:kind (ex-data t)))
                                       (and (= :executable (:kind (ex-data t)))
                                            (= :launch (:reason (ex-data t)))))
                                 :not-started :unavailable)})}))))

(defn close!
  "Close admission and wait with the handle's explicit cleanup budget. Repeatable.
  :closed confirms stopped direct child; timeout/incomplete/failed stays explicit.
  Does not interrupt a native turn or establish descendant termination."
  [handle]
  (when-not (instance? OwnedSession handle)
    (throw (ex-info "An owned managed session handle is required"
                    {:kind :invalid-input :path [:handle] :reason :invalid-value})))
  (cleanup! (.-connection ^OwnedSession handle) (.-cleanup-ms ^OwnedSession handle)))
