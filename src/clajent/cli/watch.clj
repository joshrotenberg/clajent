(ns clajent.cli.watch
  "cj watch: a supervisor over durable cj runs that makes no model calls.

  A watch reads the durable runs under the runs root (clajent.cli.runs/root)
  that cj run started in one of its projects, a run counting as the project
  of the Git repository it started in, by the repository's main checkout, as
  cj dash counts them (clajent.cli.dash/project-root). Each pass (pass!):

  - resumes a run that reads :interrupted, because its owner process is gone
    (by pid and start time, as clajent.durable/status checks), with cj resume
    ID in the directory it started in (resume-command), as a child process
    with stdin closed and its output appended to ROOT/ID/resume.log. The
    run's restart limit and :on-interrupt and :on-failure policies apply, so a
    run that keeps dying fails with :durable-restart-limit, which the watch
    reports; it resumes only runs that read :interrupted. A watch starts no
    second resume of a run while its first is under way, and the run's owner
    lock refuses any other resume while one owns it. A resume that ends with
    the run still :interrupted at the attempt it started from never started
    the run (the recipe or its directory is gone, say); the watch reports it
    and does not try that run again until its attempts change.
  - reports a :running run with no pending gate whose journal has not grown
    for :stall-ms, once for each last record it stalls at. With
    :restart-stalled?, it stops the run's owner process and that process's
    descendants (SIGTERM, then SIGKILL after stop-wait-ms) and resumes the
    run; the step it stopped in counts as interrupted against its restart
    limit. It never stops this process or one of its ancestors.
  - reports each pending gate of a :running or :waiting run once, with the cj
    respond command that answers it.

  Each event is a map with :event, :at, :id, :recipe and :cwd, and:

    :resumed        :pid :log :attempts     a resume started
    :completed      :exit :log              a run this watch resumed completed
    :failed         :status :kind :error :exit :log
                                            it ended :failed or :cancelled;
                                            :kind is its error's, such as
                                            :durable-restart-limit
    :resume-failed  :exit :log, or :error   a resume ended without starting
                                            the run, or could not start
    :stalled        :updated-at :stalled-ms :current :pid
                                            :current, the steps running
    :restarted      :stopped-pid :pid :log :attempts
                                            a stalled run's owner was stopped
                                            and the run resumed
    :restart-failed :error                  its owner could not be stopped
    :waiting        :gate :message :choices :respond, and :data when the
                    gate has it             a gate waits for an answer

  What a watch has reported lasts as long as the watch, so a new one, and
  each cj watch --once, reports what is current again.

  In a REPL, a schedule can run the passes (clajent.schedule):

    (def w (watch/watcher {:root (runs/default-root) :projects [cwd]}))
    (def s (schedule/create {:handlers {:watch (fn [_ _] (watch/pass! w))}}))
    (schedule/add! s {:id :watch :task :watch :every-ms 60000
                      :at-ms (System/currentTimeMillis)})
    (schedule/start! s)

  Each run's value is the events of its pass."
  (:require [clajent.cli.dash :as dash]
            [clajent.cli.hooks :as hooks]
            [clajent.cli.runs :as runs]
            [clajent.cli.skills :as skills]
            [clajent.durable :as durable]
            [clajent.internal.liveness :as liveness]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import (java.lang ProcessBuilder$Redirect ProcessHandle)
           (java.time Instant)
           (java.util.concurrent TimeUnit)))

(def usage
  "cj watch [--every 60s] [--once] [--project DIR]... [--stall 20m] [--restart-stalled] [--notify CMD] [--install]")

(def default-every-ms "How long cj watch waits between passes without --every." (* 60 1000))

(def default-stall-ms "How long a running run's journal may go without a record before it is reported, without --stall." (* 20 60 1000))

(def stop-wait-ms "How long stopping a stalled run's owner waits after SIGTERM, and then after SIGKILL." 10000)

(def notify-timeout-ms "How long a --notify command may run before it is killed." 30000)

(def log-name "The file in a run's directory that a resume's output is appended to." "resume.log")

;;;; Arguments

(defn- invalid! [message]
  (throw (ex-info message {:kind :invalid-input :hint usage})))

(def ^:private units {"ms" 1 "s" 1000 "m" 60000 "h" 3600000})

