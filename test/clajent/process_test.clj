(ns clajent.process-test
  (:require [clojure.test :refer [deftest is testing]]
            [clojure.data.json :as json]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [clojure.java.io :as io]
            [clojure.java.shell :as sh]
            [clajent.core :as core]
            [clajent.claude :as claude]
            [clajent.codex :as codex]
            [clajent.internal.artifact :as artifact]
            [clajent.internal.descendants :as descendants]
            [clajent.internal.jsonl :as jsonl]
            [clajent.internal.owned-stdio :as owned-stdio]
            [clajent.internal.evidence :as evidence]
            [clajent.internal.process :as process]
            [clajent.python-fixtures :as python]
            [clajent.tools-test-support :refer [with-directory]])
  (:import (java.nio.file Files)
           (java.lang ProcessHandle)
           (java.nio.file.attribute FileAttribute)))

(def fixture-binary (python/fixture "provider.py"))
(def codex-session-id "c5bcce9c-3562-4d6f-b665-447d9b410333")

(defn fixture! [settings]
  (let [dir (.toFile (Files/createTempDirectory "clajent-fixture-" (make-array FileAttribute 0)))]
    (spit (io/file dir "fixture.json") (json/write-str settings))
    (.setExecutable (io/file fixture-binary) true)
    (.getCanonicalPath dir)))

(defn delete! [dir]
  (doseq [file (reverse (file-seq (io/file dir)))] (.delete ^java.io.File file)))

