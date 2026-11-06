(ns clajent.codex-turn-experimental-test
  (:require [clojure.test :refer [deftest is]]
            [clojure.data.json :as json]
            [clajent.codex-connection-test :as peer]
            [clajent.codex-turn-test :as support]
            [clajent.process-test :as fixture]
            [clajent.internal.codex-connection :as connection]
            [clajent.internal.codex-thread :as thread]
            [clajent.internal.codex-turn :as turn]
            [clajent.internal.codex-experimental :as experimental]
            [clajent.internal.process :as process]))
(def thread-id "019b1e96-6935-7a02-a61e-325504b0b832")
(def granular {"granular" {"sandbox_approval" false "rules" false "mcp_elicitations" false}})
(def cases
  [[:responsesapi-client-metadata {} "turn/start.responsesapiClientMetadata"]
   [:additional-context {} "turn/start.additionalContext"]
   [:environments [] "turn/start.environments"]
   [:runtime-workspace-roots [] "turn/start.runtimeWorkspaceRoots"]
   [:approval-policy granular "askForApproval.granular"]
   [:permissions "" "turn/start.permissions"]
   [:collaboration-mode {"mode" "default" "settings" {"model" ""}} "turn/start.collaborationMode"]
   [:multi-agent-mode {"custom" ""} "turn/start.multiAgentMode"]
   [:cyber-access-program "standard" "turn/start.cyberAccessProgram"]])
