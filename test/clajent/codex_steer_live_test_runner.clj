(ns clajent.codex-steer-live-test-runner
  (:require [clajent.live-support :as live]
            [clajent.codex-steer-live-support :as steer]
            [clojure.test :refer [deftest is run-tests]]))

(deftest codex-native-steer-and-reuse
  (when (live/live-enabled?)
    (let [r (steer/run-smoke!)]
      (println "Codex steer evidence:" (pr-str r))
      (is (= :completed (:status r)))
      (is (true? (:initialized? r)))
      (is (= :started (:started-status r)))
      (is (true? (:partial-observed? r)))
      (is (= :written (:control-written-status r)))
      (is (= :acknowledged (:control-status r)))
      (is (true? (:control-turn-matched? r)))
      (is (some? (:request-id r)))
      (is (= :completed (:terminal-status r)))
      (is (= "completed" (:terminal-native-status r)))
      (is (true? (:terminal-scoped? r)))
      (is (true? (:steered-marker-ok? r)))
      (is (= :completed (:reuse-status r)))
      (is (true? (:reuse-marker-ok? r)))
      (is (true? (:reuse-thread-matched? r)))
      (is (true? (:reuse-distinct-turn? r)))
      (is (= :started (:reuse-started-status r)))
      (is (true? (:reuse-start-matched? r)))
      (is (= "completed" (:reuse-native-status r)))
      (is (= :closed (:closed-phase r)))
      (is (false? (:child-alive? r)))
      (is (empty? (:unexpected-files r))))))

(defn -main [& args]
  (when (seq args) (throw (ex-info "Codex steer group takes no arguments" {:kind :invalid-input})))
  (if-not (live/live-enabled?)
    (println "Codex steer tests skipped; CLAJENT_LIVE_TESTS=1 enables two turn starts and one steer input.")
    (let [r (run-tests 'clajent.codex-steer-live-test-runner)]
      (shutdown-agents)
      (when (pos? (+ (:fail r) (:error r))) (System/exit 1)))))