(defn parse-duration
  "Milliseconds of a duration such as 500ms, 30s, 20m or 2h; a bare number is
  seconds. nil when text is none of these or is zero."
  [text]
  (when-let [[_ n unit] (and (string? text) (re-matches #"(\d{1,9})(ms|s|m|h)?" text))]
    (let [ms (* (parse-long n) (units (or unit "s")))]
      (when (pos? ms) ms))))

(defn duration-text
  "A positive number of milliseconds as parse-duration reads it, in the
  largest unit that divides it."
  [ms]
  (some (fn [[unit n]] (when (zero? (mod ms n)) (str (quot ms n) unit)))
        [["h" 3600000] ["m" 60000] ["s" 1000] ["ms" 1]]))

(defn parse-args
  "Options for cj watch arguments: :every-ms, :stall-ms, :projects (the
  --project directories as given), :once?, :restart-stalled?, :install? and
  :notify."
  [args]
  (loop [[a & more] args
         opts {:every-ms default-every-ms :stall-ms default-stall-ms :projects []
               :once? false :restart-stalled? false :install? false}]
    (let [value #(let [v (first more)]
                   (if (str/blank? v) (invalid! (str a " needs a value")) v))
          duration #(or (parse-duration (value))
                        (invalid! (str a " needs a duration such as 30s, 20m or 1h")))]
      (case a
        nil (if (and (:once? opts) (:install? opts))
              (invalid! "--install runs the watch on its interval, so it does not take --once")
              opts)
        "--every" (recur (rest more) (assoc opts :every-ms (duration)))
        "--stall" (recur (rest more) (assoc opts :stall-ms (duration)))
        "--project" (recur (rest more) (update opts :projects conj (value)))
        "--notify" (recur (rest more) (assoc opts :notify (value)))
        "--once" (recur more (assoc opts :once? true))
        "--restart-stalled" (recur more (assoc opts :restart-stalled? true))
        "--install" (recur more (assoc opts :install? true))
        (invalid! (str "Unknown watch option: " a))))))

(defn projects
  "The project roots (clajent.cli.dash/project-root) of dirs, relative to cwd,
  or of cwd when dirs is empty. Each must be a directory."
  [cwd dirs]
  (vec (distinct (for [dir (if (seq dirs) dirs [cwd])
                       :let [f (io/file dir) f (if (.isAbsolute f) f (io/file cwd dir))]]
                   (if (.isDirectory f)
                     (dash/project-root (.getCanonicalPath f))
                     (invalid! (str "--project " dir " is not a directory")))))))

;;;; The watcher

(defn resume-command
  "The argv that resumes the durable run id: cj resume ID, with the cj a
  turn's hooks run (clajent.cli.hooks/cj-command)."
  [id]
  [(hooks/cj-command) "resume" id])

