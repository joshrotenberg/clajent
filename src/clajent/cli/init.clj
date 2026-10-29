(ns clajent.cli.init
  "cj init and cj doctor. init copies the plugin marketplace from this library's
  plugin/ directory to a managed data directory, then registers and installs it
  through each host's own plugin CLI. Starts no model work and changes no auth."
  (:require [clajent.cli.config :as config]
            [clajent.cli.skills :as skills]
            [clajent.cli.src :as src]
            [clajent.internal.strict-json :as json]
            [clojure.data.json :as data.json]
            [clajent.internal.tools :as tools]
            [clajent.proc :as proc]
            [clojure.java.io :as io]
            [clojure.string :as str]))

(def marketplace "cj-local")
(def plugin-id (str "cj@" marketplace))
(def marker ".cj-install.edn")

(defn data-dir
  "$XDG_DATA_HOME/cj, or ~/.local/share/cj."
  []
  (io/file (or (System/getenv "XDG_DATA_HOME")
               (str (System/getProperty "user.home") "/.local/share"))
           "cj"))

(defn which
  "Absolute path of an executable named on PATH or given as an absolute path, or nil."
  [command]
  (if (.isAbsolute (io/file command))
    (let [f (io/file command)] (when (and (.isFile f) (.canExecute f)) (.getCanonicalPath f)))
    (some (fn [dir]
          (let [f (io/file dir command)]
            (when (and (.isFile f) (.canExecute f)) (.getCanonicalPath f))))
          (str/split (or (System/getenv "PATH") "") (re-pattern java.io.File/pathSeparator)))))

