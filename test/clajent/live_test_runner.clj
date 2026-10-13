(ns clajent.live-test-runner
  (:require [clajent.live-support :as live]
            [clojure.test :refer [deftest is run-tests]]))

(def ^:dynamic *providers* #{:claude :codex})

(defn check-provider! [provider]
  ;; Keep the guard here too: directly running this test namespace must stay inert.
  (when (and (live/live-enabled?) (contains? *providers* provider))
    (let [report (live/run-smoke! provider)]
      (println "Live smoke evidence:" (pr-str report))
      (is (= :completed (:status report)))
      (is (true? (:marker-ok? report)))
      (is (true? (:session-observed? report)))
      (is (= 0 (:exit-code report)))
      (is (false? (:child-alive? report)))
      (is (pos? (:events-observed report)))
      (is (empty? (:unexpected-files report))))))

(deftest claude-print-live-smoke (check-provider! :claude))
(deftest codex-exec-live-smoke (check-provider! :codex))

(defn -main [& args]
  (if-not (live/live-enabled?)
    (println "Live tests skipped; set CLAJENT_LIVE_TESTS=1 to run two fresh provider turns.")
    (let [r (binding [*providers* (live/providers args)] (run-tests 'clajent.live-test-runner))]
      (shutdown-agents)
      (when (pos? (+ (:fail r) (:error r))) (System/exit 1)))))
