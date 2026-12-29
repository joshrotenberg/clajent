(ns clajent.internal.provider.codex
  "The codex CLI as a provider entry (see clajent.internal.provider): its exec
  argv and artifacts, its JSON events and last-message result, what its session
  rollout adds after a turn, and its hermetic rules."
  (:require [clajent.internal.codex-id :as codex-id]
            [clajent.internal.codex-options :as options]
            [clajent.internal.codex-rollout :as codex-rollout]
            [clajent.internal.hermetic :as hermetic]
            [clajent.internal.provider.evidence :as ev]
            [clajent.internal.strict-json :as strict-json]
            [clojure.data.json :as json]
            [clojure.java.io :as io]))

(def ^:private last-placeholder "{clajent:last-message}")
(def ^:private schema-placeholder "{clajent:output-schema}")

(defn- argv [{:keys [request provider-options]}]
  (let [{:keys [model session]} request
        fork-from (:fork-from provider-options)]
    (cond-> (into (cond-> (into ["exec"]
                                (options/parent-argv provider-options request))
                    session (conj "resume")
                    fork-from (conj "fork"))
                  ["--json" "--output-last-message" last-placeholder])
      model (into ["--model" model])
      true (into (options/argv provider-options request))
      (contains? request :output-schema) (into ["--output-schema" schema-placeholder])
      ;; Fresh --image is variadic. End option parsing explicitly so
      ;; it cannot consume the stdin marker as another image path.
      (seq (:images provider-options)) (conj "--")
      session (conj (:id session))
      fork-from (conj fork-from)
      true (conj "-"))))

(defn- artifacts [{:keys [request schema]}]
  (cond-> [{:id :last-message :placeholder last-placeholder}]
    (contains? request :output-schema)
    (conj {:id :output-schema :placeholder schema-placeholder
           :content (json/write-str schema)})))

(defn- validate-session-id
  ;; Native resume can start fresh when a thread-name lookup finds no match.
  ;; UUID syntax selects the exact-id path without that fallback.
  [id]
  (when-not (codex-id/uuid-string? id)
    (throw (ex-info "Codex continuation requires a canonical hyphenated UUID string; session names are unsupported because native name lookup can fall back to a fresh session"
                    {:kind :invalid-input :path [:session :id] :reason :exact-session-required}))))

(defn- message-text [native]
  (when (and (= "agent_message" (get-in native ["item" "type"]))
             (string? (get-in native ["item" "text"])))
    (get-in native ["item" "text"])))

(def ^:private max-error-events "Most Codex error events kept in :native :error-events." 16)

(defn- observe [evidence native]
  (let [type (get native "type")
        evidence (if (= type "thread.started")
                   (ev/observe-session evidence (get native "thread_id") true)
                   evidence)
        message (when (#{"item.started" "item.updated" "item.completed"} type)
                  (message-text native))]
    (cond-> evidence
      (some? message) (assoc :partial-text (ev/compact-text message))
      (#{"turn.completed" "turn.failed"} type) (ev/observe-terminal native)
      (= type "error") (-> (assoc :native-error native)
                           ;; Keep the last few, with strings bounded like retained events.
                           (update :native-errors #(vec (take-last max-error-events
                                                                   (conj (or % []) (first (ev/bound-strings native))))))
                           (cond-> (:terminal evidence) (assoc :error-after-terminal? true))))))

