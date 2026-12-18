(ns clajent.internal.codex-rpc
  "App-server envelopes and bounded reply correlation; no process or provider turns."
  (:require [clajent.internal.strict-json :as json]))

(def pending-limit 64)

(defn- i64? [value]
  (and (integer? value) (<= Long/MIN_VALUE value Long/MAX_VALUE)))

(defn request-id? [value] (or (string? value) (i64? value)))

(defn- protocol! [reason]
  (throw (ex-info "Invalid Codex app-server envelope"
                  {:kind :protocol :transport :codex-app-server :reason reason})))

(defn parse-frame
  "Classify a strict JSON object, preserving native keys and optional-field presence.
  Codex omits jsonrpc. IDs are strings or signed i64, never null/coerced decimals."
  [line]
  (let [native (try (json/read-document line)
                    (catch Exception _ (protocol! :invalid-json)))
        method? (and (map? native) (contains? native "method"))
        id? (and (map? native) (contains? native "id"))
        result? (and (map? native) (contains? native "result"))
        error? (and (map? native) (contains? native "error"))]
    (when-not (map? native) (protocol! :not-an-object))
    (when (and id? (not (request-id? (get native "id")))) (protocol! :invalid-id))
    (when (and method? (not (string? (get native "method")))) (protocol! :invalid-method))
    (when (and method? (or result? error?)) (protocol! :ambiguous-envelope))
    (when (and (not method?) (or (not id?) (= result? error?)))
      (protocol! :invalid-response))
    (when error?
      (let [error (get native "error")]
        (when-not (and (map? error) (i64? (get error "code"))
                       (string? (get error "message")))
          (protocol! :invalid-error))))
    (cond-> {:type (cond method? (if id? :request :notification)
                        error? :error :else :response)
             :native native}
      id? (assoc :id (get native "id"))
      method? (assoc :method (get native "method"))
      (contains? native "params") (assoc :params (get native "params"))
      result? (assoc :result (get native "result"))
      error? (assoc :error (get native "error")))))

(defn router
  "A router. stamp, when given, is applied to each answer just before it is
  delivered, on the reading thread."
  ([] (router nil))
  ([stamp]
   (atom (cond-> {:next-id 0 :pending {} :closed? false :close-error nil
                  :message-count 0 :unmatched-response-count 0}
           stamp (assoc :stamp stamp)))))

(defn snapshot [router]
  (locking router
    (-> @router (dissoc :pending :stamp) (assoc :pending-count (count (:pending @router))))))

(defn register!
  "Register a monotonically increasing numeric ID before a future writer sends it.
  Returns id/method/reply promise. Does not write, wait, retry or start a turn."
  [router method]
  (when-not (string? method)
    (throw (ex-info "RPC method must be a string" {:kind :invalid-input})))
  (locking router
    (let [{:keys [next-id pending closed? close-error]} @router]
      (when closed? (throw (ex-info "RPC router is closed" close-error)))
      (when (>= (count pending) pending-limit)
        (throw (ex-info "RPC pending-request capacity reached"
                        {:kind :capacity :limit pending-limit})))
      (when (> next-id Long/MAX_VALUE)
        (throw (ex-info "RPC request IDs exhausted" {:kind :capacity :reason :id-exhausted})))
      (let [entry {:id next-id :method method :reply (promise)}]
        (swap! router (fn [state] (-> state (update :next-id inc')
                                     (assoc-in [:pending next-id] entry))))
        entry))))

(defn close!
  "First close wins and resolves all pending promises. No callbacks run under lock."
  [router error]
  (locking router
    (when-not (:closed? @router)
      (let [pending (:pending @router)]
        (swap! router assoc :closed? true :close-error error :pending {})
        (doseq [[id {:keys [reply method]}] pending]
          (deliver reply {:status :closed :id id :method method :error error})))
      true)))

(defn receive!
  "Parse/route one line. Invalid frames close pending requests before rethrowing.
  Server requests/notifications are returned for explicit caller handling."
  [router line]
  (locking router
    (when (:closed? @router) (throw (ex-info "RPC router is closed" (:close-error @router)))))
  (let [frame (try (parse-frame line)
                   (catch clojure.lang.ExceptionInfo e
                     (close! router (ex-data e))
                     (throw e)))]
    (locking router
      (when (:closed? @router) (throw (ex-info "RPC router is closed" (:close-error @router))))
      (swap! router update :message-count inc)
      (if (#{:response :error} (:type frame))
        (if-let [{:keys [reply method]} (get-in @router [:pending (:id frame)])]
          (let [answer (cond-> (assoc frame :status (if (= :error (:type frame)) :rpc-error :ok)
                                      :method method)
                         (:stamp @router) ((:stamp @router)))]
            (swap! router update :pending dissoc (:id frame))
            (deliver reply answer)
            answer)
          (do (swap! router update :unmatched-response-count inc)
              (assoc frame :type :unmatched-response)))
        frame))))

(defn abandon!
  "Retire a pending waiter; delivery may already have happened. Never retries.
  A future connection must report whether its write was attempted separately."
  [router id error]
  (locking router
    (when-let [{:keys [reply method]} (get-in @router [:pending id])]
      (swap! router update :pending dissoc id)
      (deliver reply {:status :abandoned :id id :method method :error error})
      true)))
