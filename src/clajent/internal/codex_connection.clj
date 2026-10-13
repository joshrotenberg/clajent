(ns clajent.internal.codex-connection
  "Owned app-server connection over the shared bounded stdio process."
  (:require [clajent.internal.codex-rpc :as rpc]
            [clajent.internal.codex-approval :as approval]
            [clajent.internal.owned-stdio :as stdio]))

(def write-capacity stdio/write-capacity)
(def message-capacity stdio/message-capacity)
(def close! stdio/close!)
(def claim-messages! stdio/claim-messages!)
(def release-messages! stdio/release-messages!)
(def next-message! stdio/next-message!)

(defn- error [kind reason]
  {:kind kind :transport :codex-app-server :reason reason})

(defn snapshot [connection]
  (locking (:lock connection)
    (assoc (stdio/snapshot connection)
           :rpc (update (rpc/snapshot (:router connection)) :close-error
                        #(when % (cond-> (select-keys % [:kind :transport :reason :stream
                                                        :limit-bytes :observed-bytes])
                                   (get-in % [:rpc-error "code"])
                                   (assoc :rpc-code (get-in % [:rpc-error "code"]))))))))

(defn request!
  "Register before queueing. Returns separate :reply and :written promises; no retry.
  Timed deref only limits waiting. Queued/attempted writes can outlive that wait.
  Internal optional admission check runs under the connection lock after encoding;
  it must be constant-time/nonblocking and may throw to reject without sending."
  ([connection method params] (request! connection method params nil))
  ([{:keys [lock router state] :as connection} method params admit!]
   (let [entry (locking lock
                 (when (:closed? @state) (throw (ex-info "Connection closed" (:close-error @state))))
                 (rpc/register! router method))]
     ;; Encoding caller data can be slow; it must not hold the admission/close lock.
     ;; Queue admission checks closure again before any possible write.
     (try (assoc entry :written (stdio/send! connection {"id" (:id entry) "method" method "params" params} admit!))
          (catch Throwable t
            (rpc/abandon! router (:id entry) (or (ex-data t) (error :invalid-input :serialization)))
            (throw t))))))

(defn notify! [connection method params]
  (when-not (string? method) (throw (ex-info "RPC method must be a string" {:kind :invalid-input})))
  (stdio/send! connection {"method" method "params" params} nil))

(defn open! [options]
  (let [router (rpc/router) approval-owner (atom nil)]
    (assoc (stdio/open! options
                        {:transport :codex-app-server
                         :receive! #(rpc/receive! router %)
                         :message? #(#{:request :notification :unmatched-response} (:type %))
                         :on-close! #(do (rpc/close! router %)
                                         (when-let [tracker @approval-owner] (approval/expire! tracker)))})
           :approval-owner approval-owner :router router)))

(defn initialize!
  "One bounded local handshake wait. Ready means initialized was flushed, not acked.
  Failure/timeout closes this connection without retry; remote effects may exist."
  [{:keys [lock state] :as connection} params timeout-ms]
  (when-not (and (integer? timeout-ms) (<= 1 timeout-ms Integer/MAX_VALUE)
                 (map? params) (map? (get params "clientInfo"))
                 (every? #(string? (get-in params ["clientInfo" %])) ["name" "version"]))
    (throw (ex-info "Client info and a positive bounded handshake wait are required"
                    {:kind :invalid-input})))
  (let [caps (get params "capabilities")]
    (when (and (contains? params "capabilities")
               (not (or (nil? caps)
                        (and (map? caps)
                             (or (not (contains? caps "experimentalApi"))
                                 (boolean? (get caps "experimentalApi")))))))
      (throw (ex-info "Invalid experimental capability" {:kind :invalid-input :reason :experimental-capability}))))
  (locking lock
    (when-not (= :open (:phase @state))
      (throw (ex-info "Connection cannot initialize in this phase" (error :invalid-input :phase))))
    (swap! state assoc :phase :initializing))
  (let [deadline (+ (System/nanoTime) (* timeout-ms 1000000))
        wait! (fn [task]
                (let [remaining (max 0 (quot (- deadline (System/nanoTime)) 1000000))
                      result (deref task remaining ::timeout)]
                  (when (= ::timeout result)
                    (throw (ex-info "Initialization wait expired" (error :timeout :initialize-wait))))
                  result))]
    (try
      (let [request (request! connection "initialize" params)
            reply (wait! (:reply request))
            result (:result reply)]
        (when (= :rpc-error (:status reply))
          (throw (ex-info "Initialization RPC error"
                          (assoc (error :rpc :initialize-error) :rpc-error (:error reply)))))
        (when (= :closed (:status reply))
          (throw (ex-info "Initialization connection closed" (:error reply))))
        (when-not (and (= :ok (:status reply)) (map? result)
                       (every? #(string? (get result %)) ["codexHome" "platformFamily" "platformOs" "userAgent"]))
          (throw (ex-info "Invalid initialization reply" (error :protocol :initialize-reply))))
        (when-not (= :written (:status (wait! (notify! connection "initialized" {}))))
          (throw (ex-info "Initialized write failed" (or (:close-error @state) (error :transport :stdin)))))
        (locking lock
          (when (:closed? @state) (throw (ex-info "Connection closed" (:close-error @state))))
          (swap! state assoc :phase :ready :initialized? true
                 :experimental-api? (true? (get-in params ["capabilities" "experimentalApi"]))))
        reply)
      (catch Throwable t
        (close! connection (or (ex-data t) (error :transport :initialize)))
        (throw t)))))
