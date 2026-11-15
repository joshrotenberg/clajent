(ns clajent.internal.detached
  "A reference POSIX launcher for detached runs (see clajent.mcp.engine/spawn's
  :detached and the engine's :launcher).

  (launcher {:command [\"bb\" \"-cp\" \"src\" \"-m\" \"clajent.mcp.worker\"]
             :log-dir \"/var/log/clajent\"})

  returns a function for the engine's :launcher. Given the engine's references
  {:store :run :token}, it starts

    command ++ [\"--store\" <the store's reopen spec as EDN> \"--run\" <run id>
                \"--token\" <token>]

  which is what clajent.mcp.worker/-main takes. The command is the caller's
  pinned runtime, so the worker runs the code the caller chose. The argument
  list is a vector handed to the operating system, never a shell string.

  The worker is detached from the starting process:

  - its own session: with `setsid` (util-linux, found on the PATH or in
    /usr/bin and /bin) when there is one, which is the case on Linux. macOS
    ships none, so there the worker is started through `/bin/sh` with job
    control (`set -m`): the shell runs it in the background, in a process group
    of its own, and exits, leaving it without a parent. That is a process group
    of its own, not a session of its own, which is enough to survive the
    starting server's exit and signals sent to its group, not a controlling
    terminal's hangup. The command and its arguments reach the shell as
    positional parameters, not as text it parses.
  - stdin is /dev/null; stdout and stderr are appended to <log-dir>/<run>.log,
    created with mode 0600 (log-dir is created when missing).

  The launcher returns once the process has started; it does not wait for the
  worker to claim the run. It throws when the process cannot be started, and on
  a platform it does not support (anything that is not POSIX: Windows)."
  (:require [clojure.string :as str])
  (:import (java.io File)
           (java.lang ProcessBuilder ProcessBuilder$Redirect)
           (java.nio.file Files)
           (java.nio.file.attribute FileAttribute PosixFilePermissions)))

(defn- unsupported! []
  (throw (ex-info (str "detached runs need a POSIX platform (Linux or macOS); this one is "
                       (System/getProperty "os.name"))
                  {:os (System/getProperty "os.name")})))

(defn- posix? [] (not (str/starts-with? (str/lower-case (str (System/getProperty "os.name"))) "windows")))

(defn- find-setsid
  "The path of a `setsid` executable on the PATH or in /usr/bin or /bin, or nil."
  []
  (let [dirs (concat (str/split (or (System/getenv "PATH") "") (re-pattern File/pathSeparator))
                     ["/usr/bin" "/bin"])]
    (some (fn [d]
            (when-not (str/blank? d)
              (let [f (File. ^String d "setsid")]
                (when (and (.isFile f) (.canExecute f)) (.getPath f)))))
          dirs)))

(defn launch-argv
  "The argument vector that starts argv (the worker's command and arguments)
  detached: setsid argv when setsid, the path of a setsid executable, is given,
  else a /bin/sh job-control wrapper (see the namespace doc)."
  [setsid argv]
  (if setsid
    (into [setsid] argv)
    ;; sh -c SCRIPT NAME ARG...: the script sees the command as "$@"
    (into ["/bin/sh" "-c" "set -m; exec \"$@\" &" "clajent-detached"] argv)))

(defn- safe-name [s] (str/replace (str s) #"[^A-Za-z0-9_.-]" "_"))

(defn- log-file
  "The log file for run, created with mode 0600 when it does not exist."
  ^File [^File dir run]
  (.mkdirs dir)
  (let [f (File. dir (str (safe-name run) ".log"))]
    (try (Files/createFile (.toPath f)
                           (into-array FileAttribute [(PosixFilePermissions/asFileAttribute
                                                       (PosixFilePermissions/fromString "rw-------"))]))
         (catch java.nio.file.FileAlreadyExistsException _ nil))
    f))

(defn launcher
  "A :launcher function for clajent.mcp.engine/engine. :command is the
  worker's command as a vector of strings (the arguments clajent.mcp.worker
  takes are appended), :log-dir the directory of the workers' log files. See
  the namespace doc. Throws, naming the problem, on a platform that is not
  POSIX or an unusable option."
  [{:keys [command log-dir]}]
  (when-not (posix?) (unsupported!))
  (when-not (and (vector? command) (seq command) (every? string? command))
    (throw (ex-info ":command must be a non-empty vector of strings" {:command command})))
  (when-not (and (string? log-dir) (not (str/blank? log-dir)))
    (throw (ex-info ":log-dir must be a directory path" {:log-dir log-dir})))
  (let [dir (.getAbsoluteFile (File. ^String log-dir))]
    (fn [{:keys [store run token]}]
      (let [log (log-file dir run)
            argv (launch-argv (find-setsid)
                              (into command ["--store" (pr-str store) "--run" (str run) "--token" (str token)]))
            pb (doto (ProcessBuilder. ^java.util.List argv)
                 (.redirectInput (ProcessBuilder$Redirect/from (File. "/dev/null")))
                 (.redirectOutput (ProcessBuilder$Redirect/appendTo log))
                 (.redirectErrorStream true))]
        (.start pb)
        nil))))
