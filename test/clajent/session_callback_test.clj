(ns clajent.session-callback-test
  (:require [clojure.test :refer [deftest is]]
            [clajent.turn-request-test :as fixtures]
            [clajent.session-turn-test :as turns]
            [clajent.session-control-test :as controls]
            [clajent.process-test :as process]
            [clajent.session :as session]
            [clajent.internal.session-data :as data]))

(defn- await-pending! [turn n]
  (loop [tries 0]
    (let [pending (session/pending-callbacks turn)]
      (cond
        (= n (count (:requests pending))) pending
        (> tries 400) (throw (ex-info "Pending callbacks did not arrive" {:pending pending}))
        :else (do (Thread/sleep 5) (recur (inc tries)))))))

(defn- replies [provider cwd]
  (filterv #(if (= provider :claude) (= "control_response" (get % "type")) (not (contains? % "method")))
           (turns/seen cwd)))

(deftest claude-permission-requests-are-listed-and-answered-explicitly
  (fixtures/with-session [h conn cwd :claude {"managed" true
                                              "turn_cases" [{"mode" "controlled"
                                                             "permissions" [{"id" "p1" "input" {"command" "ls λ"}}
                                                                            {"id" "p2"}]}]} false]
    (let [turn (session/start-turn! h {:prompt "fixture callbacks"})
          pending (await-pending! turn 2)
          [p1 p2] (:requests pending)]
      (is (nil? ((data/checker data/pending-callbacks) pending)))
      (is (= {:provider :claude :transport :claude-duplex :kind :claude-permission :closed? false}
             (dissoc pending :requests)))
      (is (= {:request-id "p1" :tool-name "FixtureTool" :input {"command" "ls λ"}
              :native {:request {"subtype" "can_use_tool" "tool_name" "FixtureTool" "input" {"command" "ls λ"}}}}
             p1))
      (is (= ["p2" {"literal" "λ\n$(literal)"}] [(:request-id p2) (:input p2)]))
      (is (empty? (replies :claude cwd)) "listing writes nothing")
      (is (= [:decision] (:path (fixtures/error #(session/respond-callback! turn "p1" {:behavior "maybe"})))))
      (is (= [:request-id] (:path (fixtures/error #(session/respond-callback! turn "unknown" {:behavior "allow"})))))
      (let [allow (session/respond-callback! turn "p1" {:behavior "allow"})
            deny (session/respond-callback! turn "p2" {:behavior "deny" :message "not now"})
            receipt (session/await-control allow 2000)]
        (is (= :callback-response (:action (session/control-signals allow))))
        (is (= #{:written :result} (set (keys (:native (session/control-signals deny))))))
        (is (= :written (:status receipt)))
        (is (= {:status :known :id "p1" :source :native-control} (:request-id receipt)))
        (is (= :written (:status (session/await-control deny 2000))))
        (process/wait-file! cwd "permission-response-2")
        (is (= [{"request_id" "p1" "subtype" "success"
                 "response" {"behavior" "allow" "updatedInput" {"command" "ls λ"}}}
                {"request_id" "p2" "subtype" "success" "response" {"behavior" "deny" "message" "not now"}}]
               (mapv #(get % "response") (replies :claude cwd)))))
      (is (= [] (:requests (session/pending-callbacks turn))))
      (is (= {:kind :invalid-input :path [:request-id] :reason :permission-not-pending}
             (fixtures/error #(session/respond-callback! turn "p1" {:behavior "allow"}))))
      (controls/finish! :claude conn cwd)
      (is (= :completed (:status (session/await-turn turn 2000))))
      (is (true? (:closed? (session/pending-callbacks turn))))
      (is (= {:kind :invalid-input :path [:turn] :reason :turn-not-active}
             (fixtures/error #(session/respond-callback! turn "p2" {:behavior "allow"}))))
      (is (= 2 (count (replies :claude cwd)))))))

(deftest codex-command-approvals-are-listed-and-answered-explicitly
  (fixtures/with-session [h conn cwd :codex {"managed" true
                                             "turn_cases" [{"mode" "controlled"
                                                            "approvals" [{"id" 7 "params" {"command" "ls λ"}}
                                                                         {"id" "a2"}]}]} false]
    (let [turn (session/start-turn! h {:prompt "fixture callbacks"})
          pending (await-pending! turn 2)
          [a1 a2] (:requests pending)]
      (is (nil? ((data/checker data/pending-callbacks) pending)))
      (is (= :codex-command-approval (:kind pending)))
      (is (= {:request-id 7 :method "item/commandExecution/requestApproval" :item-id "command-item" :command "ls λ"}
             (dissoc a1 :native)))
      (is (= "ls λ" (get-in a1 [:native :params "command"])))
      (is (= ["a2" nil] [(:request-id a2) (:command a2)]))
      (is (= [:decision] (:path (fixtures/error #(session/respond-callback! turn 7 {:behavior "allow"})))))
      (let [accept (session/respond-callback! turn 7 "accept")
            decline (session/respond-callback! turn "a2" "decline")]
        (is (= :written (:status (session/await-control accept 2000))))
        (is (= {:status :known :id "a2" :source :native-control}
               (:request-id (session/await-control decline 2000))))
        (process/wait-file! cwd "approval-response-2")
        (is (= [{"id" 7 "result" {"decision" "accept"}} {"id" "a2" "result" {"decision" "decline"}}]
               (replies :codex cwd))))
      (is (= [] (:requests (session/pending-callbacks turn))))
      (is (= {:kind :invalid-input :path [:request-id] :reason :approval-not-pending}
             (fixtures/error #(session/respond-callback! turn 7 "accept"))))
      (controls/finish! :codex conn cwd)
      (is (= :completed (:status (session/await-turn turn 2000))))
      (is (true? (:closed? (session/pending-callbacks turn))))
      (is (= :invalid-input (:kind (fixtures/error #(session/respond-callback! turn "a2" "accept"))))))))

(deftest callback-functions-validate-handles-and-queued-turns
  (doseq [turn [nil {} {:native {}}]]
    (is (= [:turn] (:path (fixtures/error #(session/pending-callbacks turn)))))
    (is (= [:turn] (:path (fixtures/error #(session/respond-callback! turn "id" "accept"))))))
  (fixtures/with-session [h conn cwd :codex {"managed" true} false]
    (let [turn (session/start-turn! h {:prompt "fixture plain"})]
      (is (= :completed (:status (session/await-turn turn 2000))))
      (is (= {:provider :codex :transport :codex-app-server :kind :codex-command-approval :closed? true :requests []}
             (session/pending-callbacks turn))))))

(deftest codex-file-change-approvals-use-the-shared-response-path
  (fixtures/with-session [h conn cwd :codex
                          {"turn_cases" [{"mode" "controlled" "complete_after_responses" 2
                                          "approvals" [{"id" "file-accept" "method" "item/fileChange/requestApproval"}
                                                       {"id" "file-decline" "method" "item/fileChange/requestApproval"}]}]} false]
    (let [turn (session/start-turn! h {:prompt "file approvals"})
          pending (await-pending! turn 2)]
      (is (= ["item/fileChange/requestApproval" "item/fileChange/requestApproval"]
             (mapv :method (:requests pending))))
      (is (nil? ((data/checker data/pending-callbacks) pending)))
      (is (= [:decision] (:path (fixtures/error #(session/respond-callback! turn "file-accept" "future")))))
      (doseq [[id decision] [["file-accept" "accept"] ["file-decline" "decline"]]]
        (is (= :written (:status (session/await-control (session/respond-callback! turn id decision) 2000)))))
      (is (= :completed (:status (session/await-turn turn 2000))))
      (is (= [{"id" "file-accept" "result" {"decision" "accept"}}
              {"id" "file-decline" "result" {"decision" "decline"}}]
             (replies :codex cwd))))))

(defn- request-observation! [turn id]
  (loop [tries 0]
    (when (> tries 100) (throw (ex-info "Server request observation did not arrive" {})))
    (let [observation (session/next-observation! turn 20)]
      (if (= id (get-in observation [:native :frame :id])) observation
          (recur (inc tries))))))

(deftest codex-unsupported-server-requests-are-declined-and-reported
  (doseq [method ["future/request" "item/permissions/requestApproval"
                  "item/tool/requestUserInput" "mcpServer/elicitation/request"]]
    (fixtures/with-session [h conn cwd :codex
                            {"turn_cases" [{"mode" "controlled" "complete_after_responses" 1
                                            "approvals" [{"id" "unsupported" "method" method}]}]} false]
      (let [turn (session/start-turn! h {:prompt "unsupported request"})
            observation (request-observation! turn "unsupported")
            response {"id" "unsupported" "error" {"code" -32601
                                                    "message" (str "Unsupported Codex server request: " method)}}]
        (is (= method (get-in observation [:native :frame :method])))
        (is (= response (get-in observation [:native :frame :response])))
        (is (nil? ((data/checker data/side-observation) observation)))
        (is (= :completed (:status (session/await-turn turn 2000))))
        (is (= [response] (replies :codex cwd)))
        (is (empty? (:requests (session/pending-callbacks turn))))))))

(deftest codex-unsupported-server-requests-can-be-answered-explicitly
  (doseq [raw [{:result {"literal" [false nil "λ"]}}
               {:error {"code" -32601 "message" "caller decline"}}]]
    (fixtures/with-session [h conn cwd :codex
                            {"turn_cases" [{"mode" "controlled" "complete_after_responses" 1
                                            "approvals" [{"id" 42 "method" "future/request" "omit_item" true}]}]} false]
      (let [turn (session/start-turn! h {:prompt "raw request"
                                         :provider-options {:server-request-policy :manual}})
            pending (await-pending! turn 1)]
        (is (= "future/request" (:method (first (:requests pending)))))
        (is (nil? ((data/checker data/pending-callbacks) pending)))
        (is (empty? (replies :codex cwd)))
        (is (= [:decision] (:path (fixtures/error #(session/respond-callback! turn 42 {:result {} :error {}})))))
        (is (= :written (:status (session/await-control (session/respond-callback! turn 42 raw) 2000))))
        (is (= :completed (:status (session/await-turn turn 2000))))
        (is (= [(assoc (if (contains? raw :result) {"result" (:result raw)} {"error" (:error raw)}) "id" 42)]
               (replies :codex cwd)))
        (is (not (contains? (get (first (filter #(= "turn/start" (get % "method")) (turns/seen cwd))) "params")
                            "serverRequestPolicy")))))))
