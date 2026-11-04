(ns clajent.python-fixtures
  "The Python 3 interpreter that runs the synthetic doubles in test/fixtures.

  The doubles start through this interpreter rather than their
  `#!/usr/bin/env python3` line, so a pyenv, asdf or similar shim on PATH adds
  no startup time to the short deadlines the tests assert. The interpreter is
  CLAJENT_TEST_PYTHON when set, otherwise the sys.executable that python3 on
  PATH reports. It is resolved once, when a test namespace first needs it, and
  resolution throws when there is no Python 3."
  (:require [clojure.java.io :as io]
            [clojure.string :as str])
  (:import (java.io File)
           (java.nio.file Files)
           (java.nio.file.attribute FileAttribute)
           (java.util.concurrent TimeUnit)))

(defn- run
  "Run argv to completion (at most 30 s) and return {:exit :out :err}. :exit is
  nil when the process did not start or did not finish."
  [argv]
  (try
    (let [p (.start (ProcessBuilder. ^java.util.List argv))
          out (future (slurp (.getInputStream p)))
          err (future (slurp (.getErrorStream p)))]
      (.close (.getOutputStream p))
      (if (.waitFor p 30 TimeUnit/SECONDS)
        {:exit (.exitValue p) :out @out :err @err}
        (do (.destroyForcibly p) {:exit nil :out "" :err "did not exit within 30 s"})))
    (catch java.io.IOException e {:exit nil :out "" :err (ex-message e)})))

(defn- executable [^File f]
  (when (and (.isFile f) (.canExecute f)) (.getAbsolutePath f)))

(defn- on-path [command path]
  (some #(executable (io/file % command))
        (remove str/blank? (str/split (or path "") (re-pattern File/pathSeparator)))))

(def ^:private probe "import sys; print(sys.version_info[0]); print(sys.executable or '')")

(defn resolve-python
  "The interpreter for the fixtures, from env (the CLAJENT_TEST_PYTHON value) and
  path (a PATH string). A non-blank env is used as given: as a path, absolute or
  relative to the working directory, when it contains a separator, otherwise as
  a name on path. Otherwise python3 on path is asked for its sys.executable,
  which is the interpreter a shim would end up starting. Returns
  {:interpreter absolute-path :source :env|:path}; throws when there is no
  working Python 3."
  [env path]
  (let [env (some-> env str/trim not-empty)
        fail (fn [why]
               (throw (ex-info (str "No Python 3 for the synthetic test fixtures: " why
                                    ". Put python3 on PATH or set CLAJENT_TEST_PYTHON to a Python 3 interpreter.")
                               {:kind :no-python :env env})))
        candidate (if env
                    (if (str/includes? env File/separator) (executable (io/file env)) (on-path env path))
                    (on-path "python3" path))
        _ (when-not candidate
            (fail (if env
                    (str "CLAJENT_TEST_PYTHON is " (pr-str env)
                         ", which is not an executable path or a name found on PATH")
                    "python3 is not on PATH")))
        {:keys [exit out err]} (run [candidate "-c" probe])
        [major reported] (str/split-lines (or out ""))
        reported (some-> reported not-empty io/file executable)]
    (when-not (and (= 0 exit) (= "3" major))
      (fail (str candidate " is not a working Python 3 interpreter"
                 (when-let [err (some-> err str/trim not-empty)] (str " (" err ")")))))
    (cond env {:interpreter candidate :source :env}
          reported {:interpreter reported :source :path}
          :else (fail (str candidate " reports no executable sys.executable")))))

(def ^:private resolved
  (delay (resolve-python (System/getenv "CLAJENT_TEST_PYTHON") (System/getenv "PATH"))))

(defn interpreter "The absolute path of the fixtures' interpreter." [] (:interpreter @resolved))

(defn startup-ms
  "The fastest of three `python -c pass` runs, in milliseconds."
  [python]
  (apply min (repeatedly 3 #(let [start (System/nanoTime)]
                              (run [python "-c" "pass"])
                              (quot (- (System/nanoTime) start) 1000000)))))

(defn describe
  "The resolved interpreter, where it came from, and its measured startup."
  []
  (assoc @resolved :startup-ms (startup-ms (interpreter))))

(defn sh-quote "s as one /bin/sh word." [s] (str "'" (str/replace s "'" "'\\''") "'"))

(defn script!
  "Write an executable at file that execs python (default: the resolved
  interpreter) on script, a fixture path, with the caller's arguments. exec
  keeps the wrapper's pid, so the pid a test observes is the fixture's.
  Returns file's absolute path."
  ([file script] (script! file script (interpreter)))
  ([file script python]
   (let [f (io/file file)]
     (io/make-parents f)
     (spit f (str "#!/bin/sh\nexec " (sh-quote python) " "
                  (sh-quote (.getCanonicalPath (io/file script))) " \"$@\"\n"))
     (.setExecutable f true)
     (.getAbsolutePath f))))

(def ^:private fixtures-dir
  ;; test/fixtures beside the test/clajent this file is in, so a suite that runs
  ;; from another directory, as cj's does from cj/, finds the doubles.
  (delay (let [url (or (io/resource "clajent/python_fixtures.clj")
                       (throw (ex-info "clajent/python_fixtures.clj is not on the classpath" {})))]
           (-> (io/file (.toURI url)) .getParentFile .getParentFile (io/file "fixtures") .getCanonicalFile))))

(defn fixture-path
  "The absolute path of test/fixtures/NAME, from any working directory."
  [name]
  (.getPath (io/file @fixtures-dir name)))

(def ^:private wrapper-dir
  (delay (let [dir (.toFile (Files/createTempDirectory "clajent-python-fixtures-" (make-array FileAttribute 0)))]
           (.deleteOnExit dir)
           dir)))

(def ^{:arglists '([name])} fixture
  "The absolute path of an executable that runs test/fixtures/NAME with the
  resolved interpreter, written once per run under a temporary directory."
  (memoize (fn [name]
             (let [file (io/file @wrapper-dir (str/replace name #"\.py$" ""))]
               (script! file (fixture-path name))
               (.deleteOnExit file)
               (.getCanonicalPath file)))))
