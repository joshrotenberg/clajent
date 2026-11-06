(ns clajent.mcp.plugin
  "Install a kit as a user-scope plugin for Claude Code, and as an MCP
  server for Codex.

  A kit is a bb.edn whose mcp task serves its tools over stdio. The plugin
  only points at it: its MCP server runs `bb --config <kit> mcp`, so
  changing the kit needs a new session, not a reinstall. The plugin
  directory is written where the caller says; host state changes only
  through the hosts' own commands (`claude plugin ...`, `codex mcp ...`),
  never by writing their files."
  (:require [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]))

(def defaults {:name "kit" :marketplace "kit-local" :version "0.0.1" :bb "bb"
               :description "A personal agent toolkit: subagents, session recall and recipes, from a bb.edn."})

(def ^:private marker ".kit-plugin")

(defn- json-text [v] (str (json/write-str v :escape-slash false) "\n"))

(defn skill-text
  "The skill that tells an agent what the kit offers. The server's
  instructions, in a session's context from the start, describe the tools;
  this says only what they do not: where the kit is, and how to add a recipe
  to it."
  [{:keys [name kit]}]
  (str "---\n"
       "name: " name "\n"
       "description: Use the " name " MCP tools to delegate work to Claude or Codex subagents (agent_*), "
       "to search and read earlier sessions on this machine (recall_*), and to run the kit's recipes. "
       "Use recall before answering from memory about earlier work.\n"
       "---\n\n"
       "# " name "\n\n"
       "The `" name "` MCP server comes from a bb.edn the user keeps. Its instructions describe the "
       "agent and recall tools. Beyond them:\n\n"
       "- Search recall before answering from memory about earlier work, decisions or sessions.\n"
       "- Profiles are named in `agent_spawn`'s `profile` parameter; the `clajent-mcp://profiles` "
       "resource has each one's full settings.\n"
       "- The kit's recipes, if it has any, are listed in the server's instructions by tool name.\n"
       "- Other tools come from the project's own bb.edn, when it has one.\n\n"
       "## Adding a recipe\n\n"
       "When the user asks for a new recipe, add it to the kit, `" kit "`, and its profiles, "
       "`agents.edn` in the same directory. A recipe is a task with an `:agent/recipe` map "
       "(`:profile`, `:args` with `:desc` and `:require`, and a `:prompt` template using `{{arg}}`), "
       "followed by `:depends [-run-recipe]` and `:task (-run-recipe)`; copy an existing one. "
       "Its profile allows only what the recipe needs, with `:permission-mode \"dontAsk\"` and "
       "`:setting-sources []` for Claude, or a read-only sandbox and `:ignore-user-config true` for "
       "Codex. The kit's README, in clajent's `kit/` directory, explains each part. Tell the user "
       "to start a new session to get the tool, and suggest trying it once from a terminal with "
       "`bb --config " kit " <recipe> ... --model haiku`.\n"))

(defn plugin-files
  "The plugin directory's files, as {relative path: text}: a local
  marketplace at the root, and the plugin under <name>/ with its MCP server
  and skill. Options: :kit (absolute path of the kit's bb.edn, required),
  :name, :marketplace, :version, :description, :author, :bb, :env (extra
  environment for the server)."
  [opts]
  (let [{:keys [kit name marketplace version description bb env author]} (merge defaults opts)
        author {"name" (or author (System/getProperty "user.name"))}]
    (when-not (and (string? kit) (.isAbsolute (io/file kit)))
      (throw (ex-info ":kit must be the absolute path of a bb.edn" {:kit kit})))
    {".claude-plugin/marketplace.json"
     (json-text {"name" marketplace
                 "description" (str "The " name " plugin, from a local kit")
                 "owner" author
                 "plugins" [{"name" name "description" description "source" (str "./" name) "version" version
                             "author" author}]})
     (str name "/.claude-plugin/plugin.json")
     (json-text {"name" name "version" version "description" description "author" author})
     (str name "/.mcp.json")
     (json-text {"mcpServers" {name {"command" bb
                                     "args" ["--config" kit "mcp"]
                                     ;; no project variable here: Claude Code sets
                                     ;; CLAUDE_PROJECT_DIR in the server's environment,
                                     ;; while ${CLAUDE_PROJECT_DIR} in this file can expand
                                     ;; to a desktop session's temporary spare folder
                                     "env" (or env {})}}})
     (str name "/skills/" name "/SKILL.md")
     (skill-text {:name name :kit kit})
     marker
     (json-text {"kit" kit})}))

(defn- delete-tree! [^java.io.File f]
  (when (.isDirectory f) (run! delete-tree! (.listFiles f)))
  (.delete f))

(defn write!
  "Write the plugin directory at dir, replacing one written before. A
  non-empty dir that this did not write is refused."
  [dir opts]
  (let [d (io/file dir)]
    (when (.exists d)
      (when (and (seq (.list d)) (not (.exists (io/file d marker))))
        (throw (ex-info (str dir " exists and was not written by clajent.mcp.plugin") {:dir dir})))
      (delete-tree! d))
    (doseq [[path text] (plugin-files opts)]
      (let [f (io/file d path)]
        (io/make-parents f)
        (spit f text)))
    (str (.getCanonicalFile d))))

;; Hosts

(defn- run-cmd
  "Run cmd; {:cmd :exit :out :err}. env adds to the environment (tests point
  the hosts at a scratch home this way)."
  [cmd env]
  (let [pb (ProcessBuilder. ^java.util.List cmd)]
    (doseq [[k v] env] (.put (.environment pb) k v))
    (.redirectInput pb (java.lang.ProcessBuilder$Redirect/from (io/file "/dev/null")))
    (let [p (.start pb)
          out (future (slurp (.getInputStream p)))
          err (future (slurp (.getErrorStream p)))]
      {:cmd cmd :exit (.waitFor p) :out @out :err @err})))