(defn- relative-files [^java.io.File root]
  (->> (file-seq root)
       (filter #(.isFile ^java.io.File %))
       (map #(str (.relativize (.toPath root) (.toPath ^java.io.File %))))
       sort vec))

(defn- copy-tree! [^java.io.File from ^java.io.File to]
  (doseq [rel (relative-files from)]
    (let [source (io/file from rel)
          target (io/file to rel)]
      (io/make-parents target)
      (io/copy source target)
      (when (.canExecute source) (.setExecutable target true)))))

(def default-stop-timeout-s
  "The plugin's Stop hook timeout unless cj init --stop-timeout-s sets another.
  The plugin is installed once per user, so this is one value for every project."
  600)

(defn- hooks-file [dir] (io/file dir "cj" "hooks" "hooks.json"))

(defn- set-stop-timeout!
  "Rewrite the copied hooks.json so its Stop hooks use timeout-s. Writes only when
  the timeout differs from the copy's."
  [dir timeout-s]
  (let [f (hooks-file dir)]
    (when (.isFile f)
      (let [hooks (data.json/read-str (slurp f))
            set-timeout (fn [groups] (mapv (fn [g] (update g "hooks" (fn [hs] (mapv #(assoc % "timeout" timeout-s) hs)))) groups))
            updated (when (get-in hooks ["hooks" "Stop"]) (update-in hooks ["hooks" "Stop"] set-timeout))]
        (when (and updated (not= updated hooks))
          (spit f (str (data.json/write-str updated :escape-slash false) "\n")))))))

(defn- file-bytes [^java.io.File f]
  (when (.isFile f) (vec (java.nio.file.Files/readAllBytes (.toPath f)))))

(defn- delete-tree!
  "Delete f and, for a real directory, its contents. Symlinks are removed, not followed."
  [^java.io.File f]
  (when (and (.isDirectory f) (not (java.nio.file.Files/isSymbolicLink (.toPath f))))
    (run! delete-tree! (.listFiles f)))
  (io/delete-file f true))

(defn- host [binary cwd args]
  (let [r (tools/run binary (vec args) {:cwd cwd :ok-exits (set (range 256))})]
    {:argv (into [binary] args) :exit (:exit r) :out (:out r) :err (:err r)}))

(defn- step! [binary cwd args]
  (let [r (host binary cwd args)]
    (when-not (zero? (:exit r))
      (throw (ex-info (str binary " " (str/join " " args) " failed")
                      {:kind :host-failed :step (dissoc r :out)})))
    r))

(defn- registered-root
  "The registered root of the cj-local marketplace from a host listing, or nil."
  [listing]
  (let [entries (if (map? listing) (get listing "marketplaces") listing)]
    (some (fn [m] (when (= marketplace (get m "name"))
                    (or (get m "path") (get m "root") (get m "installLocation")
                        (throw (ex-info (str "Unrecognized " marketplace " listing entry") {:kind :invalid-command-output})))))
          entries)))

(defn- marketplace-steps! [binary cwd dir add-args refresh-args]
  (let [root (registered-root (json/read-document (:out (step! binary cwd ["plugin" "marketplace" "list" "--json"]))))]
    (cond
      (nil? root) [(step! binary cwd add-args)]
      (not= (.getCanonicalPath (io/file root)) dir)
      (throw (ex-info (str marketplace " is registered at another location; remove it and re-run cj init")
                      {:kind :host-conflict :registered root :expected dir}))
      refresh-args [(step! binary cwd refresh-args)]
      :else [])))

(defn- claude! [binary dir]
  (let [m (marketplace-steps! binary dir dir
                              ["plugin" "marketplace" "add" dir "--scope" "user"]
                              ["plugin" "marketplace" "update" marketplace])
        installed? (some #(= plugin-id (get % "id"))
                         (json/read-document (:out (step! binary dir ["plugin" "list" "--json"]))))]
    (conj m (step! binary dir (if installed?
                                ["plugin" "update" plugin-id "--scope" "user"]
                                ["plugin" "install" plugin-id "--scope" "user"])))))

(defn- codex! [binary dir]
  (let [m (marketplace-steps! binary dir dir ["plugin" "marketplace" "add" dir] nil)]
    (conj m (step! binary dir ["plugin" "add" plugin-id]))))

(def host-fns {:claude claude! :codex codex!})

(defn init!
  "Install or refresh the plugin. Options: :dir (managed directory), :hosts (set of
  :claude/:codex; default those on PATH), :binaries ({host path}), :dry-run?,
  :stop-timeout-s (default default-stop-timeout-s).
  Returns an EDN report; host failures are reported per host, not thrown.
  :hooks-changed? is true when the installed hooks.json differs from the one
  before, which makes Codex ask to approve the hooks again."
  [{:keys [dir hosts binaries dry-run? stop-timeout-s]}]
  (let [root (skills/source-root)
        source (some-> root (io/file "plugin"))
        dir (.getCanonicalFile (io/file (or dir (data-dir))))
        binaries (merge {:claude "claude" :codex "codex"} binaries)
        hosts (or hosts (set (filter #(which (binaries %)) (keys host-fns))))
        missing (remove #(which (binaries %)) hosts)]
    (when-not (and source (.isDirectory source))
      (throw (ex-info "plugin/ not found; set CJ_HOME to the clajent checkout" {:kind :missing-plugin})))
    (when-let [unknown (seq (remove host-fns hosts))]
      (throw (ex-info "Unknown host" {:kind :invalid-input :hosts (vec unknown) :supported (vec (keys host-fns))})))
    (when (seq missing)
      (throw (ex-info "Host CLI not found" {:kind :missing-host :hosts (vec missing)})))
    (when (and (.exists dir) (not (.isDirectory dir)))
      (throw (ex-info "Install path exists and is not a directory" {:kind :unmanaged-dir :dir (str dir)})))
    (when (and (.exists dir) (seq (.list dir)) (not (.isFile (io/file dir marker))))
      (throw (ex-info "Install directory is not empty and not managed by cj" {:kind :unmanaged-dir :dir (str dir)})))
    (let [files (relative-files source)
          report {:dir (str dir) :source (str source) :files files :hosts (vec (sort hosts)) :dry-run? (boolean dry-run?)}]
      (if dry-run?
        report
        (let [hooks-before (file-bytes (hooks-file dir))
              _ (do (delete-tree! dir)
                    (copy-tree! source dir)
                    (set-stop-timeout! dir (or stop-timeout-s default-stop-timeout-s))
                    (spit (io/file dir marker) (pr-str {:managed-by "cj" :source (str source)})))
              hooks-changed? (not= hooks-before (file-bytes (hooks-file dir)))]
          (assoc report
                 :hooks-changed? hooks-changed?
                 :hooks (if hooks-changed?
                          "hooks.json changed; Codex asks you to approve the plugin's hooks again in /hooks."
                          "hooks.json is unchanged; Codex keeps its approval.")
                 :results
                 (into (sorted-map)
                       (for [h hosts]
                         [h (try {:status :ok :steps (mapv #(dissoc % :out :err) ((host-fns h) (binaries h) (str dir)))}
                                 (catch Exception e
                                   (cond-> {:status :failed :error (or (ex-message e) (str (class e)))}
                                     (ex-data e) (assoc :data (ex-data e)))))]))
                 :next "Reload plugins or start a new host session."))))))

(def sign-in-commands
  "Each provider CLI's own login status command and the command that signs in.
  Both status commands exit 0 only when signed in."
  {"claude" {:status ["auth" "status"] :login "claude auth login"}
   "codex" {:status ["login" "status"] :login "codex login"}})

(def sign-in-timeout-ms 10000)

(defn sign-in-status
  "Run the provider CLI at binary with its login status args in cwd, waiting at
  most timeout-ms. {:signed-in? true} on exit 0, {:signed-in? false :exit n} on
  another exit, and {:signed-in? :unknown :error message} when it cannot start
  or does not exit in time. Keeps at most 4 KiB of its output. Starts no model
  work. Throws :invalid-input when cwd is not an absolute existing directory."
  [binary status-args cwd timeout-ms]
  (let [result (proc/run! {:argv (into [binary] status-args) :cwd (tools/directory! cwd)
                           :deadline-ms timeout-ms
                           :stdout-limit-bytes 4096 :stderr-limit-bytes 4096})
        exit (get-in result [:process :exit-code])]
    (case (:status result)
      :completed {:signed-in? true}
      :timed-out {:signed-in? :unknown :error (str "no exit within " timeout-ms " ms")}
      (if (= :nonzero-exit (get-in result [:error :kind]))
        {:signed-in? false :exit exit}
        {:signed-in? :unknown
         :error (or (get-in result [:error :message]) (str (get-in result [:error :kind])))}))))

(defn- auth-report
  "cj doctor's :auth for providers on PATH, and a warning for each not signed in
  or whose sign-in could not be determined."
  [tools cwd]
  (let [auth (into (sorted-map)
                   (for [[provider {:keys [status login]}] sign-in-commands
                         :let [binary (get tools provider)]
                         :when binary]
                     [provider (merge (sign-in-status binary status cwd sign-in-timeout-ms)
                                      {:command (str/join " " (cons provider status))
                                       :login login})]))]
    {:auth auth
     :warnings (vec (for [[provider {:keys [signed-in? command login]}] auth
                          :when (not (true? signed-in?))]
                      (if (false? signed-in?)
                        {:kind :provider-not-signed-in :provider provider :hint login}
                        {:kind :provider-sign-in-unknown :provider provider
                         :hint (str "Run " command " to check.")})))}))

(defn doctor
  "Report prerequisites, provider sign-in, installation state, config layers,
  source roots and their warnings as EDN."
  [cwd]
  (let [dir (data-dir)
        tools (into (sorted-map) (for [t ["bb" "git" "gh" "claude" "codex"]] [t (which t)]))
        auth (auth-report tools cwd)
        src (src/report cwd)]
    (merge
     {:bb-version (System/getProperty "babashka.version")
      :source-root (some-> (skills/source-root) str)
      :tools tools
      :auth (:auth auth)
      :plugin {:dir (str dir) :copied? (.isFile (io/file dir marker))
               :hint "cj init registers it; claude plugin list and codex plugin list show host state"
               :hooks "The plugin runs cj hook at SessionStart, SubagentStart and Stop. Codex runs plugin hooks only after you approve them in /hooks."}
      :skills (mapv :name (skills/discover cwd :skills))
      :recipes (mapv :name (skills/discover cwd :recipes))
      :config (config/doctor cwd)}
     src
     {:warnings (into (:warnings src) (:warnings auth))})))
