(ns clajent.managed-live-test-runner
  (:require [clajent.live-support :as live]
            [clajent.managed-live-support :as managed]
            [clojure.test :refer [deftest is run-tests]]))
(def ^:dynamic *providers* #{:claude :codex})
(defn check! [provider]
  (when (and (live/live-enabled?) (contains? *providers* provider))
    (let [r (managed/run-smoke! provider)]
      (println "Managed live evidence:" (pr-str r))
      (is (= :completed (:status r)))
      (is (= :closed (:closed-phase r)))
      (is (false? (:child-alive? r)))
      (is (empty? (:unexpected-files r)))
      (is (= (if (= provider :claude) 2 1) (count (:turns r))))
      (doseq [turn (:turns r)]
        (is (= :completed (:status turn)))
        (is (true? (:marker-ok? turn)))
        (is (seq (:session-id turn)))
        (is (pos? (:event-count turn))))
      (if (= provider :claude)
        (do (is (= [0 1] (mapv :turn-index (:turns r))))
            (is (= 1 (count (set (map :session-id (:turns r))))))
            (is (every? :requested-id-matched? (:turns r))))
        (do (is (true? (:initialized? r))) (is (true? (:thread-created? r)))
            (is (= :started (:started-status r))) (is (seq (get-in r [:turns 0 :turn-id]))))))))
(deftest claude-managed-smoke (check! :claude))
(deftest codex-managed-smoke (check! :codex))
(defn -main [& args]
  (if-not (live/live-enabled?)
    (println "Managed live tests skipped; CLAJENT_LIVE_TESTS=1 enables at most three turns.")
    (let [r (binding [*providers* (live/providers args)] (run-tests 'clajent.managed-live-test-runner))]
      (shutdown-agents)
      (when (pos? (+ (:fail r) (:error r))) (System/exit 1)))))
