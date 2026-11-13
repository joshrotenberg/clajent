(ns clajent.codex-turn-policy-test
  (:require [clojure.test :refer [deftest is]]
            [clajent.codex-connection-test :as peer]
            [clajent.codex-turn-test :as support]
            [clajent.codex-approval-test :as callbacks]
            [clajent.process-test :as fixture]
            [clajent.internal.codex-connection :as connection]
            [clajent.internal.codex-thread :as thread]
            [clajent.internal.codex-turn :as turn]
            [clajent.internal.process :as process]))
(def thread-id "019b1e96-6935-7a02-a61e-325504b0b832")
(def flags {"sandbox_approval" false "rules" true "mcp_elicitations" false})
(def granular {"granular" flags})
(def policies ["untrusted" "on-request" "never" granular
               {"granular" (assoc flags "request_permissions" false "skill_approval" true)}])
(def reviewers ["user" "auto_review" "guardian_subagent"])
(def invalid-policies [false :never "on-failure" {} {:granular flags} {"granular" {"rules" true}}
                       {"granular" (assoc flags "rules" nil)} {"granular" (assoc flags "rules" "false")}
                       {"granular" (assoc flags "extra" false)} {"granular" flags "extra" false}])
(deftest policy-domain-is-shared-and-nullability-stays-request-specific
  (doseq [policy policies]
    (is (= policy (get (thread/params {:approval-policy policy}) "approvalPolicy")))
    (is (= policy (get (turn/params thread-id "literal" {:approval-policy policy}) "approvalPolicy"))))
  (doseq [reviewer reviewers]
    (is (= reviewer (get (thread/params {:approvals-reviewer reviewer}) "approvalsReviewer")))
    (is (= reviewer (get (turn/params thread-id "literal" {:approvals-reviewer reviewer}) "approvalsReviewer"))))
  (doseq [[key native] [[:approval-policy "approvalPolicy"] [:approvals-reviewer "approvalsReviewer"]]]
    (is (not (contains? (turn/params thread-id "literal") native)))
    (is (contains? (turn/params thread-id "literal" {key nil}) native))
    (is (nil? (get (turn/params thread-id "literal" {key nil}) native)))
    (is (= {:kind :invalid-input :path [key] :reason :invalid-value}
           (support/cause #(thread/params {key nil})))))
  (is (not (contains? (get (turn/params thread-id "literal" {:approval-policy granular}) "approvalPolicy") "request_permissions"))))
(deftest invalid-thread-domain-and-turn-admission-retain-indexed-errors
  (with-redefs [connection/claim-messages! (fn [& _] (throw (AssertionError. "Must not claim")))
                connection/request! (fn [& _] (throw (AssertionError. "Must not write")))
                process/daemon! (fn [& _] (throw (AssertionError. "Must not launch")))]
    (doseq [[key values] [[:approval-policy invalid-policies]
                          [:approvals-reviewer [false :user "future" "" "USER"]]] value values]
      (let [expected {:kind :invalid-input :path [key] :reason :invalid-value}]
        (is (= expected (support/cause #(thread/params {key value}))))
        (is (= expected (support/cause #(turn/start! nil {:id thread-id} "literal" {key value}))))))
    (doseq [key [:approvalPolicy :approvalsReviewer "approvalPolicy" "approvalsReviewer"]]
      (is (= {:kind :invalid-input :path [key] :reason :unsupported-option}
             (support/cause #(turn/start! nil {:id thread-id} "literal" {key nil})))))))
(deftest real-wire-preserves-granular-flags-reviewer-spelling-and-reuse
  (peer/with-peer [conn cwd {}]
    (let [ref (support/create-experimental! conn cwd)
          opts [{:approval-policy granular :approvals-reviewer "guardian_subagent" :output-schema false :summary "none"}
                {:approval-policy "never" :approvals-reviewer "auto_review"}
                {:approval-policy nil :approvals-reviewer nil} :legacy]
          results (mapv (fn [options]
                          (deref (:result (if (= options :legacy) (turn/start! conn ref "literal")
                                             (turn/start! conn ref "literal" options))) 2000 ::stuck)) opts)
          wire (mapv #(get % "params") (filter #(= "turn/start" (get % "method")) (peer/seen cwd)))]
      (is (= [:completed :completed :completed :completed] (mapv :status results)))
      (is (= wire (mapv :start-params results)))
      (is (= granular (get (first wire) "approvalPolicy")))
      (is (= "guardian_subagent" (get (first wire) "approvalsReviewer")))
      (is (false? (get-in (first wire) ["approvalPolicy" "granular" "sandbox_approval"])))
      (is (not (contains? (get-in (first wire) ["approvalPolicy" "granular"]) "skill_approval")))
      (is (= "auto_review" (get (second wire) "approvalsReviewer")))
      (doseq [key ["approvalPolicy" "approvalsReviewer"]]
        (is (contains? (nth wire 2) key))
        (is (nil? (get (nth wire 2) key)))
        (is (not (contains? (last wire) key))))
      (is (= :ready (:phase (connection/snapshot conn)))))))
(deftest setting-intent-never-synthesizes-an-approval-response-and-terminal-expires-it
  (peer/with-peer [conn cwd {"turn_cases" [{"mode" "controlled" "approvals" [{"id" "chosen"} {"id" "expires"}]}]}]
    (let [ref (support/create! conn cwd)
          op (turn/start! conn ref "literal" {:approval-policy "never" :approvals-reviewer "auto_review"})]
      (is (= :started (:status (deref (:started op) 2000 ::stuck))))
      (callbacks/wait-approvals! op 2)
      (is (empty? (callbacks/replies cwd)))
      (is (= 2 (get-in (turn/snapshot op) [:approvals :pending-count])))
      (let [response (turn/respond-command-approval! conn op "chosen" "decline")]
        (is (= :written (:status (deref (:result response) 2000 ::stuck)))))
      (fixture/wait-file! cwd "approval-response-1")
      (is (= ["chosen"] (mapv #(get % "id") (callbacks/replies cwd))))
      (is (= {"decision" "decline"} (get (first (callbacks/replies cwd)) "result")))
      (is (= ::waiting (deref (:result op) 20 ::waiting)))
      (callbacks/finish! conn)
      (is (= :completed (:status (deref (:result op) 2000 ::stuck))))
      (is (= 0 (get-in (turn/snapshot op) [:approvals :pending-count])))
      (is (= :turn-not-active (:reason (support/cause #(turn/respond-command-approval! conn op "expires" "accept")))))
      ;; The approval still pending at settlement is declined with the typed decline.
      (fixture/wait-file! cwd "approval-response-2")
      (is (= [{"id" "chosen" "result" {"decision" "decline"}} {"id" "expires" "result" {"decision" "decline"}}]
             (callbacks/replies cwd))))))
