(ns clajent.common-live-harness-test
  (:require [clojure.test :refer [deftest is]]
            [clojure.java.io :as io]
            [clojure.edn :as edn]
            [clajent.internal.session :as session]
            [clajent.internal.claude-turn :as claude]
            [clajent.internal.codex-turn :as codex]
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


(deftest common-diagnostic-polling-keeps-native-vars-unwrapped-and-retains-observation-scope
  (doseq [provider [:claude :codex]]
    (fixture/with-fixture [cwd {"managed" true}]
      (let [request (support/opening provider cwd)
            marker (case provider :claude "Final managed answer" :codex "Final fixture answer")
            starter (case provider :claude claude/start! :codex codex/start!)
            start session/start-turn! poll session/next-observation! calls (atom 0)]
        (.setExecutable (io/file (:binary request)) true)
        (with-redefs [live/live-enabled? (constantly true)
                      session/start-turn! (fn [& args]
                                            (is (identical? starter (case provider :claude claude/start! :codex codex/start!)))
                                            (apply start args))
                      session/next-observation! (fn [& args] (swap! calls inc) (apply poll args))]
          (let [r (common/exercise! request marker 2000) d (edn/read-string (slurp (:diagnostic-file r)))
                observations (filter :observation (:trace d))]
            (is (= :completed (:status r)))
            (is (pos? @calls))
            (is (seq observations))
            (is (every? #(= :managed-side (get-in % [:observation :source])) observations))
            (is (every? #(= (get-in r [:opening-facts :connection :connection-id])
                           (get-in % [:observation :connection-id])) observations))
            (is (every? #(map? (:native-frame %)) observations))
            (is (some :native-result (:trace d)))
            (is (= 1 (count (turns/inputs provider cwd))))))))))

(deftest request-and-unknown-frame-inspection-keeps-actions-distinct-from-literal-data
  (doseq [[provider settings expected] [[:claude {"managed" true "turn_cases" [{"mode" "controlled" "permissions" [{"id" "toy-request"}]}]} :failed]
                                       [:codex {"turn_cases" [{"mode" "controlled" "approvals" [{"id" "toy-request"}]}]} :failed]
                                       [:claude {"managed" true "turn_cases" [{"extra_events" [{"type" "future_event" "extra" [false nil "λ"]}]}]} :completed]]]
    (fixture/with-fixture [cwd settings]
      (let [request (support/opening provider cwd)]
        (.setExecutable (io/file (:binary request)) true)
        (with-redefs [live/live-enabled? (constantly true)]
          (let [r (common/exercise! request "Final managed answer" 2000)
                d (edn/read-string (slurp (:diagnostic-file r)))]
            (is (= expected (:status r)))
            (if (= expected :failed)
              (do (is (= :unexpected-action (get-in r [:error :reason])))
                  (is (some #(or (:available-native-result %) (= :pending (:native-result-status %))) (:trace d))))
              (is (some #(= [false nil "λ"] (get-in % [:native-frame :native "extra"])) (:trace d))))
            (is (= :closed (get-in r [:cleanup :status])))
            (is (= 1 (count (turns/inputs provider cwd))))))))))

(deftest record-limit-fails-explicitly-and-preserves-available-root-without-retry
  (fixture/with-fixture [cwd {"managed" true "turn_cases" [{"mode" "gated"}]}]
    (let [request (support/opening :claude cwd) poll session/next-observation! calls (atom 0)]
      (.setExecutable (io/file (:binary request)) true)
      (with-redefs [live/live-enabled? (constantly true)
                    session/next-observation! (fn [turn wait-ms]
                                                (let [r (poll turn wait-ms)]
                                                  (swap! calls inc)
                                                  (assoc r :status :observed :native {:frame {:type :future :native {"toy" false}}})))]
        ;; The trace limit ends the run; a slow macOS runner took over 2 s to reach it.
        (let [r (common/exercise! request "Final managed answer" 10000)
              d (edn/read-string (slurp (:diagnostic-file r)))]
          (is (= :failed (:status r)))
          (is (= :trace-limit (get-in r [:error :reason])))
          (is (<= (count (:trace d)) 2050))
          (is (some #(or (:available-native-result %) (= :pending (:native-result-status %))) (:trace d)))
          (is (= :closed (get-in r [:cleanup :status])))
          (is (= 1 (count (turns/inputs :claude cwd)))))))))

(deftest native-side-overflow-remains-explicit-through-common-smoke-report
  (doseq [provider [:claude :codex]]
    (fixture/with-fixture [cwd {"managed" true "turn_cases" [{"mode" "side-flood"}]}]
      (let [request (support/opening provider cwd) poll session/next-observation! delayed? (atom false)]
        (.setExecutable (io/file (:binary request)) true)
        (with-redefs [live/live-enabled? (constantly true)
                      session/next-observation! (fn [turn wait-ms]
                                                 ;; Deterministic stopped native consumer before first diagnostic poll.
                                                 (when (compare-and-set! delayed? false true) (session/await-turn turn 3000))
                                                 (poll turn wait-ms))]
          (let [r (common/exercise! request "Final managed answer" 4000)
                d (edn/read-string (slurp (:diagnostic-file r)))]
            (is (= :failed (:status r)))
            (is (= :capacity (get-in r [:error :kind])))
            (is (= :turn-message-overflow (get-in r [:error :reason])))
            (is (= :closed (get-in r [:cleanup :status])))
            (is (= 64 (count (filter :observation (:trace d)))))
            (is (= 1 (count (turns/inputs provider cwd))))))))))
