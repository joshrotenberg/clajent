(ns clajent.python-fixtures-test
  (:require [clojure.test :refer [deftest is]]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clajent.internal.session :as session]
            [clajent.process-test :as fixture]
            [clajent.python-fixtures :as python]
            [clajent.session-test :as session-fixture]
            [clajent.tools-test-support :refer [with-directory write!]]))

(defn- shim!
  "A python3 at dir/shim/python3 that appends a line to dir/shim/calls, sleeps for
  a second, then execs the real interpreter, the way a slow pyenv or asdf shim
  would. Returns its directory."
  [dir]
  (let [calls (python/sh-quote (.getAbsolutePath (io/file dir "shim/calls")))
        file (io/file (write! dir "shim/python3"
                              (str "#!/bin/sh\necho call >> " calls "\nsleep 1\nexec "
                                   (python/sh-quote (python/interpreter)) " \"$@\"\n")))]
    (.setExecutable file true)
    (.getParent file)))

(defn- shim-calls [shims]
  (let [f (io/file shims "calls")]
    (if (.exists f) (count (str/split-lines (slurp f))) 0)))

(defn- open-within [budget-ms cwd binary]
  (let [r (session/open! (-> (session-fixture/opening :codex cwd)
                             (assoc :binary binary :thread-timeout-ms budget-ms)
                             (assoc-in [:initialization :timeout-ms] budget-ms))
                         5000)]
    (when-let [h (:handle r)] (session/close! h))
    r))

(deftest a-slow-shim-on-path-is-not-run-when-a-fixture-starts
  (with-directory
    (fn [dir]
      (let [shims (shim! dir)
            resolved (python/resolve-python nil (str shims java.io.File/pathSeparator (System/getenv "PATH")))
            through-shim (python/script! (io/file dir "through-shim") "test/fixtures/app_server.py"
                                         (str shims "/python3"))
            resolved-wrapper (python/script! (io/file dir "resolved") "test/fixtures/app_server.py"
                                             (:interpreter resolved))]
        (is (= :path (:source resolved)))
        (is (not (str/starts-with? (:interpreter resolved) shims)) resolved)
        (is (= 1 (shim-calls shims)) "resolution asks the shim once for sys.executable")
        ;; The property is that the shim never runs, so the budget here is
        ;; generous and a busy machine cannot fail it.
        (fixture/with-fixture [cwd {}]
          (let [r (open-within 10000 cwd resolved-wrapper)]
            (is (= :opened (:status r)) r)
            (is (= 1 (shim-calls shims)) "starting the fixture does not run the shim")))
        ;; A 300 ms test through the shim spends its whole budget starting
        ;; Python. Load only makes this slower, so it cannot pass by accident.
        (fixture/with-fixture [cwd {}]
          (let [r (open-within 300 cwd through-shim)]
            (is (= [:failed :initialize :timeout]
                   [(:status r) (:stage r) (get-in r [:error :kind])]) r)))))))

(deftest override-and-missing-python
  (with-directory
    (fn [dir]
      (let [empty-path (.getCanonicalPath (doto (io/file dir "empty") .mkdirs))
            fake (doto (io/file (write! dir "old/python3" "#!/bin/sh\nprintf '2\\n/usr/bin/python2\\n'\n"))
                   (.setExecutable true))
            message #(try (python/resolve-python %1 %2) nil (catch clojure.lang.ExceptionInfo e (ex-message e)))
            relative (str "./" (.relativize (.toPath (.getCanonicalFile (io/file ".")))
                                            (.toPath (io/file (python/interpreter)))))
            from-relative (python/resolve-python relative empty-path)]
        (is (= {:interpreter (python/interpreter) :source :env}
               (python/resolve-python (str " " (python/interpreter) " ") empty-path))
            "CLAJENT_TEST_PYTHON is used as given")
        (is (= :env (:source from-relative)))
        (is (.isAbsolute (io/file (:interpreter from-relative))) from-relative)
        (is (= (.getCanonicalPath (io/file (python/interpreter)))
               (.getCanonicalPath (io/file (:interpreter from-relative))))
            "a relative CLAJENT_TEST_PYTHON resolves against the working directory, not PATH")
        (is (str/includes? (message "no/such/python3" empty-path) "CLAJENT_TEST_PYTHON is \"no/such/python3\""))
        (is (str/includes? (message nil empty-path) "python3 is not on PATH"))
        (is (str/includes? (message "  " empty-path) "python3 is not on PATH") "a blank override is unset")
        (is (str/includes? (message "/no/such/python3" empty-path) "CLAJENT_TEST_PYTHON is \"/no/such/python3\""))
        (is (str/includes? (message nil (.getParent fake)) "is not a working Python 3 interpreter"))
        (is (str/includes? (message (.getPath fake) empty-path) "is not a working Python 3 interpreter"))
        (is (str/includes? (message nil empty-path) "set CLAJENT_TEST_PYTHON"))))))

(deftest wrappers-keep-the-fixture-pid-and-arguments
  (with-directory
    (fn [dir]
      (let [script (write! dir "echo.py" "import json, os, sys\nprint(json.dumps([os.getpid(), sys.argv[1:]]))\n")
            wrapper (python/script! (io/file dir "it's here" "echo") script)
            child (.start (ProcessBuilder. ^java.util.List [wrapper "a b" "$HOME" "'"]))
            out (slurp (.getInputStream child))]
        (.waitFor child)
        (is (= (str "[" (.pid child) ", [\"a b\", \"$HOME\", \"'\"]]\n") out))
        (is (= (python/fixture "provider.py") (python/fixture "provider.py")))
        (is (.canExecute (io/file (python/fixture "provider.py"))))
        (let [text (slurp (python/fixture "provider.py"))]
          (is (str/includes? text (str "exec " (python/sh-quote (python/interpreter)) " "
                                       (python/sh-quote (.getCanonicalPath (io/file "test/fixtures/provider.py")))))
              "fixture wrappers exec the resolved interpreter on the fixture"))
        (is (nat-int? (:startup-ms (python/describe))))))))