(defn- event
  "envelope (the :unknown event holding native) as the common event native is."
  [envelope native]
  (let [type (get native "type")]
    (cond
      (#{"thread.started" "turn.started" "turn.completed" "turn.failed"} type)
      (assoc envelope :type :run-state
             :data (cond-> {:state (case type "turn.completed" :completed
                                             "turn.failed" :failed :running)}
                     (= type "thread.started") (assoc :session-id (get native "thread_id"))))
      (and (#{"item.started" "item.updated" "item.completed"} type) (message-text native))
      (assoc envelope :type :message :data {:text (message-text native)})
      (and (#{"item.started" "item.updated" "item.completed"} type)
           (#{"command_execution" "mcp_tool_call" "web_search" "file_change"}
            (get-in native ["item" "type"])))
      (assoc envelope :type :tool :data {:id (get-in native ["item" "id"])
                                        :native-type (get-in native ["item" "type"])
                                        :status (get-in native ["item" "status"])})
      :else envelope)))

(def ^:private usage-keys
  {"input_tokens" :input-tokens "output_tokens" :output-tokens
   "cached_input_tokens" :cached-input-tokens
   "cache_write_input_tokens" :cache-write-input-tokens
   "reasoning_output_tokens" :reasoning-output-tokens})

(def ^:private code-kinds
  {"invalid_json_schema" :invalid-schema
   "server_is_overloaded" :capacity
   "rate_limit_exceeded" :capacity})

(defn- api-error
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

(defn- error-class
  ;; codex_error_info is the typed cause Codex records with a turn error, as in
  ;; its session rollout's task_complete event; it is read beside the message
  ;; of a turn.failed or error event too.
  [native]
  (let [info (if (map? (get native "error"))
               (get-in native ["error" "codex_error_info"])
               (get native "codex_error_info"))
        document (api-error native)
        error (get document "error")
        code (when (map? error) (get error "code"))]
    (cond
      (= "usage_limit_exceeded" info) (ev/usage-limit nil nil)
      (and (map? error) (some #{"usage_limit_reached"} [(get error "type") code]))
      (ev/usage-limit (get error "resets_at") nil)
      (and (string? code) (get code-kinds code)) {:kind (get code-kinds code)}
      (ev/capacity-statuses (get document "status")) {:kind :capacity}
      :else {:kind :provider})))

(defn- turn-error-class
  "The error Codex recorded for the turn in its session rollout (:turn-error,
  see clajent.internal.codex-rollout) as an error map when it classifies more
  specifically than :provider, else nil."
  [evidence]
  (when-let [e (:turn-error evidence)]
    (let [native {"error" e}
          class (error-class native)]
      (when-not (= :provider (:kind class))
        (assoc class :message (ev/provider-error-message native "Codex turn failed"))))))

(defn- error-event-class
  "The last Codex error event as an error map, or nil without one."
  [evidence]
  (when-let [e (:native-error evidence)]
    (assoc (error-class e) :message (ev/provider-error-message e "Codex reported an error"))))

(defn- classified-error-event
  "The last Codex error event or the rollout's turn error, the most specific
  (see ev/most-specific), when it classifies more specifically than :provider
  (usage limit, capacity, invalid schema), else nil. Used when a turn completed
  but the process failed."
  [evidence]
  (let [class (ev/most-specific [(error-event-class evidence) (turn-error-class evidence)])]
    (when-not (= :provider (:kind class)) class)))

(defn- terminal-error
  "The error a terminal event and the last-message file mean, or nil."
  [evidence {:keys [last-message]}]
  (let [terminal (:terminal evidence)]
    (cond
      (= "turn.failed" (get terminal "type"))
      (ev/most-specific [(assoc (error-class terminal) :message (ev/provider-error-message terminal "Codex turn failed"))
                         (error-event-class evidence)
                         (turn-error-class evidence)])
      ;; Codex reports stream retries ("Reconnecting... 1/5") as top-level
      ;; error events. A completed turn with a final message outranks the
      ;; ones that came before it; an error after the turn still fails.
      (and (:native-error evidence)
           (or (:error-after-terminal? evidence)
               (not (and (= "turn.completed" (get terminal "type"))
                         (ev/nonblank-string? last-message)))))
      (ev/most-specific [(error-event-class evidence) (turn-error-class evidence)])
      (not= "turn.completed" (get terminal "type"))
      {:kind :protocol :message "Codex has no completed turn"}
      (not (ev/nonblank-string? last-message))
      {:kind :protocol :message "Codex last-message file is missing or empty"})))

(defn- continuation-session-error [evidence request]
  ;; A requested continuation is not evidence that the provider resumed it.
  ;; UUID selectors accept either hex case. A prepared adapter's opaque
  ;; selector must match the identity the provider reported exactly.
  (when (:session request)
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

(defn- fork-session-error [evidence request]
  (when-let [source (get-in request [:provider-options :fork-from])]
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

(defn- rollout-home [plan child-env]
  (cond
    (:codex-home plan) (get-in plan [:codex-home :source])
    (nil? child-env) (hermetic/codex-source-home (System/getenv))
    :else
    (when-let [home (or (some-> (not-empty (get child-env "CODEX_HOME")) io/file)
                        (some-> (not-empty (get child-env "HOME")) (io/file ".codex")))]
      (str (if (.isAbsolute ^java.io.File home) home (io/file (:cwd plan) home))))))

(defn- after-turn
  "What the session rollout adds to a finished turn's evidence (see
  clajent.internal.codex-rollout), read from the user's Codex home, which a
  hermetic turn's generated home links sessions/ to. :turn-error is the error
  it recorded, for a turn that failed (turn.failed, an error event, or a
  nonzero exit); :rollout-context is the conversation's size it recorded, for
  a turn with a native session. Each is nil otherwise."
  [{:keys [plan child-env evidence exit-code started-ms]}]
  (let [session-id (:session-id evidence)]
    {:turn-error (when (and session-id
                            (or (= "turn.failed" (get-in evidence [:terminal "type"]))
                                (:native-error evidence)
                                (and (integer? exit-code) (not (zero? exit-code)))))
                   (codex-rollout/turn-error (rollout-home plan child-env) session-id started-ms))
     :rollout-context (when session-id
                        (codex-rollout/context (rollout-home plan child-env) session-id started-ms))}))

(def entry
  {:name :codex
   :executable "codex"
   :capabilities {:structured-output :native :resume true :interrupt true :sandbox true}
   :option-keys options/option-keys
   :validate-options options/validate
   :validate-session-id validate-session-id
   :native-schema-key :output-schema
   :argv argv
   :artifacts artifacts
   :artifact-flags {:last-message "--output-last-message"
                    :output-schema "--output-schema"}
   :hermetic (:codex hermetic/rules)
   :after-turn after-turn
   :retained-types #{"item.completed" "error"}
   :observe observe
   :event event
   :usage-keys usage-keys
   :with-context (fn [evidence {:keys [turn-error]}]
                   (cond-> evidence (map? turn-error) (assoc :turn-error turn-error)))
   :terminal-error terminal-error
   :session-error (fn [evidence request]
                    (or (continuation-session-error evidence request)
                        (fork-session-error evidence request)))
   ;; The turn completed but the process failed: keep a structured
   ;; classification an earlier error event had.
   :exit-error (fn [evidence base-error _context]
                 (when (nil? base-error) (classified-error-event evidence)))
   :final-text (fn [_evidence {:keys [last-message]}]
                 (when (ev/nonblank-string? last-message) last-message))
   :decode (fn [text]
             (try {:data (strict-json/read-document text)}
                  (catch Exception e
                    {:error {:kind :decode :message "Codex final output is not one valid JSON document"
                             :cause (.getMessage e)}})))
   ;; The rollout's last token_count for the turn (see after-turn).
   :context-size (fn [_evidence {:keys [rollout-context]}] rollout-context)
   :native (fn [native _evidence {:keys [last-message]}]
             (assoc native :last-message last-message))
   :native-result (fn [result]
                    {:thread-id (get-in result [:session :id])})})
