(ns clajent.internal.claude-options
  "Claude print-mode options. The runner owns the text-in/stream-json-out transport."
  (:require [clajent.internal.data :as data]
            [clojure.data.json :as json]
            [clojure.string :as str]))

;; Ordered descriptors are the single source for the allowlist, types and argv.
;; Native defaults remain native: an absent option never acquires a library default.
(def ^:private descriptors
  [[:tools "--tools" :tools]
   [:permission-mode "--permission-mode" #{"acceptEdits" "auto" "bypassPermissions" "manual" "dontAsk" "plan"}]
   [:max-turns "--max-turns" :positive-integer]
   [:system-prompt "--system-prompt" :text]
   [:append-system-prompt "--append-system-prompt" :text]
   [:system-prompt-file "--system-prompt-file" :string]
   [:append-system-prompt-file "--append-system-prompt-file" :string]
   [:append-subagent-system-prompt "--append-subagent-system-prompt" :text]
   [:append-subagent-system-prompt-file "--append-subagent-system-prompt-file" :string]
   [:system-prompt-snapshot "--system-prompt-snapshot" #{"on" "off"}]
   [:exclude-dynamic-system-prompt-sections "--exclude-dynamic-system-prompt-sections" :boolean]
   [:allowed-tools "--allowed-tools" :patterns]
   [:disallowed-tools "--disallowed-tools" :patterns]
   [:permission-prompts "--permission-prompts" #{"host" "none"}]
   [:permission-prompt-tool "--permission-prompt-tool" :string]
   [:dangerously-skip-permissions "--dangerously-skip-permissions" :boolean]
   [:allow-dangerously-skip-permissions "--allow-dangerously-skip-permissions" :boolean]
   [:restricted "--restricted" :boolean]
   [:add-dir "--add-dir" :strings-or-string]
   [:mcp-config "--mcp-config" :configs]
   [:strict-mcp-config "--strict-mcp-config" :boolean]
   [:settings "--settings" :object-or-string]
   [:setting-sources "--setting-sources" :sources]
   [:agent "--agent" :string]
   [:agents "--agents" :object-or-string]
   [:agents-json "--agents" :string]
   [:advisor "--advisor" :string]
   [:effort "--effort" #{"low" "medium" "high" "xhigh" "max"}]
   [:max-budget-usd "--max-budget-usd" :budget]
   [:max-thinking-tokens "--max-thinking-tokens" :nonnegative-integer]
   [:autocompact "--autocompact" :autocompact]
   [:fallback-model "--fallback-model" :string]
   [:betas "--betas" :strings-or-string]
   [:continue-session "--continue" :boolean]
   [:from-pr nil :interactive-selection]
   [:session-id "--session-id" :uuid]
   [:fork-session "--fork-session" :boolean]
   [:no-session-persistence "--no-session-persistence" :boolean]
   [:name "--name" :string]
   [:worktree "--worktree" :worktree]
   [:files "--file" :strings]
   [:plugin-dirs "--plugin-dir" :strings]
   [:plugin-urls "--plugin-url" :strings]
   [:bare "--bare" :boolean]
   [:safe-mode "--safe-mode" :boolean]
   [:disable-slash-commands "--disable-slash-commands" :boolean]
   [:brief "--brief" :boolean]
   [:include-partial-messages "--include-partial-messages" :boolean]
   [:include-hook-events "--include-hook-events" :boolean]
   [:forward-subagent-text "--forward-subagent-text" :boolean]
   [:prompt-suggestions "--prompt-suggestions" :boolean-value]
   [:chrome "--chrome" :chrome]
   [:ide nil :required-false]
   [:debug "--debug" :boolean]
   [:debug-filter "--debug" :string]
   [:debug-file "--debug-file" :string]
   [:hermetic nil :hermetic]
   [:output-format nil #{"stream-json"}]
   [:input-format nil #{"text"}]
   [:verbose nil :required-true]
   [:prompt-via-stdin nil :required-true]
   [:replay-user-messages nil :required-false]
   [:tmux nil :required-false]])

(def option-keys (set (map first descriptors)))

(defn- invalid! [key message]
  (throw (ex-info message {:kind :invalid-input :path [:provider-options key]})))

(defn- unsupported! [key message more]
  (throw (ex-info message (merge {:kind :unsupported-configuration
                                 :path [:provider-options key]} more))))

(defn- conflict! [keys message]
  (throw (ex-info message {:kind :unsupported-configuration
                           :path [:provider-options] :keys (vec keys)
                           :reason :conflicting-option})))

(defn- string! [key value blank?]
  (when-not (and (string? value) (not (str/includes? value "\u0000"))
                 (or blank? (not (str/blank? value))))
    (invalid! key (if blank? "Expected a string without NUL characters"
                     "Expected a nonblank string without NUL characters"))))

(defn- boolean! [key value]
  (when-not (boolean? value) (invalid! key "Expected a boolean")))

(defn- integer! [key value minimum]
  ;; Native argument parsers use JavaScript Number; larger integers can round.
  (when-not (and (integer? value) (<= minimum value 9007199254740991))
    (invalid! key (str "Expected an integer from " minimum " to 9007199254740991"))))

(defn- object-or-string! [key value]
  (if (string? value)
    (string! key value false)
    (when-not (and (map? value) (data/json-data? value))
      (invalid! key "Expected a JSON-compatible object with string keys, or a JSON/file string"))))

(defn- strings! [key value]
  (when-not (vector? value) (invalid! key "Expected a vector of strings"))
  (doseq [entry value] (string! key entry false)))

(defn- source-values [value]
  (if (string? value) (if (= "" value) [] (str/split value #"," -1)) value))

(defn validate-session-id!
  "Shared internal UUID syntax check; never selects or creates a native session."
  [key value]
  (string! key value false)
  (when-not (re-matches #"(?i)[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}" value)
    (invalid! key "Expected a UUID string"))
  value)

(defn- validate-type! [key value type]
  (if (set? type)
    (do (when-not (string? value) (invalid! key "Native enum options must be strings"))
        (when-not (contains? type value)
          (unsupported! key "Unsupported native option value"
                        {:value value :allowed (vec (sort type))})))
    (case type
      :text (string! key value true)
      :string (string! key value false)
      (:boolean :boolean-value :chrome) (boolean! key value)
      :positive-integer (integer! key value 1)
      :nonnegative-integer (integer! key value 0)
      :budget (when-not (and (number? value) (data/json-data? value)
                             (Double/isFinite (double value)) (pos? (double value)))
                (invalid! key "Expected a finite positive JSON number representable by the CLI"))
      :object-or-string (object-or-string! key value)
      :strings (strings! key value)
      :strings-or-string (if (string? value) (string! key value false) (strings! key value))
      :configs (if (string? value)
                 (string! key value false)
                 (do (when-not (vector? value)
                       (invalid! key "Expected a config string or vector of JSON objects/config strings"))
                     (doseq [entry value] (object-or-string! key entry))))
      (:tools :patterns)
      (do (strings! key value)
          (doseq [entry value]
            (when (or (str/starts-with? entry "-")
                      (re-find (if (= type :tools) #"[\s,]" #"[\p{Cntrl}]") entry))
              (invalid! key (if (= type :tools) "Each tools entry must be a single tool name"
                               "Tool patterns cannot start with '-' or contain control characters")))))
      :sources
      (do (when-not (or (string? value) (vector? value))
            (invalid! key "Expected a vector or comma-separated string of setting sources"))
          (doseq [source (source-values value)]
            (validate-type! key source #{"user" "project" "local"})))
      :uuid (validate-session-id! key value)
      :interactive-selection
      (do (string! key value false)
          (unsupported! key "PR-linked session lookup is only implemented in the native interactive path, not print mode"
                        {:capability :interactive-session-selection}))
      :worktree (when-not (boolean? value) (string! key value false))
      :hermetic (when-not (boolean? value) (validate-type! key value #{"full" "project"}))
      :required-true
      (do (boolean! key value)
          (when-not value (unsupported! key "This runner requires this transport setting to be true" {})))
      :required-false
      (do (boolean! key value)
          (when value (unsupported! key "This option requires an unsupported transport or terminal lifecycle" {})))
      :autocompact
      (let [tokens (cond
                     (integer? value) value
                     (= "auto" value) 100000
                     (string? value)
                     (when-let [[_ magnitude suffix] (re-matches #"([0-9]+(?:\.[0-9]+)?)([kKmM])" value)]
                       (* (Double/parseDouble magnitude)
                          (if (= "k" (str/lower-case suffix)) 1000 1000000))))]
        (when-not (and tokens (<= 100000 tokens 1000000))
          (invalid! key "Expected auto, 100000–1000000 integer tokens, or a k/m token string within that range"))))))

(defn- expand-presets [options]
  (if-let [scope (when (:hermetic options) (:hermetic options))]
    (let [sources (if (= "project" scope) ["user"] [])
          implied {:setting-sources sources :strict-mcp-config true
                   :exclude-dynamic-system-prompt-sections true}]
      (doseq [[key expected] implied :when (contains? options key)]
        (when-not (= expected (if (= key :setting-sources)
                               (vec (source-values (get options key))) (get options key)))
          (conflict! [:hermetic key] "hermetic conflicts with an explicit setting")))
      (merge options implied))
    options))

(defn validate
  "Validate Claude options and request-level session combinations. Returns options
  with explicit presets expanded; never reads files, credentials or configuration."
  [options request]
  (when-let [unknown (seq (remove option-keys (keys options)))]
    (unsupported! nil "Unknown or unsupported Claude options" {:keys (vec unknown)}))
  (doseq [[key _ type] descriptors :when (contains? options key)]
    (validate-type! key (get options key) type))
  (let [options (expand-presets options)
        selectors (cond-> []
                    (:session request) (conj :session)
                    (:continue-session options) (conj :continue-session))]
    (when (> (count selectors) 1)
      (conflict! selectors "Select only one of resume/session or continue-session"))
    (when (and (:fork-session options) (empty? selectors))
      (conflict! [:fork-session] "fork-session requires an explicit continuation selector"))
    (when (and (:session-id options) (seq selectors) (not (:fork-session options)))
      (conflict! [:session-id (first selectors) :fork-session]
                 "A new session-id with continuation requires fork-session"))
    (doseq [[a b] [[:agents :agents-json]
                   [:append-subagent-system-prompt :append-subagent-system-prompt-file]]]
      (when (and (contains? options a) (contains? options b))
        (conflict! [a b] "These Claude options are mutually exclusive")))
    (when (:exclude-dynamic-system-prompt-sections options)
      (doseq [key [:system-prompt :system-prompt-file] :when (contains? options key)]
        (conflict! [:exclude-dynamic-system-prompt-sections key]
                   "Dynamic-section exclusion only applies to the default system prompt")))
    (when (and (:restricted options)
               (or (:dangerously-skip-permissions options)
                   (= "bypassPermissions" (:permission-mode options))))
      (conflict! [:restricted :permission-mode :dangerously-skip-permissions]
                 "Restricted mode cannot bypass permissions"))
    (when (= "stdio" (:permission-prompt-tool options))
      (unsupported! :permission-prompt-tool "The stdio permission tool requires a duplex control channel" {}))
    (when (and (= "none" (:permission-prompts options)) (:permission-prompt-tool options))
      (conflict! [:permission-prompts :permission-prompt-tool]
                 "A permission tool conflicts with disabling permission prompts"))
    (when (false? (:debug options))
      (doseq [key [:debug-filter :debug-file] :when (contains? options key)]
        (conflict! [:debug key] "Debug filter/file enables debugging but debug is explicitly false")))
    options))

(defn- value-args [flag value]
  ;; ProcessBuilder bypasses the shell, but the CLI still parses leading dashes.
  ;; The attached form makes a scalar value unambiguously data for this flag.
  (let [value (str value)]
    (if (str/starts-with? value "-") [(str flag "=" value)] [flag value])))

(defn- json-or-string [value]
  (if (string? value) value (json/write-str value)))

(defn- repeated-args [flag values encode]
  (vec (mapcat #(value-args flag (encode %)) values)))

(defn argv
  "Return stable argv additions for validated options. Fixed transport keys are
  assertions; they never duplicate or override the runner's own arguments."
  [options request]
  (let [options (validate options request)]
    (vec
     (mapcat
      (fn [[key flag type]]
        (when (and flag (contains? options key))
          (let [value (get options key)]
            (case type
              :boolean (when (and value (not (and (= key :debug) (:debug-filter options)))) [flag])
              :boolean-value (value-args flag (str value))
              :chrome [(if value "--chrome" "--no-chrome")]
              :worktree (cond (true? value) [flag] (false? value) [] :else (value-args flag value))
              :tools (value-args flag (str/join "," value))
              (:strings :patterns) (repeated-args flag value identity)
              :strings-or-string (repeated-args flag (if (string? value) [value] value) identity)
              :configs (repeated-args flag (if (string? value) [value] value) json-or-string)
              :object-or-string (value-args flag (json-or-string value))
              :sources (value-args flag (str/join "," (source-values value)))
              :budget (value-args flag (json/write-str value))
              (value-args flag value)))))
      descriptors))))
