(ns clajent.mcp-test
  "The MCP server through presa's own client, in-process, against an
   embedded kernel and the CLI doubles."
  (:require
   [clajent.client :as a]
   [clajent.kernel.core :as core]
   [clajent.kernel.events :as events]
   [clajent.mcp :as mcp]
   [clajent.kernel.test-support :as ts]
   [clojure.java.io :as io]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing use-fixtures]]
   [presa.client :as pc]))

(def ^:dynamic *mcp* nil)

(defn- connect-mcp [& opts]
  (let [kc (a/connect :kernel :local)]
    (assert (a/await-live kc 5000))
    [kc (pc/connect (pc/in-process (mcp/server (fn [op params] (a/call kc op params)))) (apply hash-map opts))]))

(defn with-mcp [f]
  (core/reset-state!)
  (ts/check-events!)
  (ts/start-kernel! :ext '[clajent.kernel.ext.tasks])
  (let [[kc client] (connect-mcp)]
    (try
      (binding [*mcp* client] (f))
      (is (empty? @ts/violations) (str "events broke the contract: " (pr-str @ts/violations)))
      (finally (pc/close client) (a/disconnect kc) (core/reset-state!) (reset! events/check-hook nil)))))

(use-fixtures :each with-mcp)

(defn- call [tool args] (pc/call-tool *mcp* tool args))
(defn- data [r] (get r "structuredContent"))
(defn- text [r] (get-in r ["content" 0 "text"]))

(deftest the-tools-are-task-level
  (is (= #{"spawn_task" "wait_tasks" "answer_request" "task_receipt" "list_tasks"
           "follow_up" "cancel_task" "clean_up_task"}
         (set (map #(get % "name") (pc/list-tools *mcp*))))))

(deftest spawn-wait-and-read-a-receipt
  (let [dir (ts/double-dir {:managed true :turn_cases [{:text "All done."}]})
        id (get (data (call "spawn_task" {"prompt" "do it" "cwd" dir "binary" ts/claude-double})) "task_id")
        r (call "wait_tasks" {"task_ids" [id] "all" true "timeout_s" 10})]
    (is (re-find #"^k-" id))
    (is (false? (get r "isError")))
    (is (= "succeeded" (get-in (data r) ["finished" 0 "status"])))
    (is (= "All done." (get-in (data r) ["finished" 0 "answer"])))
    (is (str/includes? (text r) "succeeded"))
    (is (= id (get (data (call "task_receipt" {"task_id" id})) "id")))
    (is (= [id] (map #(get % "id") (get (data (call "list_tasks" {"status" "succeeded"})) "tasks"))))))

(deftest requests-reach-the-parent-and-ids-come-back-as-given
  (let [dir (ts/double-dir {:managed true :turn_cases [{:mode "controlled" :permissions [{:id "ask-1" :input {:file_path "notes.txt"}}]}]})
        id (get (data (call "spawn_task" {"prompt" "tidy" "cwd" dir "binary" ts/claude-double})) "task_id")]
    (is (ts/wait-until #(get-in (events/view) [:tasks id :pending "ask-1"])))
    (let [r (call "wait_tasks" {"task_ids" [id] "timeout_s" 5})]
      (is (some #(= "ask-1" (get % "request_id")) (get-in (data r) ["needs_input" 0 "requests"])))
      (is (str/includes? (text r) "answer_request with task_id")))
    (is (= "allow" (get (data (call "answer_request" {"task_id" id "request_id" "ask-1" "decision" "allow"})) "decision")))
    (is (ts/wait-until #(not (get-in (events/view) [:tasks id :pending "ask-1"]))))
    (doseq [rid (keys (get-in (events/view) [:tasks id :pending]))]
      (call "answer_request" {"task_id" id "request_id" (str rid) "decision" "allow"}))
    (spit (io/file dir "finish-turn") "")
    ;; the double's startup request can still be pending, and wait returns early for it
    (is (ts/wait-until #(= :succeeded (get-in (events/view) [:tasks id :status]))))
    (is (= "succeeded" (get-in (data (call "wait_tasks" {"task_ids" [id] "all" true "timeout_s" 10})) ["finished" 0 "status"])))))

(deftest kernel-errors-are-tool-errors-the-model-can-read
  (let [r (call "task_receipt" {"task_id" "k-none"})]
    (is (true? (get r "isError")))
    (is (= "error not-found: no task k-none" (text r))))
  (is (true? (get (call "spawn_task" {"prompt" "x" "profile" "root"}) "isError"))))

(deftest kernel-data-becomes-json-friendly
  (is (= {"task_id" "k-1" "id" "k-1" "session_id" "s-1" "status" "succeeded" "max_attempts" 2}
         (mcp/jsonify {:task/id "k-1" :id "k-1" :session/id "s-1" :status :succeeded :max-attempts 2}))))

(deftest spawn-arguments-map-onto-task-params
  (is (= {:prompt "p" :cwd "/proj" :provider :codex :model "m" :profile :edit :max-attempts 2
          :turn-timeout-ms 90000 :check {:program "bb" :args ["test"]} :worktree {:base "main"}}
         (mcp/spawn-params {"prompt" "p" "provider" "codex" "model" "m" "profile" "edit" "max_attempts" 2
                            "turn_timeout_s" 90 "check" "bb test" "worktree" true "base" "main"}
                           "/proj"))))

(deftest initialize-era-clients-work-too
  (testing "Codex speaks only initialize (2025-06-18)"
    (let [[kc client] (connect-mcp :versions ["2025-06-18"])]
      (try
        (is (= "2025-06-18" (:version (pc/info client))))
        (is (= 8 (count (pc/list-tools client))))
        (is (true? (get (pc/call-tool client "task_receipt" {"task_id" "k-none"}) "isError")))
        (finally (pc/close client) (a/disconnect kc))))))
