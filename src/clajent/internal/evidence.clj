(ns clajent.internal.evidence
  "One parser and bounded evidence projection for native CLI JSON streams."
  (:require [clajent.internal.strict-json :as strict-json]
            [clajent.internal.codex-id :as codex-id]
            [clojure.string :as str]
            [clojure.walk :as walk]))

(def ^:private partial-limit 8192)
(def retained-string-limit 4096)

(defn- nonblank-string? [x]
  (and (string? x) (not (str/blank? x))))

(defn parse-line
  "Decode one JSON event, retaining all provider-owned keys as strings.
  Malformed documents and event envelopes throw :kind :protocol."
  [provider line]
  (try
    (let [value (strict-json/read-document line)]
      (when-not (and (map? value) (nonblank-string? (get value "type")))
        (throw (ex-info "Expected a JSON object with a nonblank type" {})))
      value)
    (catch Exception e
      (throw (ex-info "Cannot decode provider event"
                      {:kind :protocol :provider provider :line line
                       :cause (.getMessage e)} e)))))

(defn- compact-text [s]
  (subs s (max 0 (- (count s) partial-limit))))

(defn- claude-text [native]
  (let [content (get-in native ["message" "content"])]
    (when (sequential? content)
      (let [parts (keep #(when (and (map? %) (= "text" (get % "type"))
                                    (string? (get % "text")))
                           (get % "text")) content)]
        (when (seq parts) (apply str parts))))))

(defn- claude-delta [native]
  (let [delta (get-in native ["event" "delta"])]
    (when (and (= "content_block_delta" (get-in native ["event" "type"]))
               (= "text_delta" (get delta "type"))
               (string? (get delta "text")))
      (get delta "text"))))

(defn- claude-child? [native]
  ;; Installed help promises forwarded assistant/user records with this field.
  ;; Scope all parent-tagged records defensively; do not claim other child types
  ;; are currently emitted by the CLI.
  (some? (get native "parent_tool_use_id")))

(defn- codex-text [native]
  (when (and (= "agent_message" (get-in native ["item" "type"]))
             (string? (get-in native ["item" "text"])))
    (get-in native ["item" "text"])))

(defn- protocol-problem [evidence message]
  (if (:protocol-error evidence)
    evidence
    (assoc evidence :protocol-error {:kind :protocol :message message})))

(defn- observe-session [evidence id provided?]
  (cond
    (not provided?) evidence
    (not (nonblank-string? id)) (protocol-problem evidence "Invalid native session identifier")
    (and (:session-id evidence) (not= id (:session-id evidence)))
    (protocol-problem evidence "Native session identifier changed during one invocation")
    :else (assoc evidence :session-id id)))

(defn- observe-terminal [evidence native]
  (if (:terminal evidence)
    (protocol-problem evidence "Multiple terminal events for one invocation")
    (assoc evidence :terminal native)))

(defn- observe-claude-result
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
    :else (observe-terminal evidence native)))

(defn initial
  "Empty evidence for one invocation. :retain-events opts into a bounded event copy."
  [execution-options]
  (cond-> {}
    (contains? execution-options :retain-events)
    (assoc :retain-limit (:retain-events execution-options))))

