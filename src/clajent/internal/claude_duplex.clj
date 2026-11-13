(ns clajent.internal.claude-duplex
  "Owned stream-json foundation; raw messages, not managed turns or permission policy."
  (:require [clajent.internal.owned-stdio :as stdio]
            [clajent.internal.strict-json :as json]
            [clajent.internal.data :as data]
            [clajent.internal.claude-options :as options]
            [clajent.internal.claude-control :as control]
            [clajent.internal.claude-permission :as permission]
            [clajent.internal.claude-turn :as claude-turn]
            [clojure.string :as str]))

(defn- nonblank? [x]
  (and (string? x) (not (str/blank? x)) (not (str/includes? x "\u0000"))))

(defn- protocol! [reason]
  (throw (ex-info "Invalid Claude duplex envelope"
                  {:kind :protocol :transport :claude-duplex :reason reason})))

(defn parse-frame
  "Strict JSON object framing with native field/presence preservation. Recognized
  control shapes require IDs and subtypes; unknown event/control subtypes stay raw."
  [line]
  (let [native (try (json/read-document line)
                    (catch Exception _ (protocol! :invalid-json)))
        type (get native "type")]
    (when-not (map? native) (protocol! :not-an-object))
    (when-not (nonblank? type) (protocol! :invalid-type))
    (case type
      "control_request"
      (let [request (get native "request") id (get native "request_id")
            subtype (get request "subtype")]
        (when-not (and (nonblank? id) (map? request) (nonblank? subtype))
          (protocol! :invalid-control-request))
        (when (and (= subtype "can_use_tool") (not (nonblank? (get request "tool_name"))))
          (protocol! :invalid-permission-request))
        {:type :control-request :id id :subtype subtype :request request :native native})
      "control_response"
      (let [response (get native "response") id (get response "request_id")
            subtype (get response "subtype")]
        (when-not (and (map? response) (nonblank? id) (nonblank? subtype)
                       (or (not= subtype "error") (contains? response "error")))
          (protocol! :invalid-control-response))
        {:type :control-response :id id :subtype subtype :response response :native native})
      {:type :event :event-type type :native native})))

