(ns clajent.client.daemon
  "Find, start and stop the kernel daemon for a state directory.

   ensure! is what apps call: it returns the running kernel's port-file info,
   starting a kernel first when there is none. A started kernel runs in its own
   session (setsid), so it outlives the process that started it and ignores
   Ctrl-C in that process's terminal. It logs to kernel.log in the state dir."
  (:require
   [clajent.client.conn :as conn]
   [clajent.protocol.paths :as paths]
   [babashka.process :as p]
   [clojure.java.io :as io])
  (:import
   (java.io File)
   (java.lang ProcessBuilder$Redirect)))

(defn alive?
  "Whether a process with this pid exists (and is ours to signal)."
  [pid]
  (and (int? pid)
       (zero? (:exit (p/shell {:continue true :out :string :err :string} "kill" "-0" (str pid))))))

(defn- answers? [port]
  (try
    (let [c (conn/connect :port port)]
      (try (= :pong (conn/request c :ping)) (finally (conn/close c))))
    (catch Exception _ false)))

(defn status
  "{:running true ...port-file info} for a live kernel; {:running false} when
   there is none, with :stale true when a port file was left behind."
  [& {:keys [state-dir]}]
  (let [dir (paths/state-dir state-dir)
        info (paths/read-port-file dir)]
    (cond
      (nil? info) {:running false :state-dir dir}
      (and (alive? (:pid info)) (answers? (:port info))) (assoc info :running true)
      :else (assoc info :running false :stale true))))

(defn root
  "The clajent checkout whose kernel/bb.edn starts a kernel: $CLAJENT_ROOT,
   else the directory above this source file that holds kernel/bb.edn."
  []
  (or (System/getenv "CLAJENT_ROOT")
      (loop [^File f (some-> (io/resource "clajent/client/daemon.clj") io/file .getParentFile)]
        (cond (nil? f) (throw (ex-info "cannot find kernel/bb.edn in a clajent checkout; set CLAJENT_ROOT" {:code :failed}))
              (.exists (io/file f "kernel/bb.edn")) (.getCanonicalPath f)
              :else (recur (.getParentFile f))))))

(defn start!
  "Start a kernel for the state directory in its own session, without waiting.
   It listens on a free port and records it in the port file."
  [& {:keys [state-dir]}]
  (let [dir (paths/state-dir state-dir)
        root (root)
        log (io/file (paths/log-file dir))
        cmd ["perl" "-MPOSIX=setsid" "-e" "setsid(); exec @ARGV or die qq(exec: $!)" "--"
             (or (System/getenv "CLAJENT_BB") "bb") "--config" (str root "/kernel/bb.edn")
             "kernel" "--state-dir" dir "--port" "0"]]
    (io/make-parents log)
    (-> (ProcessBuilder. ^java.util.List cmd)
        (.directory (io/file root "kernel"))
        (.redirectInput (ProcessBuilder$Redirect/from (io/file "/dev/null")))
        (.redirectOutput (ProcessBuilder$Redirect/appendTo log))
        (.redirectErrorStream true)
        (.start))
    {:state-dir dir :log (str log)}))

(defn- wait-for [f timeout-ms]
  (let [deadline (+ (System/currentTimeMillis) timeout-ms)]
    (loop []
      (or (f)
          (when (< (System/currentTimeMillis) deadline)
            (Thread/sleep 100)
            (recur))))))

(defn ensure!
  "The running kernel for the state directory, started first if needed.
   Throws ex-info with :code :not-connected when it does not come up."
  [& {:keys [state-dir timeout-ms] :or {timeout-ms 30000}}]
  (let [s (status :state-dir state-dir)]
    (if (:running s)
      s
      (let [{:keys [log]} (start! :state-dir state-dir)]
        (or (wait-for #(let [s (status :state-dir state-dir)] (when (:running s) s)) timeout-ms)
            (throw (ex-info (str "the kernel did not start within " timeout-ms "ms; see " log)
                            {:code :not-connected :log log})))))))

(defn stop!
  "Ask the daemon to shut down and wait for its process to exit. Returns the
   final status."
  [& {:keys [state-dir timeout-ms] :or {timeout-ms 15000}}]
  (let [{:keys [running port pid]} (status :state-dir state-dir)]
    (when running
      (let [c (conn/connect :port port)]
        (try (conn/request c :kernel/shutdown) (catch Exception _ nil) (finally (conn/close c))))
      (wait-for #(not (alive? pid)) timeout-ms))
    (status :state-dir state-dir)))
