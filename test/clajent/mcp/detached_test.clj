(ns clajent.mcp.detached-test
  "The reference launcher (clajent.internal.detached), and detached runs across
  real processes: a parent process spawns a run and exits, a worker process
  runs it, and this process observes it through its own store connection. The
  process tests need Babashka with pod-sqlite on the PATH and are skipped
  elsewhere."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [clajent.internal.detached :as detached]
            [clajent.mcp.engine :as e]
            [clajent.mcp.store :as store]))

(def fake (.getCanonicalPath (io/file "test/fixtures/fake-claude")))
(def cwd (System/getProperty "user.dir"))
(def classpath (str (.getCanonicalPath (io/file "src")) ":" (.getCanonicalPath (io/file "test"))))

(defn- on-path? [cmd]
  (some #(.canExecute (io/file % cmd)) (str/split (or (System/getenv "PATH") "") #":")))

(def sqlite?
  (and (System/getProperty "babashka.version") (on-path? "pod-sqlite")))

(defn- temp-dir []
  (.toFile (java.nio.file.Files/createTempDirectory "detached" (make-array java.nio.file.attribute.FileAttribute 0))))

;; The launcher

(deftest the-launch-argument-vector-is-a-vector-never-a-shell-string
  (let [argv ["bb" "-m" "x" "--token" "a b; rm -rf /"]]
    (is (= ["/usr/bin/setsid" "bb" "-m" "x" "--token" "a b; rm -rf /"] (detached/launch-argv "/usr/bin/setsid" argv)))
    (let [wrapped (detached/launch-argv nil argv)]
      (is (= ["/bin/sh" "-c"] (take 2 wrapped)))
      (is (= argv (vec (drop 4 wrapped))) "the command reaches the shell as positional parameters"))))

(deftest the-launcher-refuses-what-it-cannot-use
  (is (thrown-with-msg? Exception #"command" (detached/launcher {:command "bb" :log-dir "x"})))
  (is (thrown-with-msg? Exception #"command" (detached/launcher {:command [] :log-dir "x"})))
  (is (thrown-with-msg? Exception #"log-dir" (detached/launcher {:command ["bb"]})))
  (testing "a platform that is not POSIX"
    (let [os (System/getProperty "os.name")]
      (try (System/setProperty "os.name" "Windows 11")
           (is (thrown-with-msg? Exception #"POSIX" (detached/launcher {:command ["bb"] :log-dir "x"})))
           (finally (System/setProperty "os.name" os))))))

(deftest the-launcher-starts-the-command-with-references-and-a-private-log
  (let [dir (temp-dir)
        out (io/file dir "out")
        launch (detached/launcher {:command ["/bin/sh" "-c" "echo \"$@\"; cat >/dev/null; echo done" "sh"]
                                   :log-dir (str (io/file dir "logs"))})]
    (is (nil? (launch {:store {:store :sqlite :db "/x/runs.db"} :run "run/1" :token "tok"})))
    (let [log (io/file dir "logs" "run_1.log")]
      (loop [n 0]
        (when (and (< n 100) (not (str/includes? (if (.exists log) (slurp log) "") "done")))
          (Thread/sleep 50) (recur (inc n))))
      (is (= "--store {:store :sqlite, :db \"/x/runs.db\"} --run run/1 --token tok\ndone\n" (slurp log))
          "arguments arrive as given, stdin is closed, output goes to the log")
      (is (= "rw-------" (java.nio.file.attribute.PosixFilePermissions/toString
                          (java.nio.file.Files/getPosixFilePermissions (.toPath log) (make-array java.nio.file.LinkOption 0))))))
    (is (not (.exists out)))))

;; Across processes

(defn- run-bb
  "bb -e form as a process; its stdout is read to the end (the form exits)."
  [form]
  (let [p (.start (doto (ProcessBuilder. ^java.util.List ["bb" "-cp" classpath "-e" form])
                    (.directory (io/file cwd))
                    (.redirectErrorStream true)))
        out (future (slurp (.getInputStream p)))]
    (if (.waitFor p 60 java.util.concurrent.TimeUnit/SECONDS)
      (str/trim (deref out 10000 ""))
      (do (.destroyForcibly p) (throw (ex-info "the parent process did not exit" {}))))))

(defn- parent-form
  "The parent process's program. Options: :hold true keeps the process alive
  after the spawn (to be killed from outside), :delay-s delays the worker's
  start by that many seconds, :expiry-ms sets the launch expiry."
  [db log-dir prompt & [{:keys [hold delay-s expiry-ms]}]]
  (str "(require '[clajent.mcp.engine :as e] '[clajent.mcp.store :as store] '[clajent.internal.detached :as d])"
       "(let [s (store/sqlite {:db " (pr-str db) "})"
       "      g (e/engine (merge {:store s :execution-options {:binary " (pr-str fake) "}"
       "                   :launcher (d/launcher {:command "
       (pr-str (into (if delay-s ["/bin/sh" "-c" (str "sleep " delay-s "; exec \"$@\"") "sh"] [])
                     ["bb" "-cp" classpath "-m" "clajent.mcp.worker"]))
       "                                          :log-dir " (pr-str log-dir) "})}"
       "                  " (if expiry-ms (str "{:launch-expiry-ms " expiry-ms "}") "{}") "))"
       "      snap (e/spawn g {:provider \"claude\" :cwd " (pr-str cwd) " :prompt " (pr-str prompt) " :detached true})]"
       "  (println (pr-str [(:run snap) (:state snap)]))"
       "  (flush)"
       (when hold "  (Thread/sleep 600000)")
       "  (System/exit 0))"))

(defn- spawn-in-parent
  "[run state] as the exited parent process saw them."
  [db log-dir prompt]
  (read-string (last (str/split-lines (run-bb (parent-form db log-dir prompt))))))

(defn- start-parent-group
  "Start the parent process as the leader of a process group of its own (a
  shell with job control runs it in the background), without waiting for it.
  Returns {:process :pgid :await-run}, await-run reading [run state] within a
  deadline, or nil."
  [form]
  (let [p (.start (doto (ProcessBuilder. ^java.util.List
                                         ["/bin/sh" "-c" "set -m; bb -cp \"$1\" -e \"$2\" & echo \"pgid=$!\"; wait" "sh" classpath form])
                    (.directory (io/file cwd))
                    (.redirectErrorStream true)))
        reader (java.io.BufferedReader. (java.io.InputStreamReader. (.getInputStream p)))
        next-line (fn [ms] (let [f (future (.readLine reader))] (deref f ms nil)))
        pgid (some->> (next-line 30000) (re-find #"pgid=(\d+)") second)
        line (when pgid (next-line 60000))]
    {:process p :pgid pgid :run-state (some-> line read-string)}))

(defn- await-until
  "Poll (f) every 50 ms, up to ms, until it is truthy; its value, or nil."
  [f ms]
  (let [end (+ (System/currentTimeMillis) ms)]
    (loop []
      (or (f)
          (when (< (System/currentTimeMillis) end) (Thread/sleep 50) (recur))))))

(defn- worker-pid
  "The pid of the worker once it has claimed run rid (before that, the owner
  is the process that started it), or nil."
  [s rid]
  (await-until #(let [r (store/run s rid)] (when (= "running" (:state r)) (-> r :owner :pid))) 30000))

(defn- kill-tree!
  "Kill the worker pid and its process group (the launcher made it the leader
  of one), which holds the provider it started."
  [pid]
  (doseq [target [(str "-" pid) (str pid)]]
    (let [p (.start (doto (ProcessBuilder. ^java.util.List ["kill" "-KILL" target])
                          (.redirectErrorStream true)
                          (.redirectOutput (java.lang.ProcessBuilder$Redirect/to (io/file "/dev/null")))))]
      (when-not (.waitFor p 10 java.util.concurrent.TimeUnit/SECONDS) (.destroyForcibly p)))))

(deftest detached-runs-outlive-the-process-that-started-them
  (if sqlite?
    (let [dir (temp-dir)
          db (str (io/file dir "runs.db"))
          logs (str (io/file dir "logs"))
          s (store/sqlite {:db db})
          g (e/engine {:store s :execution-options {:binary fake}})
          pids (atom [])]
      (try
        (testing "a run finishes in its worker after the starting process has exited"
          (let [[rid state] (spawn-in-parent db logs "sleep 2")
                seen (atom [state])
                note! #(let [st (:state (e/inspect g rid))] (when-not (= st (last @seen)) (swap! seen conj st)) st)]
            (is (= "starting" state))
            (is (some? (await-until #(= "finished" (note!)) 40000)))
            (is (= ["starting" "running" "finished"]
                   @seen)
                "the observer saw the run running before it finished")
            (let [final (e/inspect g rid)]
              (is (= "succeeded" (:outcome final)))
              (is (true? (:detached final)))
              (is (= "echo: sleep 2" (get-in final [:result :text]))))
            (is (.exists (io/file logs (str rid ".log"))))))
        (testing "another process interrupts a detached run, which ends cancelled"
          (let [[rid] (spawn-in-parent db logs "sleep 30")]
            (swap! pids conj (worker-pid s rid))
            (is (= "running" (:state (e/inspect g rid))))
            (let [stopped (e/interrupt g rid)]
              (is (= "cancelled" (:outcome stopped))))
            (is (= "cancelled" (:outcome (e/inspect g rid))))))
        (testing "a worker that is killed reads as lost"
          (let [[rid] (spawn-in-parent db logs "sleep 30")
                pid (worker-pid s rid)]
            (swap! pids conj pid)
            (is (some? pid))
            (kill-tree! pid)
            (let [snap (await-until #(let [r (e/inspect g rid)] (when (= "finished" (:state r)) r)) 30000)]
              (is (= "lost" (:outcome snap)))
              (is (true? (:detached snap))))))
        (finally
          (doseq [pid (remove nil? @pids)] (kill-tree! pid))
          (e/close! g)
          (store/close! s))))
    (println "skipping detached-runs-outlive-the-process-that-started-them: needs Babashka with pod-sqlite on the PATH")))

(defn- events [file]
  (if (.exists (io/file file)) (str/split-lines (slurp file)) []))

(defn- count-starts [file] (count (filter #(str/starts-with? % "start ") (events file))))

(defn- finished [g rid ms]
  (await-until #(let [r (e/inspect g rid)] (when (= "finished" (:state r)) r)) ms))

(deftest killing-the-parents-whole-process-group-right-after-the-spawn-leaves-the-run-going
  (if sqlite?
    (let [dir (temp-dir)
          db (str (io/file dir "runs.db"))
          logs (str (io/file dir "logs"))
          ev (str (io/file dir "events"))
          s (store/sqlite {:db db})
          g (e/engine {:store s :execution-options {:binary fake}})
          pids (atom [])
          groups (atom [])]
      (try
        (let [{:keys [process pgid run-state]} (start-parent-group (parent-form db logs (str "sleep 1 events " ev) {:hold true}))
              [rid state] run-state]
          (swap! groups conj pgid)
          (is (some? pgid))
          (is (= "starting" state))
          (kill-tree! pgid)
          (is (.waitFor process 10 java.util.concurrent.TimeUnit/SECONDS) "the parent group is gone")
          (swap! pids conj (worker-pid s rid))
          (let [final (finished g rid 40000)]
            (is (= "succeeded" (:outcome final)))
            (is (= 1 (count-starts ev)) "the provider ran once")))
        (finally
          (doseq [pid (remove nil? (concat @pids @groups))] (kill-tree! pid))
          (e/close! g)
          (store/close! s))))
    (println "skipping killing-the-parents-whole-process-group-right-after-the-spawn-leaves-the-run-going: needs Babashka with pod-sqlite on the PATH")))

(deftest a-parent-killed-before-its-worker-claims-leaves-a-run-that-runs-once-or-expires
  (if sqlite?
    (let [dir (temp-dir)
          db (str (io/file dir "runs.db"))
          logs (str (io/file dir "logs"))
          s (store/sqlite {:db db})
          g (e/engine {:store s :execution-options {:binary fake}})
          pids (atom [])
          groups (atom [])]
      (try
        (testing "the worker starts late but within its ticket: it claims and runs once"
          (let [ev (str (io/file dir "events-1"))
                {:keys [pgid run-state]} (start-parent-group
                                          (parent-form db logs (str "events " ev) {:hold true :delay-s 2}))
                [rid state] run-state]
            (swap! groups conj pgid)
            (is (= "starting" state))
            (kill-tree! pgid)
            (is (= "starting" (:state (e/inspect g rid))) "killed before the claim")
            (swap! pids conj (worker-pid s rid))
            (let [final (finished g rid 40000)]
              (is (= "succeeded" (:outcome final)))
              (is (= 1 (count-starts ev))))))
        (testing "the worker starts after its ticket expired: the run fails and no provider starts"
          (let [ev (str (io/file dir "events-2"))
                {:keys [pgid run-state]} (start-parent-group
                                          (parent-form db logs (str "events " ev) {:hold true :delay-s 3 :expiry-ms 500}))
                [rid state] run-state]
            (swap! groups conj pgid)
            (is (= "starting" state))
            (kill-tree! pgid)
            (let [final (finished g rid 20000)]
              (is (= "failed" (:outcome final)))
              (is (= :launch-expired (get-in final [:result :error :kind]))))
            (Thread/sleep 4500)
            (is (zero? (count-starts ev)) "a late worker starts nothing")
            (is (= "failed" (:outcome (e/inspect g rid))))))
        (finally
          (doseq [pid (remove nil? (concat @pids @groups))] (kill-tree! pid))
          (e/close! g)
          (store/close! s))))
    (println "skipping a-parent-killed-before-its-worker-claims-leaves-a-run-that-runs-once-or-expires: needs Babashka with pod-sqlite on the PATH")))
