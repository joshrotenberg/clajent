(ns agent.mcp
  "An MCP server for agents that delegate work to tasks. Task-level tools
   only: the loop runs in the kernel, so a parent agent starts tasks, waits
   in bounded steps, answers what tasks ask, and reads receipts. Built on
   agent.client and presa; serves 2026-07-28 and the initialize-era
   revisions, so Claude Code and Codex can both use it.

     bb mcp              tasks on the kernel daemon (started if needed)
     bb mcp --local      tasks on a kernel inside this process

   A task's cwd defaults to this server's working directory, which is the
   project the host launched it in."
  (:require
   [agent.client :as a]
   [agent.client.daemon :as daemon]
   [agent.client.text :as text]
   [babashka.cli :as cli]
   [clojure.string :as str]
   [clojure.walk :as walk]
   [presa.protocol :as protocol]
   [presa.server :as server]
   [presa.transport.stdio :as stdio]))

;; ---------------------------------------------------------------------------
;; Data in and out
;; ---------------------------------------------------------------------------

(defn- json-key [k]
  (if (keyword? k)
    (str/replace (str (when-let [n (namespace k)] (str n "_")) (name k)) "-" "_")
    k))

(defn jsonify
  "Kernel data as JSON-ready data: :task/id becomes \"task_id\", keyword
   values become strings."
  [x]
  ;; prewalk: a map's keys are renamed before its keywords are reached as values
  (walk/prewalk (fn [v]
                   (cond
                     (map? v) (into {} (map (fn [[k x]] [(json-key k) x])) v)
                     (keyword? v) (name v)
                     :else v))
                 x))

(defn- arg [args k] (get args k))

(defn- seconds->ms [s] (when (number? s) (long (* 1000 s))))

