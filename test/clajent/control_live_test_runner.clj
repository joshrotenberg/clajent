(ns clajent.control-live-test-runner
  (:require [clajent.live-support :as live]
            [clajent.control-live-support :as control]
            [clojure.test :refer [deftest is run-tests]]))

(deftest claude-interrupt-settlement-and-reuse
  (when (live/live-enabled?)
    (let [r (control/run-smoke!)]
      (println "Claude control evidence:" (pr-str r))
      (is (= :completed (:status r)))
      (is (true? (:partial-observed? r)))
      (is (= :written (:control-written-status r)))
      (is (= :acknowledged (:control-status r)))
      (is (seq (:request-id r)))
      (is (true? (:terminal-observed? r)))
      (is (= "error_during_execution" (:terminal-subtype r)))
      (is (= :failed (:terminal-status r)))
      (is (true? (:terminal-is-error? r)))
      (is (true? (:control-target-matched? r)))
      (is (true? (:terminal-scoped? r)))
      (is (true? (:root-error-settled? r)))
      (is (= :completed (:reuse-status r)))
      (is (true? (:reuse-marker-ok? r)))
      (is (true? (:reuse-session-matched? r)))
      (is (= 1 (:reuse-turn-index r)))
      (is (true? (:reuse-connection-matched? r)))
      (is (true? (:reuse-next-index? r)))
      (is (true? (:reuse-root-success? r)))
      (is (= :closed (:closed-phase r)))
      (is (false? (:child-alive? r)))
      (is (empty? (:unexpected-files r))))))

(defn -main [& args]
  (when (seq args) (throw (ex-info "Control group takes no arguments" {:kind :invalid-input})))
  (if-not (live/live-enabled?)
    (println "Control live tests skipped; CLAJENT_LIVE_TESTS=1 enables at most two Claude turns.")
    (let [r (run-tests 'clajent.control-live-test-runner)]
      (shutdown-agents)
      (when (pos? (+ (:fail r) (:error r))) (System/exit 1)))))
