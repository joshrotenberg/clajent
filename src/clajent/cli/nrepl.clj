(ns clajent.cli.nrepl
  "cj nrepl: an nREPL server for the working directory, so a REPL client can
  hold handles (a run/start! workflow, a pending gate, a session) across
  evaluations. The server listens on 127.0.0.1 only, adds the user and project
  source roots to the classpath, prepares cj.user (clajent.cli.api/user-ns!,
  with run-recipe, recipe-doc, skills and recipes referred), and writes its
  port to .nrepl-port in the working directory. Under Babashka it is bb's
  built-in server. With --jvm, cj replaces itself with a JVM that runs -main
  on the classpath of the :nrepl alias in clajent's deps.edn.

  Evaluation is unrestricted code execution with the user's permissions."
  (:require [clajent.cli.api :as api]
            [clajent.cli.skills :as skills]
            [clajent.cli.src :as src]
            [clojure.java.io :as io]
            [clojure.java.shell :as shell]
            [clojure.pprint :as pprint]
            [clojure.string :as str]))

(def host "The address the server listens on." "127.0.0.1")

(def api-vars "The clajent.cli.api functions referred into cj.user."
  '[run-recipe recipe-doc skills recipes])

(defn- bb? [] (some? (System/getProperty "babashka.version")))

(defn parse-args
  "Options for cj nrepl arguments: --port N (default 0, a free port) and --jvm."
  [args]
  (loop [[a & more] args opts {:port 0}]
    (case a
      nil opts
      "--jvm" (recur more (assoc opts :jvm? true))
      "--port" (let [n (some-> (first more) parse-long)]
                 (when-not (and n (<= 0 n 65535))
                   (throw (ex-info "--port needs an integer from 0 to 65535"
                                   {:kind :invalid-input :hint "cj nrepl --port 7888"})))
                 (recur (rest more) (assoc opts :port n)))
      (throw (ex-info (str "Unknown nrepl option: " a)
                      {:kind :invalid-input :hint "cj nrepl [--port N] [--jvm]"})))))

(defn repl-ns!
  "cj.user for dir (clajent.cli.api/user-ns!) with api-vars referred."
  [dir]
  (let [the-ns (api/user-ns! dir)]
    (binding [*ns* the-ns] (refer 'clajent.cli.api :only api-vars))
    the-ns))

(defn- start-server [port]
  (if (bb?)
    (let [server ((requiring-resolve 'babashka.nrepl.server/start-server!) {:host host :port port :quiet true})]
      [(:port server) #((requiring-resolve 'babashka.nrepl.server/stop-server!) server)])
    (let [server ((requiring-resolve 'nrepl.server/start-server) :bind host :port port)]
      [(:port server) #((requiring-resolve 'nrepl.server/stop-server) server)])))

(defn start!
  "Start an nREPL server for the absolute directory dir on 127.0.0.1 and
  opts :port (0 picks a free port). Adds dir's source roots to the classpath
  on the calling thread first: on the JVM that is the class loader the
  server's threads, and so every session, inherit. Prepares cj.user and writes
  the port to dir/.nrepl-port. Returns {:port :host :port-file :ns :cwd
  :runtime}, to pass to stop!."
  [dir {:keys [port]}]
  (src/add-to-classpath! (src/roots dir))
  (repl-ns! dir)
  (let [[port close] (start-server (or port 0))
        file (io/file dir ".nrepl-port")]
    (spit file (str port))
    (with-meta {:port port :host host :port-file (.getPath file) :ns 'cj.user
                :cwd dir :runtime (if (bb?) :bb :jvm)}
      {::close close})))

(defn stop!
  "Stop a server from start! and delete its .nrepl-port, unless the file names
  another port by now."
  [server]
  ((::close (meta server)))
  (let [f (io/file (:port-file server))]
    (when (= (str (:port server)) (str/trim (try (slurp f) (catch Exception _ ""))))
      (io/delete-file f true))))

(defn serve!
  "cj nrepl in this process: start! in dir, print the server map as EDN, and
  block until the process is interrupted, then stop! the server."
  [dir opts]
  (let [server (start! dir opts)]
    (.addShutdownHook (Runtime/getRuntime) (Thread. #(stop! server)))
    (pprint/pprint server)
    (flush)
    @(promise)))

(defn absolute-classpath
  "Classpath text with each relative entry resolved against root."
  [root cp]
  (let [sep java.io.File/pathSeparator]
    (str/join sep (for [entry (str/split (str/trim cp) (re-pattern (java.util.regex.Pattern/quote sep)))]
                    (if (.isAbsolute (io/file entry)) entry (.getPath (io/file root entry)))))))

(defn jvm-command
  "The command that runs -main on the JVM with classpath cp."
  [cp port]
  ["clojure" "-Scp" cp "-M" "-m" "clajent.cli.nrepl" "--port" (str port)])

(defn exec-jvm!
  "cj nrepl --jvm: compute the classpath of the :nrepl alias with
  `clojure -Spath` in the clajent installation, then replace this process with
  the JVM, which runs in the same working directory."
  [{:keys [port]}]
  (let [root (or (skills/source-root)
                 (throw (ex-info "cj nrepl --jvm needs clajent's source directory; set CJ_HOME"
                                 {:kind :not-found})))
        {:keys [exit out err]} (try (shell/sh "clojure" "-Spath" "-M:nrepl" :dir (str root))
                                    (catch java.io.IOException e
                                      (throw (ex-info "cj nrepl --jvm needs the clojure command on PATH"
                                                      {:kind :not-found :hint "https://clojure.org/guides/install_clojure"}
                                                      e))))]
    (when-not (zero? exit)
      (throw (ex-info "clojure -Spath -M:nrepl failed" {:kind :failed :exit exit :err (str/trim err) :dir (str root)})))
    ((requiring-resolve 'babashka.process/exec) (jvm-command (absolute-classpath root out) port))))

(defn -main
  "cj nrepl on the JVM in the working directory; cj nrepl --jvm starts it."
  [& args]
  (serve! (System/getProperty "user.dir") (parse-args args)))
