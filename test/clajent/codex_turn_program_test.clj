(ns clajent.codex-turn-program-test
  (:require [clojure.test :refer [deftest is]]
            [clojure.data.json :as json]
            [clajent.codex-connection-test :as peer]
            [clajent.codex-turn-test :as support]
            [clajent.process-test :as fixture]
            [clajent.internal.codex-connection :as connection]
            [clajent.internal.codex-turn :as turn]
            [clajent.internal.codex-thread :as thread]
            [clajent.internal.jsonl :as jsonl]
            [clajent.internal.process :as process]))
(def thread-id "019b1e96-6935-7a02-a61e-325504b0b832")
(def context "daybreakBlue")
(def invalid-contexts [false true "" "future" "daybreak_blue" "DaybreakBlue" :standard 7 [] {} "standard\u0000"])
(defn create! [conn _cwd]
  (connection/initialize! conn (assoc peer/client "capabilities" {"experimentalApi" true}) 2000)
  (:thread (deref (:result (thread/start! conn {})) 2000 ::stuck)))
(defn turn-calls [cwd] (filter #(= "turn/start" (get % "method")) (peer/seen cwd)))
(deftest exact-nullable-program-domain-and-presence
  (is (not (contains? (turn/params thread-id "literal") "cyberAccessProgram")))
  (doseq [value [nil "standard" "daybreakBlue" "daybreakRed"]]
    (let [wire (turn/params thread-id "literal" {:cyber-access-program value})]
      (is (contains? wire "cyberAccessProgram"))
      (is (= value (get wire "cyberAccessProgram")))
      (is (= [{"type" "text" "text" "literal"}] (get wire "input"))))))
(deftest malformed-program-and-aliases-reject-before-admission
  (with-redefs [connection/claim-messages! (fn [& _] (throw (AssertionError. "Must not claim")))
                connection/request! (fn [& _] (throw (AssertionError. "Must not write")))
                process/daemon! (fn [& _] (throw (AssertionError. "Must not launch")))]
    (doseq [value invalid-contexts]
      (is (= {:kind :invalid-input :path [:cyber-access-program] :reason :invalid-value}
             (support/cause #(turn/start! nil {:id thread-id} "literal" {:cyber-access-program value})))))
    (doseq [key [:cyberAccessProgram "cyberAccessProgram" "cyber-access-program"]]
      (is (= {:kind :invalid-input :path [key] :reason :unsupported-option}
             (support/cause #(turn/start! nil {:id thread-id} "literal" {key nil})))))))
(deftest alternate-tool-output-never-enters-the-text-operation
  (with-redefs [connection/claim-messages! (fn [& _] (throw (AssertionError. "Must not claim")))
                connection/request! (fn [& _] (throw (AssertionError. "Must not write")))
                process/daemon! (fn [& _] (throw (AssertionError. "Must not launch")))]
    (doseq [key [:tool-output :toolOutput "toolOutput"] value [nil {"name" "external" "output" "text"}]]
      (is (= {:kind :invalid-input :path [key] :reason :unsupported-option}
             (support/cause #(turn/start! nil {:id thread-id} "literal" {key value})))))))
(deftest actual-wire-retains-program-separate-from-root-prompt-and-reuses
  (peer/with-peer [conn cwd {}]
    (let [ref (create! conn cwd)
          opts [{:cyber-access-program context :additional-context {"source" {"kind" "untrusted" "value" "text"}}
                 :responsesapi-client-metadata {"source" "ui"} :environments []
                 :collaboration-mode {"mode" "default" "settings" {"model" "nested"}}
                 :personality "none" :multi-agent-mode "explicitRequestOnly"
                 :parent-turn-id nil :root-turn-id nil :client-user-message-id "ui" :turn-trigger "user"
                 :output-schema false :model nil :effort "low" :summary "none" :cwd "relative"
                 :service-tier "future" :service-tier-for-turn "default" :approval-policy "never"
                 :approvals-reviewer "user" :permissions nil :sandbox-policy {"type" "readOnly"}
                 :disabled-plugin-ids [] :runtime-workspace-roots []}
                {} {:cyber-access-program "daybreakRed"} {:cyber-access-program nil} :legacy]
          results (mapv (fn [options]
                          (deref (:result (if (= options :legacy) (turn/start! conn ref "literal")
                                             (turn/start! conn ref "literal" options))) 2000 ::stuck)) opts)
          wire (mapv #(get % "params") (turn-calls cwd))]
      (is (= (repeat 5 :completed) (map :status results)))
      (is (= wire (mapv :start-params results)))
      (is (= context (get (first wire) "cyberAccessProgram")))
      (is (every? #(= [{"type" "text" "text" "literal"}] (get % "input")) wire))
      (is (false? (get (first wire) "outputSchema")))
      (is (not (contains? (second wire) "cyberAccessProgram")))
      (is (= "daybreakRed" (get (nth wire 2) "cyberAccessProgram")))
      (is (= {"type" "readOnly"} (get (first wire) "sandboxPolicy")))
      (is (= "never" (get (first wire) "approvalPolicy")))
      (is (true? (:experimental-api? @(:state conn))))
      (is (true? (get-in (first (peer/seen cwd)) ["params" "capabilities" "experimentalApi"])))
      (is (contains? (nth wire 3) "cyberAccessProgram"))
      (is (nil? (get (nth wire 3) "cyberAccessProgram")))
      (is (not (contains? (last wire) "cyberAccessProgram")))
      ;; The fixture's plain answer does not prove native program effectiveness.
      (is (every? #(= "Final fixture answer" (:text %)) results))
      (is (= :ready (:phase (connection/snapshot conn)))))))
(deftest oversized-combined-frame-releases-lease-and-permits-reuse
  (peer/with-peer [conn cwd {}]
    (let [ref (create! conn cwd)
          error (support/cause #(turn/start! conn ref "literal"
                                            {:cyber-access-program "standard"
                                             :output-schema {"description" (apply str (repeat jsonl/frame-limit-bytes "x"))}}))]
      (is (= :write-too-large (:reason error)))
      (is (< (count (pr-str error)) 400))
      (is (nil? (:owner @(:consumer conn))))
      (is (= 0 (get-in (connection/snapshot conn) [:rpc :pending-count])))
      (is (empty? (turn-calls cwd)))
      (is (= :completed (:status (deref (:result (turn/start! conn ref "reuse" {:cyber-access-program "standard"})) 2000 ::stuck)))))))
(deftest close-during-program-encoding-is-responsive-and-never-sends
  (peer/with-peer [conn cwd {}]
    (let [ref (create! conn cwd) entered (promise) release (promise) original json/write-str]
      (with-redefs [json/write-str (fn [value & args]
                                    (when (= "turn/start" (get value "method")) (deliver entered true) @release)
                                    (apply original value args))]
        (let [task (future (support/cause #(turn/start! conn ref "literal" {:cyber-access-program context})))]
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
