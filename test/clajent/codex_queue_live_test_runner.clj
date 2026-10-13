(ns clajent.codex-queue-live-test-runner
  (:require [clajent.live-support :as live]
            [clajent.codex-queue-live-support :as queue]
            [clojure.test :refer [deftest is run-tests]]))

(deftest codex-native-idle-queue-consumption
  (when (live/live-enabled?)
    (let [r (queue/run-smoke!)]
      (println "Codex queue evidence:" (pr-str r))
      (is (= :completed (:status r)))
      (is (false? (:requested-ephemeral? r)))
      (is (true? (:initialized? r)))
      (is (true? (:experimental-opt-in? r)))
      (is (= :written (:add-written-status r)))
      (is (= :queued (:receipt-status r)))
      (is (true? (:client-message-matched? r)))
      (is (seq (:submission-id r)))
      (is (= :listed (:before-list-status r)))
      (is (true? (:listed-input-matched? r)))
      (is (true? (:queued-start-attempted? r)))
      (is (= :written (:start-written-status r)))
      (is (= :started (:started-status r)))
      (is (= :completed (:terminal-status r)))
      (is (true? (:terminal-scoped? r)))
      (is (true? (:marker-ok? r)))
      (is (= :listed (:after-list-status r)))
      (is (true? (:observed-empty? r)))
      (is (= :closed (:closed-phase r)))
      (is (false? (:child-alive? r)))
      (is (empty? (:unexpected-files r))))))

(defn -main [& args]
  (when (seq args) (throw (ex-info "Codex queue group takes no arguments" {:kind :invalid-input})))
  (if-not (live/live-enabled?)
    (println "Codex queue tests skipped; CLAJENT_LIVE_TESTS=1 enables one submission and at most one selected start.")
    (let [r (run-tests 'clajent.codex-queue-live-test-runner)]
      (shutdown-agents)
      (when (pos? (+ (:fail r) (:error r))) (System/exit 1)))))
