(ns clajent.cli-watch-test
  (:require [clajent.cli-support :refer [cj! cut-journal! recipe! run-id]]
            [clajent.cli.nrepl :as nrepl]
            [clajent.cli.runs :as runs]
            [clajent.cli.skills :as skills]
            [clajent.cli.watch :as watch]
            [clajent.durable :as durable]
            [clajent.run-test :refer [collect]]
            [clajent.schedule :as schedule]
            [clajent.tools-test-support :refer [with-directory error-data]]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.java.shell :as shell]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- with-runs
  "Call (f dir root user) with an empty user layer at user and durable runs
  kept under root; dir is the project cj runs in."
  [f]
  (with-directory
    (fn [tmp]
      (let [dir (str tmp "/project") root (str tmp "/runs") user (str tmp "/user")]
        (.mkdirs (io/file dir))
        (with-redefs [skills/config-dir (constantly (io/file user))
                      runs/root (constantly root)]
          (f dir root user))))))

(defn- wait-for [f]
  (let [deadline (+ (System/currentTimeMillis) 60000)]
    (loop []
      (or (f) (if (< (System/currentTimeMillis) deadline)
                (do (Thread/sleep 20) (recur))
                (throw (ex-info "Observation did not arrive" {})))))))

(defn- facts [events] (mapv #(dissoc % :at) events))

;; Resumes run in host processes, as durable_test's crash simulation does:
;; this suite's runtime with clajent on the classpath by absolute path, since
;; a host runs in the run's directory.

(def ^:private src-dir (.getCanonicalPath (io/file "src")))

(def ^:private classpath
  (nrepl/absolute-classpath (System/getProperty "user.dir") (System/getProperty "java.class.path")))

(defn- host-command [code]
  (let [command (.orElse (.command (.info (java.lang.ProcessHandle/current))) nil)]
    (if (System/getProperty "babashka.version")
      [(or command "bb") "-cp" src-dir "-e" code]
      [(or command "java") "-cp" classpath "clojure.main" "-e" code])))

(defn- host-code
  "Code that runs form with the user layer at user, then exits 0, or 1 with
  the error on stderr when it throws."
  [user form]
  (format "(require '[clajent.cli.runs :as runs] '[clajent.cli.skills :as skills])
(let [status (with-redefs [skills/config-dir (constantly (java.io.File. %s))]
               (try (prn %s) 0
                    (catch Exception e (binding [*out* *err*] (println \"cj:\" (ex-message e)) (prn (ex-data e))) 1)))]
  (shutdown-agents)
  (System/exit status))"
          (pr-str user) form))

(defn- resume-command
  "A watch's :command: cj resume ID as cj runs it, in a host process."
  [root user]
  (fn [id] (host-command (host-code user (format "(runs/resume! {:root %s :cwd (System/getProperty \"user.dir\") :id %s})"
                                                 (pr-str root) (pr-str id))))))

(defn- step-b-started? [record] (= {:type :step/started :path [:b]} (select-keys record [:type :path])))

(defn- interrupted-run!
  "Run recipe in dir, then cut its journal back to the start of step :b, as
  its host killed there leaves it. Returns the run's id."
  [dir root recipe]
  (let [id (run-id (:err (cj! dir "run" recipe)))]
    (cut-journal! (io/file root id "journal.edn") step-b-started?)
    (is (= :interrupted (:status (durable/status {:root root :id id}))))
    id))

(defn- steps-recipe
  "Two steps; on a retry, step :b marks resumed and waits for release."
  [resumed release]
  (str "(ns t.watch-steps \"Two steps.\" {:cj/durable true}\n"
       "  (:require [clajent.cli.runs :as runs]))\n"
       "(defn -main [& _]\n"
       "  (let [a (runs/step :a (fn [] 1))]\n"
       "    (runs/step :b (fn []\n"
       "                    (when (runs/retry?)\n"
       "                      (spit " (pr-str (str resumed)) " \"\")\n"
       "                      (while (not (.exists (java.io.File. " (pr-str (str release)) "))) (Thread/sleep 20)))\n"
       "                    {:sum (inc a)}))))\n"))

(deftest arguments
  (is (= {:every-ms 60000 :stall-ms 1200000 :projects [] :once? false :restart-stalled? false :install? false}
         (watch/parse-args [])))
  (is (= {:every-ms 300000 :stall-ms 5400000 :projects ["a" "b"] :once? true :restart-stalled? true
          :install? false :notify "cat"}
         (watch/parse-args ["--every" "5m" "--stall" "90m" "--project" "a" "--project" "b" "--once"
                            "--restart-stalled" "--notify" "cat"])))
  (is (= [500 30000 1200000 7200000 15000] (map watch/parse-duration ["500ms" "30s" "20m" "2h" "15"])))
  (is (every? nil? (map watch/parse-duration ["0" "0s" "1d" "-5" "x" "" nil "9999999999h"])))
  (is (= ["1h" "20m" "1500ms" "45s"] (map watch/duration-text [3600000 1200000 1500 45000])))
  (doseq [args [["--every"] ["--every" "soon"] ["--stall" "0"] ["--project"] ["--notify" " "]
                ["--once" "--install"] ["--nope"]]]
    (is (= :invalid-input (:kind (error-data #(watch/parse-args args)))) (pr-str args)))
  (with-directory
    (fn [tmp]
      (.mkdirs (io/file tmp "a"))
      (is (= [tmp] (watch/projects tmp [])) "the current directory by default")
      (is (= [(str tmp "/a")] (watch/projects tmp ["a" (str tmp "/a")])))
      (is (= :invalid-input (:kind (error-data #(watch/projects tmp ["missing"])))))))
  (is (= ["/abs/cj" "resume" "run-1"] (with-redefs [clajent.cli.hooks/cj-command (constantly "/abs/cj")]
                                        (watch/resume-command "run-1")))))

(deftest resumes-an-interrupted-run-once
  (with-runs
    (fn [dir root user]
      (let [resumed (io/file dir "resumed") release (io/file dir "release")]
        (recipe! (str dir "/.cj") "steps" (steps-recipe resumed release))
        (let [id (interrupted-run! dir root "steps")
              log (str (io/file root id "resume.log"))
              w (watch/watcher {:root root :projects [dir] :command (resume-command root user)})
              [e & more] (watch/pass! w)]
          (testing "a run whose owner is gone is resumed in its directory, with its output in the run's log"
            (is (nil? more))
            (is (= {:event :resumed :id id :recipe "steps" :cwd dir :attempts 1 :log log} (dissoc e :at :pid)))
            (is (= {id (:pid e)} (watch/resuming w))))
          (testing "no second resume starts while the first is under way"
            (is (= [] (watch/pass! w)))
            (wait-for #(.exists resumed))
            (is (= :running (:status (durable/status {:root root :id id}))))
            (is (= [] (watch/pass! w)))
            (is (= [] (watch/pass! (watch/watcher {:root root :projects [dir] :command (constantly ["false"])})))
                "another watch sees it running")
            (is (= :durable-running (:kind (error-data #(runs/resume! {:root root :cwd dir :id id}))))
                "and the run's owner lock refuses any other resume"))
          (spit release "")
          (wait-for #(empty? (watch/resuming w)))
          (testing "the watch reports how the run it resumed ended"
            (is (= [{:event :completed :id id :recipe "steps" :cwd dir :exit 0 :log log}] (facts (watch/pass! w))))
            (is (= {:status :completed :attempts 2 :value {:sum 2}}
                   (select-keys (durable/status {:root root :id id}) [:status :attempts :value])))
            (is (str/starts-with? (slurp log) "cj watch: ")))
          (is (= [] (watch/pass! w))))))))

(deftest a-run-past-its-restart-limit-is-reported-not-retried
  (with-runs
    (fn [dir root user]
      (recipe! (str dir "/.cj") "limited"
               (str "(ns t.watch-limited \"A step that may not restart.\" {:cj/durable true}\n"
                    "  (:require [clajent.cli.runs :as runs] [clajent.task :as task]))\n"
                    "(defn -main [& _]\n"
                    "  (runs/step :a (fn [] 1))\n"
                    "  (task/run! (runs/context) {:key :b :restart-limit 0} (fn [_] 2)))\n"))
      (let [id (interrupted-run! dir root "limited")
            w (watch/watcher {:root root :projects [dir] :command (resume-command root user)})]
        (is (= [:resumed] (mapv :event (watch/pass! w))))
        (wait-for #(empty? (watch/resuming w)))
        (is (= [{:event :failed :id id :recipe "limited" :cwd dir :status :failed :kind :durable-restart-limit
                 :error "Durable step exceeded its restart limit" :exit 1 :log (str (io/file root id "resume.log"))}]
               (facts (watch/pass! w))))
        (is (= [] (watch/pass! w)) "a failed run is not resumed")
        (is (= {} (watch/resuming w)))
        (is (= 2 (:attempts (durable/status {:root root :id id}))))))))

(deftest a-resume-that-does-not-start-the-run-is-not-tried-again
  (with-runs
    (fn [dir root _]
      (recipe! (str dir "/.cj") "steps" (steps-recipe (io/file dir "resumed") (io/file dir "release")))
      (let [id (interrupted-run! dir root "steps")
            log (str (io/file root id "resume.log"))
            w (watch/watcher {:root root :projects [dir] :command (constantly ["sh" "-c" "echo no recipe; exit 3"])})]
        (is (= [:resumed] (mapv :event (watch/pass! w))))
        (wait-for #(empty? (watch/resuming w)))
        (testing "a resume that exits with the run still at its attempt is reported"
          (is (= [{:event :resume-failed :id id :recipe "steps" :cwd dir :exit 3 :log log}] (facts (watch/pass! w))))
          (is (str/includes? (slurp log) "no recipe\n"))
          (is (= [] (watch/pass! w)))
          (is (= :interrupted (:status (durable/status {:root root :id id})))))
        (testing "as is one whose command cannot start"
          (let [w (watch/watcher {:root root :projects [dir] :command (constantly ["/no/such/cj"])})
                [e & more] (watch/pass! w)]
            (is (nil? more))
            (is (= {:event :resume-failed :id id :recipe "steps" :cwd dir :log log} (dissoc e :at :error)))
            (is (string? (:error e)))
            (is (= [] (watch/pass! w)))))
        (testing "and one whose directory is gone"
          (let [other (str (.getParent (io/file dir)) "/other")]
            (recipe! (str other "/.cj") "steps" (steps-recipe (io/file other "resumed") (io/file other "release")))
            (let [gone (interrupted-run! other root "steps")
                  w (watch/watcher {:root root :projects [other] :command (constantly ["false"])})]
              (run! #(.delete ^java.io.File %) (reverse (file-seq (io/file other))))
              (is (= [{:event :resume-failed :id gone :recipe "steps" :cwd other :error (str other " is not a directory")}]
                     (facts (watch/pass! w))))
              (is (= [] (watch/pass! w))))))))))

(defn- write-journal!
  "Write records as a run's owner would have, with an old :at."
  [root id records]
  (let [file (io/file root id "journal.edn")]
    (io/make-parents file)
    (spit file (apply str (map #(str (pr-str (assoc % :at "2020-01-01T00:00:00Z")) "\n") records)))))

(deftest a-stalled-run-is-reported-once
  (with-runs
    (fn [dir root _]
      ;; A live process other than this one owns the run: the suite's parent.
      (let [parent (.orElse (.parent (java.lang.ProcessHandle/current)) nil)
            started (some-> (.orElse (.startInstant (.info parent)) nil) str)]
        (write-journal! root "stuck" [(cond-> {:type :durable/attempt :id "stuck" :name "stuck" :attempt 1 :run-id "run-1"
                                               :input {:recipe "stuck" :args [] :cwd dir} :pid (.pid parent)}
                                        started (assoc :pid-started started))
                                      {:type :step/started :path [:work] :attempt 1}])
        (is (= :running (:status (durable/status {:root root :id "stuck"}))))
        (let [w (watch/watcher {:root root :projects [dir]})
              [e & more] (watch/pass! w)]
          (testing "a running run whose journal has not grown for the stall time is reported, with its owner and steps"
            (is (nil? more))
            (is (= {:event :stalled :id "stuck" :recipe "stuck" :cwd dir :updated-at "2020-01-01T00:00:00Z"
                    :current [[:work]] :pid (.pid parent)}
                   (dissoc e :at :stalled-ms)))
            (is (< watch/default-stall-ms (:stalled-ms e))))
          (is (= [] (watch/pass! w)) "once for the record it stalls at"))
        (is (= [] (watch/pass! (watch/watcher {:root root :projects [dir] :stall-ms (* 100 365 24 60 60 1000)}))))
        (is (.isAlive parent) "without --restart-stalled nothing is stopped")
        (testing "--restart-stalled never stops an ancestor of the watch"
          (is (= [[:stalled nil] [:restart-failed "the run's owner is this process or one of its ancestors"]]
                 (mapv (juxt :event :error) (watch/pass! (watch/watcher {:root root :projects [dir] :restart-stalled? true})))))
          (is (.isAlive parent)))))))

(deftest restart-stalled-stops-the-owner-and-resumes-the-run
  (with-runs
    (fn [dir root user]
      (let [ready (io/file dir "ready")]
        (recipe! (str dir "/.cj") "slow"
                 (str "(ns t.watch-slow \"Hangs in its step until it is restarted.\" {:cj/durable true}\n"
                      "  (:require [clajent.cli.runs :as runs]))\n"
                      "(defn -main [& _]\n"
                      "  (runs/step :work (fn []\n"
                      "                     (when-not (runs/retry?)\n"
                      "                       (spit " (pr-str (str ready)) " \"\")\n"
                      "                       (while true (Thread/sleep 50)))\n"
                      "                     :done)))\n"))
        (let [code (host-code user (format "(runs/run-recipe! {:root %s :cwd %s :entry (skills/find-entry (skills/discover %s :recipes) \"slow\") :args []})"
                                           (pr-str root) (pr-str dir) (pr-str dir)))
              host (.start (doto (ProcessBuilder. ^java.util.List (host-command code))
                             (.redirectErrorStream true)
                             (.redirectOutput (io/file dir "host.log"))))]
          (try
            (wait-for #(.exists ready))
            (Thread/sleep 10)
            (let [id (:id (first (durable/runs root)))
                  log (str (io/file root id "resume.log"))
                  w (watch/watcher {:root root :projects [dir] :stall-ms 0 :restart-stalled? true
                                    :command (resume-command root user)})
                  [stalled restarted & more] (watch/pass! w)]
              (testing "the stalled run's owner is stopped and the run resumed"
                (is (nil? more))
                (is (= {:event :stalled :id id :current [[:work]] :pid (.pid host)}
                       (select-keys stalled [:event :id :current :pid])))
                (is (= {:event :restarted :id id :recipe "slow" :cwd dir :stopped-pid (.pid host) :attempts 1 :log log}
                       (dissoc restarted :at :pid)))
                (is (not (.isAlive host))))
              (wait-for #(empty? (watch/resuming w)))
              (testing "and the restart counts as an interrupted start of its step"
                (is (= [:completed] (mapv :event (watch/pass! w))))
                (let [status (durable/status {:root root :id id})]
                  (is (= {:status :completed :attempts 2 :value :done} (select-keys status [:status :attempts :value])))
                  (is (= 1 (get-in status [:steps [:work] :interrupted]))))))
            (finally
              (.destroyForcibly host)
              (.waitFor host))))))))

(def ^:private gated
  (str "(ns t.watch-gated \"Asks before merging.\" {:cj/durable true}\n"
       "  (:require [clajent.cli.runs :as runs] [clajent.durable :as durable]))\n"
       "(defn -main [& _]\n"
       "  {:choice (durable/gate! (runs/context) {:key :merge :message \"Merge?\" :choices [\"merge\" \"close\"]})})\n"))

(deftest a-waiting-gate-is-reported-once
  (with-runs
    (fn [dir root _]
      (recipe! (str dir "/.cj") "gated" gated)
      (let [id (run-id (:err (cj! dir "run" "gated")))
            w (watch/watcher {:root root :projects [dir] :command (constantly ["false"])})
            [e & more] (watch/pass! w)]
        (testing "a gate waiting for an answer is reported with the command that answers it"
          (is (nil? more))
          (is (= {:event :waiting :id id :recipe "gated" :cwd dir :gate [:merge] :message "Merge?"
                  :choices ["merge" "close"] :respond (str "cj respond " id " '[:merge]' CHOICE")}
                 (dissoc e :at)))
          (is (= [] (watch/pass! w))))
        (testing "the command is one shell words make cj respond's arguments of"
          (let [words (:out (shell/sh "sh" "-c" (str "for a in " (subs (str/replace (:respond e) "CHOICE" "merge") 3)
                                                     "; do echo \"$a\"; done")))
                argv (str/split-lines words)]
            (is (= ["respond" id "[:merge]" "merge"] argv))
            (is (= {:id id :gate [:merge] :choice "merge"} (select-keys (edn/read-string (:out (apply cj! dir argv))) [:id :gate :choice])))))
        (testing "a waiting run is not resumed, and an answered gate is not reported"
          (is (= [] (watch/pass! w)))
          (is (= [] (watch/pass! (watch/watcher {:root root :projects [dir] :command (constantly ["false"])})))))
        (testing "runs of other projects are not watched"
          (cj! dir "run" "gated")
          (is (= [] (watch/pass! (watch/watcher {:root root :projects [(.getParent (io/file dir))]})))))))))

(deftest once-from-cj
  (with-runs
    (fn [dir root user]
      (let [release (io/file dir "release")
            events (io/file dir "events.edn")]
        (spit release "")
        (recipe! (str dir "/.cj") "steps" (steps-recipe (io/file dir "resumed") release))
        (recipe! (str dir "/.cj") "gated" gated)
        (let [gate (run-id (:err (cj! dir "run" "gated")))
              steps (interrupted-run! dir root "steps")
              r (with-redefs [watch/resume-command (resume-command root user)]
                  (cj! dir "watch" "--once" "--notify" (str "cat >> '" events "'")))
              printed (mapv edn/read-string (str/split-lines (:out r)))]
          (testing "cj watch --once runs one pass over this project and prints one EDN line per event"
            (is (= [[:waiting gate] [:resumed steps]] (mapv (juxt :event :id) printed)))
            (is (= "" (:err r))))
          (testing "--notify gets each event as EDN on stdin"
            (is (= printed (mapv edn/read-string (str/split-lines (slurp events))))))
          (testing "a resume it started finishes after it has exited"
            (wait-for #(= :completed (:status (durable/status {:root root :id steps}))))))
        (is (= :invalid-input (:kind (error-data #(cj! dir "watch" "--once" "--nope")))))
        (is (str/includes? (:out (cj! dir "watch" "--help")) "cj watch [--every 60s]"))))))

(deftest install-writes-a-login-agent
  (with-directory
    (fn [home]
      (let [opts (watch/parse-args ["--every" "2m" "--restart-stalled" "--notify" "echo $X 5%"])
            args (watch/agent-args opts ["/w/a b" "/w/c"])
            log (str home "/state/cj/watch.log")
            base {:home home :config-home (str home "/.config") :cj "/opt/cj/bin/cj" :args args
                  :env {"PATH" "/usr/bin:/opt/bin"} :log log}]
        (is (= ["watch" "--every" "2m" "--stall" "20m" "--restart-stalled" "--notify" "echo $X 5%"
                "--project" "/w/a b" "--project" "/w/c"]
               args))
        (testing "a launchd agent on macOS"
          (let [r (watch/install! (assoc base :os-name "Mac OS X"))
                plist (slurp (:path r))]
            (is (= {:path (str home "/Library/LaunchAgents/io.github.joshrotenberg.cj-watch.plist") :log log :args args :replaced? false}
                   (select-keys r [:path :log :args :replaced?])))
            (is (str/includes? plist (str "<array>\n    <string>/opt/cj/bin/cj</string>\n    <string>watch</string>\n"
                                          "    <string>--every</string>\n    <string>2m</string>\n")))
            (is (str/includes? plist "<string>echo $X 5%</string>\n    <string>--project</string>\n    <string>/w/a b</string>"))
            (is (str/includes? plist "<key>PATH</key>\n    <string>/usr/bin:/opt/bin</string>"))
            (is (str/includes? plist "<key>AbandonProcessGroup</key>\n  <true/>"))
            (is (str/includes? plist (str "<key>StandardOutPath</key>\n  <string>" log "</string>")))
            (is (.isDirectory (io/file home "state" "cj")))
            (is (str/includes? (:start r) (str "launchctl bootstrap gui/$(id -u) '" (:path r) "'")))
            (is (= (str "launchctl bootout gui/$(id -u)/io.github.joshrotenberg.cj-watch; rm '" (:path r) "'") (:remove r)))
            (is (true? (:replaced? (watch/install! (assoc base :os-name "Mac OS X")))))))
        (testing "a systemd user unit on Linux"
          (let [r (watch/install! (assoc base :os-name "Linux"))
                unit (slurp (:path r))]
            (is (= (str home "/.config/systemd/user/cj-watch.service") (:path r)))
            (is (str/includes? unit (str "ExecStart=\"/opt/cj/bin/cj\" \"watch\" \"--every\" \"2m\" \"--stall\" \"20m\" "
                                         "\"--restart-stalled\" \"--notify\" \"echo $$X 5%%\" \"--project\" \"/w/a b\"")))
            (is (str/includes? unit "Environment=\"PATH=/usr/bin:/opt/bin\"\n"))
            (is (str/includes? unit "KillMode=process\n"))
            (is (str/includes? unit (str "StandardOutput=append:" log "\n")))
            (is (str/includes? (:start r) "systemctl --user enable cj-watch.service"))
            (is (str/includes? (:remove r) "systemctl --user disable --now cj-watch.service"))))
        (testing "nowhere else, and only with cj's absolute path"
          (is (= :unsupported (:kind (error-data #(watch/install! (assoc base :os-name "Windows 11"))))))
          (is (= :not-found (:kind (error-data #(watch/install! (assoc base :os-name "Linux" :cj "cj")))))))))))

(deftest passes-run-under-a-schedule
  (with-runs
    (fn [dir root _]
      (recipe! (str dir "/.cj") "gated" gated)
      (let [id (run-id (:err (cj! dir "run" "gated")))
            w (watch/watcher {:root root :projects [dir]})
            s (schedule/create {:handlers {:watch (fn [_ _] (watch/pass! w))}})]
        (try
          (schedule/add! s {:id :watch :task :watch :at-ms 0 :every-ms 60000})
          (is (= [:started] (mapv :action (schedule/tick! s))))
          (is (= [[:waiting id]] (mapv (juxt :event :id) (:value (collect (schedule/run-handle s :watch))))))
          (finally (schedule/close! s {:cancel? true})))))))
