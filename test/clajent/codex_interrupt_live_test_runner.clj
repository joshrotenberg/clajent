(ns clajent.codex-interrupt-live-test-runner
  (:require [clajent.live-support :as live]
            [clajent.codex-interrupt-live-support :as interrupt]
            [clojure.test :refer [deftest is run-tests]]))

(deftest codex-native-interrupt-and-reuse
  (when (live/live-enabled?)
    (let [r (interrupt/run-smoke!)]
      (println "Codex interrupt evidence:" (pr-str r))
      (is (= :completed (:status r)))
      (is (true? (:initialized? r)))
      (is (= :started (:started-status r)))
      (is (true? (:partial-observed? r)))
      (is (= :written (:control-written-status r)))
      (is (= :acknowledged (:control-status r)))
      (is (true? (:control-target-matched? r)))
      (is (some? (:request-id r)))
      (is (= :interrupted (:terminal-status r)))
      (is (= "interrupted" (:terminal-native-status r)))
      (is (true? (:terminal-scoped? r)))
      (is (= :completed (:reuse-status r)))
      (is (true? (:reuse-marker-ok? r)))
      (is (true? (:reuse-thread-matched? r)))
      (is (true? (:reuse-distinct-turn? r)))
      (is (= :started (:reuse-started-status r)))
      (is (true? (:reuse-start-matched? r)))
      (is (= "completed" (:reuse-native-status r)))
      (is (= "user" (get-in r [:requested-thread-settings :approvals-reviewer])))
      (is (= :closed (:closed-phase r)))
      (is (false? (:child-alive? r)))
      (is (empty? (:unexpected-files r))))))

(defn -main [& args]
  (when (seq args) (throw (ex-info "Codex interrupt group takes no arguments" {:kind :invalid-input})))
  (if-not (live/live-enabled?)
    (println "Codex interrupt tests skipped; CLAJENT_LIVE_TESTS=1 enables at most two turn starts.")
    (let [r (run-tests 'clajent.codex-interrupt-live-test-runner)]
      (shutdown-agents)
      (when (pos? (+ (:fail r) (:error r))) (System/exit 1)))))
