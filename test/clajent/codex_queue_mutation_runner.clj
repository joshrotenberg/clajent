(ns clajent.codex-queue-mutation-runner
  (:require [clajent.live-support :as live]
            [clajent.codex-queue-mutation-support :as mutation]
            [clojure.test :refer [deftest is run-tests]]))
(deftest interrupted-owned-queue-mutations
  (when (live/live-enabled?)
    (let [r (mutation/run-smoke!)]
      (println "Queue mutation evidence:" (pr-str r))
      (is (= :completed (:status r)))
      (is (false? (:requested-ephemeral? r)))
      (is (true? (:partial-observed? r)))
      (is (= :acknowledged (:control-status r)))
      (is (= :interrupted (:interrupt-terminal-status r)))
      (is (= 3 (count (:submission-ids r))))
      (is (true? (:initial-list-matched? r)))
      (is (= :updated (:update-status r)))
      (is (true? (:updated-list-matched? r)))
      (is (= :acknowledged (:reorder-status r)))
      (is (true? (:reordered-list-matched? r)))
      (is (= 3 (:deleted-count r)))
      (is (true? (:observed-empty? r)))
      (is (false? (:unexpected-turn-observed? r)))
      (is (= :closed (:closed-phase r)))
      (is (false? (:child-alive? r)))
      (is (empty? (:unexpected-files r))))))
(defn -main [& args]
  (when (seq args) (throw (ex-info "Queue mutation group takes no arguments" {:kind :invalid-input})))
  (if-not (live/live-enabled?)
    (println "Queue mutation tests skipped; CLAJENT_LIVE_TESTS=1 enables one root start, three queued inputs and one interrupt.")
    (let [r (run-tests 'clajent.codex-queue-mutation-runner)]
      (shutdown-agents)
      (when (pos? (+ (:fail r) (:error r))) (System/exit 1)))))
