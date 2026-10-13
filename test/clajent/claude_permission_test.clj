(ns clajent.claude-permission-test
  (:require [clojure.test :refer :all]
            [clojure.java.io :as io]
            [clojure.data.json :as json]
            [clajent.claude-duplex-test :as peer]
            [clajent.claude-turn-test :as turns]
            [clajent.claude-control-test :as controls]
            [clajent.process-test :as fixture]
            [clajent.internal.claude-duplex :as duplex]
            [clajent.internal.claude-turn :as turn]
            [clajent.internal.claude-permission :as permission]
            [clajent.internal.owned-stdio :as stdio]))

(defn wait-permissions! [op n]
  (loop [i 0]
    (when (< (get-in (turn/snapshot op) [:permissions :observed-count]) n)
      (when (> i 400) (throw (ex-info "Permission gate not reached" (turn/snapshot op))))
      (Thread/sleep 5) (recur (inc i)))))
(defn responses [cwd] (filterv #(= "control_response" (get % "type")) (turns/seen cwd)))

(deftest pure-decision-mapping-preserves-original-input-without-coercion
  (let [input {"text" "λ\n$(literal)" "nested" {"kept" nil}}]
    (is (= {"behavior" "allow" "updatedInput" input}
           (permission/params {"input" input} {:behavior "allow"})))
    (is (= {"behavior" "allow" "updatedInput" {}}
           (permission/params {"input" nil} {:behavior "allow" :updated-input {}})))
    (is (= {"behavior" "deny" "message" ""} (permission/params {} {:behavior "deny" :message ""}))))
  (doseq [request [{} {"input" nil} {"input" []}]]
    (is (= :allow-input (:reason (peer/cause #(permission/params request {:behavior "allow"}))))))
  (doseq [decision [{:behavior :allow} {:behavior "allow" :updated-input nil}
                    {:behavior "allow" :updated-input {:keyword "bad"}}
                    {:behavior "allow" :message "unexpected"}
                    {:behavior "deny"} {:behavior "deny" :message nil}
                    {:behavior "deny" :message "x" :updated-input {}}
                    {:behavior "deny" :message "\u0000"} nil]]
    (is (= :invalid-input (:kind (peer/cause #(permission/params {"input" {}} decision)))))))

(deftest exact-observed-request-response-is-local-flush-only-and-once
  (peer/with-peer [conn cwd {"managed" true "turn_cases" [{"mode" "controlled" "permissions" [{} {}]}]} false]
    (let [op (controls/start! conn cwd)]
      (wait-permissions! op 2)
      (is (empty? (responses cwd)))
      (let [allow (turn/respond-permission! conn op "permission-1-0" {:behavior "allow"})
            deny (turn/respond-permission! conn op "permission-1-1" {:behavior "deny" :message "Caller denied λ"})]
        (is (= :written (:status (deref (:result allow) 2000 ::stuck))))
        (is (= :written (:status (deref (:result deny) 2000 ::stuck))))
        (fixture/wait-file! cwd "permission-response-2")
        (is (= {"type" "control_response" "response" {"request_id" "permission-1-0" "subtype" "success"
                "response" {"behavior" "allow" "updatedInput" {"literal" "λ\n$(literal)"}}}}
               (:native allow)))
        (is (= "Caller denied λ" (get-in deny [:native "response" "response" "message"])))
        (is (= ::waiting (deref (:result op) 30 ::waiting)))
        (is (= 2 (get-in (turn/snapshot op) [:permissions :admitted-count])))
        (is (= :permission-not-pending (:reason (peer/cause #(turn/respond-permission! conn op "permission-1-0" {:behavior "allow"})))))
        (is (= :permission-not-pending (:reason (peer/cause #(turn/respond-permission! conn op "unknown" {:behavior "deny" :message "no"})))))
        (is (= 2 (count (responses cwd)))))
      (controls/finish! cwd)
      (is (= :completed (:status (deref (:result op) 2000 ::stuck))))
      (is (true? (get-in (turn/snapshot op) [:permissions :closed?])))
      (is (= 0 (get-in (turn/snapshot op) [:permissions :pending-count]))))))

(deftest absent-null-child-foreign-and-pre-admission-requests-remain-distinct
  (peer/with-peer [conn cwd {"managed" true "turn_cases" [{"mode" "controlled"
                  "permissions" [{"omit_input" true} {"input" nil} {"child" true} {"foreign" true}]}]} true]
    ;; The peer's ready file proves writes, not reader arrival. This scenario
    ;; requires all four startup frames queued before native write admission.
    (loop [n 0]
      (when (< (.size (:messages conn)) 4)
        (when (> n 400) (throw (ex-info "Startup frames not queued" {})))
        (Thread/sleep 5) (recur (inc n))))
    (let [op (controls/start! conn cwd)]
      (wait-permissions! op 2)
      (doseq [id ["permission-1-0" "permission-1-1"]]
        (is (= :allow-input (:reason (peer/cause #(turn/respond-permission! conn op id {:behavior "allow"}))))))
      (doseq [id ["permission-1" "permission-1-2" "permission-1-3"]]
        (is (= :permission-not-pending (:reason (peer/cause #(turn/respond-permission! conn op id {:behavior "deny" :message "no"}))))))
      (let [a (turn/respond-permission! conn op "permission-1-0" {:behavior "deny" :message "input absent"})
            b (turn/respond-permission! conn op "permission-1-1" {:behavior "allow" :updated-input {"explicit" true}})]
        (is (= :written (:status (deref (:result a) 2000 ::stuck))))
        (is (= :written (:status (deref (:result b) 2000 ::stuck)))))
      (controls/finish! cwd)
      (is (= :completed (:status (deref (:result op) 2000 ::stuck))))
      (let [requests (filter #(= :control-request (:type %))
                             (loop [xs []] (if-let [x (turn/next-message! op 10)] (recur (conj xs x)) xs)))
            by-id (into {} (map (juxt :id :request) requests))]
        (is (not (contains? (get by-id "permission-1-0") "input")))
        (is (contains? (get by-id "permission-1-1") "input"))
        (is (nil? (get-in by-id ["permission-1-1" "input"])))))))

(deftest invalid-cross-connection-and-post-terminal-responses-never-send
  (peer/with-peer [conn cwd {"managed" true "turn_cases" [{"mode" "controlled" "permissions" [{}]}]} false]
    (let [op (controls/start! conn cwd)]
      (wait-permissions! op 1)
      (peer/with-peer [other other-cwd {} false]
        (is (= :wrong-connection (:reason (peer/cause #(turn/respond-permission! other op "permission-1-0" {:behavior "allow"}))))))
      (is (= :request-id (:reason (peer/cause #(turn/respond-permission! conn op nil {:behavior "allow"})))))
      (is (= :behavior (:reason (peer/cause #(turn/respond-permission! conn op "permission-1-0" {:behavior "unknown"})))))
      (is (= 1 (get-in (turn/snapshot op) [:permissions :pending-count])))
      (controls/finish! cwd)
      (is (= :completed (:status (deref (:result op) 2000 ::stuck))))
      (is (= :turn-not-active (:reason (peer/cause #(turn/respond-permission! conn op "permission-1-0" {:behavior "allow"})))))
      (is (empty? (responses cwd)))
      (let [next-op (controls/start! conn cwd)]
        (is (= :turn-not-active (:reason (peer/cause #(turn/respond-permission! conn op "permission-1-0" {:behavior "allow"})))))
        (is (= :permission-not-pending (:reason (peer/cause #(turn/respond-permission! conn next-op "permission-1-0" {:behavior "allow"})))))
        (controls/finish! cwd)
        (is (= :completed (:status (deref (:result next-op) 2000 ::stuck))))))))

(deftest duplicate-native-id-cannot-overwrite-original-or-be-answered-twice
  (peer/with-peer [conn cwd {"managed" true "turn_cases" [{"mode" "controlled" "permissions" [{"id" "same"} {"id" "same"}]}]} false]
    (let [op (controls/start! conn cwd)]
      (wait-permissions! op 1)
      (is (= :written (:status (deref (:result (turn/respond-permission! conn op "same" {:behavior "allow"})) 2000 ::stuck))))
      (fixture/wait-file! cwd "permission-response-1")
      (is (= :permission-not-pending (:reason (peer/cause #(turn/respond-permission! conn op "same" {:behavior "allow"})))))
      (controls/finish! cwd)
      (is (= :completed (:status (deref (:result op) 2000 ::stuck))))
      (is (= 1 (get-in (turn/snapshot op) [:permissions :observed-count])))
      (is (= 1 (count (responses cwd))))))
  (peer/with-peer [conn cwd {"managed" true "turn_cases" [{"mode" "controlled" "permissions" [{"id" "same"} {"id" "same" "input" {}}]}]} false]
    ;; This adversarial peer can fail before a poll observes :running. Wait for
    ;; session/result evidence directly rather than requiring a transient phase.
    (let [op (turn/start! conn "fixture turn")]
      (fixture/wait-file! cwd "controlled-ready")
      (is (= "synthetic-session" (:id (deref (:session op) 2000 ::stuck))))
      (let [result (deref (:result op) 3000 ::stuck)]
        (is (= :permission-id-reused (get-in result [:error :reason]))))
      (is (= :closed (:phase (deref (:done conn) 4000 ::stuck))))
      (is (empty? (responses cwd))))))

(deftest settlement-during-response-encoding-expires-without-resurrection
  (peer/with-peer [conn cwd {"managed" true "turn_cases" [{"mode" "controlled" "permissions" [{}]}]} false]
    (let [op (controls/start! conn cwd) entered (promise) release (promise) original json/write-str]
      (wait-permissions! op 1)
      (with-redefs [json/write-str (fn [value & args]
                                    (when (= "control_response" (get value "type")) (deliver entered true) @release)
                                    (apply original value args))]
        (let [task (future (peer/cause #(turn/respond-permission! conn op "permission-1-0" {:behavior "allow"})))]
          (try
            (is (= true (deref entered 1000 ::stuck)))
            (is (= 1 (get-in (turn/snapshot op) [:permissions :encoding-count])))
            (is (= :permission-not-pending (:reason (peer/cause #(turn/respond-permission! conn op "permission-1-0" {:behavior "allow"})))))
            (controls/finish! cwd)
            (is (= :completed (:status (deref (:result op) 2000 ::stuck))))
            (deliver release true)
            (is (= :turn-not-active (:reason (deref task 2000 ::stuck))))
            (is (= 0 (get-in (turn/snapshot op) [:permissions :pending-count])))
            (is (= 0 (get-in (turn/snapshot op) [:permissions :admitted-count])))
            (is (empty? (responses cwd)))
            (finally (deliver release true))))))))

(deftest rejected-oversized-response-keeps-request-pending-for-explicit-correction
  (peer/with-peer [conn cwd {"managed" true "turn_cases" [{"mode" "controlled" "permissions" [{}]}]} false]
    (let [op (controls/start! conn cwd)]
      (wait-permissions! op 1)
      (is (= :write-too-large (:reason (peer/cause #(turn/respond-permission! conn op "permission-1-0"
                   {:behavior "allow" :updated-input {"text" (apply str (repeat 1048576 "x"))}})))))
      (is (= 1 (get-in (turn/snapshot op) [:permissions :pending-count])))
      (is (empty? (responses cwd)))
      (is (= :written (:status (deref (:result (turn/respond-permission! conn op "permission-1-0" {:behavior "deny" :message "corrected"})) 2000 ::stuck))))
      (controls/finish! cwd)
      (is (= :completed (:status (deref (:result op) 2000 ::stuck)))))))

(deftest close-during-encoding-expires-ids-and-eof-resolves-admitted-write
  (peer/with-peer [conn cwd {"managed" true "turn_cases" [{"mode" "controlled" "permissions" [{}]}]} false]
    (let [op (controls/start! conn cwd) entered (promise) release (promise) original json/write-str]
      (wait-permissions! op 1)
      (with-redefs [json/write-str (fn [value & args]
                                    (when (= "control_response" (get value "type")) (deliver entered true) @release)
                                    (apply original value args))]
        (let [task (future (peer/cause #(turn/respond-permission! conn op "permission-1-0" {:behavior "allow"})))]
          (try
            (is (= true (deref entered 1000 ::stuck)))
            (is (= true (deref (future (duplex/close! conn)) 500 ::stuck)))
            (is (true? (get-in (turn/snapshot op) [:permissions :closed?])))
            (deliver release true)
            (is (= :local-close (:reason (deref task 2000 ::stuck))))
            (is (= :closed (:status (deref (:result op) 2000 ::stuck))))
            (is (empty? (responses cwd)))
            (finally (deliver release true)))))))
  (peer/with-peer [conn cwd {"managed" true "permission_eof" true "turn_cases" [{"mode" "controlled" "permissions" [{}]}]} false]
    (let [op (controls/start! conn cwd)]
      (wait-permissions! op 1)
      (let [response (turn/respond-permission! conn op "permission-1-0" {:behavior "deny" :message "no"})]
        (is (#{:written :closed} (:status (deref (:result response) 2000 ::stuck))))
        (is (= :closed (:status (deref (:result op) 2000 ::stuck))))
        (is (= :closed (:phase (deref (:done conn) 4000 ::stuck))))
        (is (true? (get-in (turn/snapshot op) [:permissions :closed?])))))))

(deftest permission-tracking-stays-bounded-even-when-side-messages-are-drained
  (peer/with-peer [conn cwd {"managed" true "turn_cases" [{"mode" "controlled" "permissions" (vec (repeat 70 {}))}]} false]
    (let [op (controls/start! conn cwd) deadline (+ (System/nanoTime) 4000000000)]
      (loop []
        (when-not (realized? (:result op))
          (when (> (System/nanoTime) deadline) (throw (ex-info "Permission capacity gate not reached" {})))
          (turn/next-message! op 10)
          (recur)))
      (let [result @(:result op)]
        (is (= :failed (:status result)))
        (is (= :permission-overflow (get-in result [:error :reason])))
        (is (= 64 (get-in (turn/snapshot op) [:permissions :observed-count])))
        (is (= 0 (get-in (turn/snapshot op) [:permissions :pending-count])))
        (is (true? (get-in (turn/snapshot op) [:permissions :closed?])))
        (is (= :closed (:phase (deref (:done conn) 4000 ::stuck))))
        (is (empty? (responses cwd)))
        (is (false? (fixture/fixture-alive? cwd)))))))


(deftest queue-rejection-restores-the-id-without-counting-admission
  (peer/with-peer [conn cwd {"managed" true "turn_cases" [{"mode" "controlled" "permissions" [{}]}]} false]
    (let [op (controls/start! conn cwd)]
      (wait-permissions! op 1)
      (stdio/send! conn {"type" "fixture" "action" "pause"} nil)
      (fixture/wait-file! cwd "paused")
      (stdio/send! conn {"type" "fixture" "text" (apply str (repeat 1000000 "x"))} nil)
      (peer/wait-writer! conn)
      (dotimes [_ 64] (stdio/send! conn {"type" "fixture"} nil))
      (is (= :write-overflow (:reason (peer/cause #(turn/respond-permission! conn op "permission-1-0" {:behavior "allow"})))))
      (is (= 1 (get-in (turn/snapshot op) [:permissions :pending-count])))
      (is (= 0 (get-in (turn/snapshot op) [:permissions :admitted-count])))
      (is (empty? (responses cwd)))
      (duplex/close! conn)
      (is (= :closed (:status (deref (:result op) 2000 ::stuck)))))))
