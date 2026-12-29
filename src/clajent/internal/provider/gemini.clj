(ns clajent.internal.provider.gemini
  "The gemini CLI as a provider entry (see clajent.internal.provider): one
  headless turn with the prompt on stdin and stream-json events on stdout.
  Checked against Gemini CLI 0.74.1; see docs/GEMINI-OPTIONS.md.

  It has no native structured output, reports no cost, and has no hermetic
  rules yet, so a request with :output-schema or a hermetic :context is
  refused at plan."
  (:require [clajent.internal.codex-id :as id]
            [clajent.internal.provider.evidence :as ev]
            [clojure.string :as str]))

(def ^:private descriptors
  "[option flag type]. A :strings option is given once per value."
  [[:approval-mode "--approval-mode" :approval-mode]
   [:sandbox "--sandbox" :boolean]
   [:skip-trust "--skip-trust" :boolean]
   [:session-id "--session-id" :uuid]
   [:policy "--policy" :strings]
   [:admin-policy "--admin-policy" :strings]
   [:include-directories "--include-directories" :strings]
   [:extensions "--extensions" :strings]
   [:allowed-mcp-server-names "--allowed-mcp-server-names" :strings]])

(def option-keys (set (map first descriptors)))

(def ^:private approval-modes #{"default" "auto_edit" "yolo" "plan"})

(defn- invalid! [key message]
  (throw (ex-info message {:kind :invalid-input :path [:provider-options key]})))

(defn- value-string?
  "A nonblank string without NUL, or the comma the CLI splits list values on."
  [x]
  (and (string? x) (not (str/blank? x))
       (not (str/includes? x "\u0000")) (not (str/includes? x ","))))

(defn- validate-type! [key value type]
  (case type
    :boolean (when-not (boolean? value) (invalid! key "Expected a boolean"))
    :approval-mode (when-not (approval-modes value)
                     (invalid! key (str "Expected one of " (str/join ", " (sort approval-modes)))))
    :uuid (when-not (id/uuid-string? value)
            (invalid! key "Expected a canonical hyphenated UUID string"))
    :strings (when-not (and (vector? value) (every? value-string? value))
               (invalid! key "Expected a vector of nonblank strings without commas or NUL"))))

(defn validate
  "Check Gemini provider options as data. Returns options."
  [options request]
  (doseq [[key _ type] descriptors :when (contains? options key)]
    (validate-type! key (get options key) type))
  (when (and (contains? options :session-id) (contains? request :session))
    (throw (ex-info "A resumed turn keeps its session id; :session-id names a new session"
                    {:kind :unsupported-configuration :path [:provider-options]
                     :keys [:session-id :session] :reason :conflicting-option})))
  options)

(defn- option-argv [options]
  (into []
        (mapcat (fn [[key flag type]]
                  (let [value (get options key)]
                    (case type
                      :boolean (when (true? value) [flag])
                      ;; One token per value, so a value cannot be read as
                      ;; another option or taken by a list option before it.
                      :strings (map #(str flag "=" %) value)
                      (when (some? value) [flag value])))))
        descriptors))

(defn- argv [{:keys [request provider-options]}]
  (let [{:keys [model session]} request]
    (cond-> ["--output-format" "stream-json"]
      model (into ["--model" model])
      session (into ["--resume" (:id session)])
      true (into (option-argv provider-options)))))

(defn- validate-session-id
  ;; --resume also takes "latest" and an index into the project's sessions,
  ;; which name whatever session is there. A UUID names one session.
  [id]
  (when-not (id/uuid-string? id)
    (throw (ex-info "Gemini continuation requires a canonical hyphenated UUID string; \"latest\" and session indexes are unsupported because they do not name one session"
                    {:kind :invalid-input :path [:session :id] :reason :exact-session-required}))))

(defn- assistant-text [native]
  (when (and (= "message" (get native "type")) (= "assistant" (get native "role"))
             (string? (get native "content")))
    (get native "content")))

(defn- observe
  "evidence with one stream event. :final-text is the assistant text since the
  last tool call: the CLI sends it in delta messages and its result event
  carries no text."
  [evidence native]
  (let [type (get native "type")
        content (assistant-text native)]
    (cond
      (= type "init")
      (cond-> (ev/observe-session evidence (get native "session_id") (contains? native "session_id"))
        (string? (get native "model")) (assoc :model (get native "model")))
      (some? content)
      (let [text (if (and (true? (get native "delta")) (not (:tool-since-text? evidence)))
                   (str (:final-text evidence) content)
                   content)]
        (-> evidence
            (assoc :final-text text :partial-text (ev/compact-text text))
            (dissoc :tool-since-text?)))
      (#{"tool_use" "tool_result"} type) (assoc evidence :tool-since-text? true)
      (= type "result") (ev/observe-terminal evidence native)
      :else evidence)))

(defn- event
  "envelope (the :unknown event holding native) as the common event native is."
  [envelope native]
  (let [type (get native "type")
        content (assistant-text native)]
    (cond
      (= type "init")
      (assoc envelope :type :run-state :data {:state :running :session-id (get native "session_id")})
      (= type "result")
      (assoc envelope :type :run-state
             :data {:state (if (= "success" (get native "status")) :completed :failed)})
      (some? content) (assoc envelope :type :message :data {:text content})
      (= type "tool_use")
      (assoc envelope :type :tool :data {:name (get native "tool_name") :id (get native "tool_id")
                                        :native-type type})
      (= type "tool_result")
      (assoc envelope :type :tool :data {:id (get native "tool_id") :native-type type
                                        :status (get native "status")})
      :else envelope)))

(def ^:private usage-keys
  {"input_tokens" :input-tokens "output_tokens" :output-tokens
   "cached" :cached-input-tokens "total_tokens" :total-tokens})

(defn- terminal-error
  "The error a result event means, or nil. An error result is :provider: its
  only detail is message text, which is not classified."
  [evidence _context]
  (let [terminal (:terminal evidence)
        status (get terminal "status")]
    (cond
      (= "error" status)
      {:kind :provider :message (ev/provider-error-message terminal "Gemini turn failed")}
      (not= "success" status)
      {:kind :protocol :message "Gemini result is missing a valid status"}
      (not (ev/nonblank-string? (:final-text evidence)))
      {:kind :protocol :message "Gemini turn has no final message"})))

(def ^:private exit-reasons
  "Exit codes of a CLI that stopped before its first event, as checked with
  0.74.1: what it says on stderr is in the result's :native :stderr."
  {41 [:not-signed-in "Gemini CLI has no sign-in or API key"]
   55 [:untrusted-directory
       "Gemini CLI does not trust the working directory; trust it, or pass :skip-trust true"]})

(defn- exit-error [evidence _base-error {:keys [exit-code]}]
  (when-let [[reason message] (and (nil? (:terminal evidence)) (get exit-reasons exit-code))]
    {:kind :provider :reason reason :message message}))

(defn- session-error
  ;; A requested continuation is not evidence that the CLI resumed it.
  [evidence request]
  (when-let [expected (get-in request [:session :id])]
    (let [observed (:session-id evidence)
          reason (cond
                   (nil? observed) :missing-session
                   (not (id/same? expected observed)) :session-mismatch)]
      (when reason
        (cond-> {:kind :protocol :reason reason
                 :message (if (= reason :missing-session)
                            "Gemini continuation did not report a session identifier"
                            "Gemini continuation reported a different session identifier")
                 :expected-session-id expected}
          (some? observed) (assoc :observed-session-id observed))))))

(def entry
  {:name :gemini
   :executable "gemini"
   :capabilities {:structured-output false :resume true :interrupt true :sandbox true}
   :option-keys option-keys
   :validate-options validate
   :validate-session-id validate-session-id
   :argv argv
   :artifacts (fn [_] [])
   :artifact-flags {}
   :retained-types #{"message" "tool_use" "tool_result" "error"}
   :observe observe
   :event event
   :usage-key "stats"
   :usage-keys usage-keys
   :terminal-error terminal-error
   :session-error session-error
   :exit-error exit-error
   :final-text (fn [evidence _context] (:final-text evidence))
   ;; The stats sum every model call of the turn; the CLI reports no
   ;; conversation size.
   :context-size (fn [_evidence _context] nil)
   :native (fn [native evidence _context]
             (cond-> native (:model evidence) (assoc :model (:model evidence))))})
