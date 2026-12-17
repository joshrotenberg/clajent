(ns clajent.common-control-live-harness-test
  (:require [clojure.test :refer [deftest is]]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clajent.session :as session]
            [clajent.common-control-live-support :as common]
            [clajent.live-support :as live]
            [clajent.session-test :as support]
            [clajent.session-turn-test :as turns]
            [clajent.session-control-test :as controls]
            [clajent.process-test :as fixture]))

(def settings {"managed" true "turn_cases" [{"mode" "controlled"} {"text" "EXACT_REUSE"}]
               "control_cases" [{"complete_after_ack" true}]})
(defn exercise [provider cwd timeout]
  (let [r (support/opening provider cwd)]
    (.setExecutable (io/file (:binary r)) true)
    (with-redefs [live/live-enabled? (constantly true)] (common/exercise! r "EXACT_REUSE" timeout))))

(deftest exact-gate-selection-and-input-validation-precede-launch
  (with-redefs [live/live-enabled? (constantly false)]
    (doseq [call [#(common/exercise! {} "x" 1) #(common/run-smoke! :codex)]]
      (is (= :live-tests-disabled (:kind (support/error call))))))
  (is (= :claude (common/selected-provider ["claude"])))
  (is (= :codex (common/selected-provider ["codex"])))
  (doseq [args [[] ["both"] ["claude" "codex"] ["codex" "codex"]]]
    (is (= :provider-selection (:reason (support/error #(common/selected-provider args))))))
  (with-redefs [live/live-enabled? (constantly true)
                session/open! (fn [& _] (throw (AssertionError. "No launch")))]
    (is (= :provider-selection (:reason (support/error #(common/run-smoke! :unknown)))))
    (doseq [[marker timeout] [[nil 1] [" " 1] ["x" 0] ["x" 90001] ["x" 1.0]]]
      (is (= :acceptance (:kind (support/error #(common/exercise! {:provider :codex} marker timeout)))))))
  (let [r (common/opening-request :codex "/tmp")]
    (is (= "user" (get-in r [:provider-options :approvals-reviewer])))
    (is (= "read-only" (get-in r [:provider-options :sandbox])))
    (is (= "never" (get-in r [:provider-options :approval-policy]))))
  (is (true? (get-in (common/opening-request :claude "/tmp") [:provider-options :include-partial-messages]))))

(deftest public-control-harness-retains-receipt-root-and-reuse-separately
  (doseq [provider [:claude :codex]]
    (fixture/with-fixture [cwd settings]
      (let [r (exercise provider cwd 2000) diagnostic (edn/read-string (slurp (:diagnostic-file r)))
            trace (:trace diagnostic)]
        (is (= :completed (:status r)) r)
        (is (= 2 (:start-attempts r)))
        (is (= 1 (:interrupt-attempts r)))
        (is (true? (:control-correlated? r)))
        (is (true? (:settlement-matched? r)))
        (is (true? (:reuse-matched? r)))
        (is (true? (:reuse-marker-ok? r)))
        (is (= (case provider :claude :failed :codex :interrupted) (:terminal-status r)))
        (is (= :closed (get-in r [:cleanup :status])))
        (is (false? (get-in r [:cleanup :connection :alive?])))
        (is (= 2 (count (turns/inputs provider cwd))))
        (is (= 1 (count (controls/controls provider cwd))))
        (is (= [:root :root] (mapv :stage (filter :common-result trace))))
        (is (some #(and (:receipt %) (:native-ack %) (:written %)) trace))
        (is (some #(= :active (:stage %)) trace))
        (is (= :closed (:stage (last trace))))
        (is (= :unknown (:effective-generation-model r)))))))

(deftest early-completion-rejection-ack-timeout-and-wrong-settlement-never-reuse
  (doseq [[provider overrides reason interrupts]
          [[:claude {"turn_cases" [{}]} :turn-already-finished 0]
           [:codex {"turn_cases" [{}]} :turn-already-finished 0]
           [:claude {"control_cases" [{"mode" "error"}]} :control-receipt 1]
           [:codex {"control_cases" [{"mode" "rpc-error"}]} :control-receipt 1]
           [:claude {"control_cases" [{"mode" "terminal-first"}]} :receipt-wait 1]
           [:codex {"control_cases" [{"mode" "terminal-first"}]} :receipt-wait 1]
           [:codex {"control_cases" [{"complete_after_ack" true "terminal_status" "completed"}]} :interrupt-terminal 1]
           [:claude {"controlled_terminal" {"subtype" "error_max_turns"}} :interrupt-terminal 1]]]
    (fixture/with-fixture [cwd (merge settings overrides)]
      (let [r (exercise provider cwd 300)]
        (is (= :failed (:status r)) r)
        (is (= reason (get-in r [:error :reason])))
        (is (= 1 (:start-attempts r)))
        (is (= interrupts (:interrupt-attempts r)))
        (is (= 1 (count (turns/inputs provider cwd))))
        (is (= :closed (get-in r [:cleanup :status])))
        (is (false? (get-in r [:cleanup :connection :alive?])))))))

(deftest marker-and-native-reuse-failure-do-not-create-a-third-start
  (doseq [[provider reuse] [[:claude {"text" "wrong"}] [:codex {"text" "wrong"}]
                            [:claude {"is_error" true "subtype" "error_during_execution"}]
                            [:codex {"status" "failed" "omit_final" true}]]]
    (fixture/with-fixture [cwd (assoc settings "turn_cases" [{"mode" "controlled"} reuse])]
      (let [r (exercise provider cwd 2000)]
        (is (= :failed (:status r)))
        (is (= :reuse (get-in r [:error :reason])))
        (is (= 2 (:start-attempts r)))
        (is (= 2 (count (turns/inputs provider cwd))))
        (is (= 1 (count (controls/controls provider cwd))))
        (is (= :closed (get-in r [:cleanup :status])))))))

(deftest unrelated-projected-identities-and-actions-cannot-pass
  (doseq [[provider stage] [[:claude :receipt] [:codex :receipt] [:claude :root] [:codex :root]]]
    (fixture/with-fixture [cwd settings]
      (let [await-control session/await-control await-turn session/await-turn
            foreign (fn [r] (assoc-in r [:identity :observed :id] "foreign-identity"))]
        (with-redefs [session/await-control (fn [& args]
                                             (let [r (apply await-control args)]
                                               (if (and (= :receipt stage) (= :acknowledged (:status r))) (foreign r) r)))
                      session/await-turn (fn [& args]
                                          (let [r (apply await-turn args)]
                                            (if (and (= :root stage) (#{:failed :interrupted} (:status r))) (foreign r) r)))]
          (let [r (exercise provider cwd 2000)]
            (is (= :failed (:status r)))
            (is (= (case stage :receipt :control-receipt :root :interrupt-terminal) (get-in r [:error :reason])))
            (is (= 1 (:start-attempts r)))
            (is (= 1 (:interrupt-attempts r)))
            (is (= :closed (get-in r [:cleanup :status]))))))))
  (doseq [[provider turn] [[:claude {"mode" "controlled" "permissions" [{"id" "toy"}]}]
                         [:codex {"mode" "controlled" "approvals" [{"id" "toy"}]}]]]
    (fixture/with-fixture [cwd (assoc settings "turn_cases" [turn])]
      (let [r (exercise provider cwd 2000)]
        (is (= :failed (:status r)))
        (is (= :unexpected-action (get-in r [:error :reason])))
        (is (= 1 (:start-attempts r)))
        ;; The request can arrive after the active snapshot/control admission.
        ;; Detection still fails acceptance and forbids reuse, without undoing a send.
        (is (<= 0 (:interrupt-attempts r) 1))
        (is (= :closed (get-in r [:cleanup :status])))))))

(deftest trace-overflow-retains-bounded-failure-and-closure-without-control
  (fixture/with-fixture [cwd settings]
    (let [poll session/next-observation! snapshot session/turn-snapshot]
      (with-redefs [session/next-observation! (fn [turn ms]
                                              (let [r (poll turn ms)]
                                                (assoc r :status :observed :native {:frame {:type :future :native {"toy" false}}})))
                    session/turn-snapshot (fn [turn] (assoc (snapshot turn) :text-preview ""))]
        ;; The trace limit ends the run; a slow macOS runner took over 2 s to reach it.
        (let [r (exercise :codex cwd 10000) d (edn/read-string (slurp (:diagnostic-file r)))]
          (is (= :failed (:status r)))
          (is (= :trace-limit (get-in r [:error :reason])))
          (is (= 1 (:start-attempts r)))
          (is (= 0 (:interrupt-attempts r)))
          (is (<= (count (:trace d)) 2050))
          (is (= :closed (get-in r [:cleanup :status])))
          (is (= :closed (:stage (last (:trace d))))))))))

(deftest curated-init-and-terminal-metadata-keep-native-scope-and-literal-values
  (let [report {:provider :claude :opening-facts {:connection {:connection-id "owner"}}
                :active-identity {:observed {:status :known :id "native-session"}}}
        valid {:observation {:connection-id "owner"}
               :native-frame {:native {"type" "system" "subtype" "init" "session_id" "native-session"
                                       "model" "reported-model" "permissionMode" "dontAsk" "secret" "omit"}}}
        terminal {:stage :root :common-result {:status :failed :identity {:local-turn-index 0}}
                  :native-result {:native {:terminal {"usage" nil "modelUsage" {} "total_cost_usd" 0 "secret" "omit"}}}}
        trace [(assoc-in valid [:observation :connection-id] "foreign")
               (assoc-in valid [:native-frame :native "session_id"] "foreign")
               (assoc-in valid [:native-frame :native "parent_tool_use_id"] "child")
               valid terminal]
        facts (common/reported-evidence report trace)]
    (is (= {"session_id" "native-session" "model" "reported-model" "permissionMode" "dontAsk"}
           (:reported-init facts)))
    (is (= [{:source :native-terminal :status :failed :identity {:local-turn-index 0}
             :metadata {"usage" nil "modelUsage" {} "total_cost_usd" 0}}] (:terminal-metadata facts)))
    (is (nil? (:reported-init (common/reported-evidence (assoc report :provider :codex) trace))))
    (is (nil? (:reported-init (common/reported-evidence (assoc report :active-identity {:observed {:status :unknown}}) trace))))
    (is (= {} (get-in (common/reported-evidence report [(assoc-in terminal [:native-result :native :terminal] {})])
                     [:terminal-metadata 0 :metadata])))))

(deftest claude-native-metadata-is-reported-without-setting-adoption-or-cost-summing
  (fixture/with-fixture [cwd (assoc settings
                                 "init_metadata" {"model" "fixture-haiku" "permissionMode" "dontAsk" "claude_code_version" "fixture-0"}
                                 "controlled_terminal" {"usage" {"input_tokens" 0} "total_cost_usd" 0}
                                 "turn_cases" [{"mode" "controlled"}
                                               {"text" "EXACT_REUSE" "result_metadata" {"usage" {"input_tokens" 2} "total_cost_usd" 0.25M}}])]
    (let [r (exercise :claude cwd 2000) evidence (:reported-evidence r)]
      (is (= :completed (:status r)))
      (is (= :managed-tool-and-request-evidence (:action-detection-scope r)))
      (is (= "fixture-haiku" (get-in evidence [:reported-init "model"])))
      (is (= "fixture-0" (get-in evidence [:reported-init "claude_code_version"])))
      (is (= [:failed :completed] (mapv :status (:terminal-metadata evidence))))
      (is (= [0 0.25M] (mapv #(get-in % [:metadata "total_cost_usd"]) (:terminal-metadata evidence))))
      (is (= [0 2] (mapv #(get-in % [:metadata "usage" "input_tokens"]) (:terminal-metadata evidence))))
      (is (= :unknown (:effective-generation-model r)))
      (is (= :unknown (:cost-usd r)))
      (is (= 2 (:start-attempts r)))
      (is (= :closed (get-in r [:cleanup :status]))))))
