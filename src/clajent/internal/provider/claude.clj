(ns clajent.internal.provider.claude
  "The claude CLI as a provider entry (see clajent.internal.provider): its
  print-mode argv, its stream-json events and result, and its hermetic rules."
  (:require [clajent.internal.claude-options :as options]
            [clajent.internal.hermetic :as hermetic]
            [clajent.internal.provider.evidence :as ev]
            [clojure.data.json :as json]))

(defn- argv [{:keys [request provider-options schema]}]
  (let [{:keys [model session]} request]
    (into (cond-> ["--print" "--output-format" "stream-json" "--verbose"]
            model (into ["--model" model])
            session (into ["--resume" (:id session)])
            (contains? request :output-schema) (into ["--json-schema" (json/write-str schema)]))
          (options/argv provider-options request))))

(defn- message-text [native]
  (let [content (get-in native ["message" "content"])]
    (when (sequential? content)
      (let [parts (keep #(when (and (map? %) (= "text" (get % "type"))
                                    (string? (get % "text")))
                           (get % "text")) content)]
        (when (seq parts) (apply str parts))))))

(defn- delta-text [native]
  (let [delta (get-in native ["event" "delta"])]
    (when (and (= "content_block_delta" (get-in native ["event" "type"]))
               (= "text_delta" (get delta "type"))
               (string? (get delta "text")))
      (get delta "text"))))

(defn- child-record? [native]
  ;; Installed help promises forwarded assistant/user records with this field.
  ;; Scope all parent-tagged records defensively; do not claim other child types
  ;; are currently emitted by the CLI.
  (some? (get native "parent_tool_use_id")))

(defn- observe-result
  ;; Claude print mode continues the same invocation after a background task
  ;; notification, emitting a later root result. Root events between the two
  ;; mark a continuation; adjacent results remain a protocol error.
  [evidence native]
  (cond
    (not (:terminal evidence)) (assoc evidence :terminal native)
    (:continued? evidence) (-> evidence
                               (update :intermediate-results (fnil conj []) (:terminal evidence))
                               (assoc :terminal native)
                               (dissoc :continued?))
    :else (ev/observe-terminal evidence native)))

