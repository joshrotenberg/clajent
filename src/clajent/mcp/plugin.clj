(ns clajent.mcp.plugin
  "Install a toolkit as a user-scope plugin for Claude Code and for Codex: one
  plugin directory with a marketplace for each host, the toolkit's MCP server
  and its skills.

  A toolkit is a bb.edn whose mcp task serves its tools over stdio. The plugin
  only points at it: its MCP server runs `bb --config <kit> mcp`, so
  changing the toolkit needs a new session, not a reinstall. The plugin
  directory is written where the caller says; host state changes only
  through the hosts' own commands (`claude plugin ...`, `codex plugin ...`),
  never by writing their files."
  (:require [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]))

(def defaults {:name "kit" :marketplace "kit-local" :bb "bb"
               :description "A personal agent toolkit: subagents, session recall and recipes, from a bb.edn."})

(def ^:private base-version "0.0.1")

(def ^:private marker ".kit-plugin")

(defn- json-text [v] (str (json/write-str v :escape-slash false) "\n"))

(defn skill-files
  "The kit's skills, as {path under skills/: text}: every file under the
  skills/ directory next to the kit's bb.edn, with {{kit}} replaced by the
  kit's path and {{name}} by the plugin's name in each SKILL.md. Without
  that directory, none."
  [{:keys [kit name]}]
  (let [dir (io/file (.getParentFile (io/file kit)) "skills")
        fill (fn [path text] (if (str/ends-with? path "SKILL.md")
                               (-> text (str/replace "{{kit}}" kit) (str/replace "{{name}}" name))
                               text))]
    (into (sorted-map)
          (when (.isDirectory dir)
            (for [^java.io.File f (file-seq dir) :when (.isFile f)
                  :let [path (str (.relativize (.toPath dir) (.toPath f)))]]
              [path (fill path (slurp f))])))))

(defn- files-at
  "plugin-files with the version given."
  [{:keys [kit name marketplace version description bb env author skills] :as opts}]
  (let [author {"name" (or author (System/getProperty "user.name"))}]
    (merge
     (into {} (for [[path text] (or skills (skill-files opts))] [(str name "/skills/" path) text]))
     {".agents/plugins/marketplace.json"
      (json-text {"name" marketplace
                  "interface" {"displayName" (str name " (local toolkit)")}
                  "plugins" [{"name" name
                              "source" {"source" "local" "path" (str "./" name)}
                              "policy" {"installation" "AVAILABLE" "authentication" "ON_INSTALL"}
                              "category" "Developer Tools"}]})
      (str name "/.codex-plugin/plugin.json")
      (json-text {"name" name "version" version "description" description "author" author
                  "skills" "./skills/" "mcpServers" "./.mcp.json"
                  "interface" {"displayName" name
                               "shortDescription" "Subagents, recipes and session recall from a local toolkit"
                               "longDescription" description
                               "developerName" (get author "name")
                               "category" "Developer Tools"}})
      ".claude-plugin/marketplace.json"
      (json-text {"name" marketplace
                  "description" (str "The " name " plugin, from a local toolkit")
                  "owner" author
                  "plugins" [{"name" name "description" description "source" (str "./" name) "version" version
                              "author" author}]})
      (str name "/.claude-plugin/plugin.json")
      (json-text {"name" name "version" version "description" description "author" author})
      (str name "/.mcp.json")
      (json-text {"mcpServers" {name {"type" "stdio"
                                      "command" bb
                                      "args" ["--config" kit "mcp"]
                                      ;; no project variable here: Claude Code sets
                                      ;; CLAUDE_PROJECT_DIR in the server's environment,
                                      ;; while ${CLAUDE_PROJECT_DIR} in this file can expand
                                      ;; to a desktop session's temporary spare folder
                                      "env" (or env {})}}})
      marker
      (json-text {"kit" kit})})))

