(ns clajent.codex-turn-compatibility-test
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
(def context {"custom" "literal\n$(text)\u0000"})
(defrecord Mode [custom])
(def invalid-contexts [false "none" "future" :proactive [] '("mode") #{"mode"} {} (->Mode "literal")
                       {:custom "text"} {"custom" nil} {"custom" false} {"custom" []}
                       {"custom" "text" "extra" nil}])
(defn turn-calls [cwd] (filter #(= "turn/start" (get % "method")) (peer/seen cwd)))
(deftest exact-deprecated-domains-preserve-thread-personality-contract
  (is (not (contains? (turn/params thread-id "literal") "multiAgentMode")))
  (doseq [value [nil "explicitRequestOnly" "proactive" {"custom" ""} context]]
    (let [wire (turn/params thread-id "literal" {:multi-agent-mode value})]
      (is (contains? wire "multiAgentMode"))
      (is (= value (get wire "multiAgentMode")))
      (is (= [{"type" "text" "text" "literal"}] (get wire "input")))))
  (doseq [value ["none" "friendly" "pragmatic"]]
    (is (= value (get (turn/params thread-id "literal" {:personality value}) "personality")))
    (is (= value (get (thread/params {:personality value}) "personality"))))
  (is (not (contains? (turn/params thread-id "literal") "personality")))
  (is (contains? (turn/params thread-id "literal" {:personality nil}) "personality"))
  (is (nil? (get (turn/params thread-id "literal" {:personality nil}) "personality")))
  (is (= {:kind :invalid-input :path [:personality] :reason :invalid-value}
         (support/cause #(thread/params {:personality nil})))))
(deftest malformed-context-and-aliases-reject-before-admission
  (with-redefs [connection/claim-messages! (fn [& _] (throw (AssertionError. "Must not claim")))
                connection/request! (fn [& _] (throw (AssertionError. "Must not write")))
                process/daemon! (fn [& _] (throw (AssertionError. "Must not launch")))]
    (doseq [value invalid-contexts]
      (is (= {:kind :invalid-input :path [:multi-agent-mode] :reason :invalid-value}
             (support/cause #(turn/start! nil {:id thread-id} "literal" {:multi-agent-mode value})))))
    (doseq [value [false :friendly "future" "" {} []]]
      (is (= {:kind :invalid-input :path [:personality] :reason :invalid-value}
             (support/cause #(turn/start! nil {:id thread-id} "literal" {:personality value})))))
    (doseq [key [:multiAgentMode "multiAgentMode" "multi-agent-mode" "personality" :personality-mode]]
      (is (= {:kind :invalid-input :path [key] :reason :unsupported-option}
             (support/cause #(turn/start! nil {:id thread-id} "literal" {key nil})))))))
(deftest actual-wire-retains-compatibility-separate-from-root-prompt-and-reuses
  (peer/with-peer [conn cwd {}]
    (let [ref (support/create-experimental! conn cwd)
          opts [{:multi-agent-mode context :personality "friendly"
                 :additional-context {"source" {"kind" "untrusted" "value" "text"}}
                 :responsesapi-client-metadata {"source" "ui"} :environments []
                 :collaboration-mode {"mode" "default" "settings" {"model" "nested"}}
                 :parent-turn-id nil :root-turn-id nil :client-user-message-id "ui" :turn-trigger "user"
                 :output-schema false :model nil :effort "low" :summary "none" :cwd "relative"
                 :service-tier "future" :service-tier-for-turn "default" :approval-policy "never"
                 :approvals-reviewer "user" :permissions nil :sandbox-policy {"type" "readOnly"}
                 :disabled-plugin-ids [] :runtime-workspace-roots []}
                {} {:multi-agent-mode "proactive" :personality "pragmatic"}
                {:multi-agent-mode nil :personality nil} :legacy]
          results (mapv (fn [options]
                          (deref (:result (if (= options :legacy) (turn/start! conn ref "literal")
                                             (turn/start! conn ref "literal" options))) 2000 ::stuck)) opts)
          wire (mapv #(get % "params") (turn-calls cwd))]
      (is (= (repeat 5 :completed) (map :status results)))
      (is (= wire (mapv :start-params results)))
      (is (= context (get (first wire) "multiAgentMode")))
      (is (every? #(= [{"type" "text" "text" "literal"}] (get % "input")) wire))
      (is (false? (get (first wire) "outputSchema")))
      (is (not (contains? (second wire) "multiAgentMode")))
      (is (= "proactive" (get (nth wire 2) "multiAgentMode")))
      (is (not (contains? (nth wire 2) "effort")))
      (is (not (contains? (nth wire 2) "inputInstructions")))
      (is (= "friendly" (get (first wire) "personality")))
      (is (= "low" (get (first wire) "effort")))
      (is (nil? (get (nth wire 3) "personality")))
      (is (contains? (nth wire 3) "multiAgentMode"))
      (is (nil? (get (nth wire 3) "multiAgentMode")))
      (is (not (contains? (last wire) "multiAgentMode")))
      ;; The fixture's plain answer does not prove native compatibility effects.
      (is (every? #(= "Final fixture answer" (:text %)) results))
      (is (= :ready (:phase (connection/snapshot conn)))))))
(deftest oversized-custom-releases-lease-and-permits-reuse
  (peer/with-peer [conn cwd {}]
    (let [ref (support/create-experimental! conn cwd)
          error (support/cause #(turn/start! conn ref "literal"
                                            {:multi-agent-mode {"custom" (apply str (repeat jsonl/frame-limit-bytes "x"))}}))]
      (is (= :write-too-large (:reason error)))
      (is (< (count (pr-str error)) 400))
      (is (nil? (:owner @(:consumer conn))))
      (is (= 0 (get-in (connection/snapshot conn) [:rpc :pending-count])))
      (is (empty? (turn-calls cwd)))
      (is (= :completed (:status (deref (:result (turn/start! conn ref "reuse" {:multi-agent-mode {"custom" ""}})) 2000 ::stuck)))))))
(deftest close-during-custom-encoding-is-responsive-and-never-sends
  (peer/with-peer [conn cwd {}]
    (let [ref (support/create-experimental! conn cwd) entered (promise) release (promise) original json/write-str]
      (with-redefs [json/write-str (fn [value & args]
                                    (when (= "turn/start" (get value "method")) (deliver entered true) @release)
                                    (apply original value args))]
        (let [task (future (support/cause #(turn/start! conn ref "literal" {:multi-agent-mode context})))]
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
