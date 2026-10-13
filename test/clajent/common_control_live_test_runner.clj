(ns clajent.common-control-live-test-runner
  (:require [clajent.live-support :as live]
            [clajent.common-control-live-support :as support]
            [clojure.test :refer [deftest is run-tests]]))
(def ^:dynamic *provider* nil)
(deftest selected-common-control-smoke
  (when (live/live-enabled?)
    (let [r (support/run-smoke! *provider*)]
      (println "Common control live evidence:" (pr-str r))
      (is (= :completed (:status r)))
      (is (= 2 (:start-attempts r)))
      (is (= 1 (:interrupt-attempts r)))
      (is (true? (:partial-observed? r)))
      (is (= :written (:control-written-status r)))
      (is (= :acknowledged (:control-status r)))
      (is (true? (:control-correlated? r)))
      (is (true? (:settlement-matched? r)))
      (is (= :completed (:reuse-status r)))
      (is (true? (:reuse-matched? r)))
      (is (true? (:reuse-marker-ok? r)))
      (is (true? (:no-observed-actions? r)))
      (is (= :managed-tool-and-request-evidence (:action-detection-scope r)))
      (is (= :closed (get-in r [:cleanup :status])))
      (is (false? (get-in r [:cleanup :connection :alive?])))
      (is (empty? (:unexpected-files r))))))
(defn -main [& args]
  (if-not (live/live-enabled?)
    (println "Common control tests skipped; CLAJENT_LIVE_TESTS=1 and exactly claude or codex are required.")
    (let [provider (support/selected-provider args)
          r (binding [*provider* provider] (run-tests 'clajent.common-control-live-test-runner))]
      (shutdown-agents)
      (when (pos? (+ (:fail r) (:error r))) (System/exit 1)))))
