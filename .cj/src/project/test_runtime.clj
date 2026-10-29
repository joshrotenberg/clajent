(ns project.test-runtime
  "Resolve the Python used by synthetic tests before their behavior deadlines."
  (:require [clajent.proc :as proc]
            [clojure.java.io :as io]
            [clojure.string :as str]))

(defn- executable? [file]
  (and (.isFile ^java.io.File file) (.canExecute ^java.io.File file)))

(defn- launcher [cwd command path]
  (let [file (io/file command)]
    (cond
      (.isAbsolute file) (when (executable? file) (.getAbsolutePath file))
      (.getParent file) nil
      :else
      (some (fn [entry]
              (let [dir (io/file (if (str/blank? entry) cwd entry))
                    dir (if (.isAbsolute dir) dir (io/file cwd entry))
                    file (io/file dir command)]
                ;; Canonicalizing here would bypass an activated virtualenv.
                (when (executable? file) (.getAbsolutePath file))))
            (str/split (or path "") (re-pattern java.io.File/pathSeparator) -1)))))

(defn python
  "Resolve CLAJENT_TEST_PYTHON (absolute path or command on PATH), else python3.
  Probe once with a five-second deadline, outside fixture deadlines. Preserve
  lexical paths so virtualenv selection survives. A successful result includes
  :env for suite subprocesses; a failed result has :reason and no :env.
  The fourth argument overrides the probe deadline in milliseconds."
  ([cwd override path] (python cwd override path 5000))
  ([cwd override path deadline-ms]
   (let [command (or (some-> override str/trim not-empty) "python3")
         selected (launcher cwd command path)
         facts {:requested command :launcher selected}
         fail (fn [reason extra] (merge facts {:ok? false :reason reason} extra))]
     (if-not selected
       (fail (str "Python launcher " (pr-str command)
                  " is not executable; set CLAJENT_TEST_PYTHON to an absolute executable or a command on PATH") {})
       (try
         (let [result (proc/run! {:cwd cwd
                                 :argv [selected "-c" (str "import sys; sys.exit('Python 3 is required') "
                                                         "if sys.version_info[0] != 3 else print(sys.executable)")]
                                 :env {"PATH" (or path "")}
                                 :deadline-ms deadline-ms
                                 :stdout-limit-bytes 4096 :stderr-limit-bytes 4096})
               output (str/trim (or (get-in result [:stdout :text]) ""))
               probe {:probe-status (:status result)
                      :exit (get-in result [:process :exit-code])
                      :out (get-in result [:stdout :text])
                      :err (get-in result [:stderr :text])}]
           (cond
             (not= :completed (:status result))
             (fail "Python interpreter probe failed or timed out" probe)

             (or (str/blank? output) (re-find #"[\r\n]" output)
                 (get-in result [:stdout :truncated?])
                 (not (.isAbsolute (io/file output)))
                 (not (executable? (io/file output))))
             (fail "Python probe must report one absolute executable path in sys.executable" probe)

             :else
             (let [file (io/file output)
                   dir (.getParentFile file)
                   python3 (io/file dir "python3")]
               (if (and (executable? python3)
                        (java.nio.file.Files/isSameFile (.toPath file) (.toPath python3)))
                 (merge facts {:ok? true :executable output :python3 (.getAbsolutePath python3)
                               :env {"PATH" (str dir java.io.File/pathSeparator (or path ""))}})
                 (fail (str "The resolved interpreter directory must provide python3 pointing to "
                            "the same interpreter; set CLAJENT_TEST_PYTHON to a Python 3 installation")
                       (assoc probe :executable output))))))
         (catch Exception e
           (fail (str "Cannot resolve the Python test interpreter: " (ex-message e)) {})))))))
