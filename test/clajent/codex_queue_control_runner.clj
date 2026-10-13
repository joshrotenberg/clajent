(ns clajent.codex-queue-control-runner
  (:require [clajent.live-support :as live]
            [clajent.codex-queue-control-support :as control]
            [clojure.test :refer [deftest is run-tests]]))
(deftest mid-turn-queue-interrupt-selected-start
  (when (live/live-enabled?)
    (let [r (control/run-smoke!)]
      (println "Mid-turn queue evidence:" (pr-str r))
      (is (= :completed (:status r)))
      (is (false? (:requested-ephemeral? r)))
      (is (true? (:partial-observed? r)))
      (is (= :queued (:receipt-status r)))
      (is (true? (:listed-while-active? r)))
      (is (= :acknowledged (:control-status r)))
      (is (= :interrupted (:interrupt-terminal-status r)))
      (is (= "interrupted" (:interrupt-native-status r)))
      (is (true? (:remained-after-interrupt? r)))
      (is (true? (:queued-start-attempted? r)))
      (is (= :completed (:queued-terminal-status r)))
      (is (true? (:marker-ok? r)))
      (is (true? (:observed-empty? r)))
      (is (= :closed (:closed-phase r)))
      (is (false? (:child-alive? r)))
      (is (empty? (:unexpected-files r))))))
(defn -main [& args]
  (when (seq args) (throw (ex-info "Mid-turn queue group takes no arguments" {:kind :invalid-input})))
  (if-not (live/live-enabled?)
    (println "Mid-turn queue tests skipped; CLAJENT_LIVE_TESTS=1 enables two starts, one enqueue and one interrupt.")
    (let [r (run-tests 'clajent.codex-queue-control-runner)]
      (shutdown-agents)
      (when (pos? (+ (:fail r) (:error r))) (System/exit 1)))))
