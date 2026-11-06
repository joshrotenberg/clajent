(ns clajent.codex-turn-collaboration-test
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
(def context {"mode" "plan" "settings" {"model" "nested/model λ"
                                           "reasoning_effort" "future-effort"
                                           "developer_instructions" "literal\n$(text)\u0000"}})
(defrecord Settings [model])
(defrecord Mode [mode settings])
(def invalid-contexts
  [false "plan" [] '("plan") #{"plan"} (->Mode "plan" {"model" "m"})
   {} {"mode" "plan"} {"settings" {"model" "m"}} {:mode "plan" :settings {"model" "m"}}
   {"mode" :plan "settings" {"model" "m"}} {"mode" "future" "settings" {"model" "m"}}
   {"mode" "plan" "settings" nil} {"mode" "plan" "settings" false}
   {"mode" "plan" "settings" (->Settings "m")} {"mode" "plan" "settings" {}}
   {"mode" "plan" "settings" {"model" nil}} {"mode" "plan" "settings" {"model" false}}
   {"mode" "plan" "settings" {"model" "nul\u0000"}}
   {"mode" "plan" "settings" {:model "m"}}
   {"mode" "plan" "settings" {"model" "m" "reasoning_effort" ""}}
   {"mode" "plan" "settings" {"model" "m" "reasoning_effort" false}}
   {"mode" "plan" "settings" {"model" "m" "reasoning_effort" "nul\u0000"}}
   {"mode" "plan" "settings" {"model" "m" "developer_instructions" false}}
   {"mode" "plan" "settings" {"model" "m" "developer_instructions" []}}
   {"mode" "plan" "settings" {"model" "m" "extra" nil}}
   {"mode" "plan" "settings" {"model" "m"} "extra" nil}])
(defn turn-calls [cwd] (filter #(= "turn/start" (get % "method")) (peer/seen cwd)))
(deftest exact-typed-mode-domain-and-presence
  (is (not (contains? (turn/params thread-id "literal") "collaborationMode")))
  (doseq [value [nil context
                 {"mode" "default" "settings" {"model" ""}}
                 {"mode" "plan" "settings" {"model" "m" "reasoning_effort" nil "developer_instructions" nil}}
                 {"mode" "default" "settings" {"model" "m" "reasoning_effort" " " "developer_instructions" ""}}]]
    (let [wire (turn/params thread-id "literal" {:collaboration-mode value})]
      (is (contains? wire "collaborationMode"))
      (is (= value (get wire "collaborationMode")))
      (is (= [{"type" "text" "text" "literal"}] (get wire "input"))))))
(deftest malformed-mode-and-aliases-reject-before-admission
  (with-redefs [connection/claim-messages! (fn [& _] (throw (AssertionError. "Must not claim")))
                connection/request! (fn [& _] (throw (AssertionError. "Must not write")))
                process/daemon! (fn [& _] (throw (AssertionError. "Must not launch")))]
    (doseq [value invalid-contexts]
      (is (= {:kind :invalid-input :path [:collaboration-mode] :reason :invalid-value}
             (support/cause #(turn/start! nil {:id thread-id} "literal" {:collaboration-mode value})))))
    (doseq [key [:collaborationMode "collaborationMode" "collaboration-mode"]]
      (is (= {:kind :invalid-input :path [key] :reason :unsupported-option}
             (support/cause #(turn/start! nil {:id thread-id} "literal" {key nil})))))))
(deftest actual-wire-retains-mode-separate-from-root-prompt-and-reuses
  (peer/with-peer [conn cwd {}]
    (let [ref (support/create-experimental! conn cwd)
          opts [{:collaboration-mode context :additional-context {"source" {"kind" "untrusted" "value" "text"}}
                 :responsesapi-client-metadata {"source" "ui"} :client-user-message-id "ui" :turn-trigger "user"
                 :output-schema false :model "top-model" :effort "top-effort" :summary "none" :cwd "relative"
                 :service-tier "future" :service-tier-for-turn "default" :approval-policy "never"
                 :approvals-reviewer "user" :permissions nil :sandbox-policy {"type" "readOnly"}
                 :disabled-plugin-ids [] :runtime-workspace-roots []}
                {} {:collaboration-mode {"mode" "default" "settings" {"model" ""}}} {:collaboration-mode nil} :legacy]
          results (mapv (fn [options]
                          (deref (:result (if (= options :legacy) (turn/start! conn ref "literal")
                                             (turn/start! conn ref "literal" options))) 2000 ::stuck)) opts)
          wire (mapv #(get % "params") (turn-calls cwd))]
      (is (= (repeat 5 :completed) (map :status results)))
      (is (= wire (mapv :start-params results)))
      (is (= context (get (first wire) "collaborationMode")))
      (is (every? #(= [{"type" "text" "text" "literal"}] (get % "input")) wire))
      (is (false? (get (first wire) "outputSchema")))
      (is (not (contains? (second wire) "collaborationMode")))
      (is (= {"mode" "default" "settings" {"model" ""}} (get (nth wire 2) "collaborationMode")))
      (is (= "top-model" (get (first wire) "model")))
      (is (= "top-effort" (get (first wire) "effort")))
      (is (not (contains? (get-in (nth wire 2) ["collaborationMode" "settings"]) "developer_instructions")))
      (is (contains? (nth wire 3) "collaborationMode"))
      (is (nil? (get (nth wire 3) "collaborationMode")))
      (is (not (contains? (last wire) "collaborationMode")))
      ;; The fixture's plain answer does not prove native mode adoption.
      (is (every? #(= "Final fixture answer" (:text %)) results))
      (is (= :ready (:phase (connection/snapshot conn)))))))
(deftest oversized-mode-releases-lease-and-permits-reuse
  (peer/with-peer [conn cwd {}]
    (let [ref (support/create-experimental! conn cwd)
          error (support/cause #(turn/start! conn ref "literal"
                                            {:collaboration-mode {"mode" "plan" "settings" {"model" "m"
                                                                            "developer_instructions" (apply str (repeat jsonl/frame-limit-bytes "x"))}}}))]
      (is (= :write-too-large (:reason error)))
      (is (< (count (pr-str error)) 400))
      (is (nil? (:owner @(:consumer conn))))
      (is (= 0 (get-in (connection/snapshot conn) [:rpc :pending-count])))
      (is (empty? (turn-calls cwd)))
      (is (= :completed (:status (deref (:result (turn/start! conn ref "reuse" {:collaboration-mode nil})) 2000 ::stuck)))))))
(deftest close-during-mode-encoding-is-responsive-and-never-sends
  (peer/with-peer [conn cwd {}]
    (let [ref (support/create-experimental! conn cwd) entered (promise) release (promise) original json/write-str]
      (with-redefs [json/write-str (fn [value & args]
                                    (when (= "turn/start" (get value "method")) (deliver entered true) @release)
                                    (apply original value args))]
        (let [task (future (support/cause #(turn/start! conn ref "literal" {:collaboration-mode context})))]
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
