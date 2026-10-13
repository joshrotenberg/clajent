(ns clajent.codex-approval-test
  (:require [clojure.test :refer :all]
            [clojure.java.io :as io]
            [clojure.data.json :as json]
            [clajent.codex-connection-test :as peer]
            [clajent.codex-turn-test :as turns]
            [clajent.process-test :as fixture]
            [clajent.internal.codex-connection :as connection]
            [clajent.internal.codex-turn :as turn]
            [clajent.internal.codex-approval :as approval]
            [clajent.internal.owned-stdio :as stdio]))

(defn start! [conn cwd]
  (let [ref (turns/create! conn cwd) op (turn/start! conn ref "fixture turn")]
    (is (= :started (:status (deref (:started op) 2000 ::stuck))))
    op))
(defn wait-approvals! [op n]
  (loop [i 0]
    (when (< (get-in (turn/snapshot op) [:approvals :observed-count]) n)
      (when (> i 400) (throw (ex-info "Approval gate not reached" (turn/snapshot op))))
      (Thread/sleep 5) (recur (inc i)))))
(defn finish! [conn]
  (is (= :ok (:status (deref (:reply (connection/request! conn "fixture/complete" {})) 2000 ::stuck)))))
(defn replies [cwd] (filterv #(not (contains? % "method")) (peer/seen cwd)))

(deftest simple-native-decisions-are-typed-and-no-policy-object-escape
  (doseq [decision ["accept" "acceptForSession" "decline" "cancel"]]
    (is (= {"decision" decision} (approval/params decision))))
  (doseq [decision [:accept "reject" "" nil {} {"acceptWithExecpolicyAmendment" {"execpolicy_amendment" ["python"]}}]]
    (is (= :decision (:reason (turns/cause #(approval/params decision)))))))

(deftest exact-numeric-and-string-ids-stay-distinct-from-client-rpc-and-item-ids
  (peer/with-peer [conn cwd {"turn_cases" [{"mode" "controlled" "approvals" [{"id" 0} {"id" "0"} {"id" 3} {"id" "3" "params" {"kind" "writeStdin"}}]}]}]
    (let [op (start! conn cwd)]
      (wait-approvals! op 4)
      (is (empty? (replies cwd)))
      (let [pending (connection/request! conn "pending" {})]
        (is (= 3 (:id pending)))
        (doseq [[rid decision] [[0 "accept"] ["0" "acceptForSession"] [3 "decline"] ["3" "cancel"]]]
          (let [reply (turn/respond-command-approval! conn op rid decision)]
            (is (= :written (:status (deref (:result reply) 2000 ::stuck))))
            (is (= {"id" rid "result" {"decision" decision}} (:native reply)))
            (is (= "turn-1" (:turn-id reply)))))
        (fixture/wait-file! cwd "approval-response-4")
        (is (= [0 "0" 3 "3"] (mapv #(get % "id") (replies cwd))))
        (is (= ::waiting (deref (:reply pending) 20 ::waiting)))
        (is (= ::waiting (deref (:result op) 20 ::waiting)))
        (is (= 4 (get-in (turn/snapshot op) [:approvals :admitted-count])))
        (is (= :approval-not-pending (:reason (turns/cause #(turn/respond-command-approval! conn op "callback-id" "decline")))))
        (is (= :approval-not-pending (:reason (turns/cause #(turn/respond-command-approval! conn op 0 "decline")))))
        (is (= :request-id (:reason (turns/cause #(turn/respond-command-approval! conn op 3.0 "decline")))))
        (finish! conn)
        (is (= :completed (:status (deref (:result op) 2000 ::stuck))))
        (is (true? (get-in (turn/snapshot op) [:approvals :closed?])))
        (is (= 0 (get-in (turn/snapshot op) [:approvals :pending-count])))))))

(deftest foreign-thread-turn-and-other-methods-cannot-be-approved-by-this-api
  (peer/with-peer [conn cwd {"turn_cases" [{"mode" "controlled" "approvals" [{"id" "owned"}
      {"id" "foreign-thread" "params" {"threadId" "019b1e96-6935-7a02-a61e-325504b0b833"}}
      {"id" "foreign-turn" "params" {"turnId" "wrong-turn"}}
      {"id" "other-kind" "method" "item/fileChange/requestApproval"}]}]}]
    (let [op (start! conn cwd)]
      (wait-approvals! op 1)
      (doseq [rid ["foreign-thread" "foreign-turn" "other-kind" "unknown"]]
        (is (= :approval-not-pending (:reason (turns/cause #(turn/respond-command-approval! conn op rid "decline"))))))
      (is (= :decision (:reason (turns/cause #(turn/respond-command-approval! conn op "owned" :decline)))))
      (is (= 1 (get-in (turn/snapshot op) [:approvals :pending-count])))
      (peer/with-peer [other other-cwd {}]
        (is (= :wrong-connection (:reason (turns/cause #(turn/respond-command-approval! other op "owned" "decline"))))))
      (is (empty? (replies cwd)))
      (finish! conn)
      (is (= :completed (:status (deref (:result op) 2000 ::stuck))))
      (is (= :turn-not-active (:reason (turns/cause #(turn/respond-command-approval! conn op "owned" "decline")))))
      (let [next-op (turn/start! conn (:thread op) "next")]
        (is (= :started (:status (deref (:started next-op) 2000 ::stuck))))
        (is (= :turn-not-active (:reason (turns/cause #(turn/respond-command-approval! conn op "owned" "decline")))))
        (finish! conn)
        (is (= :completed (:status (deref (:result next-op) 2000 ::stuck))))))))

(deftest duplicate-changed-and-malformed-approval-requests-have-explicit-outcomes
  (peer/with-peer [conn cwd {"turn_cases" [{"mode" "controlled" "approvals" [{"id" "same"} {"id" "same"}]}]}]
    (let [op (start! conn cwd)]
      (wait-approvals! op 1)
      (let [reply (turn/respond-command-approval! conn op "same" "decline")]
        (is (= :written (:status (deref (:result reply) 2000 ::stuck)))))
      (fixture/wait-file! cwd "approval-response-1")
      (is (= :approval-not-pending (:reason (turns/cause #(turn/respond-command-approval! conn op "same" "decline")))))
      (finish! conn)
      (is (= :completed (:status (deref (:result op) 2000 ::stuck))))
      (is (= 1 (get-in (turn/snapshot op) [:approvals :observed-count])))
      (is (= 1 (count (replies cwd))))))
  (doseq [[requests reason] [[[ {"id" "same"} {"id" "same" "params" {"approvalId" "changed"}}] :approval-id-reused]
                            [[{"omit_item" true}] :invalid-command-approval]
                            [[{"params" {"startedAtMs" 1.5}}] :invalid-command-approval]]]
    (peer/with-peer [conn cwd {"turn_cases" [{"mode" "controlled" "approvals" requests}]}]
      (let [op (start! conn cwd) result (deref (:result op) 3000 ::stuck)]
        (is (= :failed (:status result)))
        (is (= reason (get-in result [:error :reason])))
        (is (= :closed (:phase (deref (:done conn) 4000 ::stuck))))
        (is (empty? (replies cwd)))))))

(deftest terminal-and-close-during-response-encoding-expire-without-resurrection
  (doseq [stop [:terminal :close]]
    (peer/with-peer [conn cwd {"turn_cases" [{"mode" "controlled" "approvals" [{"id" "owned"}]}]}]
      (let [op (start! conn cwd) entered (promise) release (promise) original json/write-str]
        (wait-approvals! op 1)
        (with-redefs [json/write-str (fn [value & args]
                                      (when (and (not (contains? value "method")) (contains? value "result"))
                                        (deliver entered true) @release)
                                      (apply original value args))]
          (let [task (future (turns/cause #(turn/respond-command-approval! conn op "owned" "accept")))]
            (try
              (is (= true (deref entered 1000 ::stuck)))
              (is (= 1 (get-in (turn/snapshot op) [:approvals :encoding-count])))
              (is (= :approval-not-pending (:reason (turns/cause #(turn/respond-command-approval! conn op "owned" "decline")))))
              (if (= stop :terminal) (finish! conn)
                  (is (= true (deref (future (connection/close! conn)) 500 ::stuck))))
              (is (= (if (= stop :terminal) :completed :closed) (:status (deref (:result op) 2000 ::stuck))))
              (deliver release true)
              (is (= (if (= stop :terminal) :turn-not-active :local-close) (:reason (deref task 2000 ::stuck))))
              (is (= 0 (get-in (turn/snapshot op) [:approvals :admitted-count])))
              (is (= 0 (get-in (turn/snapshot op) [:approvals :pending-count])))
              (is (empty? (replies cwd)))
              (finally (deliver release true)))))))))

(deftest capacity-is-bounded-while-side-messages-drain-and-eof-is-transport-closure
  (peer/with-peer [conn cwd {"turn_cases" [{"mode" "controlled" "approvals" (vec (repeat 70 {}))}]}]
    (let [op (start! conn cwd) deadline (+ (System/nanoTime) 4000000000)]
      (loop []
        (when-not (realized? (:result op))
          (when (> (System/nanoTime) deadline) (throw (ex-info "Approval limit gate not reached" {})))
          (turn/next-message! op 10) (recur)))
      (is (= :approval-overflow (get-in @(:result op) [:error :reason])))
      (is (= 64 (get-in (turn/snapshot op) [:approvals :observed-count])))
      (is (= :closed (:phase (deref (:done conn) 4000 ::stuck))))
      (is (empty? (replies cwd)))))
  (peer/with-peer [conn cwd {"approval_eof" true "turn_cases" [{"mode" "controlled" "approvals" [{"id" -7}]}]}]
    (let [op (start! conn cwd)]
      (wait-approvals! op 1)
      (let [reply (turn/respond-command-approval! conn op -7 "decline")]
        (is (#{:written :closed} (:status (deref (:result reply) 2000 ::stuck))))
        (is (= :closed (:status (deref (:result op) 2000 ::stuck))))
        (is (= :eof (get-in @(:result op) [:error :reason])))
        (is (= :closed (:phase (deref (:done conn) 4000 ::stuck))))
        (is (true? (get-in (turn/snapshot op) [:approvals :closed?])))))))

(deftest rejected-full-write-queue-restores-the-request-with-zero-admission
  (peer/with-peer [conn cwd {"turn_cases" [{"mode" "controlled" "approvals" [{"id" "owned"}]}]}]
    (let [op (start! conn cwd)]
      (wait-approvals! op 1)
      (connection/request! conn "pause-reading" {})
      (fixture/wait-file! cwd "paused")
      (stdio/send! conn {"method" "echo" "params" (apply str (repeat 1000000 "x"))} nil)
      (peer/wait-state! conn #(= 1 (:attempted-write-count %)))
      (dotimes [_ 64] (connection/notify! conn "queued-note" {}))
      (is (= :write-overflow (:reason (turns/cause #(turn/respond-command-approval! conn op "owned" "accept")))))
      (is (= 1 (get-in (turn/snapshot op) [:approvals :pending-count])))
      (is (= 0 (get-in (turn/snapshot op) [:approvals :admitted-count])))
      (is (empty? (replies cwd)))
      (connection/close! conn)
      (is (= :closed (:status (deref (:result op) 2000 ::stuck)))))))
