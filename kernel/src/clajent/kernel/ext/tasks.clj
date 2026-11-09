(ns clajent.kernel.ext.tasks
  "Tasks: hand a session an assignment and let it run to an end state.

   A task opens a session with a permission profile, runs a turn, runs an
   optional check command, sends a failing check's output back as the next
   attempt, and finishes with a status the parent reads from its receipt.
   Tool requests the profile does not cover wait for the parent
   (:task/answer) and are denied when nobody answers in time.

   Built only on the kernel's public API: sessions, events, the registry."
  (:require
   [clajent.protocol.tasks :as tm]
   ;; loading the extension registers the :task/* event schemas
   [clajent.protocol.schema.tasks]
   [clajent.kernel.events :as events]
   [clajent.kernel.registry :refer [register!]]
   [clajent.kernel.sessions :as sessions]
   [babashka.process :as p]
   [clojure.java.io :as io]
   [clojure.string :as str])
  (:import
   (java.util.concurrent TimeUnit)))

(defn task [id] (get-in (events/view) [:tasks id]))

(defn- fail! [code msg & {:as data}] (throw (ex-info msg (assoc data :code code))))

(defn- need-task! [id] (or (task id) (fail! :not-found (str "no task " id) :task/id id)))

;; ---------------------------------------------------------------------------
;; Profiles
;; ---------------------------------------------------------------------------

(def deny-list
  "Denied whatever the profile, before anyone is asked."
  #"rm -rf|git push|sudo |chmod -R|git reset --hard")

(def read-tools ["Read" "Glob" "Grep"])
(def edit-tools (into read-tools ["Edit" "Write" "MultiEdit" "NotebookEdit"]))

(def profiles
  {:read-only {:claude {:allowed-tools read-tools}
               :codex {:sandbox "read-only" :approval-policy "untrusted"}}
   :edit {:claude {:allowed-tools edit-tools}
          :codex {:sandbox "workspace-write" :approval-policy "untrusted"}}
   :trusted {:claude {:allowed-tools edit-tools}
             :codex {:sandbox "workspace-write" :approval-policy "untrusted"}}})

(defn check-command [{:keys [program args]}]
  (str/join " " (cons program args)))

(defn profile-decision
  "What the profile says about a request: :allow, :deny or nil (ask the parent)."
  [{:keys [profile check]} {:keys [detail]}]
  (cond
    (re-find deny-list (str detail)) :deny
    (= :trusted profile) :allow
    ;; :edit may run exactly its own check command, not a command that merely
    ;; contains it; :read-only has nothing to add to what the provider allows
    (and (= :edit profile) check (= (str/trim (str detail)) (check-command check))) :allow
    :else nil))

;; ---------------------------------------------------------------------------
;; Worktrees
;; ---------------------------------------------------------------------------

(defn- git
  "Run git in dir. Returns trimmed stdout, or throws ex-info with git's stderr."
  [dir & args]
  (let [{:keys [exit out err]} (apply p/shell {:dir dir :out :string :err :string :continue true} "git" args)]
    (if (zero? exit)
      (str/trim out)
      (fail! :failed (str "git " (str/join " " args) ": " (str/trim err))))))

(defn- lines [s] (vec (remove str/blank? (str/split-lines s))))

(defn- make-worktree!
  "A new worktree for task `id`, branched from :base (default HEAD) of the
   repository holding `cwd`. Placed under :root, default REPO.worktrees next
   to the repository."
  [id cwd {:keys [base branch root]}]
  (let [repo (try (git cwd "rev-parse" "--show-toplevel")
                  (catch Exception _ (fail! :invalid-params (str cwd " is not inside a git repository"))))
        base (or base "HEAD")
        base-sha (git repo "rev-parse" "--verify" (str base "^{commit}"))
        repo-file (io/file repo)
        path (str (io/file (or root (str (.getParent repo-file) "/" (.getName repo-file) ".worktrees")) id))
        branch (or branch (str "task/" id))]
    (git repo "worktree" "add" "-b" branch path base-sha)
    {:repo repo :path path :branch branch :base base :base-sha base-sha}))

(defn worktree-changes
  "What a task changed in its worktree, relative to where it started."
  [{:keys [path base-sha]}]
  {:commits (vec (for [l (lines (git path "log" "--format=%H%x09%s" (str base-sha "..HEAD")))
                       :let [[sha subject] (str/split l #"\t" 2)]]
                   {:sha sha :subject (or subject "")}))
   :diff-stat (git path "diff" "--stat" base-sha)
   :files (lines (git path "diff" "--name-only" base-sha))
   :untracked (lines (git path "ls-files" "--others" "--exclude-standard"))
   :dirty (boolean (seq (git path "status" "--porcelain")))})

;; ---------------------------------------------------------------------------
;; Runs
;; ---------------------------------------------------------------------------

(defonce ^:private runs (atom {}))          ; task id -> {:cancel (atom false)}
(defonce ^:private by-session (atom {}))    ; session id -> task id

(defn- publish! [e] (events/publish! e))

(defn- now [] (System/currentTimeMillis))

(defn- run-check
  "Run the check command in the task's directory. Never throws."
  [{:keys [program args timeout-ms] :or {timeout-ms 120000}} cwd]
  (let [start (now)
        tail #(let [s (str %)] (subs s (max 0 (- (count s) 12000))))]
    (try
      (let [proc (p/process (into [program] args) {:out :string :err :string :dir cwd})
            done (.waitFor ^Process (:proc proc) timeout-ms TimeUnit/MILLISECONDS)]
        (if-not done
          (do (p/destroy-tree proc)
              {:status :timeout :exit-code nil :duration-ms (- (now) start)
               :output (str "the check did not finish in " timeout-ms "ms")})
          (let [{:keys [exit out err]} @proc]
            {:status (if (zero? exit) :succeeded :failed) :exit-code exit
             :duration-ms (- (now) start) :output (tail (str out (when (seq err) (str "\n" err))))})))
      (catch Exception e
        {:status :error :exit-code nil :duration-ms (- (now) start) :output (str (ex-message e))}))))

(defn- revision-prompt [check {:keys [exit-code output]}]
  (str "The check `" (check-command check) "` failed"
       (when exit-code (str " with exit code " exit-code))
       ". Revise your work so that it passes. Its output:\n\n" output))

(defn- next-event
  "The next event on the task's subscription, or nil after a short wait."
  [sub]
  (events/take! sub 200))

(defn- expire-requests!
  "Deny requests whose deadline passed without an answer."
  [id session-id]
  (doseq [{:keys [request-id deadline] turn-id :turn/id} (vals (:pending (task id)))
          :when (> (now) deadline)]
    (try (sessions/decide! session-id request-id :deny :turn-id turn-id :by "timeout"
                           :message "No answer from the parent in time.")
         (catch Exception _ nil))))

(defn- await-turn
  "Follow events until the turn completes. Records tool decisions, expires
   unanswered requests, and interrupts on cancel or the task deadline.
   Returns the turn result, or {:status :lost} if the session went away."
  [id sub session-id turn-id {:keys [cancel deadline details]}]
  (loop [interrupted? false]
    (let [e (next-event sub)]
      (when (and e (= session-id (:session/id e)))
        (case (:event e)
          :session/approval-requested (swap! details assoc (:request-id e) (:detail e))
          :session/approval-decided (publish! {:event :task/approval :task/id id :request-id (:request-id e)
                                               :tool (:tool e) :detail (get @details (:request-id e) "")
                                               :decision (:decision e) :by (:by e)})
          nil))
      (cond
        ;; a kernel that no longer knows the task (a reset) has nothing to report to
        (nil? (task id)) {:status :lost :answer nil :error "the task is gone"}
        (and e (= :session/turn-completed (:event e)) (= turn-id (:turn/id e))) (:result e)
        (and e (= session-id (:session/id e)) (#{:session/failed :session/closed} (:event e))) {:status :lost :answer nil :error (:error e)}
        :else
        (let [stop? (or @cancel (> (now) deadline))]
          (expire-requests! id session-id)
          (when (and stop? (not interrupted?))
            (try (sessions/interrupt! session-id turn-id) (catch Exception _ nil)))
          (recur (or interrupted? stop?)))))))

(defn- finish! [id status reason]
  (when-let [t (task id)]
    (when-let [wt (get-in t [:spec :worktree])]
      (when (.exists (io/file (:path wt)))
        (try (publish! {:event :task/changes :task/id id :changes (worktree-changes wt)})
             (catch Exception _ nil))))
    (publish! {:event :task/finished :task/id id :status status :reason reason}))
  (swap! runs dissoc id))

(defn- run-attempts!
  "Attempts from `first-n` until the check passes, attempts run out, or the
   task stops. `prompt` is the first attempt's prompt."
  [id sub session-id prompt first-n]
  (let [{:keys [spec]} (task id)
        {:keys [check max-attempts turn-timeout-ms task-timeout-ms cwd]} spec
        cancel (get-in @runs [id :cancel])
        deadline (+ (:created (task id)) task-timeout-ms)
        details (atom {})]
    (loop [n first-n prompt prompt]
      (let [{turn-id :turn/id} (sessions/prompt! session-id prompt :timeout-ms turn-timeout-ms)
            _ (publish! {:event :task/attempt-started :task/id id :attempt n :turn/id turn-id :prompt prompt})
            result (await-turn id sub session-id turn-id {:cancel cancel :deadline deadline :details details})
            turn (select-keys (merge {:answer nil :error nil} result) [:status :answer :error])]
        (publish! {:event :task/attempt-finished :task/id id :attempt n :turn turn})
        (cond
          @cancel (finish! id :cancelled "cancelled by the parent")
          (> (now) deadline) (finish! id :timed-out (str "the task ran past " task-timeout-ms "ms"))
          (= :timeout (:status turn)) (finish! id :timed-out (str "a turn ran past " turn-timeout-ms "ms"))
          (= :lost (:status turn)) (finish! id :failed (str "the session ended: " (:error turn)))
          (not= :completed (:status turn)) (finish! id :failed (str "the turn ended " (name (:status turn))
                                                                   (when (:error turn) (str ": " (:error turn)))))
          (nil? check) (finish! id :succeeded nil)
          :else
          (let [c (run-check check cwd)]
            (publish! {:event :task/check-finished :task/id id :attempt n :check c})
            (cond
              (= :succeeded (:status c)) (finish! id :succeeded nil)
              (not= :failed (:status c)) (finish! id :failed (str "the check could not run: " (:output c)))
              (>= (- n first-n -1) max-attempts) (finish! id :failed (str "the check still fails after "
                                                                          max-attempts " attempts"))
              :else (recur (inc n) (revision-prompt check c)))))))))

(defn- run!
  "The whole life of a task, on its own thread."
  [id]
  (let [sub-id [:task id]
        sub (events/subscribe! sub-id :since (events/current-seq))
        {:keys [spec title]} (task id)]
    (future
      (try
        (let [{session-id :session/id}
              (sessions/create! (cond-> {:provider (:provider spec) :cwd (:cwd spec) :title title
                                         :provider-options (get-in profiles [(:profile spec) (:provider spec)])}
                                  (:model spec) (assoc :model (:model spec))
                                  (:binary spec) (assoc :binary (:binary spec))))]
          (swap! by-session assoc session-id id)
          (publish! {:event :task/started :task/id id :session/id session-id})
          (let [opened (loop []
                         (let [e (next-event sub)]
                           (cond
                             (and e (= session-id (:session/id e)) (= :session/opened (:event e))) :opened
                             (and e (= session-id (:session/id e)) (= :session/failed (:event e))) (:error e)
                             @(get-in @runs [id :cancel]) "cancelled"
                             :else (recur))))]
            (if (= :opened opened)
              (run-attempts! id sub session-id (:prompt spec) 1)
              (finish! id :failed (str "the session did not open: " opened)))))
        (catch Throwable t
          (when-not (tm/finished? (task id))
            (finish! id :failed (or (ex-message t) (str (type t))))))
        (finally
          (events/unsubscribe! sub-id))))))

;; ---------------------------------------------------------------------------
;; Operations
;; ---------------------------------------------------------------------------

(defn- new-id [] (str "k-" (subs (str (random-uuid)) 0 6)))

(defn- clip [s n] (let [s (str/replace (str s) #"\s+" " ")] (if (> (count s) n) (str (subs s 0 (dec n)) "…") s)))

(defn- check-spec! [{:keys [prompt provider profile check max-attempts] :as spec}]
  (let [bad #(fail! :invalid-params %)]
    (when (str/blank? prompt) (bad ":prompt is required"))
    (when-not (#{:claude :codex} provider) (bad ":provider must be :claude or :codex"))
    (when-not (contains? profiles profile) (bad (str ":profile must be one of " (sort (keys profiles)))))
    (when (and check (not (string? (:program check)))) (bad ":check needs a :program"))
    (when-not (pos-int? max-attempts) (bad ":max-attempts must be a positive integer"))
    spec))

(defn spawn!
  "Start a task and return its id at once."
  [params]
  (let [spec (check-spec!
              (merge {:provider :claude :profile :read-only :cwd (:cwd sessions/defaults)
                      :max-attempts (if (:check params) 3 1)
                      :turn-timeout-ms (* 15 60 1000) :task-timeout-ms (* 60 60 1000)
                      :approval-timeout-ms (* 5 60 1000)}
                     params
                     ;; names may arrive as strings from JSON clients
                     (when-let [pv (:provider params)] {:provider (keyword (name pv))})
                     (when-let [pr (:profile params)] {:profile (keyword (name pr))})))
        id (new-id)
        spec (if-let [wt (:worktree spec)]
               (let [w (make-worktree! id (:cwd spec) (if (map? wt) wt {}))]
                 (assoc spec :worktree w :cwd (:path w)))
               (dissoc spec :worktree))]
    (publish! {:event :task/created :task/id id :title (or (:title spec) (clip (:prompt spec) 60))
               :spec (dissoc spec :title)})
    (swap! runs assoc id {:cancel (atom false)})
    (run! id)
    {:task/id id :status :pending}))

(defn answer!
  "The parent's decision on a request a task is waiting on."
  [{:keys [request-id decision message] id :task/id}]
  (let [{session-id :session/id :as t} (need-task! id)
        ;; ids are matched by their printed form: Codex's are numbers, and
        ;; command lines and JSON clients send everything as strings
        [request-id {turn-id :turn/id}]
        (or (some (fn [[k v]] (when (= (str k) (str request-id)) [k v])) (:pending t))
            (fail! :not-found (str "task " id " is not waiting on request " (pr-str request-id))))]
    (when-not (#{:allow :deny} decision) (fail! :invalid-params ":decision must be :allow or :deny"))
    (sessions/decide! session-id request-id decision :turn-id turn-id :by "parent" :message message)
    {:task/id id :request-id request-id :decision decision}))

(defn cancel! [id]
  (let [t (need-task! id)]
    (if-let [{:keys [cancel]} (get @runs id)]
      (do (reset! cancel true) {:task/id id :status :cancelling})
      (fail! :invalid-state (str "task " id " is " (name (:status t))) :task/id id))))

(defn follow-up!
  "Send another assignment to a finished task's session. Runs like a new set
   of attempts, with the same check and limits, and finishes again."
  [id prompt]
  (let [{:keys [status cleaned-up attempts] session-id :session/id} (need-task! id)]
    (when-not (contains? tm/finished-statuses status)
      (fail! :invalid-state (str "task " id " is still " (name status)) :task/id id))
    (when (or cleaned-up (nil? session-id) (not (#{:idle} (:status (sessions/session session-id)))))
      (fail! :invalid-state (str "task " id "'s session is not open") :task/id id))
    (swap! runs assoc id {:cancel (atom false)})
    (let [sub-id [:task id]
          sub (events/subscribe! sub-id :since (events/current-seq))]
      (publish! {:event :task/resumed :task/id id :prompt prompt})
      (future
        (try (run-attempts! id sub session-id prompt (inc (count attempts)))
             (catch Throwable t (finish! id :failed (or (ex-message t) (str (type t)))))
             (finally (events/unsubscribe! sub-id)))))
    {:task/id id :status :running}))

(defn clean-up!
  "Close the task's session and remove its worktree, keeping the branch. A
   worktree with uncommitted changes is kept unless :force is given. The task
   and its receipt stay."
  [id & {:keys [force]}]
  (let [{:keys [status spec] session-id :session/id} (need-task! id)
        wt (:worktree spec)
        present? (and wt (.exists (io/file (:path wt))))]
    (when-not (contains? tm/finished-statuses status)
      (fail! :invalid-state (str "task " id " is still " (name status) "; cancel it first") :task/id id))
    (when (and present? (not force) (seq (git (:path wt) "status" "--porcelain")))
      (fail! :invalid-state (str "the worktree " (:path wt) " has uncommitted changes; commit them, or pass :force to discard them")
             :task/id id))
    (when (and session-id (#{:idle :waiting :running :opening} (:status (sessions/session session-id))))
      (sessions/close! session-id))
    (when present?
      (apply git (:repo wt) (concat ["worktree" "remove"] (when force ["--force"]) [(:path wt)])))
    (publish! (cond-> {:event :task/cleaned-up :task/id id} present? (assoc :removed (:path wt))))
    (cond-> {:task/id id :status :cleaned-up}
      present? (assoc :removed (:path wt) :branch (:branch wt)))))

(defn wait
  "Block up to timeout-ms until :any of the tasks finishes (or needs input),
   or :all of them have. Returns what finished, what waits for the parent,
   and what still runs."
  [ids {:keys [mode timeout-ms]}]
  (doseq [id ids] (need-task! id))
  (let [deadline (+ (now) timeout-ms)
        snapshot (fn []
                   (let [ts (map task ids)]
                     {:finished (vec (keep #(when (tm/finished? %) (tm/receipt %)) ts))
                      :needs-input (vec (keep #(when (seq (:pending %))
                                                 {:task/id (:id %) :requests (vec (vals (:pending %)))})
                                              ts))
                      :running (vec (keep #(when-not (tm/finished? %) (:id %)) ts))}))]
    (loop []
      (let [{:keys [finished needs-input running] :as s} (snapshot)
            done? (case mode
                    :all (or (empty? running) (seq needs-input))
                    (or (seq finished) (seq needs-input)))]
        (if (or done? (> (now) deadline))
          s
          (do (Thread/sleep 100) (recur)))))))

;; ---------------------------------------------------------------------------
;; Installation
;; ---------------------------------------------------------------------------

(defn- permission-interceptor
  "Decide a task session's tool request from its profile, or mark the task
   as waiting for its parent. Runs after every other interceptor and leaves a
   decision someone else already made alone."
  [{:keys [request decision] session-id :session/id turn-id :turn/id :as ctx}]
  (when-let [id (get @by-session session-id)]
    (when-not decision
      (let [{:keys [spec]} (task id)]
        (case (profile-decision spec request)
          :allow (assoc ctx :decision :allow :by :tasks/profile)
          :deny (assoc ctx :decision :deny :by :tasks/deny-list
                       :message "Denied by the task's deny list.")
          (do (publish! {:event :task/needs-input :task/id id :request-id (:request-id request)
                         :turn/id turn-id :tool (:tool request) :detail (:detail request)
                         :deadline (+ (now) (:approval-timeout-ms spec))})
              nil))))))

(defn- mark-interrupted!
  "After a restart, tasks that were running have no runner left."
  [_]
  (doseq [[id t] (:tasks (events/view)) :when (not (tm/finished? t))]
    (when-not (get @runs id)
      (publish! {:event :task/finished :task/id id :status :interrupted :reason "the kernel restarted"}))))

(defn install!
  "Register the task commands, the permission interceptor and the restart
   observer. Called when the kernel loads this extension."
  []
  ;; a kernel that is just starting owns no runners
  (reset! runs {})
  (reset! by-session {})
  (register! :tasks/permission {:kind :interceptor :point :session/permission :order 1000
                                :doc "Profile decisions for task sessions; the rest wait for the parent"
                                :handler permission-interceptor})
  (register! :tasks/restart {:kind :observer :on #{:kernel/started} :observe mark-interrupted!})
  (register! :task/spawn {:kind :command :doc "Start a task; returns its :task/id at once"
                          :required [:prompt]
                          :params [:provider :model :cwd :title :profile :check :max-attempts :worktree
                                   :turn-timeout-ms :task-timeout-ms :approval-timeout-ms :binary]
                          :handler (fn [p _] (spawn! p))})
  (register! :task/get {:kind :command :doc "A task's receipt" :required [:task/id]
                        :handler (fn [p _] (tm/receipt (need-task! (:task/id p))))})
  (register! :task/list {:kind :command :doc "Every task, newest first, optionally only one :status"
                         :params [:status]
                         :handler (fn [{:keys [status]} _]
                                    (->> (vals (:tasks (events/view)))
                                         (filter #(or (nil? status) (= status (:status %))))
                                         (sort-by :created >)
                                         (mapv #(select-keys % [:id :title :status :created :updated :session/id]))))})
  (register! :task/wait {:kind :command
                         :doc "Wait up to :timeout-ms (default 60000, at most 300000) for :any (default) or :all of :task/ids"
                         :required [:task/ids] :params [:mode :timeout-ms]
                         :handler (fn [{:keys [mode timeout-ms] ids :task/ids} _]
                                    (when-not (and (sequential? ids) (seq ids))
                                      (fail! :invalid-params ":task/ids must be a non-empty list"))
                                    (wait ids {:mode (or mode :any)
                                               :timeout-ms (min 300000 (or timeout-ms 60000))}))})
  (register! :task/answer {:kind :command :doc "Allow or deny a request a task waits on"
                           :required [:task/id :request-id :decision] :params [:message]
                           :handler (fn [p _] (answer! p))})
  (register! :task/cancel {:kind :command :doc "Interrupt and stop a task" :required [:task/id]
                           :handler (fn [p _] (cancel! (:task/id p)))})
  (register! :task/follow-up {:kind :command :doc "Another assignment for a finished task's session"
                              :required [:task/id :prompt]
                              :handler (fn [p _] (follow-up! (:task/id p) (:prompt p)))})
  (register! :task/clean-up {:kind :command
                             :doc "Close a finished task's session and remove its worktree (the branch stays); :force discards uncommitted changes"
                             :required [:task/id] :params [:force]
                             :handler (fn [p _] (clean-up! (:task/id p) :force (:force p)))}))
