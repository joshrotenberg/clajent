(ns clajent.codex-turn-responses-metadata-test
  (:require [clojure.test :refer [deftest is]]
            [clojure.data.json :as json]
            [clajent.codex-connection-test :as peer]
            [clajent.codex-turn-test :as support]
            [clajent.process-test :as fixture]
            [clajent.internal.codex-connection :as connection]
            [clajent.internal.codex-turn :as turn]
            [clajent.internal.codex-metadata :as metadata]
            [clajent.internal.jsonl :as jsonl]
            [clajent.internal.process :as process]))
(def thread-id "019b1e96-6935-7a02-a61e-325504b0b832")
(def context {"source" "ui" "" "" "opaque λ\u0000" "raw\n$(literal)\u0000"
              "SESSION_ID" "case-sensitive"})
(defrecord Metadata [])
(def invalid-contexts [false "context" [] '("context") #{"context"} (->Metadata)
                       {:source "text"} {"source" nil} {"source" false} {"source" 7}
                       {"source" []} {"source" {"value" "text"}}])
(def native-reserved
  ["guardian_credits_requested" "mcp_attribution" "installation_id" "x-codex-installation-id"
   "session_id" "thread_id" "agent_name" "turn_id" "window_id" "window_number" "context_window_id"
   "x-codex-window-id" "x-codex-turn-metadata" "x-codex-parent-thread-id" "x-openai-subagent"
   "request_kind" "compaction" "code_mode_tool_names" "tool_namespaces_info" "turn_started_at_unix_ms"
   "history_ingest_requested" "analytics_enabled" "forked_from_thread_id" "forked_from_ordinal_exclusive"
   "parent_thread_id" "parent_turn_id" "root_turn_id" "subagent_kind" "thread_source" "turn_trigger"
   "sandbox" "sandbox_mode" "auto_review_enabled" "node_repl_auto_review_required" "node_repl_disabled" "workspaces"])
(defn turn-calls [cwd] (filter #(= "turn/start" (get % "method")) (peer/seen cwd)))
(deftest literal-string-map-domain-presence-and-config-limit-separation
  (is (not (contains? (turn/params thread-id "literal") "responsesapiClientMetadata")))
  (doseq [value [nil {} context (into {} (map (fn [n] [(str "k" n) (apply str (repeat 129 "λ"))]) (range 20)))]]
    (let [wire (turn/params thread-id "literal" {:responsesapi-client-metadata value})]
      (is (contains? wire "responsesapiClientMetadata"))
      (is (= value (get wire "responsesapiClientMetadata")))
      (is (= [{"type" "text" "text" "literal"}] (get wire "input"))))))
(deftest malformed-and-reserved-metadata-reject-before-admission
  (with-redefs [connection/claim-messages! (fn [& _] (throw (AssertionError. "Must not claim")))
                connection/request! (fn [& _] (throw (AssertionError. "Must not write")))
                process/daemon! (fn [& _] (throw (AssertionError. "Must not launch")))]
    (doseq [value invalid-contexts]
      (is (= {:kind :invalid-input :path [:responsesapi-client-metadata] :reason :invalid-value}
             (support/cause #(turn/start! nil {:id thread-id} "literal" {:responsesapi-client-metadata value})))))
    (is (= (set native-reserved) metadata/reserved-keys))
    (doseq [key (concat native-reserved ["misalignment_override" "parent_response_id"])]
      (is (= {:kind :invalid-input :path [:responsesapi-client-metadata] :reason :invalid-value}
             (support/cause #(turn/start! nil {:id thread-id} "literal" {:responsesapi-client-metadata {key "literal"}})))))
    (doseq [key [:responsesapiClientMetadata "responsesapiClientMetadata" "responsesapi-client-metadata"]]
      (is (= {:kind :invalid-input :path [key] :reason :unsupported-option}
             (support/cause #(turn/start! nil {:id thread-id} "literal" {key nil})))))))
(deftest actual-wire-retains-metadata-nested-without-wire-flattening-and-reuses
  (peer/with-peer [conn cwd {}]
    (let [ref (support/create-experimental! conn cwd)
          opts [{:responsesapi-client-metadata context :additional-context {"source" {"kind" "untrusted" "value" "text"}}
                 :client-user-message-id "ui" :turn-trigger "user"
                 :output-schema false :model nil :effort "low" :summary "none" :cwd "relative"
                 :service-tier "future" :service-tier-for-turn "default" :approval-policy "never"
                 :approvals-reviewer "user" :permissions nil :sandbox-policy {"type" "readOnly"}
                 :disabled-plugin-ids [] :runtime-workspace-roots []}
                {} {:responsesapi-client-metadata {}} {:responsesapi-client-metadata nil} :legacy]
          results (mapv (fn [options]
                          (deref (:result (if (= options :legacy) (turn/start! conn ref "literal")
                                             (turn/start! conn ref "literal" options))) 2000 ::stuck)) opts)
          wire (mapv #(get % "params") (turn-calls cwd))]
      (is (= (repeat 5 :completed) (map :status results)))
      (is (= wire (mapv :start-params results)))
      (is (= context (get (first wire) "responsesapiClientMetadata")))
      (is (not (contains? (first wire) "source")))
      (is (not (contains? (first wire) "client_metadata")))
      (is (every? #(= [{"type" "text" "text" "literal"}] (get % "input")) wire))
      (is (false? (get (first wire) "outputSchema")))
      (is (not (contains? (second wire) "responsesapiClientMetadata")))
      (is (= {} (get (nth wire 2) "responsesapiClientMetadata")))
      (is (contains? (nth wire 3) "responsesapiClientMetadata"))
      (is (nil? (get (nth wire 3) "responsesapiClientMetadata")))
      (is (not (contains? (last wire) "responsesapiClientMetadata")))
      ;; The fixture's plain answer does not prove native metadata adoption.
      (is (every? #(= "Final fixture answer" (:text %)) results))
      (is (= :ready (:phase (connection/snapshot conn)))))))
(deftest oversized-context-releases-lease-and-permits-reuse
  (peer/with-peer [conn cwd {}]
    (let [ref (support/create-experimental! conn cwd)
          error (support/cause #(turn/start! conn ref "literal"
                                            {:responsesapi-client-metadata {"source" (apply str (repeat jsonl/frame-limit-bytes "x"))}}))]
      (is (= :write-too-large (:reason error)))
      (is (< (count (pr-str error)) 400))
      (is (nil? (:owner @(:consumer conn))))
      (is (= 0 (get-in (connection/snapshot conn) [:rpc :pending-count])))
      (is (empty? (turn-calls cwd)))
      (is (= :completed (:status (deref (:result (turn/start! conn ref "reuse" {:responsesapi-client-metadata {}})) 2000 ::stuck)))))))
(deftest close-during-context-encoding-is-responsive-and-never-sends
  (peer/with-peer [conn cwd {}]
    (let [ref (support/create-experimental! conn cwd) entered (promise) release (promise) original json/write-str]
      (with-redefs [json/write-str (fn [value & args]
                                    (when (= "turn/start" (get value "method")) (deliver entered true) @release)
                                    (apply original value args))]
        (let [task (future (support/cause #(turn/start! conn ref "literal" {:responsesapi-client-metadata context})))]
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