(defn- retained? [provider native]
  (contains? (case provider
               :claude #{"assistant" "user"}
               :codex #{"item.completed" "error"})
             (get native "type")))

(defn- cut [^String s]
  ;; Do not end on the high half of a surrogate pair.
  (let [end (if (Character/isHighSurrogate (.charAt s (dec retained-string-limit)))
              (dec retained-string-limit)
              retained-string-limit)]
    (subs s 0 end)))

(def ^:private max-error-events "Most Codex error events kept in :native :error-events." 16)

(defn bound-strings
  "[x' cut?]: x with every string longer than retained-string-limit cut to it."
  [native]
  (let [cut? (volatile! false)
        bounded (walk/postwalk (fn [x]
                                 (if (and (string? x) (> (count x) retained-string-limit))
                                   (do (vreset! cut? true) (cut x))
                                   x))
                               native)]
    [bounded @cut?]))

(defn- retain [provider evidence native]
  (let [limit (:retain-limit evidence)]
    (cond
      (not (and limit (retained? provider native))) evidence
      (>= (count (:events evidence)) limit) (update evidence :events-dropped (fnil inc 0))
      :else (let [[bounded cut?] (bound-strings native)]
              (cond-> (update evidence :events (fnil conj []) bounded)
                cut? (update :events-truncated (fnil inc 0)))))))

(declare observe-provider)

(defn observe
  "Accumulate compact evidence. Event history is kept only when evidence came from
  `initial` with :retain-events: the first N qualifying events, strings bounded.
  Callback delivery is separate bounded observation and can lose events without
  changing authoritative evidence. :partial-text retains at most the last 8192
  characters of current root message progress. Claude parent-tagged child records
  cannot replace root evidence."
  [provider evidence native]
  (retain provider (observe-provider provider evidence native) native))

(defn- observe-provider [provider evidence native]
  (let [type (get native "type")
        evidence (-> evidence
                     (update :event-count (fnil inc 0))
                     (assoc :last-event-type type))]
    (case provider
      :claude
      (if (claude-child? native)
        evidence
        (let [evidence (observe-session evidence (get native "session_id")
                                        (contains? native "session_id"))
              message (when (= type "assistant") (claude-text native))
              delta (when (= type "stream_event") (claude-delta native))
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
            (some? message) (assoc :partial-text (compact-text message))
            (some? delta) (update :partial-text #(compact-text (str % delta)))
            (and (not= type "result") (:terminal evidence)) (assoc :continued? true)
            (= type "result") (observe-claude-result native))))
      :codex
      (let [evidence (if (= type "thread.started")
                       (observe-session evidence (get native "thread_id") true)
                       evidence)
            message (when (#{"item.started" "item.updated" "item.completed"} type)
                      (codex-text native))]
        (cond-> evidence
          (some? message) (assoc :partial-text (compact-text message))
          (#{"turn.completed" "turn.failed"} type) (observe-terminal native)
          (= type "error") (-> (assoc :native-error native)
                               ;; Keep the last few, with strings bounded like retained events.
                               (update :native-errors #(vec (take-last max-error-events
                                                                       (conj (or % []) (first (bound-strings native))))))
                               (cond-> (:terminal evidence) (assoc :error-after-terminal? true)))))
      (throw (ex-info "Unknown provider" {:kind :invalid-input :provider provider})))))

(defn- claude-tool [native]
  (let [content (get-in native ["message" "content"])]
    (when (sequential? content)
      (first (filter #(and (map? %) (#{"tool_use" "tool_result"} (get % "type")))
                     content)))))

(defn event
  "Project a deliberately small normalized vocabulary, always preserving :native."
  [provider native]
  (let [type (get native "type")
        envelope {:type :unknown :data {:native-type type} :native native}]
    (case provider
      :claude
      (let [message (or (when (= type "assistant") (claude-text native))
                        (when (= type "stream_event") (claude-delta native)))
            tool (claude-tool native)
            child? (claude-child? native)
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
          child? (assoc-in [:data :parent-tool-use-id] (get native "parent_tool_use_id"))))
      :codex
      (cond
        (#{"thread.started" "turn.started" "turn.completed" "turn.failed"} type)
        (assoc envelope :type :run-state
               :data (cond-> {:state (case type "turn.completed" :completed
                                               "turn.failed" :failed :running)}
                       (= type "thread.started") (assoc :session-id (get native "thread_id"))))
        (and (#{"item.started" "item.updated" "item.completed"} type) (codex-text native))
        (assoc envelope :type :message :data {:text (codex-text native)})
        (and (#{"item.started" "item.updated" "item.completed"} type)
             (#{"command_execution" "mcp_tool_call" "web_search" "file_change"}
              (get-in native ["item" "type"])))
        (assoc envelope :type :tool :data {:id (get-in native ["item" "id"])
                                          :native-type (get-in native ["item" "type"])
                                          :status (get-in native ["item" "status"])})
        :else envelope)
      (throw (ex-info "Unknown provider" {:kind :invalid-input :provider provider})))))

(def ^:private usage-keys
  {:claude {"input_tokens" :input-tokens "output_tokens" :output-tokens
            "cache_read_input_tokens" :cache-read-input-tokens
            "cache_creation_input_tokens" :cache-creation-input-tokens}
   :codex {"input_tokens" :input-tokens "output_tokens" :output-tokens
           "cached_input_tokens" :cached-input-tokens
           "cache_write_input_tokens" :cache-write-input-tokens
           "reasoning_output_tokens" :reasoning-output-tokens}})

(defn- valid-count? [x]
  (or (nil? x) (and (integer? x) (not (neg? x)))))

(defn- usage [provider native-usage]
  (when (map? native-usage)
    (not-empty
     (reduce-kv (fn [result native-key common-key]
                  (let [value (get native-usage native-key)]
                    (if (and (contains? native-usage native-key) (valid-count? value))
                      (assoc result common-key value)
                      result)))
                {} (usage-keys provider)))))

(defn- accounting-error [provider terminal]
  (let [native-usage (get terminal "usage")
        cost (or (get terminal "total_cost_usd") (get terminal "cost_usd"))]
    (cond
      (and (some? native-usage) (not (map? native-usage)))
      {:kind :protocol :message "Native terminal usage is not an object"}
      (and (map? native-usage)
           (some #(and (contains? native-usage %) (not (valid-count? (get native-usage %))))
                 (keys (usage-keys provider))))
      {:kind :protocol :message "Native terminal token counts are invalid"}
      (and (= provider :claude) (some? cost) (not (and (number? cost) (not (neg? cost)))))
      {:kind :protocol :message "Native terminal cost is invalid"})))

(defn- provider-error-message [terminal fallback]
  (or (when (nonblank-string? (get terminal "result")) (get terminal "result"))
      (when (nonblank-string? (get terminal "message")) (get terminal "message"))
      (when (nonblank-string? (get-in terminal ["error" "message"]))
        (get-in terminal ["error" "message"]))
      (when (and (sequential? (get terminal "errors"))
                 (every? string? (get terminal "errors"))
                 (seq (get terminal "errors")))
        (str/join "; " (get terminal "errors")))
      fallback))

(def ^:private claude-subtype-kinds
  {"error_max_turns" :max-turns "error_max_budget_usd" :max-budget})

(def ^:private codex-code-kinds
  {"invalid_json_schema" :invalid-schema
   "server_is_overloaded" :capacity
   "rate_limit_exceeded" :capacity})

(def ^:private provider-kinds
  #{:provider :max-turns :max-budget :invalid-schema :capacity :usage-limit})

(def ^:private capacity-statuses
  "HTTP statuses that mean the provider is rate limited or overloaded."
  #{429 503 529})

(def ^:private claude-capacity-errors
  "Claude assistant message error categories that mean the same."
  #{"rate_limit" "overloaded"})

(defn- epoch-instant
  "Unix seconds as an ISO-8601 instant string, or nil when x is not a positive
  integer before the year 10000."
  [x]
  (when (and (integer? x) (< 0 x 253402300800))
    (str (java.time.Instant/ofEpochSecond (long x)))))

(defn- usage-limit
  "A :usage-limit error class, with :resets-at when resets-at is Unix seconds
  (see epoch-instant) and :limit-type when limit-type is a nonblank string."
  [resets-at limit-type]
  (let [resets-at (epoch-instant resets-at)]
    (cond-> {:kind :usage-limit}
      resets-at (assoc :resets-at resets-at)
      (nonblank-string? limit-type) (assoc :limit-type limit-type))))

(defn- rejected
  "info, a rate_limit_info, when it says the turn cannot go on: status
  rejected, and overage neither in use (isUsingOverage true) nor allowed
  (overageStatus allowed or allowed_warning). Else nil."
  [info]
  (when (and (= "rejected" (get info "status"))
             (not (true? (get info "isUsingOverage")))
             (not (#{"allowed" "allowed_warning"} (get info "overageStatus"))))
    info))

(defn- claude-rate-limit
  "The rate_limit_info that explains a Claude usage limit: the last root
  assistant message's api_error_params, else the last root rate_limit_event's,
  else nil."
  [evidence]
  (or (:api-error-limit evidence) (:rate-limit evidence)))

(defn- claude-error-class
  ;; Only the result subtype, api_error and api_error_status, the error
  ;; category, api_error and api_error_params.rate_limit_info of the last root
  ;; assistant message, and the last root rate_limit_event are read, never
  ;; message text.
  [terminal evidence]
  (let [subtype-kind (get claude-subtype-kinds (get terminal "subtype"))
        ;; :resets-at and :limit-type come from the assistant's rate_limit_info
        ;; first, then from a rejected rate_limit_event.
        infos (keep identity [(:api-error-limit evidence) (rejected (:rate-limit evidence))])
        field (fn [k] (some #(get % k) infos))]
    (cond
      subtype-kind {:kind subtype-kind}
      (or (= "usage_limit_reached" (get terminal "api_error"))
          (= "usage_limit_reached" (:api-error-kind evidence))
          (rejected (:rate-limit evidence)))
      (usage-limit (field "resetsAt") (field "rateLimitType"))
      (or (capacity-statuses (get terminal "api_error_status"))
          (claude-capacity-errors (:api-error evidence)))
      {:kind :capacity}
      :else {:kind :provider})))

(defn- codex-api-error
  ;; Codex carries an upstream API error as a JSON document in its message.
  ;; Only the decoded document's status and error.type, error.code and
  ;; error.resets_at are read; plain message text is never classified.
  [native]
  (let [message (if (map? (get native "error"))
                  (get-in native ["error" "message"])
                  (get native "message"))
        document (when (string? message)
                   (try (strict-json/read-document message) (catch Exception _ nil)))]
    (when (map? document) document)))

(defn- codex-error-class
  ;; codex_error_info is the typed cause Codex records with a turn error, as in
  ;; its session rollout's task_complete event; it is read beside the message
  ;; of a turn.failed or error event too.
  [native]
  (let [info (if (map? (get native "error"))
               (get-in native ["error" "codex_error_info"])
               (get native "codex_error_info"))
        document (codex-api-error native)
        error (get document "error")
        code (when (map? error) (get error "code"))]
    (cond
      (= "usage_limit_exceeded" info) (usage-limit nil nil)
      (and (map? error) (some #{"usage_limit_reached"} [(get error "type") code]))
      (usage-limit (get error "resets_at") nil)
      (and (string? code) (get codex-code-kinds code)) {:kind (get codex-code-kinds code)}
      (capacity-statuses (get document "status")) {:kind :capacity}
      :else {:kind :provider})))

(defn- turn-error-class
  "The error Codex recorded for the turn in its session rollout (:turn-error,
  see clajent.internal.codex-rollout) as an error map when it classifies more
  specifically than :provider, else nil."
  [evidence]
  (when-let [e (:turn-error evidence)]
    (let [native {"error" e}
          class (codex-error-class native)]
      (when-not (= :provider (:kind class))
        (assoc class :message (provider-error-message native "Codex turn failed"))))))

(defn- error-event-class
  "The last Codex error event as an error map, or nil without one."
  [evidence]
  (when-let [e (:native-error evidence)]
    (assoc (codex-error-class e) :message (provider-error-message e "Codex reported an error"))))

(defn- most-specific
  "Of the error maps in classes (nils skipped), from the turn's own failure to
  the rollout's turn error: the first :usage-limit, which outranks every other
  kind, else the first more specific than :provider, else the first."
  [classes]
  (let [classes (remove nil? classes)]
    (or (some #(when (= :usage-limit (:kind %)) %) classes)
        (some #(when-not (= :provider (:kind %)) %) classes)
        (first classes))))

(defn- classified-error-event
  "The last Codex error event or the rollout's turn error, the most specific
  (see most-specific), when it classifies more specifically than :provider
  (usage limit, capacity, invalid schema), else nil. Used when a turn completed
  but the process failed."
  [evidence]
  (let [class (most-specific [(error-event-class evidence) (turn-error-class evidence)])]
    (when-not (= :provider (:kind class)) class)))

(defn- terminal-error [provider evidence request last-message]
  (let [terminal (:terminal evidence)]
    (or (:protocol-error evidence)
        (when-not terminal {:kind :protocol :message "Missing native terminal event"})
        (case provider
          :claude
          (cond
            (not (nonblank-string? (get terminal "subtype")))
            {:kind :protocol :message "Claude result is missing a valid subtype"}
            (not (boolean? (get terminal "is_error")))
            {:kind :protocol :message "Claude result is missing a valid is_error flag"}
            (or (true? (get terminal "is_error")) (not= "success" (get terminal "subtype")))
            (assoc (claude-error-class terminal evidence)
                   :message (provider-error-message terminal "Claude turn failed")
                   :native-subtype (get terminal "subtype"))
            (and (contains? terminal "result") (not (string? (get terminal "result"))))
            {:kind :protocol :message "Claude terminal result is not text"}
            (not (or (string? (get terminal "result")) (contains? terminal "structured_output")))
            {:kind :protocol :message "Claude result has no final output"}
            (and (contains? request :output-schema) (not (contains? terminal "structured_output")))
            {:kind :decode :message "Claude returned no requested structured_output"}
            :else (some #(accounting-error provider %) (:intermediate-results evidence)))
          :codex
          (cond
            (= "turn.failed" (get terminal "type"))
            (most-specific [(assoc (codex-error-class terminal) :message (provider-error-message terminal "Codex turn failed"))
                            (error-event-class evidence)
                            (turn-error-class evidence)])
            ;; Codex reports stream retries ("Reconnecting... 1/5") as top-level
            ;; error events. A completed turn with a final message outranks the
            ;; ones that came before it; an error after the turn still fails.
            (and (:native-error evidence)
                 (or (:error-after-terminal? evidence)
                     (not (and (= "turn.completed" (get terminal "type"))
                               (nonblank-string? last-message)))))
            (most-specific [(error-event-class evidence) (turn-error-class evidence)])
            (not= "turn.completed" (get terminal "type"))
            {:kind :protocol :message "Codex has no completed turn"}
            (not (nonblank-string? last-message))
            {:kind :protocol :message "Codex last-message file is missing or empty"}))
        (accounting-error provider terminal))))

(defn- continuation-session-error [provider evidence request]
  ;; A requested continuation is not evidence that the provider resumed it.
  ;; Request validation owns UUID grammar; projection compares observed identity
  ;; without replacing it or changing unrelated provider/transport failures.
  (when (and (= provider :codex) (:session request))
    (let [expected (get-in request [:session :id])
          observed (:session-id evidence)
          reason (cond
                   (nil? observed) :missing-session
                   (not (codex-id/same? expected observed)) :session-mismatch)]
      (when reason
        (cond-> {:kind :protocol :reason reason
                 :message (if (= reason :missing-session)
                            "Codex continuation did not report a thread identifier"
                            "Codex continuation reported a different thread identifier")
                 :expected-session-id expected}
          (some? observed) (assoc :observed-session-id observed))))))

(defn- fork-session-error [provider evidence request]
  (when-let [source (and (= provider :codex) (get-in request [:provider-options :fork-from]))]
    (let [observed (:session-id evidence)
          reason (cond
                   (nil? observed) :missing-session
                   (not (codex-id/uuid-string? observed)) :invalid-fork-session
                   (codex-id/same? source observed) :fork-source-reused)]
      (when reason
        (cond-> {:kind :protocol :reason reason :source-session-id source
                 :message (case reason
                            :missing-session "Codex fork did not report a child thread identifier"
                            :invalid-fork-session "Codex fork reported an invalid child UUID"
                            :fork-source-reused "Codex fork reported the source thread as its child")}
          (some? observed) (assoc :observed-session-id observed))))))

(defn- summed-usage
  ;; Claude result usage covers only its own segment of a continued invocation,
  ;; while total_cost_usd is cumulative, so usage is summed and cost is not. A
  ;; count is summed only when every segment reports it; otherwise it is unknown
  ;; and left out, and a segment with no usage makes the whole usage unknown.
  [provider results]
  (let [counts (map #(usage provider (get % "usage")) results)]
    (when (and (seq counts) (every? some? counts))
      (not-empty
       (into {} (for [k (keys (first counts))
                      :when (every? #(contains? % k) counts)]
                  [k (reduce + (map k counts))]))))))

(defn- context-size
  ;; The conversation's size at the end of the turn: {:tokens n}, plus
  ;; :window when the provider reports one, or nil when unknown. Not :usage,
  ;; which sums every model call in the turn. Claude: the last root assistant
  ;; message's input, cache and output tokens. Codex: the rollout's last
  ;; token_count for the turn (rollout-context, see clajent.internal.codex-rollout).
  [provider evidence rollout-context]
  (case provider
    :claude (let [u (:context-usage evidence)
                  ks ["input_tokens" "cache_read_input_tokens" "cache_creation_input_tokens" "output_tokens"]]
              (when (and (map? u) (integer? (get u "input_tokens"))
                         (every? #(valid-count? (get u %)) ks))
                {:tokens (reduce + (keep #(get u %) ks))}))
    :codex rollout-context
    nil))

(defn retention
  "Retained events and their accounting for :native, or nil when not requested."
  [evidence]
  (when-let [limit (:retain-limit evidence)]
    (let [events (or (:events evidence) [])]
      {:events events
       :event-retention {:limit limit :retained (count events)
                         :dropped (or (:events-dropped evidence) 0)
                         :truncated (or (:events-truncated evidence) 0)
                         :string-limit retained-string-limit}})))

(defn project
  "Project collected native evidence into terminal common fields.
  Context includes :request, :exit-code, :last-message (Codex), :stderr, and
  :turn-error (Codex), the error the session rollout recorded for a failed
  turn, and :rollout-context (Codex), the rollout's last context size for the
  turn (see clajent.internal.codex-rollout).
  The caller adds identity/duration and may override transport/cancellation status."
  [provider evidence {:keys [request exit-code last-message stderr turn-error rollout-context]}]
  (let [evidence (cond-> evidence (and (= :codex provider) (map? turn-error)) (assoc :turn-error turn-error))
        terminal (:terminal evidence)
        schema? (contains? request :output-schema)
        raw-usage (get terminal "usage")
        native-text (case provider
                      :claude (when (string? (get terminal "result")) (get terminal "result"))
                      :codex (when (nonblank-string? last-message) last-message))
        session-error (or (continuation-session-error provider evidence request)
                          (fork-session-error provider evidence request))
        base-error (terminal-error provider evidence request last-message)
        error (or (when (and (integer? exit-code) (not (zero? exit-code)))
                    (assoc (cond (provider-kinds (:kind base-error)) base-error
                                 ;; The turn completed but the process failed: keep a
                                 ;; structured classification an earlier error event had.
                                 (and (= :codex provider) (nil? base-error)) (or (classified-error-event evidence)
                                                                                 {:kind :provider :message "Provider exited unsuccessfully"})
                                 :else {:kind :provider :message "Provider exited unsuccessfully"})
                           :provider-exit-code exit-code))
                  base-error
                  (when-not (integer? exit-code)
                    {:kind :transport :message "Provider exit status is unavailable"}))
        decoded (when (and (= provider :codex) schema? (some? native-text))
                  (try {:data (strict-json/read-document native-text)}
                       (catch Exception e
                         {:error {:kind :decode :message "Codex final output is not one valid JSON document"
                                  :cause (.getMessage e)}})))
        error (or error (:error decoded) session-error)
        cost (when (= provider :claude)
               (let [value (or (get terminal "total_cost_usd") (get terminal "cost_usd"))]
                 (when (and (number? value) (not (neg? value))) value)))
        native (cond-> (merge {:terminal terminal :exit-code exit-code :stderr (or stderr "")
                               :partial-text (:partial-text evidence)
                               :event-count (or (:event-count evidence) 0)
                               :last-event-type (:last-event-type evidence)
                               :usage raw-usage}
                              (retention evidence))
                 (= provider :codex) (assoc :last-message last-message)
                 (:turn-error evidence) (assoc :turn-error (:turn-error evidence))
                 (and (= provider :claude) (claude-rate-limit evidence)) (assoc :rate-limit (claude-rate-limit evidence))
                 (:intermediate-results evidence) (assoc :intermediate-results (:intermediate-results evidence))
                 session-error (assoc :session-error session-error)
                 (:native-error evidence) (assoc :error-event (:native-error evidence)
                                                 :error-events (:native-errors evidence))
                 (:protocol-error evidence) (assoc :protocol-error (:protocol-error evidence)))
        result {:status (if error :failed :completed)
                :text (or native-text (when error (:partial-text evidence)) "")
                :session (when (:session-id evidence) {:provider provider :id (:session-id evidence)})
                :usage (summed-usage provider (conj (vec (:intermediate-results evidence)) terminal))
                :context-size (context-size provider evidence rollout-context)
                :cost-usd cost
                :schema-validation (if schema? :not-performed :not-requested)
                :error (cond-> error
                         (and error (integer? exit-code)) (assoc :provider-exit-code exit-code))
                :native native}]
    (cond-> result
      (and (= provider :claude) (contains? terminal "structured_output"))
      (assoc :data (get terminal "structured_output"))
      (contains? decoded :data) (assoc :data (:data decoded)))))
