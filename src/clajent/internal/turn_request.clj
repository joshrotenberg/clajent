(ns clajent.internal.turn-request
  "Pure common text-turn envelope and native intent mapping; no resource admission."
  (:require [clajent.internal.codex-turn :as codex]
            [clojure.string :as str]))

(defn plain-map? [x] (and (map? x) (not (record? x))))
(defn prompt? [x]
  (and (string? x) (not (str/blank? x)) (not (str/includes? x "\u0000"))))
(def ^:private fields
  [[:prompt true prompt? [:fn prompt?]]
   [:provider-options false plain-map? [:fn plain-map?]]])
(def envelope-schema
  [:and [:fn plain-map?]
   (into [:map {:closed true}]
         (map (fn [[key required? _ schema]] [key {:optional (not required?)} schema]) fields))])
(defn- invalid! [path reason]
  (throw (ex-info "Invalid managed text-turn request"
                  {:kind :invalid-input :path path :reason reason})))
(defn- validate-fields! [request fields]
  (when-not (plain-map? request) (invalid! [] :not-a-map))
  ;; Owned session turns have no deadline path, so an idle timeout would be ignored.
  (when (contains? request :idle-timeout-ms)
    (throw (ex-info "Invalid managed text-turn request: :idle-timeout-ms is not supported on owned session turns"
                    {:kind :invalid-input :path [:idle-timeout-ms] :reason :unsupported-option})))
  (when-not (every? (set (map first fields)) (keys request)) (invalid! [] :unsupported-option))
  (doseq [[key required? valid?] fields]
    (cond
      (and required? (not (contains? request key))) (invalid! [key] :missing-value)
      (and (contains? request key) (not (valid? (get request key)))) (invalid! [key] :invalid-value)))
  request)
(defn validate-envelope! [request] (validate-fields! request fields))
(defn validate-options!
  "Pure preparation options: only the optional native provider-options container.
  Native contents and current provider admission remain native-plan's authority."
  [options]
  (validate-fields! options (rest fields)))
(def ^:private reasons
  #{:invalid-value :not-a-map :unsupported-option :conflicting-options :experimental-api-required
    :connection-not-ready :message-consumer :pending-writes :interrupt-pending :interrupt-uncertain
    :serialization :write-too-large :turn-not-active :wrong-connection :local-close
    :request-id :decision :behavior :allow-input :deny-message :permission-not-pending :approval-not-pending})
(defn native-error!
  "Bounded wrapper diagnostics for native input/state guards; no raw payload/cause."
  [data prefix fallback]
  (throw (ex-info "Invalid native managed-turn intent or current state"
                  (cond-> {:kind (if (contains? #{:invalid-input :busy} (:kind data)) (:kind data) :invalid-input)
                           :path (into prefix (map #(if (and (keyword? %) (<= (count (str %)) 80)) %
                                                     (if (and (integer? %) (<= 0 % Integer/MAX_VALUE)) % :unknown-key)))
                                       (take 6 (:path data)))
                           :reason (if (contains? reasons (:reason data)) (:reason data) fallback)}
                    (and (string? (:feature data)) (<= (count (:feature data)) 80)) (assoc :feature (:feature data))))))
(defn native-plan
  "Caller supplies the owned provider/thread context, never request identity.
  Claude has no per-turn option container; even a supplied empty map rejects."
  [provider thread-id request]
  (validate-envelope! request)
  (case provider
    :claude (do (when (contains? request :provider-options) (invalid! [:provider-options] :unsupported-provider-option))
                {:stage :text-turn :prompt (:prompt request)})
    :codex (try {:stage :turn-start :params (codex/params thread-id (:prompt request) (get request :provider-options {}))}
                (catch clojure.lang.ExceptionInfo e (native-error! (ex-data e) [:provider-options] :invalid-native-options)))
    (invalid! [] :unsupported-provider)))
