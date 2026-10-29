(ns clajent.proc-test
  (:require [clajent.proc :as proc] [clajent.run :as run] [clajent.task :as task]
            [clajent.internal.toolkit :as t] [clajent.python-fixtures :as python]
            [clajent.tools-test-support :refer [with-directory error-data]]
            [clojure.java.io :as io] [clojure.data.json :as json]
            [clojure.test :as test :refer [deftest is]])
  (:import [java.lang ProcessHandle]))

(def fixture (.getCanonicalPath (io/file "test/fixtures/proc.py")))
(defn request [cwd mode] {:argv [(python/interpreter) fixture mode] :cwd cwd})
(defn wait-file! [cwd file]
  (loop [n 0]
    (when-not (.exists (io/file cwd file))
      (when (> n 1000) (throw (ex-info "Fixture readiness failed" {:file file})))
      (Thread/sleep 5) (recur (inc n)))))
(defn wait-status! [handle status]
  (loop [n 0]
    (when-not (= status (:status (proc/snapshot handle)))
      (when (> n 1000) (throw (ex-info "Process status did not arrive" {:status status})))
      (Thread/sleep 5) (recur (inc n)))))
(defn collect [handle] (deref handle 5000 ::stuck))
(defn tidy! [handle cwd]
  (spit (io/file cwd "release") "release")
  (spit (io/file cwd "term-release") "release")
  (spit (io/file cwd "release-descendant") "release")
  (when (.exists (io/file cwd "descendant")) (wait-file! cwd "descendant-done"))
  (proc/cancel! handle)
  (collect handle))

