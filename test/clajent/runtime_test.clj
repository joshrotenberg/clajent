(ns clajent.runtime-test
  "Public handle behavior exercised unchanged by the JVM and Babashka runners."
  (:require [clajent.core :as core]
            [clajent.process-test :as fixture]
            [clajent.claude-duplex-test :as peer]
            [clajent.internal.process :as process]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.test :refer [deftest is]]))

(deftest portable-handle-wait-and-completion
  (fixture/with-fixture [cwd {"mode" "gated" "session" "portable-session"}]
    (let [handle (core/start! (fixture/request :claude cwd)
                              {:binary fixture/fixture-binary})]
      (try
        (fixture/wait-ready! cwd)
        (is (false? (realized? handle)))
        (is (= ::pending (deref handle 5 ::pending)))
        (let [view (core/snapshot handle)]
          (is (= :running (:status view)))
          (is (= view (edn/read-string (pr-str view)))))
        (spit (io/file cwd "release") "")
        (let [result (deref handle 5000 ::pending)]
          (is (= :completed (:status result)))
          (is (= result @handle))
          (is (realized? handle))
          (is (= :completed (:status (core/snapshot handle))))
          (is (false? (core/cancel! handle))))
        (finally (core/cancel! handle))))))

(deftest portable-cancellation-resolves-once
  (fixture/with-fixture [cwd {"mode" "gated"}]
    (let [handle (core/start! (fixture/request :codex cwd)
                              {:binary fixture/fixture-binary})]
      (try
        (fixture/wait-ready! cwd)
        (is (true? (core/cancel! handle)))
        (is (false? (core/cancel! handle)))
        (let [result (deref handle 5000 ::pending)]
          (is (= :cancelled (:status result)))
          (is (= result @handle))
          (is (realized? handle))
          (is (= :cancelled (:status (core/snapshot handle)))))
        (finally (core/cancel! handle))))))

(deftest arbitrary-values-are-not-turn-handles
  (doseq [value [nil {} (promise) (atom {})]]
    (is (= :invalid-input
           (try (core/snapshot value) nil
                (catch clojure.lang.ExceptionInfo e (:kind (ex-data e))))))
    (is (= :invalid-input
           (try (core/cancel! value) nil
                (catch clojure.lang.ExceptionInfo e (:kind (ex-data e))))))))

(deftest shared-daemon-results-still-resolve
  (is (= {:value {:daemon? true}}
         (deref (process/daemon! "clajent-helper-result"
                                #(hash-map :daemon? (.isDaemon (Thread/currentThread)))) 2000 ::stuck)))
  (let [error (ex-info "synthetic daemon failure" {:fixture true})
        result (deref (process/daemon! "clajent-helper-error" #(throw error)) 2000 ::stuck)]
    (is (identical? error (:exception result)))))

(deftest public-helper-refresh-clears-old-private-visibility
  (let [scratch-name (gensym "clajent-helper-refresh-")
        scratch (create-ns scratch-name)
        call (list (symbol (str scratch-name "/daemon!")) "clajent-refreshed-helper" '(fn [] :visible))
        helper (with-open [reader (java.io.PushbackReader. (io/reader "src/clajent/internal/process.clj"))]
                 (binding [*read-eval* false]
                   (loop []
                     (let [form (read {:eof ::eof} reader)]
                       (cond (= ::eof form) (throw (ex-info "Helper definition not found" {}))
                             (and (seq? form) (= 'defn (first form)) (= 'daemon! (second form))) form
                             :else (recur))))))]
    (try
      (binding [*ns* scratch]
        (refer 'clojure.core)
        (eval '(defn- daemon! [name f] nil)))
      ;; SCI permits qualified private evals; assert the simulated stale metadata
      ;; in both runtimes, then compile/use the refreshed helper from this namespace.
      (is (true? (:private (meta (ns-resolve scratch-name 'daemon!)))))
      (binding [*ns* scratch] (eval helper))
      (is (false? (:private (meta (ns-resolve scratch-name 'daemon!)))))
      (is (= {:value :visible} (deref (eval call) 2000 ::stuck)))
      (finally (remove-ns scratch-name)))))

(deftest legacy-and-current-cleanup-arities-reap-the-owned-child
  (doseq [legacy? [false true]]
    (fixture/with-fixture [cwd {}]
      (.setExecutable (io/file peer/binary) true)
      (let [child (.start (doto (ProcessBuilder. ^java.util.List [peer/binary])
                           (.directory (io/file cwd))))
            diagnostics (atom [])]
        (try
          (fixture/wait-ready! cwd)
          (is (.isAlive child))
          (let [outcome (if legacy? (process/terminate! child)
                            (process/terminate! child #(swap! diagnostics conj %)))]
            (is (= :exited-after-terminate (:termination outcome)))
            (is (= 500 (:grace-ms outcome)))
            (is (false? (.isAlive child)))
            (is (= {:termination :already-exited} (process/terminate! child)))
            (is (empty? @diagnostics)))
          (finally
            (when (.isAlive child) (.destroyForcibly child) (.waitFor child))))))))
