(ns clajent.continuation-live-test-runner
  (:require [clajent.live-support :as live]
            [clajent.continuation-live-support :as continuation]
            [clojure.test :refer [deftest is run-tests]]))

(deftest claude-close-resume-recall
  (when (live/live-enabled?)
    (let [r (continuation/run-smoke!)]
      (println "Claude continuation evidence:" (pr-str r))
      (is (= :completed (:status r)))
      (is (true? (:resume-attempted? r)))
      (is (true? (:distinct-children? r)))
      (is (true? (:same-session? r)))
      (is (empty? (:unexpected-files r)))
      (is (= 2 (count (:turns r))))
      (is (= 1 (count (set (map :session-id (:turns r))))))
      (doseq [turn (:turns r)]
        (is (= :completed (:status turn)))
        (is (true? (:root-success? turn)))
        (is (true? (:token-ok? turn)))
        (is (true? (:requested-id-matched? turn)))
        (is (= :closed (:closed-phase turn)))
        (is (false? (:child-alive? turn)))
        (is (pos? (:event-count turn)))))))

(defn -main [& args]
  (when (seq args) (throw (ex-info "Continuation group takes no arguments" {:kind :invalid-input})))
  (if-not (live/live-enabled?)
    (println "Continuation live tests skipped; CLAJENT_LIVE_TESTS=1 enables two Claude turns.")
    (let [r (run-tests 'clajent.continuation-live-test-runner)]
      (shutdown-agents)
      (when (pos? (+ (:fail r) (:error r))) (System/exit 1)))))
