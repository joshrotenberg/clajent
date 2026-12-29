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
  (proxies, trusted certificates). None of them carries instructions. The SSH
  agent (SSH_AUTH_SOCK) is a credential, so it needs :env-passthrough."
  ["PATH" "HOME" "USER" "LOGNAME" "SHELL" "LANG" "TERM" "TMPDIR"
   "HTTPS_PROXY" "HTTP_PROXY" "NO_PROXY" "ALL_PROXY" "https_proxy" "http_proxy" "no_proxy" "all_proxy"
   "NODE_EXTRA_CA_CERTS" "SSL_CERT_FILE" "SSL_CERT_DIR"])

(def opt-out-env
  "The user's telemetry, error reporting, update and nonessential traffic
  opt-outs, which a hermetic child keeps, from the environment or the Claude
  settings it does not load. They restrict what the CLI sends and carry no
  instructions."
  ["DO_NOT_TRACK" "DISABLE_TELEMETRY" "DISABLE_ERROR_REPORTING" "DISABLE_AUTOUPDATER"
   "DISABLE_NON_ESSENTIAL_MODEL_CALLS" "CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC"])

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

(def routing-env
  "Claude settings env that says where requests go, which a hermetic turn keeps
  from the user's settings: the gateway, and the cloud with its region, project
  and profile. Credentials are not kept from settings, since --settings is a
  process argument; they reach the child from the environment
  (credential-env)."
  ["ANTHROPIC_BASE_URL"
   "CLAUDE_CODE_USE_BEDROCK" "ANTHROPIC_BEDROCK_BASE_URL" "CLAUDE_CODE_SKIP_BEDROCK_AUTH" "AWS_REGION" "AWS_PROFILE"
   "CLAUDE_CODE_USE_VERTEX" "ANTHROPIC_VERTEX_PROJECT_ID" "ANTHROPIC_VERTEX_BASE_URL" "CLOUD_ML_REGION"
   "CLAUDE_CODE_SKIP_VERTEX_AUTH" "GOOGLE_CLOUD_PROJECT" "GOOGLE_APPLICATION_CREDENTIALS"])

(def credential-settings
  "Claude settings that say how to authenticate, which a hermetic turn keeps
  from the user's settings: commands that print an API key or refresh cloud
  credentials."
  ["apiKeyHelper" "awsAuthRefresh" "awsCredentialExport"])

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

(declare rules)

