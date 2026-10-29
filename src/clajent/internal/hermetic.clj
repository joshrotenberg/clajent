(ns clajent.internal.hermetic
  "The :context request option: how much of the machine's ambient context a
  provider turn sees.

  {:mode :ambient} launches the CLI as it would run without clajent. {:mode
  :hermetic} seals ambient configuration with each CLI's own flags, starts the
  child from an environment allowlist, and puts back what sealing removes as an
  explicit layer: :house-rules and :instructions files, with the files they
  import. validate! checks data only; prepare reads the named files;
  codex-home!, prompt-dir! and environment! run at launch. See
  docs/CONTEXT-HERMETICITY.md."
  (:require [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import (java.nio ByteBuffer)
           (java.nio.channels FileChannel)
           (java.nio.file CopyOption Files LinkOption OpenOption StandardCopyOption StandardOpenOption)
           (java.nio.file.attribute FileAttribute)))

(def context-keys #{:mode :house-rules :instructions :keep :env-passthrough})

(def keep-values
  "What :keep may name: Claude's per-machine prompt sections (:cwd, :git-status)
  and the user's own provider settings (:user-settings)."
  #{:cwd :git-status :user-settings})

(def max-text-bytes
  "Largest combined house rules and instructions, with the files they import, in
  UTF-8 bytes. They are read into memory and given to every turn."
  1000000)

(def base-env
  "Variables a hermetic child keeps from the parent environment, with every LC_*
  variable: who the user is, the locale, and how the network is reached
  (proxies, trusted certificates, the SSH agent). None of them carries
  instructions."
  ["PATH" "HOME" "USER" "LOGNAME" "SHELL" "LANG" "TERM" "TMPDIR"
   "HTTPS_PROXY" "HTTP_PROXY" "NO_PROXY" "ALL_PROXY" "https_proxy" "http_proxy" "no_proxy" "all_proxy"
   "NODE_EXTRA_CA_CERTS" "SSL_CERT_FILE" "SSL_CERT_DIR" "SSH_AUTH_SOCK"])

(def opt-out-env
  "The user's telemetry, error reporting and nonessential traffic opt-outs,
  which a hermetic child keeps. They restrict what the CLI sends and carry no
  instructions."
  ["DO_NOT_TRACK" "DISABLE_TELEMETRY" "DISABLE_ERROR_REPORTING" "CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC"])

(def credential-env
  "Provider credential and connection variables a hermetic child keeps.
  CLAUDE_CONFIG_DIR is where Claude stores its login."
  {:claude ["ANTHROPIC_API_KEY" "ANTHROPIC_AUTH_TOKEN" "ANTHROPIC_BASE_URL"
            "CLAUDE_CODE_OAUTH_TOKEN" "CLAUDE_CONFIG_DIR"]
   :codex ["OPENAI_API_KEY" "OPENAI_BASE_URL" "CODEX_API_KEY" "CODEX_CA_CERTIFICATE"]})

(def cloud-env
  "Claude's Bedrock and Vertex variables, kept only when the parent environment
  selects that cloud: [selector names name-prefixes]."
  [["CLAUDE_CODE_USE_BEDROCK"
    ["CLAUDE_CODE_USE_BEDROCK" "ANTHROPIC_BEDROCK_BASE_URL" "CLAUDE_CODE_SKIP_BEDROCK_AUTH"]
    ["AWS_"]]
   ["CLAUDE_CODE_USE_VERTEX"
    ["CLAUDE_CODE_USE_VERTEX" "ANTHROPIC_VERTEX_PROJECT_ID" "ANTHROPIC_VERTEX_BASE_URL" "CLOUD_ML_REGION"
     "CLAUDE_CODE_SKIP_VERTEX_AUTH" "GOOGLE_APPLICATION_CREDENTIALS" "GOOGLE_CLOUD_PROJECT"]
    ["VERTEX_REGION_" "CLOUDSDK_"]]])

(def codex-project-docs-off
  "Codex config override that stops it reading AGENTS.md from the project; the
  home AGENTS.md (house rules and instructions) still loads."
  "project_doc_max_bytes=0")

(def context-prompt-placeholder
  "Stands for the file holding a hermetic Claude turn's appended system prompt
  until launch creates it."
  "{clajent:context-prompt}")

(def import-depth "How many hops of @path imports Claude follows, and so prepare." 5)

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
  child of provider keeps: base-env, LC_*, opt-out-env, the provider's
  credential-env, the cloud-env of a cloud env selects (Claude), and
  passthrough."
  [env provider passthrough]
  (let [clouds (when (= :claude provider) (filter #(not-empty (get env (first %))) cloud-env))
        allowed (into (set base-env) (concat opt-out-env (credential-env provider) passthrough (mapcat second clouds)))
        prefixes (into ["LC_"] (mapcat #(nth % 2)) clouds)]
    (vec (sort (filter (fn [k] (or (allowed k) (some #(str/starts-with? k %) prefixes))) (keys env))))))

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

(defn- canonical [f] (try (.getCanonicalPath (io/file f)) (catch Exception _ (str f))))

(defn- with-canonical [path] (distinct [path (canonical path)]))

(defn- without-code
  "Markdown text without fenced code blocks and inline code, where Claude does
  not resolve @path imports."
  [text]
  (-> text
      (str/replace #"(?ms)^\s*(```|~~~).*?^\s*\1[^\n]*$" "")
      (str/replace #"`[^`\n]*`" "")))

(defn import-paths
  "The @path imports in Markdown text, outside code, as written."
  [text]
  (mapv second (re-seq #"(?:^|\s)@(\S+)" (without-code text))))

(defn import-file
  "The file an @path import names, for a file in dir: ~/ is under home, and a
  relative path is relative to dir."
  [dir path home]
  (cond (str/starts-with? path "~/") (io/file home (subs path 2))
        (.isAbsolute (io/file path)) (io/file path)
        :else (io/file dir path)))

(defn within?
  "Whether the canonical path is one of roots (canonical directories) or under one."
  [roots path]
  (boolean (some #(or (= path %) (str/starts-with? path (str (str/replace % #"/$" "") "/"))) roots)))

(defn- read-bounded
  "f's bytes, reading at most one more than remaining; throws :invalid-input
  when it holds more than remaining."
  ^bytes [^java.io.File f remaining]
  (let [bytes (with-open [in (io/input-stream f)] (.readNBytes ^java.io.InputStream in (int (inc remaining))))]
    (when (> (alength bytes) remaining)
      (invalid! (str "House rules and instructions exceed " max-text-bytes " bytes") [:context]))
    bytes))

(defn- read-layers
  "The house rules and instruction files in context, in order, each followed by
  the files it imports (Claude's @path syntax outside code, at most
  import-depth hops), with :kind, :path, :bytes, :text and, for an import,
  :imported-by. An import of a file already given or imported is skipped, as is
  one that names no file. Instruction files come from the project, so their
  imports must be inside cwd or the directory of an instruction file (by
  canonical path); others are skipped. House rules may import any file.
  Reading stops with :invalid-input once the files hold more than
  max-text-bytes."
  [context home cwd]
  (let [listed (vec (for [k [:house-rules :instructions] path (get context k [])] {:kind k :path path}))
        _ (doseq [k [:house-rules :instructions] [i path] (map-indexed vector (get context k []))]
            (when-not (.isFile (io/file path))
              (invalid! (str "Context file is not a readable file: " path) [:context k i])))
        project (set (map canonical (cons cwd (map #(.getParentFile (io/file %)) (:instructions context)))))
        seen (atom (set (map (comp canonical :path) listed)))
        total (atom 0)
        add (fn add [acc {:keys [kind path] :as entry} depth]
              (let [f (io/file path)
                    bytes (read-bounded f (- max-text-bytes @total))
                    text (String. bytes "UTF-8")]
                (swap! total + (alength bytes))
                (reduce (fn [acc ^java.io.File imported]
                          (let [c (canonical imported)]
                            (if (or (>= depth import-depth) (not (.isFile imported)) (@seen c)
                                    (and (= :instructions kind) (not (within? project c))))
                              acc
                              (do (swap! seen conj c)
                                  (add acc {:kind kind :imported-by path
                                            :path (str (.normalize (.toAbsolutePath (.toPath imported))))}
                                       (inc depth))))))
                        (conj acc (assoc entry :bytes (alength bytes) :text text))
                        (map #(import-file (.getParentFile f) % home) (import-paths text)))))]
    (reduce #(add %1 %2 0) [] listed)))

(def ^:private labels {:house-rules "house rules" :instructions "instructions"})

(defn- layer-text [files]
  (str/join "\n\n" (for [{:keys [kind path imported-by text]} files]
                     (str "Contents of " path " (" (labels kind)
                          (when imported-by (str ", imported by " imported-by)) "):\n\n"
                          (str/trim text)))))

(def kept-permissions
  "The permission rule lists a hermetic Claude turn keeps from the project's and
  local settings: deny, and ask, which print mode treats as a denial and which
  takes precedence over allow rules."
  ["deny" "ask"])

(defn- project-permissions
  "The kept-permissions rules from the project's and local Claude settings in
  cwd, which a hermetic turn does not load, as {list [rule]}. Restrictions
  carry no context, so they are kept. A file that does not parse is skipped, as
  Claude skips it."
  [cwd]
  (let [permissions (for [n ["settings.json" "settings.local.json"]
                          :let [f (io/file cwd ".claude" n)
                                settings (when (.isFile f) (try (json/read-str (slurp f)) (catch Exception _ nil)))
                                p (when (map? settings) (get settings "permissions"))]
                          :when (map? p)]
                      p)]
    (into {} (for [k kept-permissions
                   :let [rules (vec (distinct (for [p permissions
                                                    :let [rs (get p k)]
                                                    :when (sequential? rs)
                                                    rule rs
                                                    :when (string? rule)]
                                                rule)))]
                   :when (seq rules)]
               [k rules]))))

(defn prepare
  "What a launch needs for request's :context (:provider, :cwd, :context), or
  nil when it has none. env is the parent environment. Reads the house rules and
  instruction files and the files they import, and for Claude the project's
  permission rules. For :hermetic, returns {:report :keep :text :env
  :codex-home}, and for Claude :claude-md-excludes and :permissions; :report is
  the result's :context."
  [request env]
  (when-let [context (:context request)]
    (validate! context)
    (if (= :ambient (:mode context))
      {:report {:mode :ambient}}
      (let [provider (:provider request)
            files (read-layers context (home-dir env) (:cwd request))
            text (layer-text files)
            kept (set (:keep context))
            names (env-names env provider (:env-passthrough context))
            report (fn [kind] (mapv #(select-keys % [:path :bytes :imported-by]) (filter #(= kind (:kind %)) files)))]
        (cond-> {:keep kept :text text :env names
                 ;; rules/ holds the user's execpolicy rules, which restrict
                 ;; commands and carry no instructions.
                 :codex-home {:source (codex-source-home env)
                              :links (cond-> ["auth.json" "sessions" "rules"] (kept :user-settings) (conj "config.toml"))
                              :agents-md text}
                 :report {:mode :hermetic
                          :house-rules (report :house-rules)
                          :instructions (report :instructions)
                          :keep kept
                          :env names}}
          (= :claude provider)
          (assoc :claude-md-excludes (claude-md-excludes (with-canonical (:cwd request))
                                                         (with-canonical (claude-config-dir env)))
                 :permissions (project-permissions (:cwd request))))))))

(defn claude-prompt
  "What a hermetic Claude turn appends to its system prompt, from a file: the
  request's :append-system-prompt, then the house rules and instructions. nil
  without house rules or instructions."
  [options {:keys [text]}]
  (when-not (str/blank? text)
    (str/join "\n\n" (remove str/blank? [(:append-system-prompt options) text]))))

(defn claude-options
  "Claude provider options sealed for prepared: no setting sources (only
  \"user\" with :keep :user-settings), strict MCP config (not with
  :user-settings), dynamic prompt sections moved out of the system prompt
  (unless :keep has :cwd or :git-status), and --settings with auto-memory off,
  claudeMdExcludes and the project's permissions.deny and permissions.ask
  rules. With house rules or instructions, claude-prompt goes to
  --append-system-prompt-file prompt-file in place of :append-system-prompt.
  Settings must be a map so turn hooks and these keys can share them."
  [options {kept :keep :keys [claude-md-excludes] project-rules :permissions :as prepared} prompt-file]
  (let [user? (contains? kept :user-settings)
        settings (:settings options)
        permissions (get settings "permissions")
        prompt (claude-prompt options prepared)]
    (doseq [k [:setting-sources :hermetic] :when (contains? options k)]
      (conflict! [:context k] (str "A hermetic :context sets setting sources; remove " k)))
    (when (and (some? settings) (not (map? settings)))
      (throw (ex-info "A hermetic :context needs Claude :settings as a map, not a file path or JSON text"
                      {:kind :unsupported-configuration :path [:provider-options :settings]})))
    (when (and (not user?) (false? (:strict-mcp-config options)))
      (conflict! [:context :strict-mcp-config] "A hermetic :context uses strict MCP config"))
    (when (and prompt (contains? options :append-system-prompt-file))
      (conflict! [:context :append-system-prompt-file]
                 "Pass the file in :context :instructions instead of :append-system-prompt-file"))
    (when (and (false? (:exclude-dynamic-system-prompt-sections options))
               (not (or (kept :cwd) (kept :git-status)))
               (not-any? #(contains? options %) [:system-prompt :system-prompt-file]))
      (conflict! [:context :exclude-dynamic-system-prompt-sections]
                 "A hermetic :context moves the per-machine prompt sections; :keep :cwd or :git-status keeps them"))
    (cond-> (assoc options
                   :setting-sources (if user? ["user"] [])
                   :settings (cond-> (assoc (or settings {})
                                            "autoMemoryEnabled" false
                                            "claudeMdExcludes" (into (vec (get settings "claudeMdExcludes"))
                                                                     claude-md-excludes))
                               (seq project-rules)
                               (assoc "permissions"
                                      (reduce-kv (fn [p k rules]
                                                   (assoc p k (vec (distinct (concat (let [r (get p k)]
                                                                                       (when (sequential? r) r))
                                                                                     rules)))))
                                                 (if (map? permissions) permissions {})
                                                 project-rules))))
      (not user?) (assoc :strict-mcp-config true)
      (not (or (kept :cwd) (kept :git-status) (some #(contains? options %)
                                                    [:system-prompt :system-prompt-file
                                                     :exclude-dynamic-system-prompt-sections])))
      (assoc :exclude-dynamic-system-prompt-sections true)
      prompt (-> (dissoc :append-system-prompt) (assoc :append-system-prompt-file prompt-file)))))

(defn codex-options
  "Codex exec provider options sealed for prepared: project AGENTS.md discovery
  off. The generated home (codex-home!) does the rest: it holds no config.toml
  (unless :keep has :user-settings) or skills, and links the user's execpolicy
  rules, so --ignore-user-config and --ignore-rules are not given; the first
  would also skip the home AGENTS.md, and the second the user's and project's
  execpolicy rules. A caller's :ignore-user-config is refused for the same
  reason, and :worktree because Codex keeps managed worktrees in CODEX_HOME,
  which is deleted after the turn."
  [options _prepared]
  (when (contains? options :profile)
    (conflict! [:context :profile] "A hermetic :context does not load Codex profiles"))
  (when (:ignore-user-config options)
    (conflict! [:context :ignore-user-config]
               "Codex does not load the generated home's AGENTS.md with ignore-user-config, so the house rules and instructions would not reach the turn"))
  (when (:worktree options)
    (conflict! [:context :worktree]
               "Codex keeps managed worktrees in CODEX_HOME, and a hermetic turn's generated home is deleted after the turn"))
  (update options :config-overrides (fnil conj []) codex-project-docs-off))

(defn provider-options
  "options sealed for provider when prepared is hermetic, else options.
  prompt-file names Claude's appended system prompt file."
  [provider options prepared prompt-file]
  (if-not (:env prepared)
    options
    (case provider
      :claude (claude-options options prepared prompt-file)
      :codex (codex-options options prepared))))

(defn session-launch
  "How an owned session opens for prepared (hermetic) with the opening request's
  provider options: {:options :env}, plus :prompt (the text of the prompt file,
  named context-prompt-placeholder in :options) for Claude, and :argv (extra
  app-server arguments) and :codex-home for Codex. A Codex thread config cannot
  set project_doc_max_bytes."
  [provider options prepared]
  (case provider
    :claude (let [prompt (claude-prompt options prepared)]
              (cond-> {:options (claude-options options prepared context-prompt-placeholder)
                       :env (:env prepared)}
                prompt (assoc :prompt prompt)))
    :codex (do (when (contains? (:config options) "project_doc_max_bytes")
                 (conflict! [:context :config] "A hermetic :context sets project_doc_max_bytes"))
               {:options options :env (:env prepared) :codex-home (:codex-home prepared)
                :argv ["-c" codex-project-docs-off]})))

(defn delete-tree!
  "Delete file and, for a directory that is not a link, everything under it.
  Links are deleted, never followed."
  [^java.io.File file]
  (when (Files/isDirectory (.toPath file) (into-array LinkOption [LinkOption/NOFOLLOW_LINKS]))
    (doseq [child (or (.listFiles file) [])] (delete-tree! child)))
  (Files/deleteIfExists (.toPath file)))

(def prompt-file-name "context-prompt.md")

(defn prompt-dir!
  "A new private temporary directory holding text as prompt-file-name, for a
  Claude session's --append-system-prompt-file. Returns the directory's path."
  [text]
  (let [dir (Files/createTempDirectory "clajent-context-" (make-array FileAttribute 0))]
    (try
      (spit (.toFile (.resolve dir ^String prompt-file-name)) text :encoding "UTF-8")
      (str (.toAbsolutePath dir))
      (catch Throwable t
        (delete-tree! (.toFile dir))
        (throw t)))))

(defn codex-home!
  "Create a Codex home for spec (prepare's :codex-home) in the temp directory:
  links to the user's auth.json and sessions/ (created when missing, so
  transcripts land where recall reads them), rules/ and config.toml when they
  exist and are linked, and an AGENTS.md with the house rules and instructions.
  Returns its absolute path."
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

(defn restore-auth!
  "When auth.json in home is no longer the link codex-home! made but a file (Codex
  replaced the link, as a token refresh written by rename would) that is newer
  than source's auth.json, copy it over source's auth.json atomically, so the
  rotated token is not lost. The copy keeps the home file's modification time,
  so the next cleanup compares against when its token was written, not when it
  was copied: of two turns' replaced files, the newer token wins in either
  order. Returns true when it copied."
  [home source]
  (let [nofollow (into-array LinkOption [LinkOption/NOFOLLOW_LINKS])
        file (.toPath (io/file home "auth.json"))
        target (io/file source "auth.json")]
    (boolean
     (when (and (Files/isRegularFile file nofollow)
                (.isFile target)
                (> (.toMillis (Files/getLastModifiedTime file nofollow)) (.lastModified target)))
       ;; The temporary file is private (0600) and beside the real target, so the
       ;; rename is atomic and keeps the permissions.
       (let [real (.toRealPath (.toPath target) (make-array LinkOption 0))
             written (Files/getLastModifiedTime file nofollow)
             tmp (Files/createTempFile (.getParent real) ".auth.json." ".tmp" (make-array FileAttribute 0))]
         (try
           (with-open [channel (FileChannel/open tmp (into-array OpenOption [StandardOpenOption/WRITE]))]
             (let [buffer (ByteBuffer/wrap (Files/readAllBytes file))]
               (while (.hasRemaining buffer) (.write channel buffer)))
             ;; On disk before the rename, so a crash cannot leave an empty auth.json.
             (.force channel true))
           (Files/setLastModifiedTime tmp written)
           (Files/move tmp real (into-array CopyOption [StandardCopyOption/ATOMIC_MOVE]))
           true
           (finally (Files/deleteIfExists tmp))))))))

(defn release-codex-home!
  "restore-auth! for home, then delete home without following links. Returns
  true when auth.json was copied back. A failed restore keeps home, which holds
  the only copy of the token, and throws ex-info with :codex-home naming it."
  [home source]
  (let [restored? (try (restore-auth! home source)
                       (catch Throwable t
                         (throw (ex-info (str "Codex replaced the linked auth.json and copying it back failed; "
                                              home " keeps the replaced file")
                                         {:kind :codex-auth-kept :codex-home home}
                                         t))))]
    (delete-tree! (io/file home))
    restored?))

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
