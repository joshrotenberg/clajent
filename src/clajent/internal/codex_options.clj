(ns clajent.internal.codex-options
  "Typed exec-family options with explicit fresh/resume capability checks."
  (:require [clojure.data.json :as json]
            [clajent.internal.codex-budget :as budget]
            [clajent.internal.codex-config :as config]
            [clajent.internal.codex-id :as codex-id]
            [clojure.set :as set]
            [clojure.string :as str]))

(def ^:private parent-descriptors
  [[:profile "--profile" :profile-name]
   [:oss "--oss" :boolean]
   [:local-provider "--local-provider" :string]
   [:add-dirs "--add-dir" :directories]
   [:color "--color" #{"always" "never" "auto"}]
   [:approve-for-me "--approve-for-me" :boolean]])

(def ^:private shared-descriptors
  [[:sandbox nil #{"read-only" "workspace-write" "danger-full-access"} "sandbox_mode"]
   [:approval-policy nil #{"on-request" "never"} "approval_policy"]
   [:reasoning-effort nil :config-string "model_reasoning_effort"]
   [:reasoning-summary nil #{"auto" "concise" "detailed" "none"} "model_reasoning_summary"]
   [:verbosity nil #{"low" "medium" "high"} "model_verbosity"]
   [:web-search nil #{"disabled" "cached" "indexed" "live"} "web_search"]
   [:rollout-budget nil :rollout-budget]
   [:config-overrides nil :overrides]
   [:fork-from nil :exact-session]
   [:images "--image" :paths]
   [:enabled-features "--enable" :features]
   [:disabled-features "--disable" :features]
   [:strict-config "--strict-config" :boolean]
   [:skip-git-repo-check "--skip-git-repo-check" :boolean]
   [:ephemeral "--ephemeral" :boolean]
   [:ignore-user-config "--ignore-user-config" :boolean]
   [:ignore-rules "--ignore-rules" :boolean]
   [:worktree "--worktree" :boolean]
   [:thread-source "--thread-source" :string]
   [:cyber-access-program "--cyber-access-program" #{"standard" "daybreak_blue" "daybreak_red"}]
   [:dangerously-bypass-approvals-and-sandbox "--dangerously-bypass-approvals-and-sandbox" :boolean]
   [:dangerously-bypass-hook-trust "--dangerously-bypass-hook-trust" :boolean]
   [:full-auto nil :boolean]
   [:json nil :required-true]
   [:prompt-via-stdin nil :required-true]])

(def ^:private descriptors (into parent-descriptors shared-descriptors))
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

(defn- string! [key value]
  (when-not (and (string? value) (not (str/blank? value))
                 (not (str/includes? value "\u0000")))
    (invalid! key "Expected a nonblank string without NUL characters")))

(defn- config-string! [key value]
  (string! key value)
  ;; TOML strings contain Unicode scalar values, never isolated UTF-16 surrogates.
  (loop [remaining (seq value)]
    (when-let [ch (first remaining)]
      (let [unit (int ch)]
        (cond
          (<= 0xD800 unit 0xDBFF)
          (if (and (next remaining) (<= 0xDC00 (int (second remaining)) 0xDFFF))
            (recur (nnext remaining))
            (invalid! key "Configuration strings must contain valid Unicode"))
          (<= 0xDC00 unit 0xDFFF)
          (invalid! key "Configuration strings must contain valid Unicode")
          :else (recur (next remaining)))))))

(defn- validate-type! [key value type]
  (if (set? type)
    (do (when-not (string? value) (invalid! key "Native enum options must be strings"))
        (when-not (contains? type value)
          (unsupported! key "Unsupported native option value"
                        {:value value :allowed (vec (sort type))})))
    (case type
      :string (string! key value)
      :config-string (config-string! key value)
      :rollout-budget (budget/validate value)
      :exact-session
      (when-not (codex-id/uuid-string? value)
        (throw (ex-info "Codex fork requires an exact hyphenated UUID string"
                        {:kind :invalid-input :path [:provider-options key]
                         :reason :exact-session-required})))
      :overrides
      (do (when-not (vector? value) (invalid! key "Expected an ordered vector of config override strings"))
          (doseq [entry value] (config-string! key entry)))
      :profile-name
      (when-not (and (string? value) (re-matches #"[A-Za-z0-9_-]+" value))
        (invalid! key "Expected a plain profile name containing ASCII letters, digits, underscores or hyphens"))
      (:boolean :required-true)
      (do (when-not (boolean? value) (invalid! key "Expected a boolean"))
          (when (and (= type :required-true) (not value))
            (unsupported! key "The exec runner requires this transport setting to be true" {})))
      (:paths :directories :features)
      (do (when-not (vector? value) (invalid! key "Expected a vector of strings"))
          (doseq [entry value]
            (string! key entry)
            (when (and (= type :paths) (str/includes? entry ","))
              (invalid! key "Image paths cannot contain commas: the native CLI splits them into separate images"))
            (when (and (= type :features)
                       (not (re-matches #"[A-Za-z_][A-Za-z0-9_-]*" entry)))
              (invalid! key "Expected a bare feature name containing letters, digits, underscores or hyphens")))))))

(defn validate
  "Validate exec-family settings and request-level capabilities before launch."
  [options request]
  (when-let [unknown (seq (remove option-keys (keys options)))]
    (unsupported! nil "Unknown or unsupported Codex options" {:keys (vec unknown)}))
  (doseq [[key _ type] descriptors :when (contains? options key)]
    (validate-type! key (get options key) type))
  (when (and (contains? options :fork-from) (:session request))
    (conflict! [:fork-from :session] "Fork selection and exact continuation are mutually exclusive"))
  (when (contains? options :rollout-budget)
    (doseq [key [:enabled-features :disabled-features]
            :when (some #{"rollout_budget"} (get options key))]
      (conflict! [:rollout-budget key]
                 "A rollout-budget feature toggle can replace the typed budget configuration")))
  (doseq [key [:full-auto :approve-for-me] :when (get options key)]
    (when (and (contains? options :sandbox) (not= "workspace-write" (:sandbox options)))
      (conflict! [key :sandbox] "This option requires workspace-write sandboxing"))
    (when (:dangerously-bypass-approvals-and-sandbox options)
      (conflict! [key :dangerously-bypass-approvals-and-sandbox]
                 "This option conflicts with bypassing approvals and sandboxing")))
  (when (and (:approve-for-me options) (contains? options :approval-policy)
             (not= "on-request" (:approval-policy options)))
    (conflict! [:approve-for-me :approval-policy]
               "Automatic approval review requires the on-request approval policy"))
  (when (and (contains? options :local-provider) (not (true? (:oss options))))
    (conflict! [:local-provider :oss]
               "Codex ignores local-provider unless oss is true"))
  (when (and (contains? options :profile) (:ignore-user-config options))
    (conflict! [:profile :ignore-user-config]
               "Ignoring user configuration also ignores the selected profile"))
  (when (seq (set/intersection (set (:enabled-features options))
                               (set (:disabled-features options))))
    (conflict! [:enabled-features :disabled-features]
               "A feature cannot be both enabled and disabled"))
  (when (:worktree options)
    (when (:session request)
      (unsupported! :worktree "Codex exec resume cannot create a worktree" {:capability :fresh-only}))
    (doseq [key [:ephemeral :ignore-user-config] :when (get options key)]
      (conflict! [:worktree key] "Codex worktrees require persisted sessions and user configuration"))
    (when (some #{"worktrees"} (:disabled-features options))
      (conflict! [:worktree :disabled-features] "The worktrees feature cannot be disabled when requesting a worktree")))
  (when (and (:session request) (contains? options :thread-source))
    (unsupported! :thread-source "Codex resume preserves the existing thread source and ignores this option"
                  {:capability :fresh-only}))
  (when (:dangerously-bypass-approvals-and-sandbox options)
    (when (and (contains? options :sandbox)
               (not= "danger-full-access" (:sandbox options)))
      (conflict! [:dangerously-bypass-approvals-and-sandbox :sandbox]
                 "Bypassing the sandbox conflicts with a restricted sandbox policy"))
    (when (and (contains? options :approval-policy)
               (not= "never" (:approval-policy options)))
      (conflict! [:dangerously-bypass-approvals-and-sandbox :approval-policy]
                 "Bypassing approvals conflicts with an approval policy that can prompt")))
  (config/validate options))

(defn- value-args [flag value]
  (if (str/starts-with? value "-") [(str flag "=" value)] [flag value]))

(defn- config-string [value]
  ;; For string values only: TOML basic strings share these JSON escapes, but
  ;; do not accept escaped slashes or UTF-16 surrogate escapes. DEL must escape.
  (str/replace (json/write-str value :escape-slash false :escape-unicode false)
               "\u007f" "\\u007f"))

(defn- encode-argv [descriptors options]
  (into []
        (mapcat (fn [[key flag type config-key]]
                  (when (contains? options key)
                    (let [value (get options key)]
                      (cond
                        config-key
                        ["-c" (str config-key "=" (config-string value))]
                        (= type :rollout-budget) ["-c" (budget/config-override value)]
                        (= type :overrides) (config/argv value)
                        :else
                        (when flag
                          (case type
                            :boolean (when value [flag])
                            (:paths :directories :features) (mapcat #(value-args flag %) value)
                            (value-args flag value)))))))
                descriptors)))

(defn parent-argv
  "Options owned by exec's parent parser; place before the resume subcommand."
  [options request]
  (validate options request)
  (encode-argv parent-descriptors options))

(defn argv
  "Shared additions for fresh and resumed exec. The runner owns JSONL output,
  final-message/schema artifacts, session selection, and text stdin."
  [options request]
  (validate options request)
  (encode-argv shared-descriptors
               (cond-> options (:full-auto options) (assoc :sandbox "workspace-write"))))