(deftest passive-intent-validation-and-private-handles
  (with-directory
    (fn [cwd]
      (let [called (atom false) launch (ns-resolve 'clajent.proc 'launch!)]
        (with-redefs-fn {launch (fn [_] (reset! called true))}
          #(do (is (= cwd (:cwd (proc/plan (request cwd "echo")))))
               (is (false? @called))))
        (doseq [bad [nil {} {:argv [] :cwd cwd} {:argv [""] :cwd cwd}
                     {:argv '("python3") :cwd cwd} {:argv ["echo" nil] :cwd cwd}
                     (assoc (request cwd "echo") :cwd ".")
                     (assoc (request cwd "echo") :cwd (str cwd "/absent"))
                     (assoc (request cwd "echo") :env {"bad=name" "x"})
                     (assoc (request cwd "echo") :env {"x" nil})
                     (assoc (request cwd "echo") :deadline-ms 0)
                     (assoc (request cwd "echo") :stdout-limit-bytes -1)
                     (assoc (request cwd "echo") :stderr-limit-bytes 16777217)
                     (assoc (request cwd "echo") :drain-ms 60001)
                     (assoc (request cwd "echo") :shell true)]]
          (is (= :invalid-input (:kind (error-data #(proc/plan bad))))))
        (let [error (try (proc/plan {:argv ["echo"]}) nil
                         (catch clojure.lang.ExceptionInfo e e))]
          (is (= ":cwd is required: an absolute directory" (ex-message error)))
          (is (= {:argument :cwd :kind :invalid-input} (ex-data error))))
        (is (empty? (.listFiles (io/file cwd)))))))
    (is (= :invalid-input (:kind (error-data #(proc/cancel! (promise))))))
    (is (= :invalid-input (:kind (error-data #(proc/snapshot {}))))))

(deftest literal-argv-cwd-environment-and-closed-stdin
  (with-directory
    (fn [cwd]
      (let [args ["" "--literal" "λ 🦀" "$(touch should-not-exist); echo unsafe"]
            result (proc/run! (assoc (request cwd "echo") :argv (into [(python/interpreter) fixture "echo"] args)
                                    :env {"CLAJENT_PROC_FIXTURE" "overlaid"}))
            echoed (json/read-str (get-in result [:stdout :text]))]
        (is (= :completed (:status result)))
        (is (= 0 (get-in result [:process :exit-code])))
        (is (= args (get echoed "args")))
        (is (= cwd (get echoed "cwd")))
        (is (= "overlaid" (get echoed "overlay")))
        (is (true? (get echoed "inherited")))
        (is (= "" (get echoed "stdin")))
        (is (true? (:capture-complete? result)))
        (is (empty? (.listFiles (io/file cwd))))
        (is (t/data! result))))))

(deftest byte-prefix-limits-drain-both-floods-and-expose-decoding-loss
  (with-directory
    (fn [cwd]
      (let [result (proc/run! (assoc (request cwd "flood") :stdout-limit-bytes 1 :stderr-limit-bytes 0))]
        (is (= :completed (:status result)))
        (is (= [6000 8000] (mapv #(get-in result [% :bytes-seen]) [:stdout :stderr])))
        (is (= [1 0] (mapv #(get-in result [% :bytes-retained]) [:stdout :stderr])))
        (is (every? true? (map #(get-in result [% :truncated?]) [:stdout :stderr])))
        (is (= "�" (get-in result [:stdout :text])))
        (is (true? (get-in result [:stdout :decode-loss?])))
        (is (= "" (get-in result [:stderr :text])))
        (is (true? (:capture-complete? result)))
        (is (= :completed (get-in result [:cleanup :status])))))))

(deftest nonzero-and-missing-executable-are-distinct-data
  (with-directory
    (fn [cwd]
      (let [failed (proc/run! (request cwd "fail"))
            missing (proc/run! {:argv [(str cwd "/no-such-executable")] :cwd cwd})]
        (is (= :failed (:status failed)))
        (is (= {:kind :nonzero-exit :exit-code 7} (:error failed)))
        (is (= 7 (get-in failed [:process :exit-code])))
        (is (= "partial λ" (get-in failed [:stdout :text])))
        (is (= "failure details" (get-in failed [:stderr :text])))
        (is (= :failed (:status missing)))
        (is (= :executable (get-in missing [:error :kind])))
        (is (nil? (get-in missing [:process :pid])))
        (is (= :completed (get-in missing [:cleanup :status])))))))

(deftest bounded-wait-does-not-cancel-and-terminal-snapshot-is-frozen
  (with-directory
    (fn [cwd]
      (let [handle (proc/start! (request cwd "wait"))]
        (try
          (wait-file! cwd "ready")
          (is (= :pending (:status (proc/await handle 1))))
          (is (= :running (:status (proc/snapshot handle))))
          (is (true? (get-in (proc/snapshot handle) [:process :alive?])))
          (spit (io/file cwd "release") "release")
          (let [result (collect handle)]
            (is (= :completed (:status result)))
            (is (= result (proc/snapshot handle)))
            (is (false? (proc/cancel! handle)))
            (Thread/sleep 10)
            (is (= result (proc/snapshot handle))))
          (finally (tidy! handle cwd)))))))

(deftest cancellation-graceful-cleanup-and-forced-stop
  (doseq [mode ["graceful" "ignore"]]
    (with-directory
      (fn [cwd]
        (let [handle (proc/start! (assoc (request cwd mode) :termination-grace-ms 100 :force-wait-ms 1000))]
          (try
            (wait-file! cwd "ready")
            (is (true? (proc/cancel! handle)))
            (is (false? (proc/cancel! handle)))
            (when (= mode "graceful")
              (wait-file! cwd "term-seen")
              (is (= :stopping (:status (proc/snapshot handle))))
              (spit (io/file cwd "term-release") "release"))
            (let [result (collect handle)]
              (is (= :cancelled (:status result)))
              (is (= :cancelled (get-in result [:process :stop-reason])))
              (is (= "started" (get-in result [:stdout :text])))
              (is (false? (get-in result [:process :alive?])))
              (is (= (if (= mode "graceful") :exited-after-terminate :forced)
                     (get-in result [:process :termination])))
              (is (= :completed (get-in result [:cleanup :status]))))
            (finally (tidy! handle cwd))))))))

(deftest deadline-is-distinct-from-wait-and-first-stop-wins
  (with-directory
    (fn [cwd]
      (let [handle (proc/start! (assoc (request cwd "ignore") :deadline-ms 500 :termination-grace-ms 50))]
        (try
          (wait-file! cwd "ready")
          (is (= :pending (:status (proc/await handle 0))))
          (wait-status! handle :stopping)
          (is (false? (proc/cancel! handle)))
          (let [result (collect handle)]
            (is (= :timed-out (:status result)))
            (is (= :deadline (get-in result [:error :kind])))
            (is (= :deadline (get-in result [:process :stop-reason])))
            (is (some? (get-in result [:process :exit-code]))))
          (finally (tidy! handle cwd))))))
  (with-directory
    (fn [cwd]
      (let [handle (proc/start! (assoc (request cwd "graceful") :deadline-ms 300 :termination-grace-ms 500))]
        (try
          (wait-file! cwd "ready")
          (is (true? (proc/cancel! handle)))
          (wait-file! cwd "term-seen")
          (Thread/sleep 350)
          (spit (io/file cwd "term-release") "release")
          (let [result (collect handle)]
            (is (= :cancelled (:status result)))
            (is (= :cancelled (get-in result [:process :stop-reason]))))
          (finally (tidy! handle cwd)))))))

(deftest direct-child-exit-is-not-descendant-or-pipe-closure
  (with-directory
    (fn [cwd]
      (let [handle (proc/start! (assoc (request cwd "pipe-holder") :drain-ms 50))]
        (try
          (wait-file! cwd "descendant")
          (let [result (collect handle)
                descendant (.orElse (ProcessHandle/of (Long/parseLong (slurp (io/file cwd "descendant")))) nil)]
            (is (= 0 (get-in result [:process :exit-code])))
            (is (false? (get-in result [:process :alive?])))
            (is (= :failed (:status result)))
            (is (= :cleanup (get-in result [:error :kind])))
            (is (false? (:capture-complete? result)))
            (is (true? (get-in result [:cleanup :drain-timed-out?])))
            (is (true? (.isAlive ^ProcessHandle descendant)))
            (is (false? (proc/cancel! handle))))
          (finally (tidy! handle cwd)))))))

(deftest cleanup-errors-preserve-cancellation-and-observed-exit
  (with-directory
    (fn [cwd]
      (let [destroy (ns-resolve 'clajent.proc 'destroy!)]
        (with-redefs-fn {destroy (fn [_] (throw (java.io.IOException. "synthetic destroy failure")))}
          (fn []
            (let [handle (proc/start! (assoc (request cwd "ignore") :termination-grace-ms 0))]
              (try
                (wait-file! cwd "ready") (proc/cancel! handle)
                (let [result (collect handle)]
                  (is (= :cancelled (:status result)))
                  (is (= :cancelled (get-in result [:error :kind])))
                  (is (= :failed (get-in result [:cleanup :status])))
                  (is (= :destroy (get-in result [:cleanup :errors 0 :stage])))
                  (is (false? (get-in result [:process :alive?])))
                  (is (some? (get-in result [:process :exit-code]))))
                (finally (tidy! handle cwd))))))))))

(deftest task-process-cancellation-hooks-are-explicit-and-removed
  (with-directory
    (fn [cwd]
      (let [finished-process (promise) release-root (promise)
            handle (run/start! {:name "owned-check"}
                     (fn [ctx]
                       (let [result (task/process! ctx {:key :check} (request cwd "echo"))]
                         (deliver finished-process result) @release-root result)))]
        (try
          (is (= :completed (:status (deref finished-process 5000 ::stuck))))
          (let [cancel-calls (atom 0) cancel-var (ns-resolve 'clajent.proc 'cancel!)]
            (with-redefs-fn {cancel-var (fn [_] (swap! cancel-calls inc))}
              #(do (run/cancel! handle) (is (zero? @cancel-calls)))))
          (finally (deliver release-root true) (deref handle 5000 nil))))))
  (with-directory
    (fn [cwd]
      (let [handle (run/start! {:name "cancel-check"}
                     #(task/process! % {:key :check} (request cwd "ignore")))]
        (try
          (wait-file! cwd "ready") (run/cancel! handle)
          (let [root (deref handle 5000 ::stuck)]
            (is (= :cancelled (:status root)))
            (is (= :cancelled (get-in root [:error :data :body-value :status])))
            (is (false? (get-in root [:error :data :body-value :process :alive?]))))
          (finally (spit (io/file cwd "release") "release") (run/cancel! handle) (deref handle 5000 nil)))))))

(deftest stop-before-launch-does-not-create-a-child
  (doseq [cancel? [true false]]
    (with-directory
      (fn [cwd]
        (let [body (atom nil) calls (atom 0)
              daemon (ns-resolve 'clajent.internal.process 'daemon!)
              launch (ns-resolve 'clajent.proc 'launch!)]
          (with-redefs-fn {daemon (fn [_ f] (reset! body f) (promise))
                          launch (fn [_] (swap! calls inc))}
            (fn []
              (let [handle (proc/start! (assoc (request cwd "echo") :deadline-ms 1))]
                (when cancel? (is (true? (proc/cancel! handle))))
                (Thread/sleep 5) (@body)
                (let [result (collect handle)]
                  (is (= (if cancel? :cancelled :timed-out) (:status result)))
                  (is (nil? (get-in result [:process :pid])))
                  (is (zero? @calls)))))))))))

(deftest failed-termination-is-reported-without-an-automatic-second-attempt
  (with-directory
    (fn [cwd]
      (let [destroy (ns-resolve 'clajent.proc 'destroy!) force (ns-resolve 'clajent.proc 'force!)
            destroys (atom 0) forces (atom 0)]
        (with-redefs-fn {destroy (fn [_] (swap! destroys inc))
                        force (fn [_] (swap! forces inc) (throw (java.io.IOException. "synthetic force failure")))}
          (fn []
            (let [handle (proc/start! (assoc (request cwd "wait") :termination-grace-ms 0 :force-wait-ms 0 :drain-ms 20))]
              (wait-file! cwd "ready")
              (let [native (.orElse (ProcessHandle/of (Long/parseLong (slurp (io/file cwd "pid")))) nil)]
                (try
                  (proc/cancel! handle)
                  (let [result (collect handle)]
                    (is (= :cancelled (:status result)))
                    (is (true? (get-in result [:process :alive?])))
                    (is (= :stop-failed (get-in result [:process :phase])))
                    (is (= :failed (get-in result [:cleanup :status])))
                    (is (= [1 1] [@destroys @forces])))
                  (finally
                    (.destroyForcibly ^ProcessHandle native)
                    (.get (.onExit ^ProcessHandle native) 2 java.util.concurrent.TimeUnit/SECONDS)))))))))))

(deftest cancellation-retains-a-concurrent-execution-error
  (with-directory
    (fn [cwd]
      (let [close-var (ns-resolve 'clajent.proc 'close-stream!) original @close-var
            entered (promise) release (promise) calls (atom 0)]
        (with-redefs-fn {close-var (fn [stream]
                                   (if (= 1 (swap! calls inc))
                                     (do (deliver entered true) @release
                                         (throw (java.io.IOException. "synthetic stdin-close failure")))
                                     (original stream)))}
          (fn []
            (let [handle (proc/start! (request cwd "wait"))]
              (try
                (is (= true (deref entered 5000 ::stuck)))
                (wait-file! cwd "ready")
                (is (true? (proc/cancel! handle)))
                (deliver release true)
                (let [result (collect handle)]
                  (is (= :cancelled (:status result)))
                  (is (= :cancelled (get-in result [:error :kind])))
                  (is (= :transport (get-in result [:execution-error :kind])))
                  (is (= "synthetic stdin-close failure" (get-in result [:execution-error :message]))))
                (finally (deliver release true) (tidy! handle cwd))))))))))

(deftest non-exception-throwables-cannot-produce-false-success
  (with-directory
    (fn [cwd]
      (with-redefs-fn {(ns-resolve 'clajent.proc 'launch!)
                      (fn [_] (throw (AssertionError. "synthetic native linkage failure")))}
        (fn []
          (let [result (proc/run! (request cwd "echo"))]
            (is (= :failed (:status result)))
            (is (= :executable (get-in result [:error :kind])))
            (is (= "synthetic native linkage failure" (get-in result [:error :message])))
            (is (nil? (get-in result [:process :pid])))))))))

(deftest cancellation-after-launch-admission-is-visible-and-collected
  (with-directory
    (fn [cwd]
      (let [launch-var (ns-resolve 'clajent.proc 'launch!) original @launch-var
            entered (promise) release (promise)]
        (with-redefs-fn {launch-var (fn [request] (deliver entered true) @release (original request))}
          (fn []
            (let [handle (proc/start! (request cwd "echo"))]
              (try
                (is (= true (deref entered 5000 ::stuck)))
                (is (= :launching (get-in (proc/snapshot handle) [:process :phase])))
                (is (true? (proc/cancel! handle)))
                (deliver release true)
                (let [result (collect handle)]
                  (is (= :cancelled (:status result)))
                  (is (some? (get-in result [:process :pid])))
                  (is (false? (get-in result [:process :alive?]))))
                (finally (deliver release true) (tidy! handle cwd))))))))))

(deftest cleanup-thread-creation-error-settles-instead-of-hanging
  (with-directory
    (fn [cwd]
      (let [daemon (ns-resolve 'clajent.internal.process 'daemon!) original @daemon]
        (with-redefs-fn {daemon (fn [name f]
                                 (if (= name "clajent-proc-close")
                                   (throw (AssertionError. "synthetic close-thread linkage failure"))
                                   (original name f)))}
          (fn []
            (let [handle (proc/start! (request cwd "echo")) result (deref handle 5000 {:status :pending})]
              (is (= :failed (:status result)))
              (is (= :failed (get-in result [:cleanup :status])))
              (is (= "synthetic close-thread linkage failure" (get-in result [:cleanup :errors 0 :message])))
              (is (string? (get-in result [:stdout :text]))))))))))

(deftest reader-throwables-preserve-stream-attribution
  (with-directory
    (fn [cwd]
      (with-redefs-fn {(ns-resolve 'clajent.proc 'read-stream!)
                      (fn [_ _] (throw (AssertionError. "synthetic stream linkage failure")))}
        (fn []
          (let [result (proc/run! (request cwd "echo"))]
            (is (= :failed (:status result)))
            (is (= :stream-error (get-in result [:error :kind])))
            (is (= :stream-error (get-in result [:execution-error :kind])))
            (is (= "synthetic stream linkage failure" (get-in result [:execution-error :message])))))))))

(deftest settlement-rendering-failure-is-explicit-not-empty-output
  (with-directory
    (fn [cwd]
      (with-redefs-fn {(ns-resolve 'clajent.proc 'view)
                      (fn [_] (throw (AssertionError. "synthetic rendering failure")))}
        (fn []
          (let [result (proc/run! (request cwd "echo"))]
            (is (= :failed (:status result)))
            (is (= 0 (get-in result [:process :exit-code])))
            (is (nil? (get-in result [:stdout :text])))
            (is (= "synthetic rendering failure" (get-in result [:stdout :capture-error])))
            (is (true? (get-in result [:cleanup :settlement-failed?])))))))))

(deftest await-does-not-materialize-capture
  (with-directory
    (fn [cwd]
      (let [handle (proc/start! (request cwd "wait"))]
        (try
          (wait-file! cwd "ready")
          (with-redefs-fn {(ns-resolve 'clajent.proc 'view)
                          (fn [_] (throw (AssertionError. "await decoded capture")))}
            #(is (= :pending (:status (proc/await handle 0)))))
          (finally (tidy! handle cwd)))))))

(deftest signal-error-still-completes-one-grace-force-sequence
  (with-directory
    (fn [cwd]
      (let [force-var (ns-resolve 'clajent.proc 'force!) original @force-var forces (atom 0)]
        (with-redefs-fn {(ns-resolve 'clajent.proc 'destroy!)
                        (fn [_] (throw (AssertionError. "synthetic signal linkage failure")))
                        force-var (fn [p] (swap! forces inc) (original p))}
          (fn []
            (let [handle (proc/start! (assoc (request cwd "ignore") :termination-grace-ms 0))]
              (wait-file! cwd "ready")
              (let [native (.orElse (ProcessHandle/of (Long/parseLong (slurp (io/file cwd "pid")))) nil)]
                (try
                  (proc/cancel! handle)
                  (let [result (collect handle)]
                    (is (= :cancelled (:status result)))
                    (is (= 1 @forces))
                    (is (true? (get-in result [:process :force-requested?])))
                    (is (false? (get-in result [:process :alive?])))
                    (is (= :destroy (get-in result [:cleanup :errors 0 :stage]))))
                  (finally
                    (when (.isAlive ^ProcessHandle native) (.destroyForcibly ^ProcessHandle native))
                    (.get (.onExit ^ProcessHandle native) 2 java.util.concurrent.TimeUnit/SECONDS)))))))))))

(deftest cancellation-after-known-launch-failure-is-rejected
  (with-directory
    (fn [cwd]
      (let [view-var (ns-resolve 'clajent.proc 'view) original @view-var
            entered (promise) release (promise) calls (atom 0)]
        (with-redefs-fn {(ns-resolve 'clajent.proc 'launch!)
                        (fn [_] (throw (java.io.IOException. "known launch failure")))
                        view-var (fn [capture]
                                   (when (= 1 (swap! calls inc)) (deliver entered true) @release)
                                   (original capture))}
          (fn []
            (let [handle (proc/start! (request cwd "echo"))]
              (try
                (is (= true (deref entered 5000 ::stuck)))
                (is (false? (proc/cancel! handle)))
                (deliver release true)
                (let [result (collect handle)]
                  (is (= :failed (:status result)))
                  (is (= :executable (get-in result [:error :kind]))))
                (finally (deliver release true) (collect handle))))))))))

(deftest fallback-preserves-live-child-stop-and-execution-error
  (with-directory
    (fn [cwd]
      (let [daemon-var (ns-resolve 'clajent.internal.process 'daemon!) daemon @daemon-var
            close-var (ns-resolve 'clajent.proc 'close-stream!) close @close-var
            entered (promise) release (promise) calls (atom 0)]
        (with-redefs-fn {daemon-var (fn [name f]
                                     (if (= name "clajent-proc-close")
                                       (throw (AssertionError. "close-worker failure with live child"))
                                       (daemon name f)))
                        close-var (fn [stream]
                                    (if (= 1 (swap! calls inc))
                                      (do (deliver entered true) @release
                                          (throw (java.io.IOException. "retained concurrent transport failure")))
                                      (close stream)))
                        (ns-resolve 'clajent.proc 'destroy!) (fn [_] nil)
                        (ns-resolve 'clajent.proc 'force!) (fn [_] nil)}
          (fn []
            (let [handle (proc/start! (assoc (request cwd "wait") :termination-grace-ms 0 :force-wait-ms 0 :drain-ms 20))]
              (is (= true (deref entered 5000 ::stuck)))
              (wait-file! cwd "ready")
              (let [native (.orElse (ProcessHandle/of (Long/parseLong (slurp (io/file cwd "pid")))) nil)]
                (try
                  (proc/cancel! handle) (deliver release true)
                  (let [result (collect handle)]
                    (is (= :cancelled (:status result)))
                    (is (= :cancelled (get-in result [:error :kind])))
                    (is (= :transport (get-in result [:execution-error :kind])))
                    (is (= "retained concurrent transport failure" (get-in result [:execution-error :message])))
                    (is (true? (get-in result [:process :alive?])))
                    (is (= :stop-failed (get-in result [:process :phase])))
                    (is (nil? (get-in result [:cleanup :pending-readers])))
                    (is (nil? (get-in result [:cleanup :pending-closes])))
                    (is (= :failed (get-in result [:cleanup :status]))))
                  (finally
                    (deliver release true)
                    (.destroyForcibly ^ProcessHandle native)
                    (.get (.onExit ^ProcessHandle native) 2 java.util.concurrent.TimeUnit/SECONDS)))))))))))

(defn -main [& _]
  (prn {:test-runtime (if (System/getProperty "babashka.version") :bb :jvm)
        :runtime-version (or (System/getProperty "babashka.version") (clojure-version))
        :command-id (System/getProperty "clajent.test.command-id")})
  (let [result (test/run-tests 'clajent.proc-test)]
    (shutdown-agents)
    (when (pos? (+ (:fail result) (:error result))) (System/exit 1))))