(defn- kept-env-names
  "env-names for a provider's rules (see rules)."
  [env {:keys [credential-env cloud-env]} passthrough settings-env]
  (let [clouds (filter #(or (not-empty (get env (first %))) (not-empty (get settings-env (first %)))) cloud-env)
        allowed (into (set base-env) (concat opt-out-env credential-env passthrough (mapcat second clouds)))
        prefixes (into ["LC_"] (mapcat #(nth % 2)) clouds)]
    (vec (sort (filter (fn [k] (or (allowed k) (some #(str/starts-with? k %) prefixes))) (keys env))))))

(defn env-names
  "Sorted names of the variables in env (the parent environment) a hermetic
  child of provider keeps: base-env, LC_*, opt-out-env, the provider's
  credential-env, the cloud-env of a cloud env or settings-env (what the turn
  keeps from Claude settings) selects (Claude), and passthrough."
  ([env provider passthrough] (env-names env provider passthrough {}))
  ([env provider passthrough settings-env]
   (kept-env-names env (get rules provider) passthrough settings-env)))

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

(defn bounded-text
  "f's text as UTF-8 when it holds at most limit bytes, else nil. Reads at most
  one byte more than limit."
  [f limit]
  (let [bytes (with-open [in (io/input-stream (io/file f))] (.readNBytes ^java.io.InputStream in (int (inc limit))))]
    (when (<= (alength ^bytes bytes) limit) (String. ^bytes bytes "UTF-8"))))

(defn- read-settings
  "The Claude settings map in f, or nil when f is not a file or does not parse
  as a JSON object, as Claude skips it. Throws :invalid-input when f holds more
  than max-text-bytes."
  [^java.io.File f]
  (when (.isFile f)
    (let [text (or (bounded-text f max-text-bytes)
                   (invalid! (str "Claude settings file exceeds " max-text-bytes " bytes: " f) [:cwd] {:file (str f)}))
          settings (try (json/read-str text) (catch Exception _ nil))]
      (when (map? settings) settings))))

(def kept-restrictions
  "Settings a hermetic Claude turn keeps from the project's and local settings in
  its cwd, which it does not load. Each restricts the turn and carries no
  context; allowances (allow rules, sandbox allowed domains and write paths,
  excluded commands) are not kept. [path :list] keeps the string rules of both
  files; [path value] keeps value when either file sets it. The :sandbox ones
  are kept only when the files turn the sandbox on, and the kept sandbox does
  not approve sandboxed commands by itself (autoAllowBashIfSandboxed false), so
  the turn's permission rules still decide."
  {:permissions [[["permissions" "deny"] :list]
                 [["permissions" "ask"] :list]
                 [["permissions" "disableBypassPermissionsMode"] "disable"]
                 [["permissions" "blockReadsOutsideWorkingDirectories"] true]]
   :sandbox [[["sandbox" "failIfUnavailable"] true]
             [["sandbox" "allowUnsandboxedCommands"] false]
             [["sandbox" "network" "deniedDomains"] :list]
             [["sandbox" "filesystem" "denyRead"] :list]
             [["sandbox" "filesystem" "denyWrite"] :list]]})

(defn- restrictions
  "The kept-restrictions in settings (the project's, then the local, settings
  maps) as one settings map. The sandbox is on when the last file that says
  sets sandbox.enabled true."
  [settings]
  (let [sandbox? (true? (last (keep #(let [v (get-in % ["sandbox" "enabled"])] (when (boolean? v) v)) settings)))
        keep-one (fn [acc [path kept]]
                   (if (= :list kept)
                     (let [rules (vec (distinct (for [s settings
                                                      :let [rs (get-in s path)]
                                                      :when (sequential? rs)
                                                      rule rs
                                                      :when (string? rule)]
                                                  rule)))]
                       (cond-> acc (seq rules) (assoc-in path rules)))
                     (cond-> acc (some #(= kept (get-in % path)) settings) (assoc-in path kept))))]
    (reduce keep-one
            (if sandbox? {"sandbox" {"enabled" true "autoAllowBashIfSandboxed" false}} {})
            (concat (:permissions kept-restrictions) (when sandbox? (:sandbox kept-restrictions))))))

(defn- settings-env
  "The env a hermetic Claude turn keeps from settings it does not load (user,
  then project, then local settings maps; a later one wins): the opt-out-env
  of each, and from the user's settings alone the routing-env and every
  VERTEX_REGION_* variable. Project files come from the checked-out branch, so
  they cannot say where requests go."
  [user project]
  (let [env-of (fn [s] (let [e (get s "env")]
                         (into {} (filter (fn [[k v]] (and (string? k) (string? v)))) (when (map? e) e))))
        pick (fn [m names prefixes]
               (into {} (filter (fn [[k _]] (or (some #{k} names) (some #(str/starts-with? k %) prefixes)))) m))]
    (apply merge
           (pick (env-of user) routing-env ["VERTEX_REGION_"])
           (map #(pick (env-of %) opt-out-env []) (cons user project)))))

(defn- merge-kept
  "settings (the request's) with kept (what the turn keeps from settings it does
  not load) merged in: maps merge, rule lists are joined, and a kept value
  replaces the request's, since each kept value is the restrictive one."
  [settings kept]
  (merge-with (fn [a b]
                (cond (and (map? a) (map? b)) (merge-kept a b)
                      (and (sequential? a) (sequential? b)) (vec (distinct (concat a b)))
                      :else b))
              settings kept))

(def ^:private skill-depth "How many directories below a skills root Codex looks for SKILL.md." 6)
(def ^:private skill-dirs-max "Most directories codex-skill-files visits." 10000)

(defn- skill-files
  "The SKILL.md files under root, as Codex finds them: root itself and
  directories up to skill-depth below it, links followed, hidden ones skipped.
  Each real directory is visited once; throws :invalid-input after
  skill-dirs-max of them."
  [root]
  (let [visited (atom #{})
        walk (fn walk [^java.io.File dir depth]
               (let [c (canonical dir)]
                 (when-not (@visited c)
                   (when (>= (count @visited) skill-dirs-max)
                     (invalid! (str "More than " skill-dirs-max " directories under the skills directory " root)
                               [:context]))
                   (swap! visited conj c)
                   (concat (let [f (io/file dir "SKILL.md")] (when (.isFile f) [(canonical f)]))
                           (when (< depth skill-depth)
                             (mapcat #(walk % (inc depth))
                                     (sort (filter #(and (.isDirectory ^java.io.File %)
                                                         (not (str/starts-with? (.getName ^java.io.File %) ".")))
                                                   (.listFiles dir)))))))))]
    (when (.isDirectory (io/file root)) (vec (walk (io/file root) 0)))))

(defn codex-skill-files
  "The skills Codex 0.165.0 finds outside CODEX_HOME for a turn in cwd, which a
  generated home does not seal: home's .agents/skills, and .agents/skills in
  cwd and each directory above it (Codex stops at the repository root; the
  ones above it do no harm). Canonical SKILL.md paths, distinct."
  [home cwd]
  (let [dirs (mapcat #(take-while some? (iterate (fn [^java.io.File f] (.getParentFile f)) (io/file %)))
                     (with-canonical cwd))]
    (vec (distinct (mapcat #(skill-files (io/file % ".agents" "skills")) (cons home dirs))))))

(defn- toml-string [s] (json/write-str s :escape-slash false :escape-unicode false))

(defn codex-skills-off
  "Codex config override that turns off each of skills (SKILL.md paths)."
  [skills]
  (str "skills.config=["
       (str/join "," (for [s skills] (str "{path=" (toml-string s) ",enabled=false}")))
       "]"))

(defn- claude-kept
  "What a hermetic Claude turn in cwd keeps from the settings it does not load,
  as a settings map for --settings: the project's and local restrictions, the
  settings-env as \"env\", and the user's credential-settings."
  [env cwd]
  (let [user (read-settings (io/file (claude-config-dir env) "settings.json"))
        project (mapv #(read-settings (io/file cwd ".claude" %)) ["settings.json" "settings.local.json"])
        kept-env (settings-env user project)]
    (cond-> (restrictions project)
      (seq kept-env) (assoc "env" kept-env)
      true (merge (into {} (filter (comp string? val)) (select-keys user credential-settings))))))

(defn prepare
  "What a launch needs for request's :context (:provider, :cwd, :context), or
  nil when it has none. env is the parent environment. Reads the house rules and
  instruction files and the files they import; for Claude the user's, project's
  and local settings, and for Codex the skills directories outside its home.
  For :hermetic, returns {:report :keep :text :env :codex-home}, for Claude
  :claude-md-excludes and :kept-settings, and for Codex :skills; :report is the
  result's :context. provider-rules are the provider's hermetic rules (see
  rules), by default those of the request's :provider."
  ([request env] (prepare request env (get rules (:provider request))))
  ([request env provider-rules]
   (when-let [context (:context request)]
     (validate! context)
     (if (= :ambient (:mode context))
       {:report {:mode :ambient}}
       (let [cwd (:cwd request)
             files (read-layers context (home-dir env) cwd)
             text (layer-text files)
             kept (set (:keep context))
             own (when-let [f (:prepare provider-rules)] (f env cwd))
             names (kept-env-names env provider-rules (:env-passthrough context)
                                   (get-in own [:kept-settings "env"]))
             report (fn [kind] (mapv #(select-keys % [:path :bytes :imported-by]) (filter #(= kind (:kind %)) files)))]
         (merge {:keep kept :text text :env names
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
                own))))))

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
  claudeMdExcludes and what the turn keeps from the settings it does not load
  (prepare's :kept-settings): the project's restrictions over the request's
  settings, and the kept env and credential settings under them. With house
  rules or instructions, claude-prompt goes to --append-system-prompt-file
  prompt-file in place of :append-system-prompt. Settings must be a map so turn
  hooks and these keys can share them. :continue-session is refused: it resumes
  the cwd's latest session, which may hold ambient context."
  [options {kept :keep :keys [claude-md-excludes kept-settings] :as prepared} prompt-file]
  (let [user? (contains? kept :user-settings)
        settings (:settings options)
        request-env (get settings "env")
        kept-env (get kept-settings "env")
        prompt (claude-prompt options prepared)]
    (doseq [k [:setting-sources :hermetic] :when (contains? options k)]
      (conflict! [:context k] (str "A hermetic :context sets setting sources; remove " k)))
    (when (:continue-session options)
      (conflict! [:context :continue-session]
                 "A hermetic :context does not continue the cwd's latest session, which may hold ambient context; pass :session"))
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
                   :settings (cond-> (merge (select-keys kept-settings credential-settings)
                                            (merge-kept (or settings {})
                                                        (apply dissoc kept-settings "env" credential-settings)))
                               (and (seq kept-env) (or (nil? request-env) (map? request-env)))
                               (assoc "env" (merge kept-env request-env))
                               true (assoc "autoMemoryEnabled" false
                                           "claudeMdExcludes" (into (vec (get settings "claudeMdExcludes"))
                                                                    claude-md-excludes))))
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
  which is deleted after the turn. The skills Codex finds outside its home
  (prepare's :skills) are turned off."
  [options {:keys [skills]}]
  (when (contains? options :profile)
    (conflict! [:context :profile] "A hermetic :context does not load Codex profiles"))
  (when (:ignore-user-config options)
    (conflict! [:context :ignore-user-config]
               "Codex does not load the generated home's AGENTS.md with ignore-user-config, so the house rules and instructions would not reach the turn"))
  (when (:worktree options)
    (conflict! [:context :worktree]
               "Codex keeps managed worktrees in CODEX_HOME, and a hermetic turn's generated home is deleted after the turn"))
  (update options :config-overrides (fnil into [])
          (cond-> [codex-project-docs-off] (seq skills) (conj (codex-skills-off skills)))))

(def rules
  "Each provider's own hermetic context rules, which its provider entry holds
  (see clajent.internal.provider) and prepare reads:

  :credential-env  the credential and connection variables its child keeps
  :cloud-env       cloud selections that keep more variables (see cloud-env)
  :prepare         (fn [env cwd]): what prepare adds for it, from the machine
  :options         (fn [options prepared prompt-file]): its provider options
                   sealed for a hermetic turn
  :context-prompt  (fn [options prepared]): the text of the prompt file a turn
                   is given at launch, or nil
  :home?           true when a turn runs in a generated home (prepare's
                   :codex-home)"
  {:claude {:credential-env (:claude credential-env)
            :cloud-env cloud-env
            :prepare (fn [env cwd]
                       {:claude-md-excludes (claude-md-excludes (with-canonical cwd)
                                                                (with-canonical (claude-config-dir env)))
                        :kept-settings (claude-kept env cwd)})
            :options claude-options
            :context-prompt claude-prompt}
   :codex {:credential-env (:codex credential-env)
           :prepare (fn [env cwd] {:skills (codex-skill-files (home-dir env) cwd)})
           :options (fn [options prepared _prompt-file] (codex-options options prepared))
           :home? true}})

(defn session-launch
  "How an owned session opens for prepared (hermetic) with the opening request's
  provider options: {:options :env}, plus :prompt (the text of the prompt file,
  named context-prompt-placeholder in :options) for Claude, and :argv (extra
  app-server arguments) and :codex-home for Codex. A Codex thread config cannot
  set project_doc_max_bytes or skills."
  [provider options prepared]
  (case provider
    :claude (let [prompt (claude-prompt options prepared)]
              (cond-> {:options (claude-options options prepared context-prompt-placeholder)
                       :env (:env prepared)}
                prompt (assoc :prompt prompt)))
    :codex (let [config (:config options)
                 skills (:skills prepared)]
             (when (contains? config "project_doc_max_bytes")
               (conflict! [:context :config] "A hermetic :context sets project_doc_max_bytes"))
             (when (some #(or (= "skills" %) (str/starts-with? (str %) "skills.")) (keys config))
               (conflict! [:context :config] "A hermetic :context sets which skills are on"))
             {:options options :env (:env prepared) :codex-home (:codex-home prepared)
              :argv (cond-> ["-c" codex-project-docs-off] (seq skills) (into ["-c" (codex-skills-off skills)]))})))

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

(def auth-lock-name
  "The file restore-auth! locks beside the user's auth.json, so cleanups in
  other processes wait for each other. It is left in place, empty."
  ".clajent-auth.lock")

(def ^:private auth-lock (Object.))

(defn restore-auth!
  "When auth.json in home is no longer the link codex-home! made but a file (Codex
  replaced the link, as a token refresh written by rename would) that is newer
  than source's auth.json, copy it over source's auth.json atomically, so the
  rotated token is not lost. The copy keeps the home file's modification time,
  so the next cleanup compares against when its token was written, not when it
  was copied: of two turns' replaced files, the newer token wins in either
  order. The comparison and the copy hold a lock (in this process, and on
  auth-lock-name beside source's auth.json across processes), so two
  cleanups at once cannot both pass the comparison. Returns true when it
  copied."
  [home source]
  (let [nofollow (into-array LinkOption [LinkOption/NOFOLLOW_LINKS])
        file (.toPath (io/file home "auth.json"))
        target (io/file source "auth.json")]
    (boolean
     (when (and (Files/isRegularFile file nofollow) (.isFile target))
       (let [real (.toRealPath (.toPath target) (make-array LinkOption 0))
             written (Files/getLastModifiedTime file nofollow)]
         (locking auth-lock
           ;; Closing the channel releases the file lock.
           (with-open [lock-channel (FileChannel/open (.resolve (.getParent real) ^String auth-lock-name)
                                                      (into-array OpenOption [StandardOpenOption/CREATE
                                                                              StandardOpenOption/WRITE]))]
             (.lock lock-channel)
             (when (> (.toMillis written) (.toMillis (Files/getLastModifiedTime real (make-array LinkOption 0))))
               ;; The temporary file is private (0600) and beside the real target, so the
               ;; rename is atomic and keeps the permissions.
               (let [tmp (Files/createTempFile (.getParent real) ".auth.json." ".tmp" (make-array FileAttribute 0))]
                 (try
                   (with-open [channel (FileChannel/open tmp (into-array OpenOption [StandardOpenOption/WRITE]))]
                     (let [buffer (ByteBuffer/wrap (Files/readAllBytes file))]
                       (while (.hasRemaining buffer) (.write channel buffer)))
                     ;; On disk before the rename, so a crash cannot leave an empty auth.json.
                     (.force channel true))
                   (Files/setLastModifiedTime tmp written)
                   (Files/move tmp real (into-array CopyOption [StandardCopyOption/ATOMIC_MOVE]))
                   true
                   (finally (Files/deleteIfExists tmp))))))))))))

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