(defn- check! [r]
  (when-not (zero? (:exit r))
    (throw (ex-info (str (str/join " " (:cmd r)) " failed: " (str/trim (str (:err r) (:out r)))) r)))
  r)

(defn- read-json [s] (try (json/read-str s) (catch Exception _ nil)))

(defn- marketplaces [env]
  (let [v (read-json (:out (check! (run-cmd ["claude" "plugin" "marketplace" "list" "--json"] env))))]
    (if (map? v) (get v "marketplaces") v)))

(defn- marketplace-root [m] (or (get m "path") (get m "root") (get m "installLocation")
                                (get-in m ["source" "path"])))

(defn- installed? [env plugin-id]
  (let [v (read-json (:out (check! (run-cmd ["claude" "plugin" "list" "--json"] env))))
        plugins (if (map? v) (get v "plugins") v)]
    (boolean (some #(= plugin-id (or (get % "id") (get % "name"))) plugins))))

(defn- install-claude! [dir {:keys [name marketplace]} env]
  (let [plugin-id (str name "@" marketplace)
        existing (some #(when (= marketplace (get % "name")) %) (marketplaces env))]
    (when (and existing (marketplace-root existing)
               (not= (str (.getCanonicalFile (io/file (marketplace-root existing)))) dir))
      (throw (ex-info (str "marketplace " marketplace " is registered at " (marketplace-root existing)
                           "; remove it first") {:marketplace existing})))
    (check! (run-cmd (if existing
                       ["claude" "plugin" "marketplace" "update" marketplace]
                       ["claude" "plugin" "marketplace" "add" dir "--scope" "user"])
                     env))
    (check! (run-cmd (if (installed? env plugin-id)
                       ["claude" "plugin" "update" plugin-id]
                       ["claude" "plugin" "install" plugin-id "--scope" "user"])
                     env))
    {:host :claude :plugin plugin-id :marketplace marketplace}))

(defn- install-codex! [{:keys [name kit bb env]} host-env]
  (when (zero? (:exit (run-cmd ["codex" "mcp" "get" name] host-env)))
    (check! (run-cmd ["codex" "mcp" "remove" name] host-env)))
  (check! (run-cmd (concat ["codex" "mcp" "add" name]
                           (mapcat (fn [[k v]] ["--env" (str k "=" v)]) env)
                           ["--" bb "--config" kit "mcp"])
                   host-env))
  {:host :codex :server name})

(defn install!
  "Write the plugin directory at :dir and install it: for Claude Code a
  local marketplace and a user-scope plugin (added, or updated when already
  there), for Codex an MCP server entry (replaced when already there).
  Options: plugin-files' plus :dir (required), :hosts (default [:claude
  :codex]) and :host-env (environment for the host commands). Returns what
  was done per host."
  [{:keys [dir hosts host-env] :or {hosts [:claude :codex]} :as opts}]
  (let [opts (merge defaults opts)
        root (write! dir opts)]
    {:dir root
     :hosts (mapv #(case %
                     :claude (install-claude! root opts host-env)
                     :codex (install-codex! opts host-env))
                  hosts)}))

(defn uninstall!
  "Undo install!: the Claude Code plugin and marketplace, the Codex server,
  and the plugin directory. Steps that find nothing to undo are skipped."
  [{:keys [dir hosts host-env] :or {hosts [:claude :codex]} :as opts}]
  (let [{:keys [name marketplace]} (merge defaults opts)]
    (when (some #{:claude} hosts)
      (when (installed? host-env (str name "@" marketplace))
        (check! (run-cmd ["claude" "plugin" "uninstall" (str name "@" marketplace)] host-env)))
      (when (some #(= marketplace (get % "name")) (marketplaces host-env))
        (check! (run-cmd ["claude" "plugin" "marketplace" "remove" marketplace] host-env))))
    (when (some #{:codex} hosts)
      (when (zero? (:exit (run-cmd ["codex" "mcp" "get" name] host-env)))
        (check! (run-cmd ["codex" "mcp" "remove" name] host-env))))
    (when (and dir (.exists (io/file dir marker))) (delete-tree! (io/file dir)))
    {:removed true}))

(defn status
  "What is installed: {:dir :claude {:marketplace :plugin} :codex {:server}}."
  [{:keys [dir host-env] :as opts}]
  (let [{:keys [name marketplace]} (merge defaults opts)
        m (some #(when (= marketplace (get % "name")) %) (marketplaces host-env))]
    {:dir (when (and dir (.exists (io/file dir marker))) dir)
     :claude {:marketplace (some-> m marketplace-root)
              :plugin (installed? host-env (str name "@" marketplace))}
     :codex {:server (zero? (:exit (run-cmd ["codex" "mcp" "get" name] host-env)))}}))