(defn spawn-params
  "spawn_task arguments as :task/spawn params."
  [args cwd]
  (let [check (arg args "check")
        wt (arg args "worktree")]
    (cond-> {:prompt (arg args "prompt") :cwd (or (arg args "cwd") cwd)}
      (arg args "provider") (assoc :provider (keyword (arg args "provider")))
      (arg args "model") (assoc :model (arg args "model"))
      (arg args "profile") (assoc :profile (keyword (arg args "profile")))
      (arg args "title") (assoc :title (arg args "title"))
      (arg args "max_attempts") (assoc :max-attempts (long (arg args "max_attempts")))
      (arg args "turn_timeout_s") (assoc :turn-timeout-ms (seconds->ms (arg args "turn_timeout_s")))
      (arg args "task_timeout_s") (assoc :task-timeout-ms (seconds->ms (arg args "task_timeout_s")))
      (arg args "approval_timeout_s") (assoc :approval-timeout-ms (seconds->ms (arg args "approval_timeout_s")))
      (arg args "binary") (assoc :binary (arg args "binary"))
      (string? check) (assoc :check (let [[p & as] (str/split (str/trim check) #"\s+")] {:program p :args (vec as)}))
      (or wt (arg args "base")) (assoc :worktree (if (arg args "base") {:base (arg args "base")} true)))))

(def hints
  {:answer (fn [id request-id] (str "answer_request with task_id " id ", request_id " (pr-str (str request-id))
                                    " and decision allow or deny"))
   :wait (fn [ids] (str "wait_tasks with task_ids " (pr-str (vec ids))))})

(defn- result
  "A tool result with both forms: the data, and the same as text."
  [data text]
  {"content" [{"type" "text" "text" text}]
   "structuredContent" (jsonify data)
   "isError" false})

;; ---------------------------------------------------------------------------
;; Tools
;; ---------------------------------------------------------------------------

(def ^:private str-prop {"type" "string"})

(defn tools
  "The tool maps for presa, calling the kernel through `call`."
  [call cwd]
  (let [task-id {"type" "string" "description" "A task id, like k-1a2b3c"}
        wait! (fn [ids all? timeout-s]
                (call :task/wait {:task/ids (vec ids) :mode (if all? :all :any)
                                  :timeout-ms (seconds->ms (min 280 (or timeout-s 45)))}))]
    [{:name "spawn_task"
      :description (str "Start a subagent task and return its id at once. It runs the prompt as an assignment "
                        "in its own session, then the optional check command; a failing check is sent back for "
                        "another attempt. Use wait_tasks to follow it.")
      :input-schema {"type" "object"
                     "properties" {"prompt" {"type" "string" "description" "The assignment"}
                                   "provider" {"type" "string" "enum" ["claude" "codex"]}
                                   "model" {"type" "string" "description" "e.g. haiku, sonnet"}
                                   "profile" {"type" "string" "enum" ["read-only" "edit" "trusted"]
                                              "description" (str "read-only (default): read tools only. edit: may edit files and "
                                                                 "run exactly its check. trusted: anything but a deny list. "
                                                                 "Other tool requests wait for you (answer_request).")}
                                   "cwd" {"type" "string" "description" "Directory to work in (default: this project)"}
                                   "worktree" {"type" "boolean" "description" "Work in a new git worktree on its own branch"}
                                   "base" {"type" "string" "description" "With worktree: the ref to branch from (default HEAD)"}
                                   "check" {"type" "string" "description" "A command that passes when the work is done, e.g. 'bb test' (split on spaces, no shell)"}
                                   "max_attempts" {"type" "integer" "minimum" 1}
                                   "turn_timeout_s" {"type" "number"} "task_timeout_s" {"type" "number"}
                                   "approval_timeout_s" {"type" "number" "description" "How long a tool request waits for you before it is denied (default 300)"}
                                   "title" str-prop
                                   "binary" {"type" "string" "description" "A provider executable to use instead of the installed CLI (tests)"}}
                     "required" ["prompt"]}
      :handler (fn [args _]
                 (let [{id :task/id :as r} (call :task/spawn (spawn-params args cwd))]
                   (result r (str id " started; follow it with " ((:wait hints) [id])))))}
     {:name "wait_tasks"
      :description (str "Wait up to timeout_s (default 45, at most 280) for any (or, with all, every) of the tasks "
                        "to finish or to need an answer. Returns finished receipts, requests waiting for you, and "
                        "what still runs. Call again while tasks run.")
      :input-schema {"type" "object"
                     "properties" {"task_ids" {"type" "array" "items" {"type" "string"} "minItems" 1}
                                   "all" {"type" "boolean"}
                                   "timeout_s" {"type" "number"}}
                     "required" ["task_ids"]}
      :handler (fn [args _]
                 (let [r (wait! (arg args "task_ids") (arg args "all") (arg args "timeout_s"))]
                   (result r (let [t (text/wait-text r hints)] (if (str/blank? t) "nothing to report yet" t)))))}
     {:name "answer_request"
      :description "Allow or deny a tool request a task is waiting on (see wait_tasks)."
      :input-schema {"type" "object"
                     "properties" {"task_id" task-id
                                   "request_id" {"type" ["string" "integer"]}
                                   "decision" {"type" "string" "enum" ["allow" "deny"]}
                                   "message" {"type" "string" "description" "Why, when denying"}}
                     "required" ["task_id" "request_id" "decision"]}
      :handler (fn [args _]
                 (let [r (call :task/answer (cond-> {:task/id (arg args "task_id")
                                                     :request-id (arg args "request_id")
                                                     :decision (keyword (arg args "decision"))}
                                              (arg args "message") (assoc :message (arg args "message"))))]
                   (result r (str (name (:decision r)) " " (pr-str (:request-id r)) " on " (:task/id r)))))}
     {:name "task_receipt"
      :description "A task's receipt: status, answer, attempts and checks, tool decisions, and worktree changes."
      :input-schema {"type" "object" "properties" {"task_id" task-id} "required" ["task_id"]}
      :handler (fn [args _]
                 (let [r (call :task/get {:task/id (arg args "task_id")})]
                   (result r (text/receipt-text r))))}
     {:name "list_tasks"
      :description "Every task, newest first, optionally only those with one status."
      :input-schema {"type" "object"
                     "properties" {"status" {"type" "string"
                                             "enum" ["pending" "running" "needs-input" "succeeded" "failed"
                                                     "cancelled" "timed-out" "interrupted"]}}}
      :handler (fn [args _]
                 (let [ts (call :task/list (cond-> {} (arg args "status") (assoc :status (keyword (arg args "status")))))]
                   (result {:tasks ts}
                           (if (seq ts)
                             (str/join "\n" (for [{:keys [id status title]} ts] (str id "  " (name status) "  " title)))
                             "no tasks"))))}
     {:name "follow_up"
      :description "Give a finished task's session another assignment; it runs and finishes again."
      :input-schema {"type" "object" "properties" {"task_id" task-id "prompt" str-prop} "required" ["task_id" "prompt"]}
      :handler (fn [args _]
                 (let [r (call :task/follow-up {:task/id (arg args "task_id") :prompt (arg args "prompt")})]
                   (result r (str (:task/id r) " running; follow it with " ((:wait hints) [(:task/id r)])))))}
     {:name "cancel_task"
      :description "Interrupt and stop a task."
      :input-schema {"type" "object" "properties" {"task_id" task-id} "required" ["task_id"]}
      :handler (fn [args _]
                 (let [r (call :task/cancel {:task/id (arg args "task_id")})]
                   (result r (str (:task/id r) " " (name (:status r))))))}
     {:name "clean_up_task"
      :description (str "Close a finished task's session and remove its worktree, keeping the branch. "
                        "Refused while the worktree has uncommitted changes, unless force.")
      :input-schema {"type" "object" "properties" {"task_id" task-id "force" {"type" "boolean"}} "required" ["task_id"]}
      :handler (fn [args _]
                 (let [r (call :task/clean-up (cond-> {:task/id (arg args "task_id")} (arg args "force") (assoc :force true)))]
                   (result r (str (:task/id r) " cleaned up"
                                  (when (:removed r) (str "; removed " (:removed r) ", kept branch " (:branch r)))))))}]))

(defn- guarded
  "A tool handler whose kernel errors become isError results the model can
   read, instead of protocol errors."
  [handler]
  (fn [args context]
    (try (handler args context)
         (catch clojure.lang.ExceptionInfo e
           (server/tool-error (str "error" (when-let [c (:code (ex-data e))] (str " " (name c))) ": " (ex-message e)))))))

(def instructions
  (str "Delegate work to subagent tasks that run in a shared agent-stack kernel. spawn_task starts one "
       "(give it a check command when the result can be verified), wait_tasks follows tasks in bounded "
       "steps, answer_request decides tool requests a task's profile does not cover, task_receipt shows "
       "what it did. Read receipts critically before relying on them; clean_up_task when done."))

(defn server
  "A presa server whose tools call the kernel through `call`."
  [call & {:keys [cwd] :or {cwd (System/getProperty "user.dir")}}]
  (server/server {:name "agent-stack"
                  :version "0.1.0"
                  :instructions instructions
                  :versions protocol/versions
                  :tools (mapv #(update % :handler guarded) (tools call cwd))}))

(defn- kernel-call
  "A call fn on a client that connects on first use."
  [connect]
  (let [client (delay (let [c (connect)]
                        (when-not (a/await-live c 10000)
                          (throw (ex-info "the agent-stack kernel did not answer" {:code :not-connected})))
                        c))]
    (fn [op params] (a/call @client op params))))

(defn -main [& args]
  (let [{:keys [local state-dir port]} (cli/parse-opts args {:coerce {:port :long}})
        call (kernel-call (fn []
                            (cond
                              local (a/connect :kernel :local)
                              port (a/connect :port port)
                              :else (do (daemon/ensure! :state-dir state-dir)
                                        (a/connect :state-dir state-dir)))))]
    (stdio/serve! (server call))
    (shutdown-agents)))
