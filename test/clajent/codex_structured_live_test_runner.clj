(ns clajent.codex-structured-live-test-runner
  (:require [clajent.live-support :as live]
            [clajent.codex-structured-live-support :as structured]
            [clojure.test :refer [deftest is run-tests]]))
(deftest codex-native-structured-final-answer
  (when (live/live-enabled?)
    (let [r (structured/run-smoke!)]
      (println "Codex structured evidence:" (pr-str r))
      (is (= :completed (:status r)))
      (is (true? (:initialized? r)))
      (is (= :started (:started-status r)))
      (is (= :completed (:terminal-status r)))
      (is (= "completed" (:terminal-native-status r)))
      (is (true? (:terminal-scoped? r)))
      (is (true? (:answer-valid? r)))
      (is (true? (:no-observed-actions? r)))
      (is (= (get-in r [:requested-turn-options :output-schema]) (get-in r [:start-params "outputSchema"])))
      (is (= :closed (:closed-phase r)))
      (is (false? (:child-alive? r)))
      (is (empty? (:unexpected-files r))))))
(defn -main [& args]
  (when (seq args) (throw (ex-info "Structured group takes no arguments" {:kind :invalid-input})))
  (if-not (live/live-enabled?)
    (println "Codex structured tests skipped; CLAJENT_LIVE_TESTS=1 enables one turn.")
    (let [r (run-tests 'clajent.codex-structured-live-test-runner)]
      (shutdown-agents)
      (when (pos? (+ (:fail r) (:error r))) (System/exit 1)))))