(defn turn-calls [cwd] (filter #(= "turn/start" (get % "method")) (peer/seen cwd)))
(defn expected [key feature]
  {:kind :invalid-input :transport :codex-app-server :reason :experimental-api-required
   :path [key] :feature feature})
(deftest native-option-presence-nesting-and-declaration-order
  (doseq [[key value feature] cases]
    (is (= {:path [key] :feature feature}
           (experimental/turn-feature (turn/params thread-id "literal" {key value}))))
    (is (nil? (experimental/turn-feature (turn/params thread-id "literal" {key nil})))))
  (is (= {:path [:responsesapi-client-metadata] :feature "turn/start.responsesapiClientMetadata"}
         (experimental/turn-feature (turn/params thread-id "literal"
                                               {:permissions "profile" :approval-policy granular
                                                :responsesapi-client-metadata {}}))))
  (is (= {:path [:approval-policy] :feature "askForApproval.granular"}
         (experimental/turn-feature (turn/params thread-id "literal" {:permissions "profile" :approval-policy granular}))))
  (is (nil? (experimental/turn-feature
             (turn/params thread-id "literal" {:approval-policy "never" :disabled-plugin-ids []
                                                :personality "friendly" :output-schema
                                                {"permissions" "literal" "additionalContext" {} "cyberAccessProgram" "daybreakRed"}}))))
  (is (nil? (experimental/turn-feature (turn/params thread-id "literal")))))
(deftest absent-null-or-false-opt-in-rejects-before-lease-rpc-worker-and-keeps-peer
  (doseq [caps [nil {} {"experimentalApi" false}]]
    (peer/with-peer [conn cwd {}]
      (connection/initialize! conn (assoc peer/client "capabilities" caps) 2000)
      (fixture/wait-ready! cwd)
      (let [ref (:thread (deref (:result (thread/start! conn {})) 2000 ::stuck))
            before (peer/seen cwd) next-id (get-in (connection/snapshot conn) [:rpc :next-id])]
        (with-redefs [connection/claim-messages! (fn [& _] (throw (AssertionError. "Must not claim")))
                      connection/request! (fn [& _] (throw (AssertionError. "Must not register/write")))
                      process/daemon! (fn [& _] (throw (AssertionError. "Must not launch")))]
          (doseq [[key value feature] cases]
            (is (= (expected key feature) (support/cause #(turn/start! conn ref "literal" {key value}))))))
        (is (= before (peer/seen cwd)))
        (is (= next-id (get-in (connection/snapshot conn) [:rpc :next-id])))
        (is (= 0 (get-in (connection/snapshot conn) [:rpc :pending-count])))
        (is (nil? (:owner @(:consumer conn))))
        (is (false? (:experimental-api? @(:state conn))))
        (is (= :ready (:phase (connection/snapshot conn))))
        (is (true? (fixture/fixture-alive? cwd)))
        (is (= :completed (:status (deref (:result (turn/start! conn ref "stable reuse")) 2000 ::stuck))))))))
(deftest stable-legacy-and-null-settings-do-not-require-capability
  (peer/with-peer [conn cwd {}]
    (let [ref (support/create! conn cwd)
          nulls (into {} (map (fn [[key _ _]] [key nil]) cases))
          opts [:legacy {} nulls {:output-schema {"additionalContext" {} "permissions" "literal"}
                                  :disabled-plugin-ids [] :personality "pragmatic" :approval-policy "never"}]
          results (mapv (fn [options]
                          (deref (:result (if (= options :legacy) (turn/start! conn ref "literal")
                                             (turn/start! conn ref "literal" options))) 2000 ::stuck)) opts)]
      (is (= (repeat 4 :completed) (map :status results)))
      (is (= (map #(get % "params") (turn-calls cwd)) (map :start-params results)))
      (is (false? (:experimental-api? @(:state conn))))
      (is (= 1 (count (filter #(= "initialize" (get % "method")) (peer/seen cwd))))))))
(deftest explicit-opt-in-admits-all-empty-present-feature-values
  (peer/with-peer [conn cwd {}]
    (let [ref (support/create-experimental! conn cwd)
          results (mapv (fn [[key value _]]
                          (deref (:result (turn/start! conn ref "literal" {key value})) 2000 ::stuck)) cases)]
      (is (= (repeat 9 :completed) (map :status results)))
      (is (= (map #(get % "params") (turn-calls cwd)) (map :start-params results)))
      (is (true? (:experimental-api? @(:state conn))))
      (is (true? (get-in (first (peer/seen cwd)) ["params" "capabilities" "experimentalApi"]))))))
(deftest capability-recheck-during-encoding-abandons-rpc-and-releases-lease
  (peer/with-peer [conn cwd {}]
    (let [ref (support/create-experimental! conn cwd) entered (promise) release (promise) original json/write-str]
      (with-redefs [json/write-str (fn [value & args]
                                    (when (= "turn/start" (get value "method")) (deliver entered true) @release)
                                    (apply original value args))]
        (let [task (future (support/cause #(turn/start! conn ref "literal" {:additional-context {}})))]
          (try
            (is (= true (deref entered 1000 ::stuck)))
            (is (map? (deref (future (connection/snapshot conn)) 500 ::stuck)))
            ;; Synthetic race only; normal initialize does not expose capability mutation.
            (swap! (:state conn) assoc :experimental-api? false)
            (deliver release true)
            (is (= (expected :additional-context "turn/start.additionalContext") (deref task 2000 ::stuck)))
            (is (empty? (turn-calls cwd)))
            (is (nil? (:owner @(:consumer conn))))
            (is (= 0 (get-in (connection/snapshot conn) [:rpc :pending-count])))
            (is (= :ready (:phase (connection/snapshot conn))))
            (is (true? (fixture/fixture-alive? cwd)))
            (finally (deliver release true)))))
      (is (= :completed (:status (deref (:result (turn/start! conn ref "stable reuse")) 2000 ::stuck)))))))
(deftest closed-opted-in-peer-rejects-before-new-admission
  (peer/with-peer [conn cwd {}]
    (let [ref (support/create-experimental! conn cwd)]
      (connection/close! conn)
      (is (= :closed (:phase (deref (:done conn) 4000 ::stuck))))
      (with-redefs [connection/claim-messages! (fn [& _] (throw (AssertionError. "Must not claim")))
                    connection/request! (fn [& _] (throw (AssertionError. "Must not write")))
                    process/daemon! (fn [& _] (throw (AssertionError. "Must not launch")))]
        (is (= :connection-not-ready (:reason (support/cause #(turn/start! conn ref "literal" {:permissions "profile"}))))))
      (is (empty? (turn-calls cwd)))
      (is (false? (fixture/fixture-alive? cwd))))))