(defn watcher
  "A watch over the durable runs under the absolute :root that started in
  :projects, directories that each count as the project-root they are in.
  Options: :stall-ms (default-stall-ms), :restart-stalled? (false), and
  :command, a function of a run id that returns the argv that resumes it
  (default resume-command). Starts nothing; pass! runs a pass."
  [{:keys [root projects] :as options}]
  (when-not (and (string? root) (.isAbsolute (io/file root)))
    (throw (ex-info "A watch needs an absolute :root" {:kind :invalid-input :argument :root})))
  {:root root
   :projects (set (map dash/project-root projects))
   :stall-ms (get options :stall-ms default-stall-ms)
   :restart-stalled? (boolean (:restart-stalled? options))
   :command (or (:command options) #(resume-command %))
   ;; :children, the resumes this watch started, by run id; :reported, what
   ;; it has reported once; :unstarted, run id to the attempts a resume left
   ;; it at without starting it; :roots, directories' project roots.
   :state (atom {:children {} :reported #{} :unstarted {} :roots {}})})

(defn resuming
  "The resumes watcher w started that are still running, as {run-id pid}."
  [w]
  (into {} (for [[id {:keys [^Process process]}] (:children @(:state w))
                 :when (.isAlive process)]
             [id (.pid process)])))

(defn- project-of [w dir]
  (or (get-in @(:state w) [:roots dir])
      (let [root (dash/project-root dir)]
        (swap! (:state w) assoc-in [:roots dir] root)
        root)))

(defn- status-of [w id]
  (try (durable/status {:root (:root w) :id id}) (catch Exception _ nil)))

(defn- statuses
  "The status of each durable run under root, by id; a journal that cannot be
  read is left out."
  [root]
  (->> (.listFiles (io/file root))
       (filter #(.isFile (io/file ^java.io.File % "journal.edn")))
       (map #(.getName ^java.io.File %))
       sort
       (keep #(try (durable/status {:root root :id %}) (catch Exception _ nil)))))

(defn- watched? [w status]
  (let [{:keys [recipe cwd]} (:input status)]
    (and (string? recipe) (string? cwd) (contains? (:projects w) (project-of w cwd)))))

(defn- event [kind status facts]
  (merge {:event kind :at (str (Instant/now)) :id (:id status)
          :recipe (get-in status [:input :recipe]) :cwd (get-in status [:input :cwd])}
         facts))

(defn- once!
  "True the first time watcher w sees key, so its event is reported once."
  [w key]
  (let [[old] (swap-vals! (:state w) update :reported conj key)]
    (not (contains? (:reported old) key))))

(defn- shell-quote [s]
  (str "'" (str/replace (str s) "'" "'\\''") "'"))

;;;; Resuming

(defn- spawn!
  "Start the resume of status's run as a child of watcher w, in the directory
  the run started in. Returns [:resumed facts], or [:resume-failed facts]
  when it cannot start; then the run is not tried again at its attempts."
  [w {:keys [id attempts] :as status}]
  (let [cwd (get-in status [:input :cwd])
        log (str (io/file (:root w) id log-name))
        unstarted! #(swap! (:state w) assoc-in [:unstarted id] attempts)]
    (if-not (.isDirectory (io/file cwd))
      (do (unstarted!) [:resume-failed {:error (str cwd " is not a directory")}])
      (try
        (let [argv ((:command w) id)
              _ (spit log (str "cj watch: " (str/join " " argv) " at " (Instant/now) "\n") :append true)
              process (.start (doto (ProcessBuilder. ^java.util.List argv)
                                (.directory (io/file cwd))
                                (.redirectErrorStream true)
                                (.redirectOutput (ProcessBuilder$Redirect/appendTo (io/file log)))))]
          (.close (.getOutputStream process))
          (swap! (:state w) assoc-in [:children id] {:process process :attempts attempts :log log})
          [:resumed {:pid (.pid process) :log log :attempts attempts}])
        (catch java.io.IOException e
          (unstarted!)
          [:resume-failed {:error (or (ex-message e) (str (class e))) :log log}])))))

(defn- ended
  "The event for the resume of run id that watcher w started and that has
  exited, from the run's status now, or nil."
  [w id {:keys [^Process process attempts log]}]
  (let [status (status-of w id)
        facts {:exit (.exitValue process) :log log}]
    (case (:status status)
      :completed (event :completed status facts)
      (:failed :cancelled)
      (let [{:keys [message data]} (:error status)]
        (event :failed status (cond-> (assoc facts :status (:status status))
                                (:kind data) (assoc :kind (:kind data))
                                (not (str/blank? message)) (assoc :error message))))
      :interrupted (when (= attempts (:attempts status))
                     (swap! (:state w) assoc-in [:unstarted id] attempts)
                     (event :resume-failed status facts))
      nil)))

(defn- collect!
  "Events for the resumes watcher w started that have exited, which it then
  forgets."
  [w]
  (reduce (fn [events [id child]]
            (if (.isAlive ^Process (:process child))
              events
              (do (swap! (:state w) update :children dissoc id)
                  (if-let [e (ended w id child)] (conj events e) events))))
          [] (sort-by key (:children @(:state w)))))

(defn- resume! [w status]
  (let [{:keys [children unstarted]} @(:state w)
        id (:id status)]
    (when-not (or (contains? children id) (= (:attempts status) (get unstarted id)))
      (let [[kind facts] (spawn! w status)]
        [(event kind status facts)]))))

;;;; Stalled runs

(defn- ancestor-or-self? [pid]
  (loop [^ProcessHandle h (ProcessHandle/current)]
    (cond (nil? h) false
          (= pid (.pid h)) true
          :else (recur (.orElse (.parent h) nil)))))

(defn- exited? [handles ms]
  (let [deadline (+ (System/currentTimeMillis) ms)]
    (loop []
      (cond (not-any? #(.isAlive ^ProcessHandle %) handles) true
            (< (System/currentTimeMillis) deadline) (do (Thread/sleep 50) (recur))
            :else false))))

(defn- stop-process!
  "Stop process pid, when it is alive and started at started, and its
  descendants: SIGTERM, then SIGKILL after stop-wait-ms. True once they have
  exited."
  [pid started]
  (let [^ProcessHandle handle (.orElse (ProcessHandle/of pid) nil)]
    (if-not (and handle (liveness/alive? pid started))
      true
      (let [tree (conj (vec (iterator-seq (.iterator (.descendants handle)))) handle)]
        (run! #(.destroy ^ProcessHandle %) tree)
        (or (exited? tree stop-wait-ms)
            (do (run! #(.destroyForcibly ^ProcessHandle %) tree)
                (exited? tree stop-wait-ms)))))))

(defn- restart!
  "Stop the owner of status's stalled run and resume it: a :restarted event,
  :restart-failed when the owner cannot be stopped, or nil when the run no
  longer reads :interrupted once it has."
  [w status {:keys [pid pid-started]}]
  (cond
    (not (integer? pid)) (event :restart-failed status {:error "the journal records no owner process"})
    (ancestor-or-self? pid) (event :restart-failed status {:pid pid :error "the run's owner is this process or one of its ancestors"})
    (not (stop-process! pid pid-started)) (event :restart-failed status {:pid pid :error (str "process " pid " did not exit")})
    :else (let [now (status-of w (:id status))]
            (when (= :interrupted (:status now))
              ;; The owner may be a resume of this watch's, stopped on purpose.
              (swap! (:state w) update :children dissoc (:id status))
              (let [[kind facts] (spawn! w now)]
                (event (if (= :resumed kind) :restarted kind) now (assoc facts :stopped-pid pid)))))))

(defn- epoch-ms [s]
  (try (.toEpochMilli (Instant/parse s)) (catch Exception _ nil)))

(defn- stalled! [w status]
  (let [records (durable/journal {:root (:root w) :id (:id status)})
        updated (:at (peek records))
        stalled-ms (some->> (epoch-ms updated) (- (System/currentTimeMillis)))]
    (when (and stalled-ms (> stalled-ms (:stall-ms w)) (once! w [:stalled (:id status) updated]))
      (let [owner (some #(when (= :durable/attempt (:type %)) %) (rseq records))
            current (->> (:steps status)
                         (keep (fn [[path step]] (when (= :running (:status step)) path)))
                         (sort-by pr-str)
                         vec)]
        (cond-> [(event :stalled status (cond-> {:updated-at updated :stalled-ms stalled-ms :current current}
                                          (:pid owner) (assoc :pid (:pid owner))))]
          (:restart-stalled? w) (conj (restart! w status owner)))))))

;;;; Gates

(defn- pending-gates [status]
  (->> (vals (:gates status))
       (filter #(= :pending (:status %)))
       (sort-by #(pr-str (:path %)))))

(defn- gates! [w status gates]
  (vec (for [{:keys [path message choices data]} gates
             :when (once! w [:gate (:id status) path])]
         (event :waiting status
                (cond-> {:gate path :message message :choices choices
                         :respond (str "cj respond " (:id status) " " (shell-quote (pr-str path)) " CHOICE")}
                  (some? data) (assoc :data data))))))

;;;; Passes

(defn- run-events [w status]
  (let [gates (pending-gates status)]
    (case (:status status)
      :interrupted (resume! w status)
      :running (if (seq gates) (gates! w status gates) (stalled! w status))
      :waiting (gates! w status gates)
      nil)))

(defn pass!
  "One pass of watcher w (see the namespace docstring): the events for the
  resumes it started that have ended, then, run by run in id order, for the
  watched runs under its root. Returns the events, in order."
  [w]
  (let [events (collect! w)]
    (into events
          (comp (filter #(watched? w %)) (mapcat #(remove nil? (run-events w %))))
          (statuses (:root w)))))

;;;; cj watch

(defn notify!
  "Run the shell command cmd (sh -c) with event as one EDN line on stdin,
  discarding its stdout, for at most notify-timeout-ms. A failure is
  reported on stderr, not thrown."
  [cmd event]
  (let [problem! #(binding [*out* *err*] (println "cj: watch: --notify" %))]
    (try
      (let [process (.start (doto (ProcessBuilder. ^java.util.List ["sh" "-c" cmd])
                              (.redirectOutput ProcessBuilder$Redirect/DISCARD)
                              (.redirectError ProcessBuilder$Redirect/INHERIT)))]
        (try (with-open [in (io/writer (.getOutputStream process) :encoding "UTF-8")]
               (.write in (str (pr-str event) "\n")))
             (catch java.io.IOException _ nil))
        (if (.waitFor process (long notify-timeout-ms) TimeUnit/MILLISECONDS)
          (when-not (zero? (.exitValue process))
            (problem! (str "exited " (.exitValue process))))
          (do (.destroyForcibly process)
              (problem! (str "did not exit within " (duration-text notify-timeout-ms))))))
      (catch Exception e (problem! (or (ex-message e) (str (class e))))))))

(defn- emit! [notify event]
  (println (pr-str event))
  (flush)
  (when notify (notify! notify event)))

(defn watch!
  "Run passes of a watcher over :root and :projects with :stall-ms and
  :restart-stalled?, every :every-ms, or one with :once?, printing each event
  as one EDN line on stdout and running the :notify command for it. A pass
  that throws is reported on stderr and the next one runs as usual; with
  :once? it throws. A resume outlives the watch that started it."
  [{:keys [once? every-ms notify] :as opts}]
  (let [w (watcher (select-keys opts [:root :projects :stall-ms :restart-stalled?]))]
    (loop []
      (let [events (if once?
                     (pass! w)
                     (try (pass! w)
                          (catch Exception e
                            (binding [*out* *err*] (println "cj: watch:" (or (ex-message e) (str (class e)))))
                            [])))]
        (run! #(emit! notify %) events))
      (when-not once?
        (Thread/sleep (long every-ms))
        (recur)))))

;;;; Login agent

(def label "The launchd label of the agent cj watch --install writes." "io.github.joshrotenberg.cj-watch")

(def unit-name "The systemd user unit cj watch --install writes." "cj-watch.service")

(def install-env
  "The environment variables a login agent gets from the cj watch --install
  that writes it, when they are set: launchd and systemd start it with
  almost none."
  ["PATH" "XDG_STATE_HOME" "XDG_CONFIG_HOME" "CJ_HOME" "CJ_BIN"])

(defn agent-args
  "The cj arguments a login agent runs: cj watch with opts' interval, stall,
  --restart-stalled and --notify, and a --project for each of projects."
  [opts projects]
  (cond-> ["watch" "--every" (duration-text (:every-ms opts)) "--stall" (duration-text (:stall-ms opts))]
    (:restart-stalled? opts) (conj "--restart-stalled")
    (:notify opts) (into ["--notify" (:notify opts)])
    true (into (mapcat #(vector "--project" %) projects))))

(defn- xml [s]
  (-> (str s) (str/replace "&" "&amp;") (str/replace "<" "&lt;") (str/replace ">" "&gt;") (str/replace "\"" "&quot;")))

(defn plist
  "The launchd agent that runs argv with env from home, appending its output
  to log, at login and again whenever it exits. Its resumes are left running
  when it stops (AbandonProcessGroup)."
  [{:keys [argv env home log]}]
  (str "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
       "<!DOCTYPE plist PUBLIC \"-//Apple//DTD PLIST 1.0//EN\" \"http://www.apple.com/DTDs/PropertyList-1.0.dtd\">\n"
       "<plist version=\"1.0\">\n<dict>\n"
       "  <key>Label</key>\n  <string>" (xml label) "</string>\n"
       "  <key>ProgramArguments</key>\n  <array>\n"
       (apply str (for [a argv] (str "    <string>" (xml a) "</string>\n")))
       "  </array>\n"
       "  <key>EnvironmentVariables</key>\n  <dict>\n"
       (apply str (for [[k v] (sort env)] (str "    <key>" (xml k) "</key>\n    <string>" (xml v) "</string>\n")))
       "  </dict>\n"
       "  <key>WorkingDirectory</key>\n  <string>" (xml home) "</string>\n"
       "  <key>RunAtLoad</key>\n  <true/>\n"
       "  <key>KeepAlive</key>\n  <true/>\n"
       "  <key>AbandonProcessGroup</key>\n  <true/>\n"
       "  <key>StandardOutPath</key>\n  <string>" (xml log) "</string>\n"
       "  <key>StandardErrorPath</key>\n  <string>" (xml log) "</string>\n"
       "</dict>\n</plist>\n"))

(defn- unit-quote [s]
  (str "\"" (-> s (str/replace "\\" "\\\\") (str/replace "\"" "\\\"") (str/replace "%" "%%")) "\""))

(defn systemd-unit
  "The systemd user unit that runs argv with env from the home directory,
  appending its output to log, at login and again when it exits. Stopping it
  stops only the watch, not its resumes (KillMode=process)."
  [{:keys [argv env log]}]
  (let [log (str/replace log "%" "%%")]
    (str "[Unit]\n"
         "Description=cj watch: resume interrupted durable cj runs, report stalled runs and gates\n\n"
         "[Service]\n"
         "ExecStart=" (str/join " " (map #(unit-quote (str/replace % "$" "$$")) argv)) "\n"
         (apply str (for [[k v] (sort env)] (str "Environment=" (unit-quote (str k "=" v)) "\n")))
         "WorkingDirectory=%h\n"
         "Restart=always\n"
         "RestartSec=10\n"
         "KillMode=process\n"
         "StandardOutput=append:" log "\n"
         "StandardError=append:" log "\n\n"
         "[Install]\n"
         "WantedBy=default.target\n")))

(defn install!
  "Write the login agent that runs the absolute :cj with :args and :env,
  appending its output to :log: a launchd agent in
  :home/Library/LaunchAgents when :os-name starts with Mac, a systemd user
  unit in :config-home/systemd/user when it starts with Linux. Replaces one
  written before. Returns {:path :log :args :replaced? :start :remove}, with
  the shell commands that start the agent now (it also starts at the next
  login) and that remove it; it does not start it."
  [{:keys [os-name home config-home cj args env log]}]
  (when-not (and (string? cj) (.isAbsolute (io/file cj)))
    (throw (ex-info (str "cj watch --install needs cj's absolute path, not " (pr-str cj))
                    {:kind :not-found :hint "set CJ_BIN to the cj executable"})))
  (let [mac? (str/starts-with? (str os-name) "Mac")
        file (cond mac? (io/file home "Library" "LaunchAgents" (str label ".plist"))
                   (str/starts-with? (str os-name) "Linux") (io/file config-home "systemd" "user" unit-name)
                   :else (throw (ex-info (str "cj watch --install writes a launchd agent on macOS or a systemd unit on Linux, not on " os-name)
                                         {:kind :unsupported})))
        path (.getPath file)
        spec {:argv (into [cj] args) :env env :home home :log log}
        replaced? (.exists file)]
    (io/make-parents file)
    (io/make-parents (io/file log))
    (spit file (if mac? (plist spec) (systemd-unit spec)))
    (merge {:path path :log log :args (vec args) :replaced? replaced?}
           (if mac?
             {:start (str "launchctl bootout gui/$(id -u)/" label " 2>/dev/null; launchctl bootstrap gui/$(id -u) " (shell-quote path))
              :remove (str "launchctl bootout gui/$(id -u)/" label "; rm " (shell-quote path))}
             {:start (str "systemctl --user daemon-reload && systemctl --user enable " unit-name
                          " && systemctl --user restart " unit-name)
              :remove (str "systemctl --user disable --now " unit-name "; rm " (shell-quote path)
                           "; systemctl --user daemon-reload")}))))

(defn command
  "cj watch ARGS from cwd: with --install, install! the login agent for them
  and return its report; otherwise watch! this process's durable runs and
  return nil."
  [cwd args]
  (let [opts (parse-args args)
        dirs (projects cwd (:projects opts))]
    (if (:install? opts)
      (install! {:os-name (System/getProperty "os.name")
                 :home (System/getProperty "user.home")
                 :config-home (.getPath (.getParentFile (skills/config-dir)))
                 :cj (hooks/cj-command)
                 :args (agent-args opts dirs)
                 :env (into {} (keep #(when-let [v (not-empty (System/getenv %))] [% v])) install-env)
                 :log (.getPath (io/file (.getParentFile (io/file (runs/default-root))) "watch.log"))})
      (watch! (assoc opts :root (runs/default-root) :projects dirs)))))