(defn argv
  "Pinned stream-json launch with a typed shared spawn-option subset. These are
  spawn-time settings, not mid-turn mutation or provider adoption evidence."
  [options]
  (when-not (and (map? options) (not (record? options))
                 (every? #{:binary :cwd :permission-prompts? :model
                           :system-prompt :append-system-prompt :tools :allowed-tools
                           :disallowed-tools :permission-mode :max-turns :max-budget-usd
                           :max-thinking-tokens :effort :fallback-model
                           :add-dir :mcp-config :strict-mcp-config
                           :settings :setting-sources :hermetic
                           :exclude-dynamic-system-prompt-sections
                           :agent :agents :agents-json
                           :system-prompt-file :append-system-prompt-file
                           :append-subagent-system-prompt :append-subagent-system-prompt-file
                           :system-prompt-snapshot :no-session-persistence
                           :files :plugin-dirs :plugin-urls :betas
                           :debug :debug-filter :debug-file
                           :include-partial-messages :include-hook-events :forward-subagent-text
                           :restricted :safe-mode :disable-slash-commands
                           :dangerously-skip-permissions :allow-dangerously-skip-permissions
                           :advisor :autocompact :name :worktree :bare :session-id :resume} (keys options))
                 (or (not (contains? options :permission-prompts?))
                     (boolean? (:permission-prompts? options))))
    (throw (ex-info "Unsupported duplex launch options" {:kind :invalid-input})))
  (when (and (contains? options :model)
             (not (and (nonblank? (:model options))
                       (not (str/starts-with? (:model options) "-")))))
    (throw (ex-info "Invalid duplex model" {:kind :invalid-input :path [:model]})))
  (let [shared (try
                 (when (contains? options :resume)
                   (options/validate-session-id! :resume (:resume options)))
                 (options/argv (select-keys options [:system-prompt :append-system-prompt
                                                        :tools :allowed-tools :disallowed-tools :permission-mode
                                                        :max-turns :max-budget-usd :max-thinking-tokens
                                                        :effort :fallback-model
                                                        :add-dir :mcp-config :strict-mcp-config
                                                        :settings :setting-sources :hermetic
                                                        :exclude-dynamic-system-prompt-sections
                                                        :agent :agents :agents-json
                                                        :system-prompt-file :append-system-prompt-file
                                                        :append-subagent-system-prompt :append-subagent-system-prompt-file
                                                        :system-prompt-snapshot :no-session-persistence
                                                        :files :plugin-dirs :plugin-urls :betas
                                                        :debug :debug-filter :debug-file
                                                        :include-partial-messages :include-hook-events :forward-subagent-text
                                                        :restricted :safe-mode :disable-slash-commands
                                                        :dangerously-skip-permissions :allow-dangerously-skip-permissions
                                                        :advisor :autocompact :name :worktree :bare :session-id])
                               (cond-> {} (:resume options)
                                 (assoc :session {:provider :claude :id (:resume options)})))
                     (catch clojure.lang.ExceptionInfo e
                       ;; Launch keys are top-level here; share validation/emission
                       ;; with the print runner without misreporting their path.
                       (throw (ex-info (.getMessage e)
                                       (cond-> (update (ex-data e) :path #(vec (rest %)))
                                         (:keys (ex-data e))
                                         (update :keys #(mapv (fn [key] (if (= key :session) :resume key)) %))) e))))]
    (cond-> ["--print" "--verbose" "--output-format" "stream-json" "--input-format" "stream-json"]
      (contains? options :model) (into ["--model" (:model options)])
      (contains? options :resume) (into ["--resume" (:resume options)])
      true (into shared)
      (:permission-prompts? options) (into ["--permission-prompt-tool" "stdio"]))))

(defn open!
  "Launch an explicit binary/cwd with open stdin. Ready is local process ownership,
  not native handshake, provider readiness or permission delivery. No auto-response.
  :env, :codex-home and :context-dir are owned-stdio launch settings, not CLI options."
  [options]
  (let [args (argv (dissoc options :env :codex-home :context-dir)) controls (control/router) permission-owner (atom nil)
        session-state (atom {:id nil :next-turn 0 :terminal-uuids []})]
    (assoc (stdio/open! (assoc (select-keys options [:binary :cwd :env :codex-home :context-dir]) :argv args)
                        {:transport :claude-duplex :initial-phase :ready
                         :receive! #(control/receive! controls (parse-frame %))
                         :message? #(not= :matched-control (:type %))
                         ;; A root init or result seen while idle still binds/dedupes the next turn.
                         ;; The kind names the one latest frame kept of each.
                         :hold? (fn [frame]
                                  (let [native (:native frame)]
                                    (when (and (= :event (:type frame)) (nil? (get native "parent_tool_use_id")))
                                      (cond (= "result" (get native "type")) :result
                                            (and (= "system" (get native "type")) (= "init" (get native "subtype"))) :init))))
                         ;; Every idle result is remembered for replay de-duplication,
                         ;; though only the latest is held for binding.
                         :on-hold! (fn [kind frame]
                                     (when (= :result kind)
                                       (claude-turn/remember-terminal! {:session-state session-state} (:native frame))))
                         :on-close! #(do (control/close! controls %)
                                         (when-let [tracker @permission-owner] (permission/expire! tracker)))})
           :permission-owner permission-owner
           :controls controls
           :requested-session-id (or (:session-id options) (:resume options))
           :session-state session-state)))

(defn write!
  "Queue one explicit raw JSON object; result means local flush only. This internal
  escape hatch does not await control replies. Managed consumer ownership rejects
  raw writes while a turn is active; typed permission responses are later work."
  [connection envelope]
  (when-not (and (= :claude-duplex (:transport connection))
                 (map? envelope) (data/json-data? envelope))
    (throw (ex-info "Claude connection and JSON object required" {:kind :invalid-input})))
  (let [admit! #(do (control/handover! (:controls connection))
                   (when (:owner @(:consumer connection))
                     (throw (ex-info "Managed turn owns duplex writes" {:kind :busy :reason :turn-active}))))]
    (locking (:lock connection) (admit!))
    (stdio/send! connection envelope admit!)))

(defn snapshot [connection]
  (locking (:lock connection)
    (assoc (stdio/snapshot connection) :controls (control/snapshot (:controls connection)))))
(def close! stdio/close!)
(def next-message! stdio/next-message!)
