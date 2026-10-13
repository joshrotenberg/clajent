(ns clajent.common-live-harness-test
  (:require [clojure.test :refer :all]
            [clojure.java.io :as io]
            [clajent.common-live-support :as common]
            [clajent.live-support :as live]
            [clajent.session-test :as support]
            [clajent.session-turn-test :as turns]
            [clajent.process-test :as fixture]))

(deftest common-live-gate-is-exact-and-precedes-resource-creation
  (with-redefs [live/live-enabled? (constantly false)]
    (doseq [f [#(common/run-smoke! :claude) #(common/exercise! {} "x" 20)]]
      (is (= :live-tests-disabled (try (f) (catch clojure.lang.ExceptionInfo e (:kind (ex-data e))))))))
  (is (live/enabled? "1"))
  (doseq [value [nil "true" "yes" "0" " 1"]] (is (not (live/enabled? value)))))

(deftest common-smoke-uses-common-API-one-scoped-root-and-stops-child
  (doseq [provider [:claude :codex]]
    (fixture/with-fixture [cwd {"managed" true}]
      (let [request (support/opening provider cwd)
            marker (case provider :claude "Final managed answer" :codex "Final fixture answer")]
        (.setExecutable (io/file (:binary request)) true)
        (with-redefs [live/live-enabled? (constantly true)]
          (let [r (common/exercise! request marker 2000)]
            (is (= :completed (:status r)) r)
            (is (true? (:marker-ok? r)))
            (is (true? (:terminal-scoped? r)))
            (is (true? (:no-observed-actions? r)))
            (is (= :closed (get-in r [:cleanup :status])))
            (is (false? (get-in r [:cleanup :connection :alive?])))
            (is (= 1 (count (turns/inputs provider cwd))))
            (is (= :unknown (:effective-generation-model r)))
            (is (.exists (io/file (:diagnostic-file r))))))))))

(deftest failures-actions-and-wait-expiry-never-retry-or-pass
  (doseq [[provider case expected] [[:claude {"text" "wrong"} nil]
                                   [:codex {"text" "wrong"} nil]
                                   [:codex {"action_type" "commandExecution"} :unexpected-action]
                                   [:claude {"mode" "gated"} nil]
                                   [:codex {"mode" "gated"} nil]]]
    (fixture/with-fixture [cwd {"managed" true "turn_cases" [case]}]
      (let [request (support/opening provider cwd)]
        (.setExecutable (io/file (:binary request)) true)
        (with-redefs [live/live-enabled? (constantly true)]
          (let [r (common/exercise! request "UNEXPECTED_MARKER" 200)]
            (is (= :failed (:status r)))
            (when expected (is (= expected (get-in r [:error :reason]))))
            (is (= 1 (count (turns/inputs provider cwd))))
            (is (= :closed (get-in r [:cleanup :status])))
            (is (false? (get-in r [:cleanup :connection :alive?])))))))))
