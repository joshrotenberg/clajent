(ns clajent.common-live-test-runner
  (:require [clajent.live-support :as live]
            [clajent.common-live-support :as common]
            [clojure.test :refer [deftest is run-tests]]))
(def ^:dynamic *providers* #{:claude :codex})
(defn check! [provider]
  (when (and (live/live-enabled?) (contains? *providers* provider))
    (let [r (common/run-smoke! provider)]
      (println "Common live evidence:" (pr-str r))
      (is (= :completed (:status r)))
      (is (= :opened (:opening-status r)))
      (is (= :completed (:terminal-status r)))
      (is (true? (:marker-ok? r)))
      (is (true? (:terminal-scoped? r)))
      (is (true? (:no-observed-actions? r)))
      (is (= :completed (get-in r [:turn-snapshot :phase])))
      (is (true? (get-in r [:turn-snapshot :result-realized?])))
      (is (= :closed (get-in r [:cleanup :status])))
      (is (false? (get-in r [:cleanup :connection :alive?])))
      (is (empty? (:unexpected-files r))))))
(deftest claude-common-smoke (check! :claude))
(deftest codex-common-smoke (check! :codex))
(defn -main [& args]
  (if-not (live/live-enabled?)
    (println "Common tests skipped; CLAJENT_LIVE_TESTS=1 enables one turn per provider.")
    (let [r (binding [*providers* (live/providers args)] (run-tests 'clajent.common-live-test-runner))]
      (shutdown-agents)
      (when (pos? (+ (:fail r) (:error r))) (System/exit 1)))))
