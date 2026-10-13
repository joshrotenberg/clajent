(ns clajent.codex-queue-observe-runner
  (:require [clajent.live-support :as live]
            [clajent.codex-queue-observe-support :as observe]
            [clojure.test :refer [deftest is run-tests]]))
(deftest automatic-owned-queue-turn
  (when (live/live-enabled?)
    (let [r (observe/run-smoke!)]
      (println "Automatic queue evidence:" (pr-str r))
      (is (= :completed (:status r)))
      (is (= :queued (:receipt-status r)))
      (is (false? (:requested-ephemeral? r)))
      (is (false? (:explicit-start-sent? r)))
      (is (true? (:automatic-start-observed? r)))
      (is (seq (:turn-id r)))
      (is (= "completed" (:terminal-status r)))
      (is (true? (:marker-ok? r)))
      (is (true? (:observed-empty? r)))
      (is (= :closed (:closed-phase r)))
      (is (false? (:child-alive? r)))
      (is (empty? (:unexpected-files r))))))
(defn -main [& args]
  (when (seq args) (throw (ex-info "Queue observation takes no arguments" {:kind :invalid-input})))
  (if-not (live/live-enabled?)
    (println "Automatic queue observation skipped; CLAJENT_LIVE_TESTS=1 enables one submission and no explicit start.")
    (let [r (run-tests 'clajent.codex-queue-observe-runner)]
      (shutdown-agents)
      (when (pos? (+ (:fail r) (:error r))) (System/exit 1)))))
