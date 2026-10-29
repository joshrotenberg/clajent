(ns clajent.internal.hermetic
  "The :context request option: how much of the machine's ambient context a
  provider turn sees.

  {:mode :ambient} launches the CLI as it would run without clajent. {:mode
  :hermetic} seals ambient configuration with each CLI's own flags, starts the
  child from an environment allowlist, and puts back what sealing removes as an
  explicit layer: :house-rules and :instructions files. validate! checks data
  only; prepare reads the named files; codex-home! and environment! run at
  launch. See docs/CONTEXT-HERMETICITY.md."
  (:require [clojure.java.io :as io]
            [clojure.string :as str])
  (:import (java.nio.file Files LinkOption)
           (java.nio.file.attribute FileAttribute)))

(def context-keys #{:mode :house-rules :instructions :keep :env-passthrough})

(def keep-values
  "What :keep may name: Claude's per-machine prompt sections (:cwd, :git-status)
  and the user's own provider settings (:user-settings)."
  #{:cwd :git-status :user-settings})

(def max-text-bytes
  "Largest combined house rules and instructions, in UTF-8 bytes. Claude gets
  them as one argument, and Linux limits one argument to 128 KiB."
  100000)

(def base-env
  "Variables a hermetic child keeps from the parent environment, with every LC_* variable."
  ["PATH" "HOME" "USER" "SHELL" "LANG" "TERM" "TMPDIR"])

(def credential-env
  "Provider credential variables a hermetic child keeps. CLAUDE_CONFIG_DIR is
  where Claude stores its login."
  {:claude ["ANTHROPIC_API_KEY" "ANTHROPIC_AUTH_TOKEN" "ANTHROPIC_BASE_URL"
            "CLAUDE_CODE_OAUTH_TOKEN" "CLAUDE_CONFIG_DIR"]
   :codex ["OPENAI_API_KEY" "OPENAI_BASE_URL" "CODEX_API_KEY"]})

(def codex-project-docs-off
  "Codex config override that stops it reading AGENTS.md from the project; the
  home AGENTS.md (house rules and instructions) still loads."
  "project_doc_max_bytes=0")

(defn- invalid! [message path & [more]]
  (throw (ex-info message (merge {:kind :invalid-input :path path} more))))

(defn- conflict! [keys message]
  (throw (ex-info message {:kind :unsupported-configuration :path [:provider-options]
                           :keys (vec keys) :reason :conflicting-option})))

(defn- absolute-path! [x path]
  (when-not (and (string? x) (not (str/blank? x)) (not (str/includes? x "\u0000"))
                 (.isAbsolute (io/file x)))
    (invalid! "Expected an absolute file path" path)))

(defn validate!
  "Check a :context value as data; reads no files. Returns context."
  [context]
  (when-not (and (map? context) (not (record? context)))
    (invalid! ":context must be a map" [:context]))
  (when-let [unknown (seq (remove context-keys (keys context)))]
    (invalid! "Unknown :context keys" [:context] {:keys (vec unknown)}))
  (case (:mode context)
    :ambient (when-let [extra (seq (disj (set (keys context)) :mode))]
               (invalid! "Only a :hermetic context takes house rules, instructions, keep or env-passthrough"
                         [:context] {:keys (vec extra)}))
    :hermetic nil
    (invalid! ":context :mode must be :ambient or :hermetic" [:context :mode]))
  (doseq [k [:house-rules :instructions] :when (contains? context k)]
    (let [paths (get context k)]
      (when-not (vector? paths) (invalid! "Expected a vector of absolute file paths" [:context k]))
      (doseq [[i p] (map-indexed vector paths)] (absolute-path! p [:context k i]))))
  (when (contains? context :keep)
    (let [v (:keep context)]
      (when-not (and (or (set? v) (vector? v)) (every? keep-values v))
        (invalid! (str ":keep must be a set of " (str/join ", " (sort keep-values))) [:context :keep]))))
  (when (contains? context :env-passthrough)
    (let [v (:env-passthrough context)]
      (when-not (and (vector? v) (every? #(and (string? %) (re-matches #"[A-Za-z_][A-Za-z0-9_]*" %)) v))
        (invalid! ":env-passthrough must be a vector of environment variable names"
                  [:context :env-passthrough]))))
  context)

(defn env-names
  "Sorted names of the variables in env (the parent environment) a hermetic
  child of provider keeps: base-env, LC_*, the provider's credential-env and
  passthrough."
  [env provider passthrough]
  (let [allowed (into (set base-env) (concat (credential-env provider) passthrough))]
    (vec (sort (filter #(or (allowed %) (str/starts-with? % "LC_")) (keys env))))))

(defn- home-dir [env] (or (not-empty (get env "HOME")) (System/getProperty "user.home")))

(defn codex-source-home
  "The user's Codex home: CODEX_HOME in env, else ~/.codex."
  [env]
  (.getAbsolutePath (if-let [h (not-empty (get env "CODEX_HOME"))]
                      (io/file h)
                      (io/file (home-dir env) ".codex"))))

(defn claude-config-dir
  "The user's Claude config directory: CLAUDE_CONFIG_DIR in env, else ~/.claude."
  [env]
  (.getAbsolutePath (if-let [d (not-empty (get env "CLAUDE_CONFIG_DIR"))]
                      (io/file d)
                      (io/file (home-dir env) ".claude"))))

(def ^:private memory-files ["CLAUDE.md" "CLAUDE.local.md" ".claude/CLAUDE.md" ".claude/rules/**"])

(defn claude-md-excludes
  "claudeMdExcludes for a hermetic Claude turn: globs for every CLAUDE.md,
  CLAUDE.local.md and rules file, and the absolute paths of those in each of
  config-dirs (the user's) and in each of cwds and every directory above it,
  since a glob's ** may not match a directory whose name starts with a dot.
  Pass a directory and its canonical path when they differ."
  [cwds config-dirs]
  (let [dirs (mapcat #(take-while some? (iterate (fn [^java.io.File f] (.getParentFile f)) (io/file %))) cwds)
        under (fn [dir file] (str (str/replace (str dir) #"/$" "") "/" file))]
    (vec (distinct
          (concat (map #(str "**/" %) memory-files)
                  (for [dir config-dirs file ["CLAUDE.md" "rules/**"]] (under dir file))
                  (for [dir dirs file memory-files] (under dir file)))))))

(defn- with-canonical [path]
  (distinct [path (try (.getCanonicalPath (io/file path)) (catch Exception _ path))]))

(defn- read-layer [paths kind label]
  (vec (map-indexed
        (fn [i path]
          (let [f (io/file path)]
            (when-not (.isFile f)
              (invalid! (str "Context file is not a readable file: " path) [:context kind i]))
            {:path path :bytes (.length f) :label label :text (slurp f :encoding "UTF-8")}))
        paths)))

(defn- layer-text [files]
  (str/join "\n\n" (for [{:keys [path label text]} files]
                     (str "Contents of " path " (" label "):\n\n" (str/trim text)))))

(defn prepare
  "What a launch needs for request's :context (:provider, :cwd, :context), or
  nil when it has none. env is the parent environment. Reads the house rules and
  instruction files. For :hermetic, returns {:report :keep :text :env
  :claude-md-excludes :codex-home}; :report is the result's :context."
  [request env]
  (when-let [context (:context request)]
    (validate! context)
    (if (= :ambient (:mode context))
      {:report {:mode :ambient}}
      (let [provider (:provider request)
            house (read-layer (:house-rules context []) :house-rules "house rules")
            instructions (read-layer (:instructions context []) :instructions "instructions")
            text (layer-text (concat house instructions))
            kept (set (:keep context))
            names (env-names env provider (:env-passthrough context))]
        (when (> (alength (.getBytes ^String text "UTF-8")) max-text-bytes)
          (invalid! (str "House rules and instructions exceed " max-text-bytes " bytes") [:context]))
        {:keep kept :text text :env names
         :claude-md-excludes (claude-md-excludes (with-canonical (:cwd request))
                                                 (with-canonical (claude-config-dir env)))
         :codex-home {:source (codex-source-home env)
                      :links (cond-> ["auth.json" "sessions"] (kept :user-settings) (conj "config.toml"))
                      :agents-md text}
         :report {:mode :hermetic
                  :house-rules (mapv #(select-keys % [:path :bytes]) house)
                  :instructions (mapv #(select-keys % [:path :bytes]) instructions)
                  :keep kept
                  :env names}}))))

(defn claude-options
  "Claude provider options sealed for prepared: no setting sources (only
  \"user\" with :keep :user-settings), strict MCP config (not with
  :user-settings), dynamic prompt sections moved out of the system prompt
  (unless :keep has :cwd or :git-status), --settings with auto-memory off and
  claudeMdExcludes, and the house rules and instructions appended to the system
  prompt. Settings must be a map so turn hooks and these keys can share them."
  [options {kept :keep :keys [text claude-md-excludes]}]
  (let [user? (contains? kept :user-settings)
        settings (:settings options)]
    (doseq [k [:setting-sources :hermetic] :when (contains? options k)]
      (conflict! [:context k] (str "A hermetic :context sets setting sources; remove " k)))
    (when (and (some? settings) (not (map? settings)))
      (throw (ex-info "A hermetic :context needs Claude :settings as a map, not a file path or JSON text"
                      {:kind :unsupported-configuration :path [:provider-options :settings]})))
    (when (and (not user?) (false? (:strict-mcp-config options)))
      (conflict! [:context :strict-mcp-config] "A hermetic :context uses strict MCP config"))
    (when (and (seq text) (contains? options :append-system-prompt-file))
      (conflict! [:context :append-system-prompt-file]
                 "Pass the file in :context :instructions instead of :append-system-prompt-file"))
    (cond-> (assoc options
                   :setting-sources (if user? ["user"] [])
                   :settings (assoc (or settings {})
                                    "autoMemoryEnabled" false
                                    "claudeMdExcludes" (into (vec (get settings "claudeMdExcludes"))
                                                             claude-md-excludes)))
      (not user?) (assoc :strict-mcp-config true)
      (not (or (kept :cwd) (kept :git-status) (some #(contains? options %)
                                                    [:system-prompt :system-prompt-file
                                                     :exclude-dynamic-system-prompt-sections])))
      (assoc :exclude-dynamic-system-prompt-sections true)
      (seq text) (assoc :append-system-prompt (str/join "\n\n" (remove str/blank? [(:append-system-prompt options) text]))))))

(defn codex-options
  "Codex exec provider options sealed for prepared: --ignore-rules, project
  AGENTS.md discovery off, and --ignore-user-config unless :keep has
  :user-settings. The generated home (codex-home!) does the rest."
  [options {kept :keep}]
  (when (contains? options :profile)
    (conflict! [:context :profile] "A hermetic :context does not load Codex profiles"))
  (cond-> (-> options
              (assoc :ignore-rules true)
              (update :config-overrides (fnil conj []) codex-project-docs-off))
    (not (contains? kept :user-settings)) (assoc :ignore-user-config true)))

(defn provider-options
  "options sealed for provider when prepared is hermetic, else options."
  [provider options prepared]
  (if-not (:env prepared)
    options
    (case provider
      :claude (claude-options options prepared)
      :codex (codex-options options prepared))))

(defn delete-tree!
  "Delete file and, for a directory that is not a link, everything under it.
  Links are deleted, never followed."
  [^java.io.File file]
  (when (Files/isDirectory (.toPath file) (into-array LinkOption [LinkOption/NOFOLLOW_LINKS]))
    (doseq [child (or (.listFiles file) [])] (delete-tree! child)))
  (Files/deleteIfExists (.toPath file)))

(defn codex-home!
  "Create a Codex home for spec (prepare's :codex-home) in the temp directory:
  links to the user's auth.json and sessions/ (created when missing, so
  transcripts land where recall reads them), config.toml when linked, and an
  AGENTS.md with the house rules and instructions. Returns its absolute path."
  [{:keys [source links agents-md]}]
  (let [dir (Files/createTempDirectory "clajent-codex-home-" (make-array FileAttribute 0))]
    (try
      (doseq [name links
              :let [target (io/file source name)]]
        (when (= "sessions" name) (.mkdirs target))
        (when (.exists target)
          (Files/createSymbolicLink (.resolve dir ^String name) (.toPath target) (make-array FileAttribute 0))))
      (when-not (str/blank? agents-md)
        (spit (.toFile (.resolve dir "AGENTS.md")) (str agents-md "\n") :encoding "UTF-8"))
      (str (.toAbsolutePath dir))
      (catch Throwable t
        (delete-tree! (.toFile dir))
        (throw t)))))

(defn child-env
  "The environment for a hermetic child: names copied from env, and CODEX_HOME
  when home is given."
  [env names home]
  (cond-> (into {} (keep (fn [n] (when-let [v (get env n)] [n v]))) names)
    home (assoc "CODEX_HOME" home)))

(defn environment!
  "Replace builder's environment with child-env from the parent environment."
  [^ProcessBuilder builder names home]
  (let [env (.environment builder)
        values (child-env (System/getenv) names home)]
    (.clear env)
    (doseq [[k v] values] (.put env k v))
    builder))