(defn- content-hash
  "The first 12 hex digits of the SHA-256 of files, in path order, then of
  digest when there is one."
  [files digest]
  (let [md (java.security.MessageDigest/getInstance "SHA-256")]
    (doseq [[path text] (sort-by key files)]
      (.update md (.getBytes (str path "\u0000" text "\u0000") "UTF-8")))
    (when digest
      (.update md (.getBytes (str "config-digest\u0000" digest "\u0000") "UTF-8")))
    (subs (apply str (map #(format "%02x" (bit-and % 0xff)) (.digest md))) 0 12)))

(defn plugin-files
  "The plugin directory's files, as {relative path: text}: a local
  marketplace for each host at the root (.claude-plugin/ for Claude Code,
  .agents/plugins/ for Codex), and the plugin under <name>/ with a manifest
  for each host, its MCP server and its skills. Options: :kit (absolute path
  of the kit's bb.edn, required), :name, :marketplace, :version,
  :description, :author, :bb, :env (extra environment for the server),
  :skills ({path under skills/: text}; default `skill-files`),
  :config-digest (a string, such as a hash of configuration the files do not
  show: it is part of what the computed version hashes, so a change to it
  changes the version).

  Without :version, the version is 0.0.1+ and a hash of the files, so it
  changes whenever they do: Claude Code caches a plugin by version, and
  `claude plugin update` refreshes it only when the version changes."
  [opts]
  (let [{:keys [kit version] :as opts} (merge defaults opts)]
    (when-not (and (string? kit) (.isAbsolute (io/file kit)))
      (throw (ex-info ":kit must be the absolute path of a bb.edn" {:kit kit})))
    (if version
      (files-at opts)
      (let [opts (cond-> opts (not (:skills opts)) (assoc :skills (skill-files opts)))]
        (files-at (assoc opts :version (str base-version "+" (content-hash (files-at (assoc opts :version base-version)) (:config-digest opts)))))))))

(defn plugin-version
  "The version in files, as `plugin-files` writes them."
  [files]
  (some (fn [[path text]] (when (str/ends-with? path "/.claude-plugin/plugin.json")
                            (get (json/read-str text) "version")))
        files))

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
  "Run host's command (:commands names its executable, default the host's
  name) with args; {:cmd :exit :out :err}. :host-env adds to the
  environment (tests point the hosts at a scratch home this way)."
  [{:keys [commands host-env]} host & args]
  (let [cmd (into [(get commands host (name host))] args)
        pb (ProcessBuilder. ^java.util.List cmd)]
    (doseq [[k v] host-env] (.put (.environment pb) k v))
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

(defn- marketplaces
  "host's registered plugin marketplaces."
  [opts host]
  (let [v (read-json (:out (check! (run-cmd opts host "plugin" "marketplace" "list" "--json"))))]
    (if (map? v) (get v "marketplaces") v)))

(defn- marketplace-root [m] (or (get m "path") (get m "root") (get m "installLocation")
                                (get-in m ["source" "path"])))

(defn- installed?
  "Whether host has plugin-id installed."
  [opts host plugin-id]
  (let [v (read-json (:out (check! (run-cmd opts host "plugin" "list" "--json"))))
        plugins (if (map? v) (or (get v "plugins") (get v "installed")) v)]
    (boolean (some #(= plugin-id (or (get % "id") (get % "pluginId") (get % "name"))) plugins))))

(defn- registered
  "host's marketplace named marketplace, refusing one registered at another
  directory than dir."
  [opts host dir marketplace]
  (let [existing (some #(when (= marketplace (get % "name")) %) (marketplaces opts host))]
    (when (and existing (marketplace-root existing)
               (not= (str (.getCanonicalFile (io/file (marketplace-root existing)))) dir))
      (throw (ex-info (str (name host) " has marketplace " marketplace " registered at " (marketplace-root existing)
                           "; remove it first with `" (name host) " plugin marketplace remove " marketplace "`")
                      {:marketplace existing})))
    existing))

(defn- install-claude!
  "Register dir as a Claude Code marketplace (or refresh it), then install
  the plugin, or update it when it is installed. The update takes effect
  when the version changed, as it does with the files unless :version was
  given; otherwise the plugin is :current."
  [dir {:keys [name marketplace] :as opts}]
  (let [plugin-id (str name "@" marketplace)]
    (check! (if (registered opts :claude dir marketplace)
              (run-cmd opts :claude "plugin" "marketplace" "update" marketplace)
              (run-cmd opts :claude "plugin" "marketplace" "add" dir "--scope" "user")))
    {:host :claude :plugin plugin-id :marketplace marketplace
     :action (if (installed? opts :claude plugin-id)
               (let [r (read-json (:out (check! (run-cmd opts :claude "plugin" "update" plugin-id "--scope" "user" "--json"))))]
                 (if (= "up_to_date" (get r "updateOutcome")) :current :updated))
               (do (check! (run-cmd opts :claude "plugin" "install" plugin-id "--scope" "user"))
                   :installed))}))

(defn- install-codex!
  "Register dir as a Codex marketplace when it is not yet, then add the
  plugin, which also refreshes an installed one."
  [dir {:keys [name marketplace] :as opts}]
  (let [plugin-id (str name "@" marketplace)
        was (installed? opts :codex plugin-id)]
    (when-not (registered opts :codex dir marketplace)
      (check! (run-cmd opts :codex "plugin" "marketplace" "add" dir)))
    (check! (run-cmd opts :codex "plugin" "add" plugin-id))
    {:host :codex :plugin plugin-id :marketplace marketplace :action (if was :updated :installed)}))

(defn install!
  "Write the plugin directory at :dir and install it, user scope: for each
  host a local marketplace and the plugin, installed or updated.
  Options: plugin-files' plus :dir (required), :hosts (default [:claude
  :codex]), :host-env (environment for the host commands) and :commands
  ({host executable}, default the host's name). Returns {:dir :version
  :hosts [{:host :plugin :marketplace :action}]}, :action :installed,
  :updated, or (Claude Code, nothing changed) :current."
  [{:keys [dir hosts] :or {hosts [:claude :codex]} :as opts}]
  (let [opts (merge defaults opts)
        root (write! dir opts)]
    {:dir root
     :version (plugin-version (plugin-files opts))
     :hosts (mapv #(case %
                     :claude (install-claude! root opts)
                     :codex (install-codex! root opts))
                  hosts)}))

(defn uninstall!
  "Undo install!: each host's plugin and marketplace, and the plugin
  directory. Steps that find nothing to undo are skipped. Options as for
  install!."
  [{:keys [dir hosts] :or {hosts [:claude :codex]} :as opts}]
  (let [{:keys [name marketplace] :as opts} (merge defaults opts)
        plugin-id (str name "@" marketplace)]
    (when (some #{:claude} hosts)
      (when (installed? opts :claude plugin-id)
        (check! (run-cmd opts :claude "plugin" "uninstall" plugin-id)))
      (when (some #(= marketplace (get % "name")) (marketplaces opts :claude))
        (check! (run-cmd opts :claude "plugin" "marketplace" "remove" marketplace))))
    (when (some #{:codex} hosts)
      (when (installed? opts :codex plugin-id)
        (check! (run-cmd opts :codex "plugin" "remove" plugin-id)))
      (when (some #(= marketplace (get % "name")) (marketplaces opts :codex))
        (check! (run-cmd opts :codex "plugin" "marketplace" "remove" marketplace))))
    (when (and dir (.exists (io/file dir marker))) (delete-tree! (io/file dir)))
    {:removed true}))

(defn status
  "What is installed: {:dir :claude {:marketplace :plugin} :codex
  {:marketplace :plugin}}. Options as for install!."
  [{:keys [dir] :as opts}]
  (let [{:keys [name marketplace] :as opts} (merge defaults opts)
        plugin-id (str name "@" marketplace)
        root (fn [host] (some #(when (= marketplace (get % "name")) (marketplace-root %)) (marketplaces opts host)))]
    {:dir (when (and dir (.exists (io/file dir marker))) dir)
     :claude {:marketplace (root :claude) :plugin (installed? opts :claude plugin-id)}
     :codex {:marketplace (root :codex) :plugin (installed? opts :codex plugin-id)}}))

(defn report
  "install!'s result as lines for a person."
  [{:keys [dir version hosts]}]
  (str/join "\n" (concat [(str "plugin " version " written to " dir)]
                         (for [{:keys [host plugin action]} hosts]
                           (str "  " (name host) ": " (name action) " " plugin))
                         ["Start a new session, or reconnect its MCP server, to use it."])))