(defmacro with-fixture [[binding settings] & body]
  `(let [~binding (fixture! ~settings)]
     (try ~@body (finally (delete! ~binding)))))

(defn request [provider cwd]
  {:provider provider :cwd cwd :prompt "--leading-flag\nUnicode: λ café 🦀\nsecond line"})

(defn execute [provider cwd & [opts]]
  (core/run! (request provider cwd) (merge {:binary fixture-binary} opts)))

(defn wait-ready! [cwd]
  (loop [n 0]
    (cond (.exists (io/file cwd "ready")) true
          (> n 300) (throw (ex-info "Fixture failed to become ready" {:cwd cwd}))
          :else (do (Thread/sleep 10) (recur (inc n))))))

(defn fixture-alive? [cwd]
  (let [pid (Long/parseLong (slurp (io/file cwd "pid")))
        handle (.orElse (ProcessHandle/of pid) nil)]
    (boolean (and handle (.isAlive ^ProcessHandle handle)))))

(def wait-file-limit-ms
  "How long wait-file! waits by default. A time limit, not a poll count, and
  generous: under load, such as several check runs at once, a fixture process
  can take seconds to write its file."
  10000)

(defn wait-file!
  "Poll every 5 ms until the fixture file cwd/name exists. Throws once
  limit-ms (default wait-file-limit-ms) has passed without it."
  ([cwd name] (wait-file! cwd name wait-file-limit-ms))
  ([cwd name limit-ms]
   (let [deadline (+ (System/nanoTime) (* limit-ms 1000000))]
     (loop []
       (cond (.exists (io/file cwd name)) true
             (> (System/nanoTime) deadline)
             (throw (ex-info "Fixture file did not appear" {:cwd cwd :file name :limit-ms limit-ms}))
             :else (do (Thread/sleep 5) (recur)))))))

(deftest prepared-codex-turn-uses-exact-environment-and-owned-artifacts
  (with-fixture [cwd {"record_context" true "session" "opaque-ID" "data" {"n" 42}}]
    (let [req (assoc (request :codex cwd) :session {:provider :codex :id "opaque-ID"}
                     :output-schema {"type" "object"})
          argv ["--tag" "abc" "--tag" "" "exec" "resume" "opaque-ID" "--json"
                "--output-last-message" "{clajent:last-message}"
                "--output-schema" "{clajent:output-schema}" "-"]
          env {"HOME" cwd "LC_ALL" "C" "SECRET_VALUE" "private-prepared-environment-value"}
          launch {:env env :argv argv}
          opts {:binary fixture-binary}
          handle (core/start-prepared! req launch opts)
          result (deref handle 5000 ::stuck)
          seen (json/read-str (slurp (io/file cwd "seen.json")))
          child-env (get (json/read-str (slurp (io/file cwd "context.json"))) "env")
          child-args (get seen "argv")
          final-file (nth child-args 9)
          schema-file (nth child-args 11)]
      (is (= :completed (:status result)) (pr-str result))
      (is (= {"n" 42} (:data result)))
      (is (= env (select-keys child-env (keys env))))
      (is (nil? (get child-env "PATH")))
      (is (= (:prompt req) (get seen "stdin")))
      (is (= argv (assoc child-args 9 "{clajent:last-message}" 11 "{clajent:output-schema}")))
      (is (every? #(.isAbsolute (io/file %)) [final-file schema-file]))
      (is (not-any? #(.exists (io/file %)) [final-file schema-file]))
      (is (not (str/includes? (pr-str [result (core/snapshot handle) (core/events handle)])
                              (get env "SECRET_VALUE"))))
      (spit (io/file cwd "fixture.json") (json/write-str {"session" "opaque-id"}))
      (is (= :session-mismatch
             (get-in @(core/start-prepared! req launch opts) [:native :session-error :reason]))))))

(deftest extra-env-adds-variables-to-the-inherited-environment
  (doseq [provider [:claude :codex]]
    (with-fixture [cwd {"record_context" true}]
      (let [extra {"CLAJENT_TEST_RUN" "run-λ-1" "CLAJENT_TEST_DEPTH" "2"}
            opts {:binary fixture-binary :extra-env extra}
            handle (core/start! (request provider cwd) opts)
            result (deref handle 5000 ::stuck)
            child-env (get (json/read-str (slurp (io/file cwd "context.json"))) "env")]
        (is (= :completed (:status result)) (pr-str result))
        (is (= extra (select-keys child-env (keys extra))))
        (is (= (System/getenv "PATH") (get child-env "PATH")) "the rest is inherited")
        (is (= ["CLAJENT_TEST_DEPTH" "CLAJENT_TEST_RUN"] (:extra-env (core/plan (request provider cwd) opts))))
        (is (not (str/includes? (pr-str (core/plan (request provider cwd) opts)) "run-λ-1"))
            "the plan names the variables, not their values")))))

(deftest extra-env-is-validated
  (with-fixture [cwd {}]
    (doseq [bad [[] {"A=B" "x"} {"" "x"} {:A "x"} {"A" 1} {"A" "a\u0000b"}]]
      (is (= [:execution-options :extra-env]
             (try (core/plan (request :claude cwd) {:extra-env bad}) nil
                  (catch clojure.lang.ExceptionInfo e (:path (ex-data e)))))
          (pr-str bad)))))

(deftest prepared-codex-preserves-placeholder-text-in-an-unowned-operand
  (with-fixture [cwd {}]
    (let [marker "{clajent:last-message}"
          argv ["exec" "--json" "--output-last-message" marker "--output-schema" marker "-"]
          result @(core/start-prepared! (request :codex cwd) {:argv argv :env {}} {:binary fixture-binary})
          seen (get (json/read-str (slurp (io/file cwd "seen.json"))) "argv")]
      (is (= :completed (:status result)))
      (is (.isAbsolute (io/file (nth seen 3))))
      (is (= argv (assoc seen 3 marker))))))

(deftest prepared-codex-looks-up-rollout-in-child-environment
  (with-fixture [cwd {"mode" "usage-limit" "codex_home" "private-codex-home"}]
    (let [req (request :codex cwd)
          opts {:binary fixture-binary}
          argv (:argv (core/plan req opts))
          result @(core/start-prepared! req {:argv argv :env {"CODEX_HOME" "private-codex-home"}} opts)]
      (is (= :usage-limit (get-in result [:error :kind])))
      (is (= "usage_limit_exceeded" (get-in result [:native :turn-error "codex_error_info"])))
      (is (nil? (get-in @(core/start-prepared! req {:argv argv :env {}} opts)
                        [:native :turn-error]))))))

(deftest prepared-claude-turn-is-cancellable
  (with-fixture [cwd {"mode" "interrupt-handled"}]
    (let [req (request :claude cwd)
          opts {:binary fixture-binary}
          handle (core/start-prepared! req {:argv (:argv (core/plan req opts)) :env {}}
                                       opts)]
      (try
        (wait-ready! cwd)
        (is (true? (core/cancel! handle)))
        (is (= :cancelled (:status (deref handle 5000 ::stuck))))
        (is (false? (get-in (core/snapshot handle) [:process :alive?])))
        (is (false? (core/cancel! handle)))
        (finally (core/cancel! handle))))))

(deftest wait-file-waits-on-a-time-limit
  (with-directory
    (fn [cwd]
      (spit (io/file cwd "present") "")
      (is (true? (wait-file! cwd "present" 0)) "a file already there is found without waiting")
      (let [start (System/nanoTime)
            e (try (wait-file! cwd "absent" 200) nil (catch clojure.lang.ExceptionInfo e e))]
        (is (= {:cwd cwd :file "absent" :limit-ms 200} (ex-data e)))
        (is (<= 200 (quot (- (System/nanoTime) start) 1000000)) "it gives up only after the limit"))
      (future (Thread/sleep 100) (spit (io/file cwd "later") ""))
      (is (true? (wait-file! cwd "later" 5000)) "a file written while it waits is found"))))

(deftest normal-termination-allows-cleanup-and-exposes-stopping-facts
  (doseq [provider [:claude :codex] stop [:cancelled :timed-out]]
    (with-fixture [cwd {"mode" "termination-handled"}]
      (let [req (cond-> (request provider cwd) (= stop :timed-out) (assoc :timeout-ms 500))
            handle (core/start! req {:binary fixture-binary :interrupt-grace-ms 100})]
        (try
          (wait-ready! cwd)
          (let [before (core/snapshot handle)]
            (is (= :running (:status before)))
            (is (= :running (get-in before [:process :phase])))
            (is (true? (get-in before [:process :alive?])))
            (is (= (Long/parseLong (slurp (io/file cwd "pid")))
                   (get-in before [:process :pid])))
            (Thread/sleep 20)
            (is (< (:elapsed-ms before) (:elapsed-ms (core/snapshot handle)))))
          (when (= stop :cancelled) (is (true? (core/cancel! handle))))
          (wait-file! cwd "termination-seen")
          (let [stopping (core/snapshot handle)]
            (is (= :stopping (:status stopping)))
            (is (= :stopping (get-in stopping [:process :phase])))
            (is (= stop (get-in stopping [:process :stop-reason])))
            (is (false? (core/cancel! handle)))
            (is (= ::pending (deref handle 10 ::pending))))
          (spit (io/file cwd "cleanup-release") "")
          (let [result (deref handle 2500 ::stuck)
                final-snapshot (core/snapshot handle)
                facts (get-in result [:native :process])]
            (is (= stop (:status result)) (pr-str result))
            (is (.exists (io/file cwd "cleanup-complete")))
            (is (.exists (io/file cwd "interrupt-seen")))
            (is (= :exited-after-terminate (:termination facts)))
            (is (true? (:interrupted? facts)))
            (is (= 100 (:interrupt-grace-ms facts)))
            (is (= 500 (:grace-ms facts)))
            (is (= 0 (:exit-code facts)))
            (is (= :exited (:phase facts)))
            (is (false? (:alive? facts)))
            (is (false? (fixture-alive? cwd)))
            (is (= facts (:process final-snapshot)))
            (is (= (:duration-ms result) (:elapsed-ms final-snapshot)))
            (Thread/sleep 20)
            (is (= final-snapshot (core/snapshot handle))))
          (finally
            (spit (io/file cwd "cleanup-release") "")
            (core/cancel! handle)
            (deref handle 5000 nil)))))))

(deftest ignored-normal-termination-escalates-within-a-bound
  (doseq [provider [:claude :codex] stop [:cancelled :timed-out]]
    (with-fixture [cwd {"mode" "termination-ignored"}]
      (let [req (cond-> (request provider cwd) (= stop :timed-out) (assoc :timeout-ms 250))
            handle (core/start! req {:binary fixture-binary :interrupt-grace-ms 100})]
        (try
          (wait-ready! cwd)
          (when (= stop :cancelled) (is (true? (core/cancel! handle))))
          (let [result (deref handle 2500 ::stuck)
                facts (get-in result [:native :process])]
            (is (= stop (:status result)) (pr-str result))
            (is (= stop (:stop-reason facts)))
            (is (= :forced (:termination facts)))
            (is (= 100 (:interrupt-grace-ms facts)))
            (is (= 500 (:grace-ms facts)))
            (is (integer? (:exit-code facts)))
            (is (not= 0 (:exit-code facts)))
            (is (false? (:alive? facts)))
            (is (false? (fixture-alive? cwd)))
            (is (<= (+ 600 (if (= stop :timed-out) 250 0)) (:duration-ms result)))
            (is (= facts (:process (core/snapshot handle))))
            (is (false? (core/cancel! handle))))
          (finally (core/cancel! handle) (deref handle 5000 nil)))))))

(defn- pid-alive? [pid]
  (boolean (some-> (.orElse (ProcessHandle/of pid) nil) (.isAlive))))

(defn- writer-blocked?
  "Poll until the turn's stdin writer thread is inside a native write, which
  means the child's pipe is full. False when it never gets there."
  [run-id]
  (let [name (str "clajent-stdin-" run-id)
        deadline (+ (System/nanoTime) 5000000000)]
    (loop []
      (let [blocked? (some (fn [[^Thread t stack]]
                             (and (= name (.getName t))
                                  (some #(= "writeBytes" (.getMethodName ^StackTraceElement %)) stack)))
                           (Thread/getAllStackTraces))]
        (cond blocked? true
              (> (System/nanoTime) deadline) false
              :else (do (Thread/sleep 5) (recur)))))))

(deftest cancellation-stops-a-child-that-ignores-termination-with-stdin-unread
  (doseq [provider [:claude :codex]]
    (with-directory
      (fn [cwd]
        (let [script (io/file cwd "unread.py")
              _ (spit script (str "import os, pathlib, signal, time\n"
                                  "signal.signal(signal.SIGINT, signal.SIG_IGN)\n"
                                  "signal.signal(signal.SIGTERM, signal.SIG_IGN)\n"
                                  "pathlib.Path('pid').write_text(str(os.getpid()))\n"
                                  "pathlib.Path('ready').touch()\n"
                                  "while True: time.sleep(1)\n"))
              binary (python/script! (io/file cwd "unread") script)
              grace-ms 100
              handle (core/start! (assoc (request provider cwd)
                                         :prompt (apply str (repeat 300000 "x")))
                                  {:binary binary :interrupt-grace-ms grace-ms})]
          (try
            (wait-ready! cwd)
            (is (writer-blocked? (:run-id (core/snapshot handle))) "the prompt writer is blocked")
            (is (true? (core/cancel! handle)))
            (let [result (deref handle (+ grace-ms 3500) ::stuck)]
              (is (= :cancelled (:status result)) (pr-str result))
              (is (not= :transport (get-in result [:error :kind])) (pr-str (:error result)))
              (is (= :forced (get-in result [:native :process :termination])))
              (is (false? (fixture-alive? cwd))))
            (finally
              (when (.exists (io/file cwd "pid"))
                (some-> (ProcessHandle/of (Long/parseLong (slurp (io/file cwd "pid"))))
                        (.orElse nil) (.destroyForcibly)))
              (core/cancel! handle)
              (deref handle 5000 nil))))))))

(deftest interrupt-handler-result-survives-cancel
  (with-directory
    (fn [cwd]
      (let [script (io/file cwd "sigint.py")
            _ (spit script (str "import json, os, pathlib, signal, sys, time\n"
                                "def interrupt(signum, frame):\n"
                                "    sys.stdout.write(json.dumps({'type': 'result', 'subtype': 'success', 'is_error': False,\n"
                                "                                 'result': 'final after interrupt', 'session_id': 's1'}) + '\\n')\n"
                                "    sys.stdout.flush()\n"
                                "    sys.exit(0)\n"
                                "signal.signal(signal.SIGINT, interrupt)\n"
                                "sys.stdin.read()\n"
                                "pathlib.Path('pid').write_text(str(os.getpid()))\n"
                                "pathlib.Path('ready').touch()\n"
                                "while True: time.sleep(0.05)\n"))
            binary (python/script! (io/file cwd "sigint") script)
            handle (core/start! (request :claude cwd) {:binary binary})]
        (try
          (wait-ready! cwd)
          (is (true? (core/cancel! handle)))
          (let [result (deref handle 5000 ::stuck)]
            (is (= :cancelled (:status result)) (pr-str result))
            (is (= "final after interrupt" (:text result)) (pr-str result))
            (is (= :exited-after-interrupt (get-in result [:native :process :termination])))
            (is (false? (fixture-alive? cwd))))
          (finally (core/cancel! handle) (deref handle 5000 nil)))))))

(deftest interrupt-within-the-grace-stops-without-terminate
  (doseq [provider [:claude :codex]]
    (with-fixture [cwd {"mode" "interrupt-handled"}]
      (let [handle (core/start! (request provider cwd) {:binary fixture-binary})]
        (try
          (wait-ready! cwd)
          (is (true? (core/cancel! handle)))
          (let [result (deref handle 2500 ::stuck)
                facts (get-in result [:native :process])]
            (is (= :cancelled (:status result)) (pr-str result))
            (is (.exists (io/file cwd "interrupt-seen")))
            (is (= :exited-after-interrupt (:termination facts)))
            (is (true? (:interrupted? facts)))
            (is (= 2000 (:interrupt-grace-ms facts)))
            (is (= 0 (:exit-code facts)))
            (is (false? (fixture-alive? cwd)))
            (is (< (:duration-ms result) 2000)))
          (finally (core/cancel! handle) (deref handle 5000 nil)))))))

(defn- with-descendant-enumeration
  "Run f unless the host denies the ProcessHandle enumeration these tests need.
  Probe a direct child before starting a fixture that could leave descendants."
  [test-name f]
  (let [child (.start (ProcessBuilder. ^java.util.List
                                       [(python/interpreter) "-c" "import time; time.sleep(1)"]))
        reason (try
                 (with-open [descendants (.descendants (.toHandle child))]
                   (.toList descendants))
                 nil
                 (catch RuntimeException e
                   ;; macOS workspace-write denies sysctl process enumeration.
                   ;; Other errors must still fail the test.
                   (if (= "Operation not permitted (sysctl failed)" (.getMessage e))
                     (str "ProcessHandle.descendants(): " (.getMessage e))
                     (throw e)))
                 (finally
                   (.destroyForcibly child)
                   (.waitFor child)))]
    (if reason
      (println (str "skipping " test-name ": " reason))
      (f))))

(defn- child-running? [^ProcessHandle child]
  (and (.isAlive child)
       ;; An orphan can stay in the process table as a zombie until PID 1 reaps it.
       (let [{:keys [exit out err]} (sh/sh "ps" "-p" (str (.pid child)) "-o" "stat=")]
         (cond (zero? exit) (not (str/starts-with? (str/trim out) "Z"))
               (and (= 1 exit) (str/blank? out) (str/blank? err)) false
               :else (throw (ex-info "Could not inspect the fixture child" {:pid (.pid child) :error err}))))))

(deftest tracked-turn-stops-observed-child-on-natural-exit
  (with-descendant-enumeration
    "tracked-turn-stops-observed-child-on-natural-exit"
    (fn []
      (doseq [prepared? [false true]]
        (with-fixture [cwd {"mode" "exit-leaving-child"}]
          (let [req (request :claude cwd)
                opts {:binary fixture-binary :track-descendants? true}
                handle (if prepared?
                         (core/start-prepared! req {:argv ["--print"] :env {}} opts)
                         (core/start! req opts))]
            (try
              (wait-file! cwd "child-pid")
              (let [pid (parse-long (slurp (io/file cwd "child-pid")))
                    ^ProcessHandle child (.orElseThrow (ProcessHandle/of pid))
                    parent (some-> (.parent child) (.orElse nil) (.pid))]
                (when-not (= (get-in (core/snapshot handle) [:process :pid]) parent)
                  (throw (ex-info "Unexpected fixture child" {:pid pid :parent parent})))
                (try
                  (is (child-running? child))
                  (let [deadline (+ (System/nanoTime) 5000000000)]
                    (is (loop []
                          (cond (pos? (get-in (core/snapshot handle) [:process :descendants-observed] 0)) true
                                (or (realized? handle) (> (System/nanoTime) deadline)) false
                                :else (do (Thread/sleep 10) (recur))))
                        "Clajent samples the live child before its parent exits"))
                  (spit (io/file cwd "release") "")
                  (let [result (deref handle 5000 ::stuck)
                        cleanup (get-in result [:native :process :cleanup])]
                    (is (= :completed (:status result)) (pr-str result))
                    (is (= 0 (get-in result [:native :process :exit-code])))
                    (is (= "Terminal answer" (:text result)))
                    (is (pos? (get cleanup :observed 0)))
                    (is (false? (:confirmed cleanup)) "sampling leaves gaps in ancestry")
                    (is (vector? (:surviving-pids cleanup)))
                    (is (= cleanup (get-in (core/snapshot handle) [:process :cleanup])))
                    (is (not (child-running? child)))
                    (when-not (.isAlive child)
                      (is (not (some #{pid} (:surviving-pids cleanup))))))
                  (finally (when (.isAlive child) (.destroyForcibly child)))))
              (finally
                (core/cancel! handle)
                (deref handle 5000 nil)))))))))

(deftest tracked-spawn-failure-confirms-nothing-was-started
  (with-directory
    (fn [cwd]
      (let [handle (core/start! (request :claude cwd)
                                {:binary (str cwd "/missing") :track-descendants? true})
            result (deref handle 5000 ::stuck)
            process (get-in result [:native :process])]
        (is (= :failed (:status result)))
        (is (= :not-started (:phase process)))
        (is (nil? (:pid process)))
        (is (true? (get-in process [:cleanup :confirmed])))
        (is (= (:cleanup process) (get-in (core/snapshot handle) [:process :cleanup])))))))

(deftest grandchild-started-during-the-grace-is-stopped
  (with-descendant-enumeration
    "grandchild-started-during-the-grace-is-stopped"
    (fn []
      (with-fixture [cwd {"mode" "interrupt-spawns"}]
        (let [handle (core/start! (request :claude cwd) {:binary fixture-binary :interrupt-grace-ms 300})]
          (try
            (wait-ready! cwd)
            (is (true? (core/cancel! handle)))
            (let [result (deref handle 5000 ::stuck)
                  facts (get-in result [:native :process])
                  grandchild (Long/parseLong (slurp (io/file cwd "grandchild-pid")))]
              (is (= :cancelled (:status result)) (pr-str result))
              (is (= :forced (:termination facts)))
              (is (<= 1 (:descendants-observed facts)))
              (is (false? (fixture-alive? cwd)))
              (is (loop [n 0]
                    (cond (not (pid-alive? grandchild)) true
                          (> n 100) false
                          :else (do (Thread/sleep 10) (recur (inc n)))))))
            (finally
              (core/cancel! handle)
              (deref handle 5000 nil)
              (when (.exists (io/file cwd "grandchild-pid"))
                (some-> (ProcessHandle/of (Long/parseLong (slurp (io/file cwd "grandchild-pid"))))
                        (.orElse nil) (.destroyForcibly))))))))))

(deftest shutdown-hook-stops-a-live-handle
  (with-fixture [cwd {"mode" "termination-ignored"}]
    (let [handle (core/start! (request :codex cwd) {:binary fixture-binary :interrupt-grace-ms 100})]
      (try
        (wait-ready! cwd)
        ;; Invoke the hook body directly; it returns only after the stop finishes.
        ((requiring-resolve 'clajent.internal.process/stop-live!))
        (is (false? (fixture-alive? cwd)))
        (let [result (deref handle 2500 ::stuck)
              facts (get-in result [:native :process])]
          (is (= :cancelled (:status result)) (pr-str result))
          (is (= :host-shutdown (:stop-reason facts)))
          (is (= :forced (:termination facts))))
        (is (empty? @@(requiring-resolve 'clajent.internal.process/live-stops)))
        (finally (core/cancel! handle) (deref handle 5000 nil))))))

(defn- sleeper-script!
  "An executable that records its pid in dir/pid, then execs sleep 60. With
  :ignore-term? it first ignores SIGTERM, so only SIGKILL stops it."
  ([dir] (sleeper-script! dir nil))
  ([dir {:keys [ignore-term?]}]
   (let [script (io/file dir (if ignore-term? "stubborn" "sleeper"))
         record (str "echo $$ > '" dir "/pid.tmp'\nmv '" dir "/pid.tmp' '" dir "/pid'\n")]
     (spit script (str "#!/bin/sh\n"
                       (if ignore-term?
                         (str "trap '' TERM\n" record "while true; do sleep 1; done\n")
                         (str record "exec sleep 60\n"))))
     (.setExecutable script true)
     (.getCanonicalPath script))))

(defn- await-file [file]
  (loop [n 0]
    (cond (.exists (io/file file)) (Long/parseLong (str/trim (slurp file)))
          (> n 500) nil
          :else (do (Thread/sleep 20) (recur (inc n))))))

(def ^:private host-exit-limit-s 20)

(defn- host-command [runtime form]
  (case runtime
    :bb ["bb" "-cp" (.getCanonicalPath (io/file "src")) "-e" form]
    :jvm ["java" "-cp" (System/getProperty "java.class.path") "clojure.main" "-e" form]))

(defn- host-runtimes []
  (cond-> [:bb] (nil? (System/getProperty "babashka.version")) (conj :jvm)))

(defn- exits-host!
  "Start a host process on runtime that opens an owned child with open-form,
  waits for dir/pid and exits. Returns the host's exit code and the child's pid
  once the child is gone, or fails the test when the host does not exit in time."
  ([runtime dir open-form] (exits-host! runtime dir open-form nil))
  ([runtime dir open-form env]
  (let [form (pr-str `(do (require 'clajent.session 'clajent.core 'clajent.internal.owned-stdio)
                          ~open-form
                          (loop [n# 0]
                            (when (and (not (.exists (java.io.File. ~dir "pid"))) (< n# 500))
                              (Thread/sleep 20) (recur (inc n#))))
                          (System/exit 0)))
        p (.start (let [builder (doto (ProcessBuilder. ^java.util.List (host-command runtime form))
                                  (.redirectErrorStream true))]
                    (doseq [[k v] env] (.put (.environment builder) k v))
                    builder))
        out (future (slurp (.getInputStream p)))
        pid (atom nil)]
    (try
      (if-not (.waitFor p host-exit-limit-s java.util.concurrent.TimeUnit/SECONDS)
        (is false (str runtime " host did not exit within " host-exit-limit-s " s"))
        (do (reset! pid (await-file (io/file dir "pid")))
            (is (= 0 (.exitValue p)) (str runtime " " (deref out 1000 "")))
            (is (pos-int? @pid) (str runtime ": the child started"))
            (is (loop [n 0]
                  (cond (not (pid-alive? (or @pid 0))) true
                        (> n 250) false
                        :else (do (Thread/sleep 20) (recur (inc n)))))
                (str runtime ": the child is gone after the host exited"))))
      (finally
        (.destroyForcibly p)
        (when-let [pid (or @pid (when (.exists (io/file dir "pid")) (await-file (io/file dir "pid"))))]
          (some-> (ProcessHandle/of pid) (.orElse nil) (.destroyForcibly))))))))

(def ^:private raw-open
  '(fn [opts] ((resolve 'clajent.internal.owned-stdio/open!) opts
               {:transport :test :receive! identity :message? (constantly false)
                :on-close! (fn [_] nil)})))

(deftest closing-an-owned-session-stops-a-child-that-ignores-sigterm
  (with-directory
    (fn [dir]
      (let [connection (owned-stdio/open! {:binary (sleeper-script! dir {:ignore-term? true}) :cwd dir}
                                          {:transport :test :receive! identity :message? (constantly false)
                                           :on-close! (fn [_] nil)})]
        (try
          (is (pos-int? (await-file (io/file dir "pid"))))
          (owned-stdio/close! connection)
          (let [done (deref (:done connection) 5000 ::stuck)]
            (is (not= ::stuck done) "close completes within a bound")
            (is (false? (.isAlive ^Process (:child connection)))))
          (finally
            (.destroyForcibly (.toHandle ^Process (:child connection)))))))))

(deftest host-exit-stops-an-owned-session-child
  (doseq [runtime (host-runtimes)]
    (with-directory
     (fn [dir]
       (exits-host! runtime dir
                    `((resolve 'clajent.session/open!)
                      {:provider :claude :cwd ~dir :binary ~(sleeper-script! dir)} 5000))))))

(deftest host-exit-kills-a-child-that-ignores-sigterm
  (doseq [runtime (host-runtimes)]
    (with-directory
     (fn [dir]
       (exits-host! runtime dir
                    `(~raw-open {:binary ~(sleeper-script! dir {:ignore-term? true}) :cwd ~dir}))))))

(deftest host-exit-removes-the-generated-context-directory
  (doseq [runtime (host-runtimes)]
    (with-directory
     (fn [dir]
       (let [context (io/file dir "context")]
         (.mkdir context)
         (spit (io/file context "prompt.md") "context")
         (exits-host! runtime dir
                      `(~raw-open {:binary ~(sleeper-script! dir) :cwd ~dir
                                   :context-dir ~(.getCanonicalPath context)}))
         (is (loop [n 0]
               (cond (not (.exists context)) true
                     (> n 250) false
                     :else (do (Thread/sleep 20) (recur (inc n)))))
             (str runtime ": the context directory is gone after the host exited")))))))

(deftest a-closed-owned-connection-leaves-live-stops
  (with-directory
   (fn [dir]
    (let [live @(requiring-resolve 'clajent.internal.process/live-stops)
          open! (requiring-resolve 'clajent.internal.owned-stdio/open!)
          close! (requiring-resolve 'clajent.internal.owned-stdio/close!)
          before (count @live)
          connection (open! {:binary (sleeper-script! dir) :cwd dir}
                            {:transport :test :receive! identity :message? (constantly false)
                             :on-close! (fn [_] nil)})]
      (try
        (is (= (inc before) (count @live)) "registered while open")
        (finally
          (close! connection)
          (deref (:done connection) 5000 nil)))
      (is (= before (count @live)) "removed once closed")))))

(defn- registered-stop
  "The stop fn that open! registered in live-stops while running open-fn, found
  as the one entry that was not there before. Returns [connection stop-id stop]."
  [live open-fn]
  (let [before (set (keys @live))
        connection (open-fn)
        added (remove before (keys @live))]
    [connection (first added) (get @live (first added))]))

(def ^:private raw-callbacks
  {:transport :test :receive! identity :message? (constantly false)})

(deftest the-registered-stop-waits-for-cleanup-even-when-closing-throws
  (with-directory
   (fn [dir]
     (let [live @(requiring-resolve 'clajent.internal.process/live-stops)
           open! (requiring-resolve 'clajent.internal.owned-stdio/open!)
           context (io/file dir "context")
           _ (.mkdir context)
           _ (spit (io/file context "prompt.md") "context")
           [connection stop-id stop]
           (registered-stop live
                            #(open! {:binary (sleeper-script! dir) :cwd dir
                                     :context-dir (.getCanonicalPath context)}
                                    (assoc raw-callbacks
                                           :on-close! (fn [_] (throw (ex-info "close failed" {}))))))
           pid (await-file (io/file dir "pid"))]
       (try
         (is (fn? stop) "the connection registered a stop")
         (is (pos-int? pid) "the child started")
         (is (thrown? clojure.lang.ExceptionInfo (stop)) "the closing failure still propagates")
         (is (false? (pid-alive? (or pid 0))) "the child is gone when the stop returns")
         (is (not (.exists context)) "the context directory is gone when the stop returns")
         (is (realized? (:done connection)) ":done is resolved when the stop returns")
         (is (not (contains? @live stop-id)) "the stop is unregistered")
         (finally
           (when stop-id (swap! live dissoc stop-id))
           (some-> pid ProcessHandle/of (.orElse nil) (.destroyForcibly))))))))

(deftest a-supervisor-failure-still-unregisters-and-resolves-done
  (with-directory
   (fn [dir]
     (let [live @(requiring-resolve 'clajent.internal.process/live-stops)
           open! (requiring-resolve 'clajent.internal.owned-stdio/open!)
           close! (requiring-resolve 'clajent.internal.owned-stdio/close!)
           real-daemon! process/daemon!
           context (io/file dir "context")]
       (.mkdir context)
       ;; The supervisor derefs the reader tasks after terminating the child; a
       ;; task that cannot be dereferenced makes the supervisor throw there.
       (with-redefs [process/daemon! (fn [name f]
                                       (let [task (real-daemon! name f)]
                                         (if (= "clajent-stdio-stdout" name) (Object.) task)))]
         (let [[connection stop-id] (registered-stop
                                     live
                                     #(open! {:binary (sleeper-script! dir) :cwd dir
                                              :context-dir (.getCanonicalPath context)}
                                             (assoc raw-callbacks :on-close! (fn [_] nil))))
               pid (await-file (io/file dir "pid"))]
           (try
             (is (contains? @live stop-id) "registered while open")
             (close! connection)
             (let [done (deref (:done connection) 5000 ::stuck)]
               (is (map? done) (pr-str done))
               (is (= :cleanup (get-in done [:error :reason])))
               (is (= :transport (get-in done [:error :kind]))))
             (is (not (contains? @live stop-id)) "the stop is unregistered after the failure")
             (finally
               (when stop-id (swap! live dissoc stop-id))
               (some-> pid ProcessHandle/of (.orElse nil) (.destroyForcibly))))))))))

(deftest host-exit-removes-the-generated-codex-home
  (doseq [runtime (host-runtimes)]
    (with-directory
     (fn [dir]
       (let [script (io/file dir "homed")
             source (io/file dir "codex-source")]
         (.mkdir source)
         ;; Records CODEX_HOME, then the pid (the pid file is what the host waits for).
         (spit script (str "#!/bin/sh\necho \"$CODEX_HOME\" > '" dir "/home'\n"
                           "echo $$ > '" dir "/pid.tmp'\nmv '" dir "/pid.tmp' '" dir "/pid'\n"
                           "exec sleep 60\n"))
         (.setExecutable script true)
         (exits-host! runtime dir
                      `(~raw-open {:binary ~(.getCanonicalPath script) :cwd ~dir
                                   :env ["PATH"]
                                   :codex-home {:source ~(.getCanonicalPath source)
                                                :links [] :agents-md "rules"}}))
         (let [home-file (io/file dir "home")
               home (when (.exists home-file) (str/trim (slurp home-file)))]
           (is (seq home) (str runtime ": the child saw a generated CODEX_HOME"))
           (when (seq home)
             (is (loop [n 0]
                   (cond (not (.exists (io/file home))) true
                         (> n 250) false
                         :else (do (Thread/sleep 20) (recur (inc n)))))
                 (str runtime ": the Codex home is gone after the host exited"))
             (delete! home))))))))

(deftest host-exit-removes-a-turns-artifact-directory
  (doseq [runtime (host-runtimes)]
    (with-directory
     (fn [dir]
       (let [script (io/file dir "schema-sleeper")]
         ;; Records the --output-schema path, then the pid (what the host waits for).
         (spit script (str "#!/bin/sh\nprev=\n"
                           "for a in \"$@\"; do\n"
                           "  if [ \"$prev\" = \"--output-schema\" ]; then echo \"$a\" > '" dir "/schema'; fi\n"
                           "  prev=$a\ndone\n"
                           "echo $$ > '" dir "/pid.tmp'\nmv '" dir "/pid.tmp' '" dir "/pid'\n"
                           "exec sleep 60\n"))
         (.setExecutable script true)
         (exits-host! runtime dir
                      `((resolve 'clajent.core/start!)
                        {:provider :codex :cwd ~dir :prompt "hi" :output-schema {"type" "string"}}
                        {:binary ~(.getCanonicalPath script)}))
         (let [schema-file (io/file dir "schema")
               schema (when (.exists schema-file) (str/trim (slurp schema-file)))]
           (is (seq schema) (str runtime ": the child saw an output schema file"))
           (when (seq schema)
             (is (loop [n 0]
                   (cond (not (.exists (io/file schema))) true
                         (> n 250) false
                         :else (do (Thread/sleep 20) (recur (inc n)))))
                 (str runtime ": the artifact file is gone after the host exited"))
             (is (not (.exists (.getParentFile (io/file schema))))
                 (str runtime ": the artifact directory is gone after the host exited"))
             (delete! (.getParentFile (io/file schema))))))))))

(defn- wait-gone? [pred]
  (loop [n 0]
    (cond (pred) true
          (> n 250) false
          :else (do (Thread/sleep 20) (recur (inc n))))))

(deftest host-exit-cleans-up-a-turn-whose-descendant-holds-stdout
  (doseq [runtime (host-runtimes)]
    (with-directory
     (fn [dir]
       (let [script (io/file dir "holder")]
         ;; Records the --output-schema path, starts a descendant that holds stdout and
         ;; stderr, writes the pid, and exits, so the turn is draining when the host exits.
         (spit script (str "#!/bin/sh\nprev=\n"
                           "for a in \"$@\"; do\n"
                           "  if [ \"$prev\" = \"--output-schema\" ]; then echo \"$a\" > '" dir "/schema'; fi\n"
                           "  prev=$a\ndone\n"
                           "sleep 60 &\necho $! > '" dir "/sleeper.pid'\n"
                           "echo $$ > '" dir "/pid.tmp'\nmv '" dir "/pid.tmp' '" dir "/pid'\n"
                           "exit 0\n"))
         (.setExecutable script true)
         (try
           (exits-host! runtime dir
                        `(do ((resolve 'clajent.core/start!)
                              {:provider :codex :cwd ~dir :prompt "hi" :output-schema {"type" "string"}}
                              {:binary ~(.getCanonicalPath script)})
                             ;; Let the child exit, so the host stops a turn that is draining.
                             (loop [n# 0]
                               (when (and (not (.exists (java.io.File. ~dir "pid"))) (< n# 500))
                                 (Thread/sleep 20) (recur (inc n#))))
                             (Thread/sleep 300)))
           (let [schema-file (io/file dir "schema")
                 schema (when (.exists schema-file) (str/trim (slurp schema-file)))]
             (is (seq schema) (str runtime ": the child saw an output schema file"))
             (when (seq schema)
               (is (wait-gone? #(not (.exists (.getParentFile (io/file schema)))))
                   (str runtime ": the artifact directory is gone after the host exited"))
               (delete! (.getParentFile (io/file schema)))))
           (finally
             (when-let [pid (some-> (io/file dir "sleeper.pid") (as-> f (when (.exists f) (str/trim (slurp f)))))]
               (some-> (ProcessHandle/of (Long/parseLong pid)) (.orElse nil) .destroyForcibly)))))))))

(deftest host-exit-removes-a-hermetic-codex-turns-home
  (doseq [runtime (host-runtimes)]
    (with-directory
     (fn [dir]
       (let [script (io/file dir "homed")
             source (io/file dir "codex-source")]
         (.mkdir source)
         (spit script (str "#!/bin/sh\necho \"$CODEX_HOME\" > '" dir "/home'\n"
                           "echo $$ > '" dir "/pid.tmp'\nmv '" dir "/pid.tmp' '" dir "/pid'\n"
                           "exec sleep 60\n"))
         (.setExecutable script true)
         ;; The host reads its Codex source and user files from dir, never the user's.
         (exits-host! runtime dir
                      `((resolve 'clajent.core/start!)
                        {:provider :codex :cwd ~dir :prompt "hi" :context {:mode :hermetic}}
                        {:binary ~(.getCanonicalPath script)})
                      {"CODEX_HOME" (.getCanonicalPath source) "HOME" dir})
         (let [home-file (io/file dir "home")
               home (when (.exists home-file) (str/trim (slurp home-file)))]
           (is (seq home) (str runtime ": the child saw a generated CODEX_HOME"))
           (is (not= (.getCanonicalPath source) home))
           (when (seq home)
             (is (wait-gone? #(not (.exists (io/file home))))
                 (str runtime ": the generated Codex home is gone after the host exited"))
             (delete! home))))))))

(deftest process-visibility-for-natural-exit-and-launch-failure
  (doseq [provider [:claude :codex]]
    (with-fixture [cwd {}]
      (let [handle (core/start! (request provider cwd) {:binary fixture-binary})
            result @handle
            facts (get-in result [:native :process])]
        (is (= :completed (:status result)))
        (is (pos-int? (:pid facts)))
        (is (= :exited (:phase facts)))
        (is (= 0 (:exit-code facts)))
        (is (false? (:alive? facts)))
        (is (not (contains? facts :termination)))
        (is (= facts (:process (core/snapshot handle))))))
    (with-fixture [cwd {}]
      (let [handle (core/start! (request provider cwd) {:binary (str cwd "/absent-provider")})
            result @handle
            facts (get-in result [:native :process])
            final-snapshot (core/snapshot handle)]
        (is (= :failed (:status result)))
        (is (= :executable (get-in result [:error :kind])))
        (is (nil? (:pid facts)))
        (is (= :not-started (:phase facts)))
        (is (false? (:alive? facts)))
        (is (= facts (:process final-snapshot)))
        (Thread/sleep 20)
        (is (= final-snapshot (core/snapshot handle)))))))

(deftest fatal-json-failure-stops-a-gated-child-and-freezes-stream-evidence
  (doseq [provider [:claude :codex]]
    (with-fixture [cwd {"mode" "malformed-gated"}]
      (let [events (atom [])
            handle (core/start! (request provider cwd)
                                {:binary fixture-binary :on-event #(swap! events conj %)})]
        (try
          (let [result (deref handle 2500 ::stuck)
                final-snapshot (core/snapshot handle)]
            (is (map? result) (pr-str result))
            (is (= :failed (:status result)))
            (is (= :protocol (get-in result [:error :kind])))
            (is (= :stdout (get-in result [:error :stream])))
            (is (= "{invalid json" (get-in result [:error :invalid-line])))
            (is (= (:error result) (get-in result [:native :process-error])))
            (is (= "Narration, not the final answer" (:text result)))
            (is (= (if (= provider :codex) codex-session-id "synthetic-session")
                   (get-in result [:session :id])))
            (is (nil? (get-in result [:native :terminal])))
            (is (= 3 (get-in result [:native :event-count])))
            (is (<= (count @events) 3))
            (is (every? #(not= :turn/completed (:type %)) @events))
            (let [facts (get-in result [:native :observer])]
              (is (= 3 (+ (:started-count facts) (:discarded-count facts)
                          (:overflow-count facts)))))
            (is (integer? (get-in result [:native :exit-code])))
            (is (false? (fixture-alive? cwd)))
            (is (false? (core/cancel! handle)))
            (Thread/sleep 50)
            (is (= final-snapshot (core/snapshot handle)))
            (is (= result @handle)))
          (finally (core/cancel! handle) (deref handle 5000 nil)))))))

(deftest broken-stdin-signals-failure-before-child-exit
  (doseq [provider [:claude :codex]]
    (with-fixture [cwd {"mode" "broken-stdin-gated"}]
      (let [handle (core/start! (assoc (request provider cwd) :prompt (apply str (repeat 1048576 "x")))
                                {:binary fixture-binary})]
        (try
          (let [result (deref handle 2500 ::stuck)]
            (is (= :failed (:status result)) (pr-str result))
            (is (= :transport (get-in result [:error :kind])))
            (is (= :stdin (get-in result [:error :stream])))
            (is (= (:error result) (get-in result [:native :process-error])))
            (is (integer? (get-in result [:native :exit-code])))
            (is (false? (fixture-alive? cwd))))
          (finally (core/cancel! handle) (deref handle 5000 nil)))))))

(deftest oversized-stdout-frames-fail-before-delimiter-or-child-exit
  (doseq [provider [:claude :codex] ending ["\n" ""]]
    (with-fixture [cwd {"mode" "frame-oversized-gated"
                        "frame_size" (inc jsonl/frame-limit-bytes) "frame_ending" ending}]
      (let [handle (core/start! (request provider cwd) {:binary fixture-binary})]
        (try
          (let [result (deref handle 5000 ::stuck)
                error (:error result)
                frozen (core/snapshot handle)]
            (is (= :failed (:status result)) (pr-str result))
            (is (= :output-limit (:kind error)))
            (is (= :frame-too-large (:reason error)))
            (is (= :stdout (:stream error)))
            (is (= jsonl/frame-limit-bytes (:limit-bytes error)))
            (is (= (inc jsonl/frame-limit-bytes) (:observed-bytes error)))
            (is (= error (get-in result [:native :process-error])))
            (is (not (contains? error :invalid-line)))
            (is (< (count (pr-str error)) 400))
            (is (= "Narration, not the final answer" (:text result)))
            (is (= (if (= provider :codex) codex-session-id "synthetic-session")
                   (get-in result [:session :id])))
            (is (= 3 (get-in result [:native :event-count])))
            (is (nil? (get-in result [:native :terminal])))
            (is (integer? (get-in result [:native :exit-code])))
            (is (false? (fixture-alive? cwd)))
            (is (false? (core/cancel! handle)))
            (Thread/sleep 20)
            (is (= frozen (core/snapshot handle)))
            (is (= result @handle)))
          (finally (core/cancel! handle) (deref handle 5000 nil)))))))

(deftest exact-byte-boundary-frames-remain-valid-for-both-providers
  (doseq [provider [:claude :codex] size [(dec jsonl/frame-limit-bytes) jsonl/frame-limit-bytes]]
    (with-fixture [cwd {"mode" "frame-sized" "frame_size" size
                        "frame_fill" "λ" "frame_ending" "\r\n"}]
      (let [handle (core/start! (request provider cwd) {:binary fixture-binary})]
        (try
          (let [result (deref handle 10000 ::stuck)]
            (is (= :completed (:status result)) (pr-str result))
            (is (= "Terminal answer" (:text result)))
            (is (= 5 (get-in result [:native :event-count])))
            (is (= 0 (get-in result [:native :exit-code])))
            (is (false? (fixture-alive? cwd))))
          (finally (core/cancel! handle) (deref handle 5000 nil)))))))

(deftest the-frame-limit-is-an-execution-option
  (doseq [provider [:claude :codex]]
    (testing "a smaller limit fails a frame over it, and reports that limit"
      (with-fixture [cwd {"mode" "frame-sized" "frame_size" 4096}]
        (let [result (deref (core/start! (request provider cwd) {:binary fixture-binary :frame-limit-bytes 2048}) 10000 ::stuck)]
          (is (= :failed (:status result)) (pr-str result))
          (is (= [:output-limit :frame-too-large 2048 2049]
                 ((juxt :kind :reason :limit-bytes :observed-bytes) (:error result)))))))
    (testing "a larger limit admits a frame over the default"
      (with-fixture [cwd {"mode" "frame-sized" "frame_size" (inc jsonl/frame-limit-bytes)}]
        (let [result (deref (core/start! (request provider cwd)
                                         {:binary fixture-binary :frame-limit-bytes (* 2 jsonl/frame-limit-bytes)})
                            10000 ::stuck)]
          (is (= :completed (:status result)) (pr-str result))
          (is (= "Terminal answer" (:text result))))))))

(deftest reader-setup-failures-signal-the-live-supervisor
  (doseq [provider [:claude :codex] stream [:stdout :stderr]]
    (with-fixture [cwd {"mode" "gated"}]
      (let [original-reader io/reader
            original-input io/input-stream
            prefix (str "clajent-" (name stream) "-")
            wrap (fn [f]
                   (fn [& args]
                     (if (.startsWith (.getName (Thread/currentThread)) prefix)
                       (do (wait-ready! cwd)
                           (throw (java.io.IOException. "injected-reader-failure")))
                       (apply f args))))]
        (with-redefs [io/reader (wrap original-reader)
                      io/input-stream (wrap original-input)]
          (let [handle (core/start! (request provider cwd) {:binary fixture-binary})]
            (try
              (let [result (deref handle 2500 ::stuck)]
                (is (= :failed (:status result)) (pr-str result))
                (is (= :transport (get-in result [:error :kind])))
                (is (= stream (get-in result [:error :stream])))
                (is (= "injected-reader-failure" (get-in result [:error :message])))
                (is (= (:error result) (get-in result [:native :process-error])))
                (is (false? (fixture-alive? cwd))))
              (finally (core/cancel! handle) (deref handle 5000 nil)))))))))

(defn invoke-codex [mode req]
  (let [host {:binary fixture-binary}]
    (case mode
      :native (codex/exec! (cond-> (merge (dissoc req :provider :session :provider-options)
                                        (:provider-options req))
                            (:session req) (assoc :resume (get-in req [:session :id]))) host)
      :sync (core/run! req host)
      :async (let [handle (core/start! req host)]
               (try
                 (let [result (deref handle 5000 ::stuck)]
                   (is (map? result) (pr-str result))
                   (is (= (:status result) (:status (core/snapshot handle))))
                   (is (= (:session result) (:session (core/snapshot handle))))
                   result)
                 (finally (core/cancel! handle)))))))

(defn assert-artifact-cleaned! [cwd]
  (let [path (get (json/read-str (slurp (io/file cwd "artifact-info.json"))) "path")]
    (is (not (.exists (io/file path))))
    (is (not (.exists (.getParentFile (io/file path)))))))

(deftest codex-answer-artifact-byte-boundaries-across-facades
  (doseq [mode [:native :sync :async] structured? [false true]
          size [(dec artifact/last-message-limit-bytes) artifact/last-message-limit-bytes]]
    (with-fixture [cwd {"artifact_size" size "artifact_structured" structured?}]
      (let [req (cond-> (request :codex cwd) structured? (assoc :output-schema {"type" "string"}))
            result (invoke-codex mode req)
            native (if (= mode :native) result (:native result))
            raw (:last-message native)]
        (is (= :completed (:status result)) (:error result))
        (is (= size (alength (.getBytes ^String raw "UTF-8"))))
        (is (= codex-session-id (if (= mode :native) (:thread-id result) (get-in result [:session :id]))))
        (is (= "turn.completed" (get-in native [:terminal "type"])))
        (is (= 0 (:exit-code native)))
        (when (and structured? (not= mode :native))
          (is (string? (:data result)))
          (is (= (- size 2) (alength (.getBytes ^String (:data result) "UTF-8")))))
        (when (not= mode :native) (is (= raw (:text result))))
        (assert-artifact-cleaned! cwd)))))

(deftest oversized-codex-answer-artifacts-fail-with-terminal-evidence
  (doseq [mode [:native :sync :async] structured? [false true]]
    (with-fixture [cwd {"artifact_size" (inc artifact/last-message-limit-bytes)
                        "artifact_structured" structured?}]
      (let [req (cond-> (request :codex cwd) structured? (assoc :output-schema {"type" "string"}))
            result (invoke-codex mode req)
            native (if (= mode :native) result (:native result))
            error (:error result)]
        (is (= :failed (:status result)))
        (is (= :output-limit (:kind error)))
        (is (= :artifact-too-large (:reason error)))
        (is (= :last-message (:artifact error)))
        (is (= artifact/last-message-limit-bytes (:limit-bytes error)))
        (is (= (inc artifact/last-message-limit-bytes) (:observed-bytes error)))
        (is (< (count (pr-str error)) 400))
        (is (= error (:process-error native)))
        (is (= "turn.completed" (get-in native [:terminal "type"])))
        (is (= codex-session-id (if (= mode :native) (:thread-id result) (get-in result [:session :id]))))
        (is (= 0 (:exit-code native)))
        (is (nil? (:last-message native)))
        (is (= "Narration, not the final answer" (:partial-text native)))
        (when (not= mode :native) (is (= (:partial-text native) (:text result))))
        (is (not (contains? result :data)))
        (is (false? (fixture-alive? cwd)))
        (assert-artifact-cleaned! cwd)))))

(deftest codex-answer-file-symlink-is-not-read-or-followed-during-cleanup
  (with-fixture [outside {}]
    (let [target (io/file outside "keep.txt")]
      (spit target "outside answer must not be read")
      (with-fixture [cwd {"mode" "symlink-file" "outside_file" (.getCanonicalPath target)}]
        (let [result (execute :codex cwd)]
          (is (= :failed (:status result)))
          (is (= :protocol (get-in result [:error :kind])))
          (is (nil? (get-in result [:native :last-message])))
          (is (not= "outside answer must not be read" (:text result)))
          (is (= "outside answer must not be read" (slurp target)))
          (assert-artifact-cleaned! cwd))))))

(deftest codex-session-names-are-rejected-before-process-launch
  (doseq [mode [:native :sync :async]]
    (with-fixture [cwd {}]
      (let [req (assoc (request :codex cwd)
                       :session {:provider :codex :id "missing-thread-name"})
            error (try (invoke-codex mode req) nil
                       (catch clojure.lang.ExceptionInfo e (ex-data e)))]
        (is (= :invalid-input (:kind error)))
        (is (= [:session :id] (:path error)))
        (is (= :exact-session-required (:reason error)))
        (is (not (.exists (io/file cwd "seen.json"))))))))

(deftest codex-can-resume-the-observed-fresh-identity
  (doseq [mode [:native :sync :async]]
    (with-fixture [cwd {}]
      (let [fresh (invoke-codex mode (request :codex cwd))
            observed (if (= mode :native) (:thread-id fresh) (get-in fresh [:session :id]))
            requested (.toUpperCase ^String observed java.util.Locale/ROOT)
            resumed (invoke-codex mode (assoc (request :codex cwd)
                                              :session {:provider :codex :id requested}))
            seen (json/read-str (slurp (io/file cwd "seen.json")))]
        (is (= :completed (:status fresh)))
        (is (= :completed (:status resumed)) (pr-str resumed))
        (is (= codex-session-id observed))
        (is (= observed (if (= mode :native) (:thread-id resumed) (get-in resumed [:session :id]))))
        (is (= ["exec" "resume"] (subvec (get seen "argv") 0 2)))
        (is (= [requested "-"] (vec (take-last 2 (get seen "argv")))))))))

(deftest codex-continuation-must-report-the-requested-identity
  (doseq [mode [:native :sync :async]
          [settings observed reason]
          [[{"session" "72b5dc77-10a0-493c-b1e4-7786c25a8ff8"}
            "72b5dc77-10a0-493c-b1e4-7786c25a8ff8" :session-mismatch]
           [{"omit_session_start" true} nil :missing-session]]]
    (with-fixture [cwd settings]
      (let [result (invoke-codex mode (assoc (request :codex cwd)
                                            :session {:provider :codex :id codex-session-id}))
            native (if (= mode :native) result (:native result))]
        (is (= :failed (:status result)) (pr-str result))
        (is (= :protocol (get-in result [:error :kind])))
        (is (= reason (get-in result [:error :reason])))
        (is (= codex-session-id (get-in result [:error :expected-session-id])))
        (is (= observed (get-in result [:error :observed-session-id])))
        (is (= observed (if (= mode :native) (:thread-id result) (get-in result [:session :id]))))
        (is (= reason (get-in native [:session-error :reason])))
        (is (= "turn.completed" (get-in native [:terminal "type"])))
        (is (= "Terminal answer" (:last-message native)))
        (when (not= mode :native)
          (is (= "Terminal answer" (:text result))))))))

(deftest codex-reasoning-and-search-settings-reach-fresh-and-resumed-processes
  (doseq [mode [:native :sync :async] resume? [false true]]
    (with-fixture [cwd {}]
      (let [options {:reasoning-effort "custom/λ🦀\n\"quoted\"\u007f"
                     :reasoning-summary "none" :verbosity "low" :web-search "disabled"
                     :sandbox "read-only" :approval-policy "never"
                     :enabled-features ["web_search_request"]}
            req (cond-> (assoc (request :codex cwd) :provider-options options)
                  resume? (assoc :session {:provider :codex :id codex-session-id}))
            result (invoke-codex mode req)
            seen (json/read-str (slurp (io/file cwd "seen.json")))
            args (get seen "argv")
            config (into [] (keep (fn [[flag value]] (when (= "-c" flag) value)))
                         (partition 2 1 args))]
        (is (= :completed (:status result)) (pr-str result))
        (is (= ["sandbox_mode=\"read-only\"" "approval_policy=\"never\""
                "model_reasoning_effort=\"custom/λ🦀\\n\\\"quoted\\\"\\u007f\""
                "model_reasoning_summary=\"none\"" "model_verbosity=\"low\""
                "web_search=\"disabled\""] config))
        (is (some #{["--enable" "web_search_request"]} (map vec (partition 2 1 args))))
        (is (= (:prompt req) (get seen "stdin")))
        (is (= (if resume? ["exec" "resume"] ["exec"])
               (subvec args 0 (if resume? 2 1))))))))

(deftest malformed-codex-config-settings-fail-before-spawn
  (doseq [mode [:native :sync :async]
          options [{:reasoning-effort nil} {:reasoning-summary "verbose"}
                   {:verbosity :low} {:web-search false}]]
    (with-fixture [cwd {}]
      (is (thrown? clojure.lang.ExceptionInfo
                   (invoke-codex mode (assoc (request :codex cwd) :provider-options options))))
      (is (not (.exists (io/file cwd "seen.json")))))))

(deftest codex-parent-options-reach-fresh-and-resumed-processes
  (doseq [mode [:native :sync :async] resume? [false true]]
    (with-fixture [cwd {}]
      (let [options {:profile "--fixture" :oss true :local-provider "custom/λ provider"
                     :add-dirs ["--writable dir" "relative,dir" "/not-read-by-planning/🦀"]
                     :color "never" :sandbox "read-only" :approval-policy "never"
                     :images ["image.png"]}
            req (cond-> (assoc (request :codex cwd) :provider-options options)
                  resume? (assoc :session {:provider :codex :id codex-session-id}))
            result (invoke-codex mode req)
            seen (json/read-str (slurp (io/file cwd "seen.json")))
            args (get seen "argv")
            prefix (cond-> ["exec" "--profile=--fixture" "--oss"
                            "--local-provider" "custom/λ provider"
                            "--add-dir=--writable dir" "--add-dir" "relative,dir"
                            "--add-dir" "/not-read-by-planning/🦀" "--color" "never"]
                     resume? (conj "resume"))]
        (is (= :completed (:status result)) (pr-str result))
        (is (= prefix (subvec args 0 (count prefix))))
        (is (= "--json" (nth args (count prefix))))
        (is (= (if resume? ["--" codex-session-id "-"] ["--" "-"])
               (vec (take-last (if resume? 3 2) args))))
        (is (= cwd (get seen "cwd")))
        (is (= (:prompt req) (get seen "stdin")))
        (is (= codex-session-id
               (if (= mode :native) (:thread-id result) (get-in result [:session :id]))))))))

(deftest ignored-codex-parent-options-are-rejected-before-spawn
  (doseq [mode [:native :sync :async]
          options [{:local-provider "ollama"}
                   {:local-provider "custom" :oss false}
                   {:profile "work" :ignore-user-config true}]]
    (with-fixture [cwd {}]
      (let [error (try (invoke-codex mode (assoc (request :codex cwd)
                                               :provider-options options))
                       nil
                       (catch clojure.lang.ExceptionInfo e (ex-data e)))]
        (is (= :unsupported-configuration (:kind error)))
        (is (= :conflicting-option (:reason error)))
        (is (not (.exists (io/file cwd "seen.json"))))))))

(deftest codex-approval-controls-preserve-native-and-common-process-parity
  (doseq [mode [:native :sync :async] resume? [false true]
          [options automatic? config]
          [[{:full-auto true} false ["sandbox_mode=\"workspace-write\""]]
           [{:approve-for-me true} true []]
           [{:approve-for-me true :full-auto true :approval-policy "on-request"}
            true ["sandbox_mode=\"workspace-write\"" "approval_policy=\"on-request\""]]]]
    (with-fixture [cwd {}]
      (let [req (cond-> (assoc (request :codex cwd) :provider-options options)
                  resume? (assoc :session {:provider :codex :id codex-session-id}))
            result (invoke-codex mode req)
            seen (json/read-str (slurp (io/file cwd "seen.json")))
            args (get seen "argv")
            prefix (cond-> ["exec"] automatic? (conj "--approve-for-me")
                                         resume? (conj "resume"))]
        (is (= :completed (:status result)) (pr-str result))
        (is (= prefix (subvec args 0 (count prefix))))
        (is (= config (into [] (keep (fn [[flag value]] (when (= "-c" flag) value)))
                             (partition 2 1 args))))
        (is (not-any? #{"--full-auto" "--sandbox"} args))
        (is (= (:prompt req) (get seen "stdin")))
        (is (= codex-session-id
               (if (= mode :native) (:thread-id result) (get-in result [:session :id]))))))))

(deftest contradictory-codex-approval-modes-fail-before-launch
  (doseq [mode [:native :sync :async] resume? [false true]
          options [{:full-auto true :sandbox "read-only"}
                   {:approve-for-me true :approval-policy "never"}
                   {:approve-for-me true :dangerously-bypass-approvals-and-sandbox true}]]
    (with-fixture [cwd {}]
      (let [req (cond-> (assoc (request :codex cwd) :provider-options options)
                  resume? (assoc :session {:provider :codex :id codex-session-id}))
            error (try (invoke-codex mode req) nil
                       (catch clojure.lang.ExceptionInfo e (ex-data e)))]
        (is (= :unsupported-configuration (:kind error)))
        (is (= :conflicting-option (:reason error)))
        (is (not (.exists (io/file cwd "seen.json"))))))))

(deftest codex-rollout-budget-config-survives-fresh-and-resumed-processes
  (doseq [mode [:native :sync :async] resume? [false true]
          [budget expected]
          [[{:limit-tokens 1000}
            "features.rollout_budget={enabled=true,limit_tokens=1000,reminder_at_remaining_tokens=[],sampling_token_weight=1.0,prefill_token_weight=1.0}"]
           [{:limit-tokens 1000 :reminder-at-remaining-tokens [500 100]
             :sampling-token-weight 1.5 :prefill-token-weight 0.25}
            "features.rollout_budget={enabled=true,limit_tokens=1000,reminder_at_remaining_tokens=[500,100],sampling_token_weight=1.5,prefill_token_weight=0.25}"]]]
    (with-fixture [cwd {}]
      (let [req (cond-> (assoc (request :codex cwd)
                               :provider-options {:rollout-budget budget :approval-policy "never"})
                  resume? (assoc :session {:provider :codex :id codex-session-id}))
            result (invoke-codex mode req)
            seen (json/read-str (slurp (io/file cwd "seen.json")))
            args (get seen "argv")
            config (into [] (keep (fn [[flag value]] (when (= "-c" flag) value)))
                         (partition 2 1 args))]
        (is (= :completed (:status result)) (pr-str result))
        (is (= ["approval_policy=\"never\"" expected] config))
        (is (= (:prompt req) (get seen "stdin")))
        (is (= cwd (get seen "cwd")))
        (is (= (if resume? ["exec" "resume"] ["exec"])
               (subvec args 0 (if resume? 2 1))))
        (is (= codex-session-id
               (if (= mode :native) (:thread-id result) (get-in result [:session :id]))))))))

(deftest invalid-codex-rollout-budgets-fail-before-spawn
  (doseq [mode [:native :sync :async]
          options [{:rollout-budget {:limit-tokens 0}}
                   {:rollout-budget {:limit-tokens 100 :prefill-token-weight Double/NaN}}
                   {:rollout-budget {:limit-tokens 100 :reminder-at-remaining-tokens [100]}}
                   {:rollout-budget {:limit-tokens 100} :enabled-features ["rollout_budget"]}
                   {:rollout-budget {:limit-tokens 100} :disabled-features ["rollout_budget"]}]]
    (with-fixture [cwd {}]
      (is (thrown? clojure.lang.ExceptionInfo
                   (invoke-codex mode (assoc (request :codex cwd) :provider-options options))))
      (is (not (.exists (io/file cwd "seen.json")))))))

(deftest codex-raw-config-preserves-order-and-literal-arguments
  (doseq [mode [:native :sync :async] resume? [false true]]
    (with-fixture [cwd {}]
      (let [entries ["model_context_window=4096" "features.future_other=true"
                     "future.text=literal λ\n$(not-a-shell-command)=kept"
                     "future.path=\"{clajent:last-message}\"" "-future=true"]
            req (cond-> (assoc (request :codex cwd)
                               :provider-options {:config-overrides entries :web-search "disabled"})
                  resume? (assoc :session {:provider :codex :id codex-session-id}))
            result (invoke-codex mode req)
            seen (json/read-str (slurp (io/file cwd "seen.json")))
            args (get seen "argv")
            config (into [] (keep (fn [[flag value]] (when (= "-c" flag) value)))
                         (partition 2 1 args))]
        (is (= :completed (:status result)) (pr-str result))
        (is (= (into ["web_search=\"disabled\""] (butlast entries)) config))
        (is (some #{"--config=-future=true"} args))
        (is (= (:prompt req) (get seen "stdin")))
        (is (= cwd (get seen "cwd")))
        (is (= "Terminal answer" (if (= mode :native) (:last-message result) (:text result))))))))

(deftest conflicting-codex-config-overrides-fail-before-spawn
  (doseq [mode [:native :sync :async]
          options [{:config-overrides ["foo=1" "foo.bar=2"]}
                   {:sandbox "read-only" :config-overrides ["sandbox_mode=other"]}
                   {:rollout-budget {:limit-tokens 100} :config-overrides ["features={}"]}
                   {:config-overrides ["model=other"]}]]
    (with-fixture [cwd {}]
      (let [error (try (invoke-codex mode (assoc (request :codex cwd) :provider-options options)) nil
                       (catch clojure.lang.ExceptionInfo e (ex-data e)))]
        (is (= :unsupported-configuration (:kind error)))
        (is (= :conflicting-option (:reason error)))
        (is (not (.exists (io/file cwd "seen.json"))))))))

(def fork-source-id "019b1e96-6935-7a02-a61e-325504b0b832")

(deftest codex-fork-child-can-be-resumed-through-all-entry-points
  (doseq [mode [:native :sync :async]]
    (with-fixture [cwd {"data" nil}]
      (let [source (.toUpperCase fork-source-id)
            options {:fork-from source :profile "fixture" :color "never"
                     :images ["--literal.png"] :thread-source "fork-fixture"
                     :sandbox "read-only" :approval-policy "never"
                     :rollout-budget {:limit-tokens 100} :config-overrides ["features.other=true"]}
            forked (invoke-codex mode (assoc (request :codex cwd)
                                             :provider-options options :output-schema {"type" "null"}))
            seen (json/read-str (slurp (io/file cwd "seen.json")))
            args (get seen "argv")
            child (if (= mode :native) (:thread-id forked) (get-in forked [:session :id]))
            resumed (invoke-codex mode (assoc (request :codex cwd)
                                              :session {:provider :codex :id child}))
            resume-seen (json/read-str (slurp (io/file cwd "seen.json")))]
        (is (= :completed (:status forked)) (pr-str forked))
        (is (= ["exec" "--profile" "fixture" "--color" "never" "fork"] (subvec args 0 6)))
        (is (= ["--" source "-"] (vec (take-last 3 args))))
        (is (some #{"--image=--literal.png"} args))
        (is (= codex-session-id child))
        (is (not= source (.toUpperCase ^String child)))
        (is (= :completed (:status resumed)) (pr-str resumed))
        (is (= [child "-"] (vec (take-last 2 (get resume-seen "argv")))))
        (when (not= mode :native)
          (is (contains? forked :data))
          (is (nil? (:data forked))))))))

(deftest codex-fork-identity-failures-preserve-observation-and-native-output
  (doseq [mode [:native :sync :async]
          [settings observed reason]
          [[{"omit_session_start" true} nil :missing-session]
           [{"session" "named-child"} "named-child" :invalid-fork-session]
           [{"session" (.toUpperCase fork-source-id)} (.toUpperCase fork-source-id) :fork-source-reused]]]
    (with-fixture [cwd settings]
      (let [result (invoke-codex mode (assoc (request :codex cwd)
                                            :provider-options {:fork-from fork-source-id}))
            native (if (= mode :native) result (:native result))]
        (is (= :failed (:status result)))
        (is (= :protocol (get-in result [:error :kind])))
        (is (= reason (get-in result [:error :reason])))
        (is (= fork-source-id (get-in result [:error :source-session-id])))
        (is (= observed (if (= mode :native) (:thread-id result) (get-in result [:session :id]))))
        (is (= "Terminal answer" (:last-message native)))
        (is (= "turn.completed" (get-in native [:terminal "type"])))))))

(deftest codex-invalid-fork-selectors-fail-before-process-launch
  (doseq [mode [:native :sync :async] continuation? [false true]]
    (with-fixture [cwd {}]
      (let [req (cond-> (assoc (request :codex cwd)
                               :provider-options {:fork-from (if continuation? fork-source-id "named-source")})
                  continuation? (assoc :session {:provider :codex :id codex-session-id}))
            error (try (invoke-codex mode req) nil (catch clojure.lang.ExceptionInfo e (ex-data e)))]
        (is (= (if continuation? :unsupported-configuration :invalid-input) (:kind error)))
        (is (not (.exists (io/file cwd "seen.json"))))))))

(deftest four-real-process-launch-cases
  (doseq [provider [:claude :codex] resume? [false true]]
    (with-fixture [cwd {"session" (if (= provider :codex) codex-session-id "observed-session")}]
      (let [requested-id (if (= provider :codex) codex-session-id "exact-session")
            req (cond-> (request provider cwd)
                  resume? (assoc :session {:provider provider :id requested-id}))
            result (core/run! req {:binary fixture-binary})
            seen (json/read-str (slurp (io/file cwd "seen.json")))]
        (is (= :completed (:status result)) (pr-str result))
        (is (= (:prompt req) (get seen "stdin")))
        (is (= cwd (get seen "cwd")))
        (is (= resume? (boolean (some #{requested-id} (get seen "argv")))))
        (is (= "Terminal answer" (:text result)))
        (is (= {:provider provider :id (if (= provider :codex) codex-session-id "observed-session")}
               (:session result)))
        (is (nil? (:usage result)))
        (is (nil? (:cost-usd result)))
        (is (= result (edn/read-string (pr-str result))))
        (doseq [arg (get seen "argv") :when (.contains ^String arg "clajent-")]
          (when (.endsWith ^String arg "last-message.json")
            (is (not (.exists (io/file arg))))))))))

(deftest callbacks-do-not-change-projection
  (doseq [provider [:claude :codex]]
    (with-fixture [cwd {}]
      (let [events (atom [])
            without (execute provider cwd)
            with (execute provider cwd {:on-event #(swap! events conj %)})
            stable #(-> % (dissoc :run-id :duration-ms)
                        (update :native dissoc :observer)
                        (update-in [:native :process] dissoc :pid))]
        (is (= (stable without) (stable with)))
        (is (some #(= :unknown (:type %)) @events))
        (is (every? #(= (:run-id with) (:run-id %)) @events)))
      (let [result (execute provider cwd {:on-event (fn [_] (throw (ex-info "callback broke" {})))})]
        (is (= :completed (:status result)))
        (is (= :callback-error (get-in result [:native :diagnostics 0 :kind])))))))

(deftest failures-preserve-session-and-evidence
  (doseq [provider [:claude :codex]
          mode ["native-failure" "nonzero" "malformed" "missing-terminal"]]
    (with-fixture [cwd {"mode" mode}]
      (let [result (execute provider cwd)]
        (is (= :failed (:status result)) (str provider " " mode " " result))
        (is (= (if (= provider :codex) codex-session-id "synthetic-session")
               (get-in result [:session :id])))
        (is (some? (:error result)))
        (is (string? (:text result))))))
  (with-fixture [cwd {"mode" "missing-final"}]
    (is (= :failed (:status (execute :codex cwd))))))

(deftest structured-output-and-null-presence
  (doseq [provider [:claude :codex] value [{"revision" "abc" "findings" []} nil]]
    (with-fixture [cwd {"data" value}]
      (let [result (core/run! (assoc (request provider cwd) :output-schema {"type" ["object" "null"]})
                              {:binary fixture-binary})]
        (is (= :completed (:status result)) (pr-str result))
        (is (contains? result :data))
        (is (= value (:data result)))
        (is (= :not-performed (:schema-validation result)))
        (is (= result (edn/read-string (pr-str result)))))))
  (doseq [provider [:claude :codex]]
    (with-fixture [cwd {}]
      (let [result (core/run! (assoc (request provider cwd) :output-schema {"type" "object"})
                              {:binary fixture-binary})]
        (is (= :failed (:status result)))
        (is (not (contains? result :data)))))))

(deftest asynchronous-wait-and-cancellation
  (with-fixture [cwd {"mode" "gated"}]
    (let [handle (core/start! (request :claude cwd) {:binary fixture-binary})]
      (try
        (wait-ready! cwd)
        (is (false? (realized? handle)))
        (is (= ::waiting (deref handle 20 ::waiting)))
        (is (= :running (:status (core/snapshot handle))))
        (is (true? (core/cancel! handle)))
        (let [result (deref handle 5000 ::stuck)]
          (is (= :cancelled (:status result)) (pr-str result))
          (is (= :cancelled (:kind (:error result))))
          (is (= result @handle))
          (is (true? (realized? handle)))
          (is (false? (core/cancel! handle))))
        (finally (core/cancel! handle)))))
  (with-fixture [cwd {"mode" "gated"}]
    (let [result (core/run! (assoc (request :codex cwd) :timeout-ms 250) {:binary fixture-binary})]
      (is (= :timed-out (:status result)))
      (is (= :timeout (get-in result [:error :kind]))))))

(deftest concurrent-runs-are-isolated
  (with-fixture [a {"mode" "gated" "session" "a" "text" "Answer A"}]
    (with-fixture [b {"mode" "gated" "session" "b" "text" "Answer B"}]
      (let [events-a (atom []) events-b (atom [])
            ha (core/start! (request :codex a) {:binary fixture-binary :on-event #(swap! events-a conj %)})
            hb (core/start! (request :codex b) {:binary fixture-binary :on-event #(swap! events-b conj %)})]
        (try
          (wait-ready! a) (wait-ready! b)
          (is (= ::pending (deref ha 10 ::pending)))
          (spit (io/file b "release") "")
          (is (= "Answer B" (:text (deref hb 5000 nil))))
          (is (false? (realized? ha)))
          (spit (io/file a "release") "")
          (is (= "Answer A" (:text (deref ha 5000 nil))))
          (is (= "a" (get-in @ha [:session :id])))
          (is (= "b" (get-in @hb [:session :id])))
          (is (every? #(= (:run-id @ha) (:run-id %)) @events-a))
          (is (every? #(= (:run-id @hb) (:run-id %)) @events-b))
          (finally (core/cancel! ha) (core/cancel! hb)))))))

(deftest draining-both-streams-and-launch-failure
  (with-fixture [cwd {"mode" "flood"}]
    (let [result (core/run! (assoc (request :codex cwd) :timeout-ms 5000) {:binary fixture-binary})]
      (is (= :completed (:status result)) (pr-str result))
      (is (<= (count (get-in result [:native :stderr])) 16384))))
  (with-fixture [cwd {}]
    (let [result (core/run! (request :claude cwd) {:binary "/definitely/no/such/clajent-binary"})]
      (is (= :failed (:status result)))
      (is (= :executable (get-in result [:error :kind]))))
    (is (thrown? clojure.lang.ExceptionInfo
                 (core/start! (assoc (request :claude cwd) :unknown true) {:binary fixture-binary})))
    (is (not (.exists (io/file cwd "seen.json"))))))

(defn- fake-claude-holding-stdout!
  "A fake claude in cwd that prints an init event and, when terminal is given, that
  line; then starts `sleep 20 &` (inheriting stdout) and exits with exit-code."
  ([cwd terminal] (fake-claude-holding-stdout! cwd terminal 0))
  ([cwd terminal exit-code]
   (let [file (io/file cwd "fake-claude")]
     (spit file
           (str "#!/bin/sh\ncat >/dev/null\n"
                "echo '{\"type\":\"system\",\"subtype\":\"init\",\"session_id\":\"s1\"}'\n"
                (when terminal (str "echo '" terminal "'\n"))
                "sleep 20 &\necho $! > sleeper.pid\nexit " exit-code "\n"))
     (.setExecutable file true)
     (.getPath file))))

(def ^:private success-line
  "{\"type\":\"result\",\"subtype\":\"success\",\"is_error\":false,\"result\":\"ok\",\"session_id\":\"s1\"}")

(def ^:private error-line
  "{\"type\":\"result\",\"subtype\":\"success\",\"is_error\":true,\"result\":\"bad\",\"session_id\":\"s1\"}")

(defn- kill-sleeper! [cwd]
  (let [pid (io/file cwd "sleeper.pid")]
    (when (.exists pid)
      (some-> (ProcessHandle/of (Long/parseLong (.trim (slurp pid)))) (.orElse nil) .destroyForcibly))))

(defn- run-holding-stdout [cwd terminal exit-code]
  (try
    (let [binary (fake-claude-holding-stdout! cwd terminal exit-code)
          begun (System/nanoTime)
          ;; bounded, so a hang fails the test and still reaches the cleanup below
          result (deref (future (core/run! (request :claude cwd) {:binary binary})) 15000 ::hung)]
      (is (not= ::hung result) "the turn finished")
      (is (< (quot (- (System/nanoTime) begun) 1000000) 10000))
      result)
    (finally (kill-sleeper! cwd))))

;; Java's process reaper may close the pipe when the child exits, so the reader
;; can see EOF and no drain timeout happens; assert what holds in both schedules.
(deftest open-stream-after-a-terminal-event-completes-the-turn
  (with-fixture [cwd {}]
    (let [result (run-holding-stdout cwd success-line 0)]
      (is (= :completed (:status result)) (pr-str result))
      (is (= "ok" (:text result)))
      (is (nil? (:error result))))))

(deftest open-stream-without-a-terminal-event-still-fails-the-turn
  (with-fixture [cwd {}]
    (let [result (run-holding-stdout cwd nil 0)]
      (is (= :failed (:status result)) (pr-str result))
      (is (some? (get-in result [:error :message]))))))

(deftest open-stream-after-nonzero-exit-stays-failed
  (with-fixture [cwd {}]
    (let [result (run-holding-stdout cwd success-line 3)]
      (is (= :failed (:status result)) (pr-str result)))))

(deftest open-stream-after-an-error-result-stays-failed
  (with-fixture [cwd {}]
    (let [result (run-holding-stdout cwd error-line 0)]
      (is (= :failed (:status result)) (pr-str result)))))

(deftest cancel-after-the-child-exited-does-not-relabel-a-completed-turn
  (with-fixture [cwd {}]
    ;; Finalization is gated, so the handle is certainly unfinished after the child exits.
    (let [binary (fake-claude-holding-stdout! cwd success-line 0)
          reached (promise)
          gate (promise)
          project evidence/project]
      (with-redefs [evidence/project (fn [& args]
                                       (deliver reached true)
                                       (deref gate 15000 nil)
                                       (apply project args))]
        (let [handle (core/start! (request :claude cwd) {:binary binary})]
          (try
            (is (true? (deref reached 10000 nil)) "finalization was reached")
            (let [pid (get-in (core/snapshot handle) [:process :pid])]
              (is (not (pid-alive? pid)) "the child exited"))
            (is (not (realized? handle)) "the handle is still pending")
            (is (false? (core/cancel! handle)) "cancel! does not claim an exited child")
            (deliver gate true)
            (let [result (deref handle 15000 ::hung)]
              (is (not= ::hung result))
              (is (= :completed (:status result)) (pr-str result))
              (is (nil? (:error result))))
            (finally
              (deliver gate true)
              (kill-sleeper! cwd)
              (deref handle 15000 nil))))))))

(deftest host-shutdown-after-the-result-keeps-a-completed-turn
  (with-fixture [cwd {}]
    ;; The sleeper holds stdout open, so the stdout task is still running while the
    ;; drain waits; the host stop runs in that window.
    (let [binary (fake-claude-holding-stdout! cwd success-line 0)
          prepare @#'process/artifacts!
          made (atom nil)]
      ;; Kept in force for the whole turn: the worker prepares artifacts on its own thread.
      (with-redefs [process/artifacts! (fn [plan]
                                         (reset! made (prepare (assoc plan :artifacts
                                                                      [{:id :probe :placeholder "{probe}"
                                                                        :content "x"}])))
                                         @made)]
        (let [handle (core/start! (request :claude cwd) {:binary binary})]
          (try
            (let [limit (+ (System/currentTimeMillis) 10000)]
              (loop []
                (when (and (< (System/currentTimeMillis) limit)
                           (not= :draining (get-in (core/snapshot handle) [:process :phase])))
                  (Thread/sleep 5)
                  (recur))))
            (is (= :draining (get-in (core/snapshot handle) [:process :phase])) "the drain began")
            (is (not (realized? handle)) "the stdout task has not finished the turn")
            (is (not= ::hung (deref (future (process/stop-live!)) 15000 ::hung)))
            (let [result (deref handle 15000 ::hung)]
              (is (not= ::hung result))
              (is (= :completed (:status result)) (pr-str result))
              (is (= "ok" (:text result)))
              (is (nil? (:error result))))
            (is (some? (:dir @made)) "an artifact directory was made")
            (when (:dir @made)
              (is (not (.exists (.toFile ^java.nio.file.Path (:dir @made)))) "cleanup ran"))
            (finally
              (kill-sleeper! cwd)
              (core/cancel! handle)
              (deref handle 15000 nil))))))))

(defn- fake-claude-closing-stdin!
  "A fake claude in cwd that closes stdin, prints a Not logged in error result and
  exits 1."
  [cwd]
  (let [file (io/file cwd "fake-claude-closing-stdin")]
    (spit file (str "#!/bin/sh\nexec 0<&-\n"
                    "echo '{\"type\":\"result\",\"subtype\":\"success\",\"is_error\":true,"
                    "\"result\":\"Not logged in\",\"session_id\":\"s1\"}'\nexit 1\n"))
    (.setExecutable file true)
    (.getPath file)))

(deftest a-stdin-failure-reports-the-providers-own-terminal-error
  (with-fixture [cwd {}]
    (let [binary (fake-claude-closing-stdin! cwd)
          result (deref (future (core/run! (assoc (request :claude cwd)
                                                  :prompt (apply str (repeat 300000 "x")))
                                          {:binary binary}))
                        15000 ::hung)]
      (is (not= ::hung result))
      (is (= :failed (:status result)) (pr-str result))
      (is (= :provider (get-in result [:error :kind])) (pr-str (:error result)))
      (is (= "Not logged in" (get-in result [:error :message])))
      (is (= 1 (get-in result [:error :provider-exit-code]))))))

(deftest a-stdin-failure-stops-a-child-that-outlives-its-provider-error
  (with-descendant-enumeration
    "a-stdin-failure-stops-a-child-that-outlives-its-provider-error"
    (fn []
      (with-fixture [cwd {}]
        (let [file (io/file cwd "fake-claude-lingering")
              _ (do (spit file (str "#!/bin/sh\necho $$ > '" cwd "/pid'\nexec 0<&-\n"
                                    "echo '{\"type\":\"result\",\"subtype\":\"success\",\"is_error\":true,"
                                    "\"result\":\"Not logged in\",\"session_id\":\"s1\"}'\nsleep 60\n"))
                    (.setExecutable file true))
              ;; no :timeout-ms, so only stopping the child can end the turn
              result (deref (future (core/run! (assoc (request :claude cwd)
                                                      :prompt (apply str (repeat 300000 "x")))
                                              {:binary (.getPath file) :interrupt-grace-ms 100}))
                            15000 ::hung)
              pid (await-file (io/file cwd "pid"))]
          (try
            (is (not= ::hung result))
            (is (= :failed (:status result)) (pr-str result))
            (is (= :provider (get-in result [:error :kind])) (pr-str (:error result)))
            (is (= "Not logged in" (get-in result [:error :message])))
            (is (false? (pid-alive? pid)) "the child is gone")
            (finally
              (some-> pid ProcessHandle/of (.orElse nil) .destroyForcibly))))))))

(deftest a-shutdown-during-preparation-stops-the-turn-and-waits-for-cleanup
  (with-fixture [cwd {}]
    (let [entered (promise)
          gate (promise)
          prepare @#'process/artifacts!]
      (with-redefs [process/artifacts! (fn [plan]
                                         (deliver entered true)
                                         (deref gate 15000 nil)
                                         (prepare plan))]
        (let [handle (core/start! (assoc (request :codex cwd) :output-schema {"type" "string"})
                                  {:binary fixture-binary})]
          (try
            (is (true? (deref entered 10000 nil)) "preparation started")
            (let [stopping (future (process/stop-live!))]
              (Thread/sleep 100)
              (is (not (realized? stopping)) "the stop waits for cleanup")
              (deliver gate true)
              (is (not= ::hung (deref stopping 15000 ::hung))))
            (let [result (deref handle 15000 ::hung)]
              (is (= :cancelled (:status result)) (pr-str result))
              (is (nil? (get-in result [:native :process :pid])) "no child was launched"))
            (finally
              (deliver gate true)
              (core/cancel! handle)
              (deref handle 15000 nil))))))))

(deftest native-facades-use-same-evidence
  (with-fixture [cwd {}]
    (let [events (atom [])
          result (claude/query! {:cwd cwd :prompt "hi" :tools []}
                                {:binary fixture-binary :on-event #(swap! events conj %)})]
      (is (= "Terminal answer" (get-in result [:result "result"])))
      (is (= 0 (:exit-code result)))
      (is (every? #(contains? % "type") @events)))
    (let [result (codex/exec! {:cwd cwd :prompt "hi" :sandbox "read-only"}
                            {:binary fixture-binary})]
      (is (= "Terminal answer" (:last-message result)))
      (is (= codex-session-id (:thread-id result))))))

(deftest retained-events-reach-common-and-native-results
  (let [codex-item {"type" "item.completed"
                    "item" {"id" "i9" "type" "collab_tool_call" "tool" "spawn_agent" "status" "completed"}}
        claude-item {"type" "assistant"
                     "message" {"content" [{"type" "tool_use" "id" "t9" "name" "Task" "input" {}}]}}]
    (doseq [[provider item narration]
            [[:codex codex-item {"type" "item.completed"
                                 "item" {"type" "agent_message" "text" "Narration, not the final answer"}}]
             [:claude claude-item {"type" "assistant"
                                   "message" {"content" [{"type" "text"
                                                          "text" "Narration, not the final answer"}]}}]]]
      (with-fixture [cwd {"extra_events" [item]}]
        (let [without (execute provider cwd)
              with (execute provider cwd {:retain-events 1})
              stable #(-> % (dissoc :run-id :duration-ms)
                          (update :native dissoc :events :event-retention)
                          (update-in [:native :process] dissoc :pid))]
          (is (= (stable without) (stable with)))
          (is (not (contains? (:native without) :events)))
          (is (= [narration] (get-in with [:native :events])))
          (is (= {:limit 1 :retained 1 :dropped 1 :truncated 0 :string-limit 4096}
                 (get-in with [:native :event-retention])))
          (is (= [narration item]
                 (get-in (execute provider cwd {:retain-events 5}) [:native :events])))))))
  (with-fixture [cwd {}]
    (is (= 1 (count (:events (claude/query! {:cwd cwd :prompt "hi"}
                                            {:binary fixture-binary :retain-events 3})))))
    (is (= 1 (get-in (codex/exec! {:cwd cwd :prompt "hi"}
                                  {:binary fixture-binary :retain-events 3})
                     [:event-retention :retained])))))

(defn- thrown-data [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo e (ex-data e))))

(deftest event-log-reads-a-finished-turn-without-a-callback
  (doseq [provider [:claude :codex]]
    (with-fixture [cwd {}]
      (let [seen (atom [])
            handle (core/start! (request provider cwd)
                                {:binary fixture-binary :on-event #(swap! seen conj %)})
            result @handle
            log (core/events handle)]
        (is (= :completed (:status result)))
        (is (= {:next-cursor 4 :closed? true :dropped 0 :truncated 0 :limit 256 :string-limit 4096}
               (dissoc log :events)))
        (is (= [1 2 3 4] (mapv :cursor (:events log))))
        (is (= @seen (mapv #(dissoc % :cursor) (:events log))))
        (is (= log (edn/read-string (pr-str log))))
        (is (= [3 4] (mapv :cursor (:events (core/events handle 2)))))
        (is (= [] (:events (core/events handle 4))))
        (is (= :invalid-input (:kind (thrown-data #(core/events handle 5)))))
        (is (= :invalid-input (:kind (thrown-data #(core/events handle -1)))))
        (is (= :invalid-input (:kind (thrown-data #(core/events (promise))))))))))

(deftest event-log-follows-a-running-turn
  (doseq [provider [:claude :codex]]
    (with-fixture [cwd {"mode" "gated"}]
      (let [handle (core/start! (request provider cwd) {:binary fixture-binary})]
        (try
          (wait-ready! cwd)
          (let [early (loop [n 0]
                        (let [page (core/events handle)]
                          (if (or (= 3 (:next-cursor page)) (> n 300))
                            page
                            (do (Thread/sleep 10) (recur (inc n))))))]
            (is (false? (:closed? early)))
            (is (= [1 2 3] (mapv :cursor (:events early))))
            (spit (io/file cwd "release") "")
            (is (= :completed (:status (deref handle 5000 ::stuck))))
            (let [later (core/events handle (:next-cursor early))]
              (is (true? (:closed? later)))
              (is (= [[4 :run-state]] (mapv (juxt :cursor :type) (:events later))))))
          (finally (core/cancel! handle) (deref handle 5000 nil)))))))

(deftest event-log-bounds-events-and-strings-and-counts-the-loss
  (let [long-payload (apply str (repeat 5000 "z"))]
    (with-fixture [cwd {"extra_events" [{"type" "future.native.event" "payload" long-payload}]}]
      (let [handle (core/start! (request :claude cwd) {:binary fixture-binary})
            result @handle
            log (core/events handle)
            logged (get-in log [:events 3 :native "payload"])]
        (is (= :completed (:status result)))
        (is (= 1 (:truncated log)))
        (is (= (subs long-payload 0 4096) logged))))
    (with-fixture [cwd {"mode" "flood"}]
      (let [handle (core/start! (assoc (request :codex cwd) :timeout-ms 5000) {:binary fixture-binary})
            result @handle
            log (core/events handle)]
        (is (= :completed (:status result)) (pr-str (:error result)))
        (is (= 504 (get-in result [:native :event-count]) (:next-cursor log)))
        (is (= 256 (count (:events log))))
        (is (= 248 (:dropped log)))
        (is (= (range 249 505) (map :cursor (:events log))))
        (is (= (:events log) (:events (core/events handle 10))))))))

(deftest conversation-turns-resume-the-last-observed-session
  (with-fixture [cwd {"session" "first-session"}]
    (let [c (core/conversation (dissoc (request :claude cwd) :prompt) {:binary fixture-binary})
          seen #(json/read-str (slurp (io/file cwd "seen.json")))
          resumed #(let [argv (get (seen) "argv") i (.indexOf ^java.util.List argv "--resume")]
                     (when (<= 0 i) (nth argv (inc i))))
          one @(core/turn! c "one")]
      (is (= {:provider :claude :id "first-session"} (:session one)))
      (is (nil? (resumed)))
      ;; A resumed Claude turn can report a new session; the next turn follows it.
      (spit (io/file cwd "fixture.json") (json/write-str {"session" "second-session"}))
      (let [two @(core/turn! c "two")]
        (is (= "two" (get (seen) "stdin")))
        (is (= "first-session" (resumed)))
        (is (= {:provider :claude :id "second-session"} (:session two))))
      (is (= :completed (:status @(core/turn! c "three"))))
      (is (= "second-session" (resumed)))))
  (with-fixture [cwd {}]
    (let [c (core/conversation (dissoc (request :codex cwd) :prompt) {:binary fixture-binary})
          argv #(get (json/read-str (slurp (io/file cwd "seen.json"))) "argv")]
      (is (= :completed (:status @(core/turn! c "one"))))
      (is (not-any? #{"resume" codex-session-id} (argv)))
      (let [two @(core/turn! c "two")]
        (is (= :completed (:status two)) (pr-str (:error two)))
        (is (= ["exec" "resume"] (take 2 (argv))))
        (is (= [codex-session-id "-"] (take-last 2 (argv)))))))
  (with-fixture [cwd {}]
    (let [c (core/conversation (-> (request :codex cwd) (dissoc :prompt)
                                   (assoc :session {:provider :codex :id codex-session-id}))
                               {:binary fixture-binary})
          one @(core/turn! c "one")
          argv (get (json/read-str (slurp (io/file cwd "seen.json"))) "argv")]
      (is (= :completed (:status one)) (pr-str (:error one)))
      (is (= ["exec" "resume"] (take 2 argv)))
      (is (= [codex-session-id "-"] (take-last 2 argv))))))

(deftest conversation-turns-run-one-at-a-time-and-need-a-session
  (with-fixture [cwd {"mode" "gated"}]
    (let [c (core/conversation (dissoc (request :claude cwd) :prompt) {:binary fixture-binary})]
      ;; A turn that fails validation leaves the conversation as it was.
      (is (= :invalid-input (:kind (thrown-data #(core/turn! c " ")))))
      (let [one (core/turn! c "one")]
        (try
          (wait-ready! cwd)
          (is (= {:kind :turn-running :run-id (:run-id (core/snapshot one))}
                 (thrown-data #(core/turn! c "two"))))
          (spit (io/file cwd "release") "")
          (is (= :completed (:status (deref one 5000 ::stuck))))
          (is (= :completed (:status (deref (core/turn! c "two") 5000 ::stuck))))
          (finally (core/cancel! one) (deref one 5000 nil))))))
  (with-fixture [cwd {}]
    (let [c (core/conversation (dissoc (request :claude cwd) :prompt)
                               {:binary "/definitely/no/such/clajent-binary"})
          failed @(core/turn! c "one")]
      (is (= :executable (get-in failed [:error :kind])))
      (is (= {:kind :missing-session :run-id (:run-id failed) :status :failed}
             (thrown-data #(core/turn! c "two")))))
    (is (= {:kind :invalid-input :path [:prompt]}
           (thrown-data #(core/conversation (request :claude cwd)))))
    (is (= :invalid-input (:kind (thrown-data #(core/conversation (dissoc (request :claude cwd) :cwd))))))
    (is (= :invalid-input (:kind (thrown-data #(core/conversation (dissoc (request :claude cwd) :prompt)
                                                                  {:on-event :not-a-function})))))
    (is (= :invalid-input (:kind (thrown-data #(core/turn! (atom {}) "one")))))))

(deftest conversation-stops-at-a-continuation-that-reports-another-session
  (let [other "72b5dc77-10a0-493c-b1e4-7786c25a8ff8"]
    (with-fixture [cwd {}]
      (let [c (core/conversation (dissoc (request :codex cwd) :prompt) {:binary fixture-binary})
            seen (io/file cwd "seen.json")]
        (is (= :completed (:status @(core/turn! c "one"))))
        (spit (io/file cwd "fixture.json") (json/write-str {"session" other}))
        (let [two @(core/turn! c "two")]
          (is (= :failed (:status two)))
          (is (= {:provider :codex :id other} (:session two)))
          (.delete seen)
          (is (= {:kind :session-mismatch :run-id (:run-id two) :status :failed
                  :session-error (get-in two [:native :session-error])}
                 (thrown-data #(core/turn! c "three"))))
          (is (= :session-mismatch (get-in two [:native :session-error :reason])))
          (is (not (.exists seen))))))))

(deftest conversation-refuses-options-that-cannot-resume
  (with-fixture [cwd {}]
    (doseq [[provider options keys]
            [[:codex {:fork-from "72b5dc77-10a0-493c-b1e4-7786c25a8ff8"} [:fork-from :session]]
             [:codex {:thread-source "user"} nil]
             [:claude {:continue-session true} [:session :continue-session]]
             [:claude {:session-id "6f1a3b2c-0d4e-4f5a-9b8c-7d6e5f4a3b2c"}
              [:session-id :session :fork-session]]]]
      (let [base (-> (request provider cwd) (dissoc :prompt) (assoc :provider-options options))
            data (thrown-data #(core/conversation base {:binary fixture-binary}))]
        ;; The first turn alone is valid; only a resumed turn is not.
        (is (= :completed (:status (core/run! (assoc base :prompt "one") {:binary fixture-binary}))))
        (is (= :unsupported-configuration (:kind data)) (pr-str [provider options]))
        (when keys (is (= keys (:keys data))))))))

(deftest native-failure-retains-raw-error
  (with-fixture [cwd {"mode" "standalone-error"}]
    (let [result (codex/exec! {:cwd cwd :prompt "hi"} {:binary fixture-binary})]
      (is (= :failed (:status result)))
      (is (= "kept" (get-in result [:error-event "details" "code"])))
      (is (map? (:error result)))))
  (with-fixture [cwd {"mode" "missing-terminal"}]
    (let [result (claude/query! {:cwd cwd :prompt "hi"} {:binary fixture-binary})]
      (is (= :failed (:status result)))
      (is (= "synthetic-session" (:session-id result)))
      (is (nil? (:terminal result))))))

(deftest artifact-placeholders-do-not-rewrite-caller-values
  (with-fixture [cwd {}]
    (let [result (core/run! (assoc (request :codex cwd)
                                   :model "{clajent:last-message}"
                                   :session {:provider :codex :id codex-session-id}
                                   :provider-options {:images ["{clajent:output-schema}"]}
                                   :output-schema {"type" "object"})
                            {:binary fixture-binary})
          argv (get (json/read-str (slurp (io/file cwd "seen.json"))) "argv")]
      (is (= "{clajent:last-message}" (nth argv (inc (.indexOf argv "--model")))))
      (is (= "{clajent:output-schema}" (nth argv (inc (.indexOf argv "--image")))))
      (is (= :failed (:status result))))))

(deftest cleanup-does-not-follow-links
  (with-fixture [outside {}]
    (with-fixture [cwd {"mode" "symlink" "outside" outside}]
      (let [result (execute :codex cwd)]
        (is (= :failed (:status result)))
        (is (= "do not delete" (slurp (io/file outside "keep.txt"))))))))

(deftest slow-callback-does-not-time-out-completed-execution
  (with-fixture [cwd {}]
    (let [result (core/run! (assoc (request :claude cwd) :timeout-ms 150)
                            {:binary fixture-binary :on-event (fn [_] (Thread/sleep 300))})]
      (is (= :completed (:status result)))
      (is (true? (get-in result [:native :observer :closed?])))
      (is (true? (get-in result [:native :observer :in-flight?])))
      (is (< (:duration-ms result) 1500)))))

(deftest a-final-descendant-sweep-cannot-time-out-a-completed-provider
  (with-fixture [cwd {}]
    (let [timeout-ms 1000
          settle! descendants/settle!
          provider-exited (promise)]
      (with-redefs [descendants/settle! (fn [tracking ^Process provider]
                                          (deliver provider-exited (not (.isAlive provider)))
                                          (Thread/sleep (+ timeout-ms 100))
                                          (settle! tracking provider))]
        (let [handle (core/start! (assoc (request :claude cwd) :timeout-ms timeout-ms)
                                  {:binary fixture-binary :track-descendants? true})]
          (try
            (is (true? (deref provider-exited 3000 ::stuck)))
            (let [result (deref handle 5000 ::stuck)]
              (is (= :completed (:status result)) (pr-str result))
              (is (= "Terminal answer" (:text result)))
              (is (false? (get-in result [:native :process :cleanup :confirmed])))
              (is (> (get result :duration-ms 0) timeout-ms)))
            (finally (core/cancel! handle) (deref handle 5000 nil))))))))

(deftest deadline-still-covers-result-projection-after-evidence-closure
  (doseq [provider [:claude :codex]]
    (with-fixture [cwd {}]
      (let [project evidence/project]
        (with-redefs [evidence/project (fn [& args]
                                        (Thread/sleep 300)
                                        (apply project args))]
          (let [result (core/run! (assoc (request provider cwd) :timeout-ms 250)
                                  {:binary fixture-binary :on-event (fn [_])})]
            (is (= :timed-out (:status result)))
            (is (= :timeout (get-in result [:error :kind])))
            (is (some? (get-in result [:native :terminal])))
            (is (true? (get-in result [:native :observer :closed?])))
            (is (false? (get-in result [:native :process :alive?])))))))))

(deftest blocked-observer-does-not-block-evidence-and-reports-bounded-loss
  (doseq [provider [:claude :codex]]
    (with-fixture [cwd {"mode" "observer-flood-gated"}]
      (let [entered (promise) unblock (promise) returned (promise) calls (atom [])
            handle (core/start! (request provider cwd)
                                {:binary fixture-binary
                                 :on-event (fn [event]
                                             (swap! calls conj event)
                                             (deliver entered true)
                                             @unblock
                                             (deliver returned true)
                                             (throw (ex-info "late callback error" {})))})]
        (try
          (wait-ready! cwd)
          (is (= true (deref entered 1000 ::stuck)))
          (is (= :running (:status (core/snapshot handle))))
          (spit (io/file cwd "release") "")
          (let [result (deref handle 3000 ::stuck)
                facts (get-in result [:native :observer])
                frozen (core/snapshot handle)]
            (is (= :completed (:status result)) (pr-str result))
            (is (= "Terminal answer" (:text result)))
            (is (= 504 (get-in result [:native :event-count])))
            (is (some? (get-in result [:native :terminal])))
            (is (false? (fixture-alive? cwd)))
            (is (= 64 (:capacity facts)))
            (is (= 1 (:started-count facts)))
            (is (= 0 (:completed-count facts)))
            (is (true? (:closed? facts)))
            (is (true? (:in-flight? facts)))
            (is (= 64 (:discarded-count facts)))
            (is (> (:overflow-count facts) 400))
            (is (= 504 (+ (:started-count facts) (:discarded-count facts)
                            (:overflow-count facts))))
            (is (= facts (:observer frozen)))
            (is (= 1 (count @calls)))
            (deliver unblock true)
            (is (= true (deref returned 1000 ::stuck)))
            (Thread/sleep 75)
            (is (= 1 (count @calls)))
            (is (= frozen (core/snapshot handle)))
            (is (= result @handle))
            (is (= 0 (get-in frozen [:progress :callback-error-count])))
            (is (not-any? #(= :callback-error (:kind %)) (get-in result [:native :diagnostics]))))
          (finally (deliver unblock true) (core/cancel! handle) (deref handle 5000 nil)))))))

(deftest cancellation-remains-responsive-with-a-blocked-observer
  (doseq [provider [:claude :codex]]
    (with-fixture [cwd {"mode" "gated"}]
      (let [entered (promise) unblock (promise)
            handle (core/start! (request provider cwd)
                                {:binary fixture-binary
                                 :on-event (fn [_] (deliver entered true) @unblock)})]
        (try
          (wait-ready! cwd)
          (is (= true (deref entered 1000 ::stuck)))
          (is (true? (core/cancel! handle)))
          (let [result (deref handle 2500 ::stuck)
                frozen (core/snapshot handle)]
            (is (= :cancelled (:status result)))
            (is (false? (fixture-alive? cwd)))
            (is (true? (get-in result [:native :observer :closed?])))
            (is (true? (get-in result [:native :observer :in-flight?])))
            (deliver unblock true)
            (Thread/sleep 50)
            (is (= frozen (core/snapshot handle))))
          (finally (deliver unblock true) (core/cancel! handle) (deref handle 5000 nil)))))))

(deftest quick-observers-deliver-fifo-and-report-errors-before-closure
  (doseq [provider [:claude :codex]]
    (with-fixture [cwd {}]
      (let [calls (atom [])
            handle (core/start! (request provider cwd)
                                {:binary fixture-binary
                                 :on-event (fn [event]
                                             (swap! calls conj event)
                                             (when (= 2 (count @calls))
                                               (throw (ex-info "early callback error" {}))))})
            result @handle
            facts (get-in result [:native :observer])]
        (is (= :completed (:status result)))
        (is (= 4 (count @calls)))
        (is (= (if (= provider :claude)
                 ["system" "assistant" "future.native.event" "result"]
                 ["thread.started" "item.completed" "future.native.event" "turn.completed"])
               (mapv #(get-in % [:native "type"]) @calls)))
        (is (= 4 (:started-count facts) (:completed-count facts) (:enqueued-count facts)))
        (is (= 0 (:overflow-count facts) (:discarded-count facts)))
        (is (false? (:in-flight? facts)))
        (is (true? (:closed? facts)))
        (is (= 1 (get-in (core/snapshot handle) [:progress :callback-error-count])))
        (is (= :callback-error (get-in result [:native :diagnostics 0 :kind])))))))

(deftest claude-continuation-after-background-task-completes-with-the-last-result
  (with-fixture [cwd {"mode" "continued" "text" "Checks passed"}]
    (let [result @(core/start! (request :claude cwd) {:binary fixture-binary})
          native (claude/query! (dissoc (request :claude cwd) :provider) {:binary fixture-binary})]
      (is (= :completed (:status result)) (pr-str (:error result)))
      (is (= "Checks passed" (:text result)))
      (is (= {:input-tokens 11 :output-tokens 22} (:usage result)))
      (is (== 0.75M (:cost-usd result)))
      (is (= 1 (get-in result [:native :terminal "result_index"])))
      (is (= ["Waiting for the background task"]
             (mapv #(get % "result") (get-in result [:native :intermediate-results]))))
      (is (= :completed (:status native)))
      (is (= "Checks passed" (get-in native [:result "result"])))
      (is (= 1 (count (:intermediate-results native)))))))

(deftest snapshots-remain-compact-on-native-failure
  (with-fixture [cwd {"mode" "native-failure" "error" (apply str (repeat 20000 "x"))}]
    (let [handle (core/start! (request :claude cwd) {:binary fixture-binary})
          result @handle]
      (is (= 20000 (count (get-in result [:error :message]))))
      (is (= 512 (count (get-in (core/snapshot handle) [:error :message]))))
      (is (< (count (pr-str (core/snapshot handle))) 1500)))))

(deftest expanded-claude-native-and-async-common-launch-the-same-command
  (let [source-id "11111111-1111-4111-8111-111111111111"
        fork-id "22222222-2222-4222-8222-222222222222"
        settings {"permissions" {"deny" ["Bash(rm *)"]} "env" {"FIXTURE_LABEL" "λ with spaces"}}
        native-options {:allowed-tools ["Bash(git diff *)" "Read"]
                        :disallowed-tools ["Bash(rm *)"]
                        :settings settings
                        :fork-session true
                        :session-id fork-id
                        :prompt-suggestions false
                        :include-partial-messages true}
        host {:binary fixture-binary}]
    (with-fixture [cwd {"session" fork-id}]
      (let [base (assoc (request :claude cwd) :model "explicit-fixture-model")
            native-result (claude/query! (merge (dissoc base :provider)
                                                 native-options {:resume source-id}) host)
            native-seen (json/read-str (slurp (io/file cwd "seen.json")))
            handle (core/start! (assoc base :session {:provider :claude :id source-id}
                                          :provider-options native-options) host)
            common-result (deref handle 5000 ::stuck)
            common-seen (json/read-str (slurp (io/file cwd "seen.json")))
            argv (get common-seen "argv")
            pairs (set (map vec (partition 2 1 argv)))
            settings-index (.indexOf argv "--settings")]
        (is (= :completed (:status native-result)) (pr-str native-result))
        (is (= :completed (:status common-result)) (pr-str common-result))
        (is (= native-seen common-seen))
        (is (= (:prompt base) (get common-seen "stdin")))
        (is (= cwd (get common-seen "cwd")))
        (is (= fork-id (:session-id native-result)))
        (is (= {:provider :claude :id fork-id} (:session common-result)))
        (is (= (get-in native-result [:terminal "result"]) (:text common-result)))
        (is (contains? pairs ["--model" "explicit-fixture-model"]))
        (is (contains? pairs ["--resume" source-id]))
        (is (contains? pairs ["--session-id" fork-id]))
        (is (some #{"--fork-session"} argv))
        (is (contains? pairs ["--prompt-suggestions" "false"]))
        (is (some #{"--include-partial-messages"} argv))
        (is (some #(.contains ^String % "Bash(git diff *)") argv))
        (is (some #(.contains ^String % "Bash(rm *)") argv))
        (is (not-any? #{"Bash(git" "diff" "*)"} argv))
        (is (not (neg? settings-index)))
        (when-not (neg? settings-index)
          (is (= settings (json/read-str (nth argv (inc settings-index))))))))
    (with-fixture [cwd {}]
      (is (thrown? clojure.lang.ExceptionInfo
                   (core/start! (assoc (request :claude cwd)
                                         :provider-options {:fork-session true}) host)))
      (is (thrown? clojure.lang.ExceptionInfo
                   (claude/query! {:cwd cwd :prompt "fixture" :fork-session true} host)))
      (is (not (.exists (io/file cwd "seen.json")))))))

(deftest codex-shared-options-survive-native-and-common-fresh-and-resume
  (doseq [resume? [false true]]
    (with-fixture [cwd {"session" codex-session-id}]
      (let [options (cond-> {:sandbox "read-only" :approval-policy "never"
                     :images ["-leading image.png" "images/日本語.png"]
                     :enabled-features ["future_feature"] :disabled-features ["other_feature"]
                     :strict-config true :ignore-user-config true :ignore-rules true
                            :skip-git-repo-check true :ephemeral true}
                      (not resume?) (assoc :thread-source "fixture"))
            shared (assoc (dissoc (request :codex cwd) :provider) :model "fixture-model")
            native (codex/exec! (cond-> (merge shared options)
                                 resume? (assoc :resume codex-session-id))
                               {:binary fixture-binary})
            native-seen (json/read-str (slurp (io/file cwd "seen.json")))
            common (deref (core/start! (cond-> (assoc shared :provider :codex :provider-options options)
                                        resume? (assoc :session {:provider :codex :id codex-session-id}))
                                      {:binary fixture-binary}) 5000 ::stuck)
            common-seen (json/read-str (slurp (io/file cwd "seen.json")))
            ;; Each process owns a different final-message file. Normalize only
            ;; the value following the owned flag, never arbitrary caller data.
            normalize (fn [seen]
                        (update seen "argv"
                                (fn [args]
                                  (assoc args (inc (.indexOf args "--output-last-message"))
                                         "{owned-final-message}"))))
            args (get common-seen "argv")
            pairs (set (map vec (partition 2 1 args)))]
        (is (= :completed (:status native)) (pr-str native))
        (is (= :completed (:status common)) (pr-str common))
        (is (= (normalize native-seen) (normalize common-seen)))
        (is (= (:prompt shared) (get common-seen "stdin")))
        (is (= cwd (get common-seen "cwd")))
        (is (= codex-session-id (:thread-id native)))
        (is (= {:provider :codex :id codex-session-id} (:session common)))
        (is (= (if resume? ["exec" "resume"] ["exec"])
               (subvec args 0 (if resume? 2 1))))
        (is (= (if resume? [codex-session-id "-"] ["-"])
               (vec (take-last (if resume? 2 1) args))))
        (is (some #{"--image=-leading image.png"} args))
        (doseq [pair [["--image" "images/日本語.png"] ["--enable" "future_feature"]
                     ["--disable" "other_feature"]
                     ["-c" "sandbox_mode=\"read-only\""] ["-c" "approval_policy=\"never\""]]]
          (is (contains? pairs pair) (pr-str pair)))
        (is (= (not resume?) (contains? pairs ["--thread-source" "fixture"])))
        (doseq [flag ["--strict-config" "--ignore-user-config" "--ignore-rules"
                     "--skip-git-repo-check" "--ephemeral"]]
          (is (some #{flag} args) flag)))))
  (with-fixture [cwd {}]
    (let [options {:enabled-features ["same"] :disabled-features ["same"]}]
      (is (thrown? clojure.lang.ExceptionInfo
                   (codex/exec! (merge {:prompt "fixture" :cwd cwd} options)
                                {:binary fixture-binary})))
      (is (thrown? clojure.lang.ExceptionInfo
                   (core/start! (assoc (request :codex cwd) :provider-options options)
                                {:binary fixture-binary})))
      (is (not (.exists (io/file cwd "seen.json")))))))

(deftest terminate-without-interrupt-skips-sigint
  (with-directory
    (fn [dir]
      (let [marker (io/file dir "got-sigint")
            script (str "import signal, time, pathlib\n"
                        "signal.signal(signal.SIGINT, lambda *_: pathlib.Path(" (pr-str (str marker)) ").write_text('x'))\n"
                        "print('ready', flush=True)\n"
                        "time.sleep(30)\n")
            child (.start (ProcessBuilder. ^java.util.List [(python/interpreter) "-c" script]))]
        (.readLine (java.io.BufferedReader. (java.io.InputStreamReader. (.getInputStream child))))
        (let [facts (process/terminate! child (fn [_] nil) {:interrupt-grace-ms 0})]
          (is (false? (:interrupted? facts)))
          (is (= 0 (:interrupt-grace-ms facts)))
          (is (not (.isAlive child)))
          (is (not (.exists marker)) "the child never received SIGINT"))))))

(defn- await-event-count! [handle n]
  (let [deadline (+ (System/nanoTime) 3000000000)]
    (loop []
      (let [s (core/snapshot handle)]
        (cond (>= (get-in s [:progress :event-count]) n) s
              (> (System/nanoTime) deadline) (throw (ex-info "No provider event" {:snapshot s}))
              :else (do (Thread/sleep 5) (recur)))))))

(deftest snapshots-measure-silence-and-reset-on-an-event
  (with-fixture [cwd {:mode "progress-gated" :gate_init true}]
    (let [handle (core/start! (request :claude cwd) {:binary fixture-binary})]
      (try
        (wait-file! cwd "seen.json" 3000)
        (let [before (core/snapshot handle)]
          (is (zero? (get-in before [:progress :event-count])))
          (Thread/sleep 300)
          (is (<= (+ 100 (get-in before [:progress :last-event-ms]))
                  (get-in (core/snapshot handle) [:progress :last-event-ms]))))
        (spit (io/file cwd "init-release") "")
        (await-event-count! handle 2)
        (let [before (core/snapshot handle)]
          (Thread/sleep 300)
          (let [quiet (core/snapshot handle)
                count-before (get-in quiet [:progress :event-count])]
            (is (<= (+ 100 (get-in before [:progress :last-event-ms]))
                    (get-in quiet [:progress :last-event-ms])))
            (spit (io/file cwd "pulse") "")
            (let [after (await-event-count! handle (inc count-before))]
              (is (< (get-in after [:progress :last-event-ms])
                     (get-in quiet [:progress :last-event-ms]))))))
        (finally (core/cancel! handle) (deref handle 5000 ::timeout))))))

(deftest idle-timeout-stops-a-silent-provider
  (with-fixture [cwd {:mode "progress-gated"}]
    (let [handle (core/start! (assoc (request :claude cwd) :idle-timeout-ms 500 :timeout-ms 10000)
                              {:binary fixture-binary :interrupt-grace-ms 0})
          result (deref handle 5000 ::timeout)]
      (try
        (is (map? result))
        (is (= :timed-out (:status result)))
        (is (= :idle-timeout (get-in result [:error :kind])))
        (is (pos? (get-in (core/snapshot handle) [:progress :event-count])))
        (is (< (:duration-ms result 10000) 5000))
        (finally (core/cancel! handle))))))

(deftest idle-timeout-stops-a-turn-that-never-emits
  (with-fixture [cwd {:mode "success" :gate_init true}]
    (let [handle (core/start! (assoc (request :claude cwd) :idle-timeout-ms 500 :timeout-ms 10000)
                              {:binary fixture-binary :interrupt-grace-ms 0})
          result (deref handle 5000 ::timeout)]
      (try
        (is (= :timed-out (:status result)))
        (is (= :idle-timeout (get-in result [:error :kind])))
        (is (zero? (get-in (core/snapshot handle) [:progress :event-count])))
        (finally (core/cancel! handle))))))

(deftest the-earlier-of-idle-and-total-timeouts-wins
  (testing "idle first"
    (with-fixture [cwd {:mode "success" :gate_init true}]
      (let [handle (core/start! (assoc (request :claude cwd) :idle-timeout-ms 400 :timeout-ms 8000)
                                {:binary fixture-binary :interrupt-grace-ms 0})
            result (deref handle 5000 ::timeout)]
        (try
          (is (= :timed-out (:status result)))
          (is (= :idle-timeout (get-in result [:error :kind])))
          (finally (core/cancel! handle))))))
  (testing "total first"
    (with-fixture [cwd {:mode "success" :gate_init true}]
      (let [handle (core/start! (assoc (request :claude cwd) :idle-timeout-ms 8000 :timeout-ms 400)
                                {:binary fixture-binary :interrupt-grace-ms 0})
            result (deref handle 5000 ::timeout)]
        (try
          (is (= :timed-out (:status result)))
          (is (= :timeout (get-in result [:error :kind])))
          (finally (core/cancel! handle)))))))

(deftest steady-events-prevent-idle-timeout
  (with-fixture [cwd {:mode "progress-gated" :steady true}]
    (let [handle (core/start! (assoc (request :claude cwd) :idle-timeout-ms 1500 :timeout-ms 20000)
                              {:binary fixture-binary})]
      (try
        ;; Events every 100 ms: 25 of them outlast the 1500 ms idle window.
        (await-event-count! handle 25)
        (is (= :running (:status (core/snapshot handle))))
        (spit (io/file cwd "release") "")
        (is (= :completed (:status (deref handle 5000 ::timeout))))
        (finally (core/cancel! handle) (deref handle 5000 ::timeout))))))

(deftest idle-timeout-never-overwrites-a-completed-turn
  ;; The fixture prints its result, then outlives the idle window before exiting.
  (with-fixture [cwd {:mode "success" :text "done at last" :exit_delay 2}]
    (let [handle (core/start! (assoc (request :claude cwd) :idle-timeout-ms 500 :timeout-ms 20000)
                              {:binary fixture-binary})
          result (deref handle 10000 ::timeout)]
      (try
        (is (= :completed (:status result)))
        (is (= "done at last" (:text result)))
        (finally (core/cancel! handle))))))

(deftest idle-clock-starts-at-launch-not-during-preparation
  (with-fixture [cwd {:mode "success"}]
    (let [prepare @#'process/artifacts!]
      (with-redefs [process/artifacts! (fn [plan] (Thread/sleep 800) (prepare plan))]
        (let [handle (core/start! (assoc (request :claude cwd) :idle-timeout-ms 400 :timeout-ms 20000)
                                  {:binary fixture-binary})
              result (deref handle 10000 ::timeout)]
          (try
            (is (= :completed (:status result)))
            (finally (core/cancel! handle))))))))
