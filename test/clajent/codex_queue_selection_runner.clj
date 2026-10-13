(ns clajent.codex-queue-selection-runner
  (:require [clajent.live-support :as live]
            [clajent.codex-queue-selection-support :as selection]
            [clojure.test :refer [deftest is run-tests]]))
(deftest non-head-selection-and-automatic-tail
  (when (live/live-enabled?)
    (let [r (selection/run-smoke!)]
      (println "Queue selection evidence:" (pr-str r))
      (is (= :completed (:status r)))
      (is (false? (:requested-ephemeral? r)))
      (is (true? (:partial-observed? r)))
      (is (= :interrupted (:interrupt-terminal-status r)))
      (is (true? (:listed-two? r)))
      (is (= (second (:submission-ids r)) (:selected-submission-id r)))
      (is (= :completed (:selected-terminal-status r)))
      (is (true? (:selected-marker-ok? r)))
      (is (seq (:automatic-turn-id r)))
      (is (not= (:selected-turn-id r) (:automatic-turn-id r)))
      (is (= "completed" (:automatic-terminal-status r)))
      (is (true? (:automatic-marker-ok? r)))
      (is (true? (:observed-empty? r)))
      (is (= :closed (:closed-phase r)))
      (is (false? (:child-alive? r)))
      (is (empty? (:unexpected-files r))))))
(defn -main [& args]
  (when (seq args) (throw (ex-info "Queue selection group takes no arguments" {:kind :invalid-input})))
  (if-not (live/live-enabled?)
    (println "Queue selection tests skipped; CLAJENT_LIVE_TESTS=1 enables two explicit starts/two inputs/one interrupt and one expected automatic turn.")
    (let [r (run-tests 'clajent.codex-queue-selection-runner)]
      (shutdown-agents)
      (when (pos? (+ (:fail r) (:error r))) (System/exit 1)))))
