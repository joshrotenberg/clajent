(ns clajent.internal.recall-projection
  "Projection of native Claude and Codex JSONL records into recall items and
  session metadata, shared by the bounded scan and the index."
  (:require [clajent.internal.redact :refer [redact]]
            [clojure.data.json :as writer]
            [clojure.java.io :as io] [clojure.string :as str]))

(defn end-boundary [^String value n]
  (let [end (min n (count value))]
    (if (and (pos? end) (< end (count value)) (Character/isHighSurrogate (.charAt value (dec end)))
             (Character/isLowSurrogate (.charAt value end))) (dec end) end)))
(defn cut [value n] (when (string? value) (subs value 0 (end-boundary value n))))
(defn text-content [value]
  (cond
    (string? value) {:text value ::unknown 0}
    (vector? value)
    (let [parts (mapv (fn [part]
                        (let [s (when (map? part)
                                  (or (when (string? (get part "text")) (get part "text"))
                                      (when (string? (get part "content")) (get part "content"))))
                              kind (when (map? part) (get part "type"))]
                          {:text s ::unknown (if (and s (or (nil? kind)
                                                          (#{"text" "input_text" "output_text" "summary_text"} kind))) 0 1)})) value)]
      {:text (when-let [strings (seq (keep :text parts))] (str/join "\n" strings))
       ::unknown (reduce + 0 (map ::unknown parts)) ::omit? (empty? value)})
    :else {:text nil ::unknown (if (nil? value) 0 1)}))
(defn text-item [item value] (merge item (text-content value)))
(defn json-text [value] (if (string? value) value (writer/write-str value)))
(defn block [role b]
  (when (map? b)
    (case (get b "type")
      "text" {:type role :text (get b "text")}
      "thinking" {:type :reasoning :text (get b "thinking")}
      "tool_use" {:type :tool-call :name (get b "name") :text (json-text (get b "input"))}
      "tool_result" (text-item {:type :tool-result} (get b "content"))
      {:type :unknown})))
(def ^:private injected-tags
  "Blocks Codex records as user messages that a person did not type, by opening
  and closing tag."
  [["<environment_context>" "</environment_context>"]
   ["<external_codex_apps_open_page>" "</external_codex_apps_open_page>"]])
(def ^:private injected-starts (into ["# AGENTS.md instructions"] (map first injected-tags)))
(defn injected-start?
  "Whether text, past leading whitespace, starts as a block Codex injects
  before a prompt does. A title cut short can end before the block does."
  [text]
  (boolean (and (string? text) (some #(str/starts-with? (str/triml text) %) injected-starts))))
(defn- injected-end
  "The index just past the complete injected block s starts with, or nil: a
  header line and <INSTRUCTIONS>...</INSTRUCTIONS>, or one of `injected-tags`
  from its opening tag to its closing one."
  [s]
  (letfn [(close [tag from] (some-> (str/index-of s tag from) (+ (count tag))))]
    (cond (some (fn [[open _]] (str/starts-with? s open)) injected-tags)
          (close (some (fn [[open end]] (when (str/starts-with? s open) end)) injected-tags) 0)
          (str/starts-with? s "# AGENTS.md instructions")
          (let [line (or (str/index-of s "\n") (count s)) open (str/index-of s "<INSTRUCTIONS>")]
            (when (and open (or (< open line) (str/blank? (subs s line open))))
              (close "</INSTRUCTIONS>" open))))))
(defn- injected-block?
  "Whether part is only complete injected blocks and whitespace."
  [part]
  (boolean (when (string? part)
             (loop [s (str/triml part)]
               (when-let [end (injected-end s)]
                 (let [more (str/triml (subs s end))] (or (empty? more) (recur more))))))))
(defn- injected?
  "Whether Codex user content is only blocks Codex records as user messages
  that a person did not type: the AGENTS.md instructions, the environment
  context and the apps page."
  [content]
  (let [parts (if (string? content) [content] (when (vector? content) (map #(when (map? %) (get % "text")) content)))]
    (boolean (and (seq parts) (every? injected-block? parts)))))
(defn prompt-text
  "text without the <system-reminder> blocks Claude Code adds to user items,
  before or after what the person typed; an unclosed block runs to the end.
  Trimmed. Blank when text is only such blocks."
  [text]
  (when (string? text)
    (str/trim (str/replace text #"(?s)<system-reminder>.*?(?:</system-reminder>|\z)" ""))))
(defn title
  "The title an item gives its session: the start of a user item's prompt
  text, unless Codex injected that text or it is blank."
  [item]
  (when (and (= :user (:type item)) (not (::injected? item)))
    (let [t (prompt-text (:text item))]
      (when-not (str/blank? t) (cut (redact t) 200)))))
(defn claude-title
  "The title a Claude record names for its session, as [kind text]: a
  custom-title (set by the person) or an ai-title (written by Claude Code)."
  [m]
  (let [[kind k] (case (get m "type") "custom-title" [:custom "customTitle"] "ai-title" [:ai "aiTitle"] nil)
        t (when k (get m k))]
    (when (and (string? t) (not (str/blank? t))) [kind (cut (redact (str/trim t)) 200)])))
(defn project [provider m]
  (if (= provider :claude)
    (if (#{"user" "assistant"} (get m "type"))
      (let [content (get-in m ["message" "content"]) role ({"user" :user "assistant" :assistant} (get m "type"))]
        (cond (string? content) [{:type role :text content}]
              (vector? content) (map #(block role %) content)
              :else [{:type :unknown}]))
      (let [t (get m "type") a (get m "attachment")]
        (cond
          ;; a message the person typed while a turn was running
          (and (= "attachment" t) (map? a) (= "queued_command" (get a "type"))
               (= "prompt" (get a "commandMode")) (string? (get a "prompt")))
          [{:type :user :text (get a "prompt")}]
          ;; other attachments are context Claude Code adds (reminders, tool
          ;; lists, hook results); the rest is its bookkeeping
          (#{"attachment" "summary" "system" "progress" "file-history-snapshot" "file-history-delta"
             "queue-operation" "last-prompt" "mode" "permission-mode" "custom-title" "ai-title"
             "agent-name" "session-owner" "api-request" "api-request-blob" "api-request-shape"
             "atis-latch" "bridge-session" "pr-link" "relocated" "tools-used" "cost-state"
             "continued-in"} t)
          nil
          :else [{:type :unknown}])))
    (let [p (get m "payload")]
      (case (get m "type")
        "response_item"
        (case (get p "type")
          "message" (if-let [role ({"user" :user "assistant" :assistant} (get p "role"))]
                      [(cond-> (text-item {:type role} (get p "content"))
                         (and (= :user role) (injected? (get p "content"))) (assoc ::injected? true))]
                      [])
          "reasoning" [(text-item {:type :reasoning} (get p "summary"))]
          ("function_call" "custom_tool_call")
          [{:type :tool-call :name (get p "name") :text (or (get p "arguments") (get p "input"))}]
          ("function_call_output" "custom_tool_call_output")
          [{:type :tool-result :text (json-text (get p "output"))}]
          [{:type :unknown}])
        ("session_meta" "turn_context" "event_msg" "compacted") []
        [{:type :unknown}]))))

(defn claude-child-marker? [m]
  (or (true? (get m "isSidechain"))
      (let [id (get m "agentId")] (and (string? id) (not (str/blank? id))))))
(defn metadata [session m]
  (let [claude? (= :claude (:provider session)) p (if claude? m (get m "payload"))
        meta? (or claude? (= "session_meta" (get m "type")))
        native-id (when meta? (get p (if claude? "sessionId" "id")))
        parent (when (and (not claude?) meta?) (get-in p ["source" "subagent" "thread_spawn" "parent_thread_id"]))
        agent-id (when claude? (get m "agentId"))
        child? (and claude? (or (:subagent? session) (claude-child-marker? m)))
        refined? (and child? (not (:subagent? session)))
        prior-conversation (when refined? (:id session))
        session (cond-> session
                  refined? (assoc :subagent? true :id nil :identity-source nil)
                  (and prior-conversation (string? native-id) (not= prior-conversation native-id))
                  (assoc :lineage-conflict? true))
        id (if (:subagent? session) (or agent-id (when-not claude? native-id)) native-id)
        observed-parent (cond (string? parent) {:id (cut parent 512) :basis :native}
                              (and claude? (:subagent? session) (string? (or prior-conversation native-id)))
                              {:id (cut (or prior-conversation native-id) 512) :basis :native-session-id})
        timestamp (get m "timestamp")
        origin (if claude?
                 (get m "entrypoint")
                 (when (= "session_meta" (get m "type"))
                   (let [source (get p "source")] (if (string? source) source (get p "originator")))))]
    (cond-> session
      (and (string? origin) (nil? (:origin session))) (assoc :origin (cut origin 128))
      (and (string? id) (:id session) (not= id (:id session))) (assoc :identity-conflict? true)
      (and (string? id) (<= 1 (count id) 512) (nil? (:id session))) (assoc :id id :identity-source :native)
      (and meta? (string? (get p "cwd")) (nil? (:cwd session))) (assoc :cwd (cut (get p "cwd") 4096))
      (and (string? timestamp) (nil? (:started-at session))) (assoc :started-at (cut timestamp 128))
      (string? timestamp) (assoc :last-event-at (cut timestamp 128))
      (and observed-parent (nil? (:parent session))) (assoc :parent observed-parent :subagent? true)
      (and observed-parent (:parent session) (not= observed-parent (:parent session)))
      (assoc :lineage-conflict? true))))
(defn initial-session [source]
  (let [relative (.relativize (.toPath (io/file (:root source))) (.toPath (io/file (:path source))))
        sub? (and (= :claude (:provider source)) (some #{"subagents"} (map str relative)))]
    (merge source {:id nil :identity-source nil :cwd nil :title nil :parent nil :origin nil :turn-origin nil
                  :subagent? (boolean sub?)})))