(defn- observe
  "evidence with one stream event. Parent-tagged child records cannot replace
  root evidence."
  [evidence native]
  (let [type (get native "type")]
    (if (child-record? native)
      evidence
      (let [evidence (ev/observe-session evidence (get native "session_id")
                                         (contains? native "session_id"))
            message (when (= type "assistant") (message-text native))
            delta (when (= type "stream_event") (delta-text native))
            message-start? (and (= type "stream_event")
                                (= "message_start" (get-in native ["event" "type"])))]
        (cond-> evidence
          ;; The last root assistant message's usage is the conversation's
          ;; size after its model call (see context-size).
          (= type "assistant") (assoc :context-usage (let [u (get-in native ["message" "usage"])] (when (map? u) u)))
          ;; The last root assistant message's error category ("rate_limit"),
          ;; typed api_error ("usage_limit_reached") and its rate_limit_info.
          (= type "assistant") (assoc :api-error (let [e (get native "error")] (when (string? e) e))
                                      :api-error-kind (let [e (get native "api_error")] (when (string? e) e))
                                      :api-error-limit (let [params (get native "api_error_params")
                                                             info (when (map? params) (get params "rate_limit_info"))]
                                                         (when (map? info) info)))
          (= type "rate_limit_event") (assoc :rate-limit (let [info (get native "rate_limit_info")]
                                                           (when (map? info) info)))
          message-start? (assoc :partial-text "")
          (some? message) (assoc :partial-text (ev/compact-text message))
          (some? delta) (update :partial-text #(ev/compact-text (str % delta)))
          (and (not= type "result") (:terminal evidence)) (assoc :continued? true)
          (= type "result") (observe-result native))))))

(defn- tool-block [native]
  (let [content (get-in native ["message" "content"])]
    (when (sequential? content)
      (first (filter #(and (map? %) (#{"tool_use" "tool_result"} (get % "type")))
                     content)))))

(defn- event
  "envelope (the :unknown event holding native) as the common event native is."
  [envelope native]
  (let [type (get native "type")
        message (or (when (= type "assistant") (message-text native))
                    (when (= type "stream_event") (delta-text native)))
        tool (tool-block native)
        child? (child-record? native)
        normalized (cond
                     (and (not child?) (= type "system") (= "init" (get native "subtype")))
                     (assoc envelope :type :run-state :data {:state :running
                                                            :session-id (get native "session_id")})
                     (and (not child?) (= type "result"))
                     (assoc envelope :type :run-state :data {:state (if (and (= "success" (get native "subtype"))
                                                                            (false? (get native "is_error")))
                                                                     :completed :failed)})
                     (some? message) (assoc envelope :type :message :data {:text message})
                     tool (assoc envelope :type :tool :data {:name (get tool "name")
                                                             :id (or (get tool "id") (get tool "tool_use_id"))
                                                             :native-type (get tool "type")})
                     :else envelope)]
    (cond-> normalized
      child? (assoc-in [:data :parent-tool-use-id] (get native "parent_tool_use_id")))))

(def ^:private usage-keys
  {"input_tokens" :input-tokens "output_tokens" :output-tokens
   "cache_read_input_tokens" :cache-read-input-tokens
   "cache_creation_input_tokens" :cache-creation-input-tokens})

(def ^:private subtype-kinds
  {"error_max_turns" :max-turns "error_max_budget_usd" :max-budget})

(def ^:private capacity-errors
  "Claude assistant message error categories that mean rate limited or overloaded."
  #{"rate_limit" "overloaded"})

(defn- rejected
  "info, a rate_limit_info, when it says the turn cannot go on: status
  rejected, and overage neither in use (isUsingOverage true) nor allowed
  (overageStatus allowed or allowed_warning). Else nil."
  [info]
  (when (and (= "rejected" (get info "status"))
             (not (true? (get info "isUsingOverage")))
             (not (#{"allowed" "allowed_warning"} (get info "overageStatus"))))
    info))

(defn- rate-limit
  "The rate_limit_info that explains a Claude usage limit: the last root
  assistant message's api_error_params, else the last root rate_limit_event's,
  else nil."
  [evidence]
  (or (:api-error-limit evidence) (:rate-limit evidence)))

(defn- error-class
  ;; Only the result subtype, api_error and api_error_status, the error
  ;; category, api_error and api_error_params.rate_limit_info of the last root
  ;; assistant message, and the last root rate_limit_event are read, never
  ;; message text.
  [terminal evidence]
  (let [subtype-kind (get subtype-kinds (get terminal "subtype"))
        ;; :resets-at and :limit-type come from the assistant's rate_limit_info
        ;; first, then from a rejected rate_limit_event.
        infos (keep identity [(:api-error-limit evidence) (rejected (:rate-limit evidence))])
        field (fn [k] (some #(get % k) infos))]
    (cond
      subtype-kind {:kind subtype-kind}
      (or (= "usage_limit_reached" (get terminal "api_error"))
          (= "usage_limit_reached" (:api-error-kind evidence))
          (rejected (:rate-limit evidence)))
      (ev/usage-limit (field "resetsAt") (field "rateLimitType"))
      (or (ev/capacity-statuses (get terminal "api_error_status"))
          (capacity-errors (:api-error evidence)))
      {:kind :capacity}
      :else {:kind :provider})))

(defn- terminal-error
  "The error a terminal result means, or nil."
  [evidence {:keys [request]}]
  (let [terminal (:terminal evidence)]
    (cond
      (not (ev/nonblank-string? (get terminal "subtype")))
      {:kind :protocol :message "Claude result is missing a valid subtype"}
      (not (boolean? (get terminal "is_error")))
      {:kind :protocol :message "Claude result is missing a valid is_error flag"}
      (or (true? (get terminal "is_error")) (not= "success" (get terminal "subtype")))
      (assoc (error-class terminal evidence)
             :message (ev/provider-error-message terminal "Claude turn failed")
             :native-subtype (get terminal "subtype"))
      (and (contains? terminal "result") (not (string? (get terminal "result"))))
      {:kind :protocol :message "Claude terminal result is not text"}
      (not (or (string? (get terminal "result")) (contains? terminal "structured_output")))
      {:kind :protocol :message "Claude result has no final output"}
      (and (contains? request :output-schema) (not (contains? terminal "structured_output")))
      {:kind :decode :message "Claude returned no requested structured_output"}
      :else (some #(ev/accounting-error usage-keys true %) (:intermediate-results evidence)))))

(defn- context-size
  ;; The last root assistant message's input, cache and output tokens.
  [evidence _context]
  (let [u (:context-usage evidence)
        ks ["input_tokens" "cache_read_input_tokens" "cache_creation_input_tokens" "output_tokens"]]
    (when (and (map? u) (integer? (get u "input_tokens"))
               (every? #(ev/valid-count? (get u %)) ks))
      {:tokens (reduce + (keep #(get u %) ks))})))

(def entry
  {:name :claude
   :executable "claude"
   :capabilities {:structured-output :native :resume true :interrupt true :sandbox false}
   :option-keys options/option-keys
   :validate-options options/validate
   :native-schema-key :json-schema
   :argv argv
   :artifacts (fn [_] [])
   :artifact-flags {:context-prompt "--append-system-prompt-file"}
   :hermetic (:claude hermetic/rules)
   :retained-types #{"assistant" "user"}
   :observe observe
   :event event
   :usage-keys usage-keys
   :cost? true
   :terminal-error terminal-error
   :final-text (fn [evidence _context]
                 (let [result (get (:terminal evidence) "result")]
                   (when (string? result) result)))
   :cost (fn [terminal]
           (let [value (or (get terminal "total_cost_usd") (get terminal "cost_usd"))]
             (when (and (number? value) (not (neg? value))) value)))
   :context-size context-size
   :native (fn [native evidence _context]
             (cond-> native
               (rate-limit evidence) (assoc :rate-limit (rate-limit evidence))))
   :data (fn [terminal]
           (when (contains? terminal "structured_output")
             {:data (get terminal "structured_output")}))
   :native-result (fn [result]
                    {:result (get-in result [:native :terminal])
                     :session-id (get-in result [:session :id])})})
