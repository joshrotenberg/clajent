(ns clajent.codex-turn-lineage-test
  (:require [clojure.test :refer [deftest is]]
            [clojure.data.json :as json]
            [clajent.codex-connection-test :as peer]
            [clajent.codex-turn-test :as support]
            [clajent.process-test :as fixture]
            [clajent.internal.codex-connection :as connection]
            [clajent.internal.codex-turn :as turn]
            [clajent.internal.jsonl :as jsonl]
            [clajent.internal.process :as process]))
(def thread-id "019b1e96-6935-7a02-a61e-325504b0b832")
(def fields [[:parent-turn-id "parentTurnId"] [:root-turn-id "rootTurnId"]])
(defn turn-calls [cwd] (filter #(= "turn/start" (get % "method")) (peer/seen cwd)))
(deftest nullable-exact-text-domain-does-not-invent-identifiers-or-pairing
  (doseq [[key native] fields]
    (is (not (contains? (turn/params thread-id "literal") native)))
    (doseq [value [nil "" " not-a-uuid λ " "future/source\n$(literal)"]]
      (let [wire (turn/params thread-id "literal" {key value})]
        (is (contains? wire native))
        (is (= value (get wire native)))))))
(deftest absent-lineage-never-fabricates-attribution
  (let [wire (turn/params thread-id "literal" {:parent-turn-id "parent-only"})]
    (is (= "parent-only" (get wire "parentTurnId")))
    (is (not (contains? wire "rootTurnId"))))
  (let [wire (turn/params thread-id "literal" {:root-turn-id "root-only"})]
    (is (= "root-only" (get wire "rootTurnId")))
    (is (not (contains? wire "parentTurnId")))))
(deftest invalid-lineage-and-aliases-fail-before-admission
  (with-redefs [connection/claim-messages! (fn [& _] (throw (AssertionError. "Must not claim")))
                connection/request! (fn [& _] (throw (AssertionError. "Must not write")))
                process/daemon! (fn [& _] (throw (AssertionError. "Must not launch")))]
    (doseq [[key _] fields value [false true 7 :source [] {} "nul\u0000"]]
      (is (= {:kind :invalid-input :path [key] :reason :invalid-value}
             (support/cause #(turn/start! nil {:id thread-id} "literal" {key value})))))
    (doseq [key [:parentTurnId :rootTurnId "parentTurnId" "rootTurnId"
                "parent-turn-id" "root-turn-id"]]
      (is (= {:kind :invalid-input :path [key] :reason :unsupported-option}
             (support/cause #(turn/start! nil {:id thread-id} "literal" {key nil})))))))
(deftest actual-wire-keeps-requested-lineage-separate-from-root-identity
  (peer/with-peer [conn cwd {"turn_cases" [{"root_turn_id" "provider-root"}]}]
    (let [ref (support/create-experimental! conn cwd)
          opts [{:parent-turn-id "turn-99" :root-turn-id "other-turn"
                 :client-user-message-id "ui" :turn-trigger "user"
                 :environments [] :collaboration-mode {"mode" "default" "settings" {"model" "nested"}}
                 :additional-context {"source" {"kind" "untrusted" "value" "text"}}
                 :responsesapi-client-metadata {"source" "ui"}
                 :model nil :effort "low" :summary "none" :output-schema false :cwd "relative"
                 :service-tier "future" :service-tier-for-turn "default" :approval-policy "never"
                 :approvals-reviewer "user" :permissions nil :sandbox-policy {"type" "readOnly"}
                 :disabled-plugin-ids [] :runtime-workspace-roots []}
                {} {:parent-turn-id nil :root-turn-id nil}
                {:parent-turn-id "" :root-turn-id ""} :legacy]
          results (mapv (fn [options]
                          (deref (:result (if (= options :legacy) (turn/start! conn ref "literal")
                                             (turn/start! conn ref "literal" options))) 2000 ::stuck)) opts)
          wire (mapv #(get % "params") (turn-calls cwd))]
      (is (= (repeat 5 :completed) (map :status results)))
      (is (= wire (mapv :start-params results)))
      (is (= "turn-99" (get (first wire) "parentTurnId")))
      (is (= "other-turn" (get (first wire) "rootTurnId")))
      (is (every? #(= "provider-root" (get-in % [:native :terminal "rootTurnId"])) results))
      (is (not-any? #(or (contains? % :root-turn-id) (contains? % :parent-turn-id)) results))
      (is (= ["turn-1" "turn-2" "turn-3" "turn-4" "turn-5"] (mapv :turn-id results)))
      (is (every? #(= ref (:thread %)) results))
      (is (every? #(>= (get-in % [:native :unrelated-count]) 2) results))
      (doseq [[_ native] fields]
        (is (not (contains? (second wire) native)))
        (is (contains? (nth wire 2) native))
        (is (nil? (get (nth wire 2) native)))
        (is (= "" (get (nth wire 3) native)))
        (is (not (contains? (last wire) native))))
      (let [before (count (turn-calls cwd))]
        (is (= :invalid-input (:kind (support/cause #(turn/start! conn (assoc ref :connection-id "foreign") "literal"
                                                                              {:parent-turn-id (:id ref) :root-turn-id "user"})))))
        (is (= before (count (turn-calls cwd)))))
      (is (= :ready (:phase (connection/snapshot conn)))))))
(deftest oversized-lineage-releases-lease-and-permits-reuse
  (peer/with-peer [conn cwd {}]
    (let [ref (support/create! conn cwd)
          error (support/cause #(turn/start! conn ref "literal"
                                            {:root-turn-id (apply str (repeat jsonl/frame-limit-bytes "x"))}))]
      (is (= :write-too-large (:reason error)))
      (is (< (count (pr-str error)) 400))
      (is (nil? (:owner @(:consumer conn))))
      (is (= 0 (get-in (connection/snapshot conn) [:rpc :pending-count])))
      (is (empty? (turn-calls cwd)))
      (is (= :completed (:status (deref (:result (turn/start! conn ref "reuse" {:root-turn-id nil})) 2000 ::stuck)))))))
(deftest close-during-lineage-encoding-is-responsive-and-never-sends
  (peer/with-peer [conn cwd {}]
    (let [ref (support/create! conn cwd) entered (promise) release (promise) original json/write-str]
      (with-redefs [json/write-str (fn [value & args]
                                    (when (= "turn/start" (get value "method")) (deliver entered true) @release)
                                    (apply original value args))]
        (let [task (future (support/cause #(turn/start! conn ref "literal" {:parent-turn-id "literal" :root-turn-id nil})))]
          (try
            (is (= true (deref entered 1000 ::stuck)))
            (is (map? (deref (future (connection/snapshot conn)) 500 ::stuck)))
            (is (= true (deref (future (connection/close! conn)) 500 ::stuck)))
            (deliver release true)
            (let [error (deref task 2000 ::stuck) done (deref (:done conn) 4000 ::stuck)]
              (is (= :local-close (:reason error)))
              (is (= :closed (:phase done)))
              (is (nil? (:owner @(:consumer conn))))
              (is (= 0 (get-in (connection/snapshot conn) [:rpc :pending-count])))
              (is (empty? (turn-calls cwd)))
              (is (false? (fixture/fixture-alive? cwd))))
            (finally (deliver release true))))))))
