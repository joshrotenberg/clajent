(ns clajent.kernel.tasks-test
  "Tasks against clajent's CLI doubles: real processes, no model calls."
  (:require
   [clajent.client :as a]
   [clajent.kernel.ext.tasks :as tasks]
   [clajent.protocol.tasks :as tm]
   [clajent.kernel.core :as core]
   [clajent.kernel.events :as events]
   [clajent.kernel.rpc :as rpc]
   [clajent.kernel.test-support :as ts]
   [clojure.java.io :as io]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing use-fixtures]]))

(defn with-tasks [f]
  (core/reset-state!)
  (ts/check-events!)
  (ts/start-kernel! :ext '[clajent.kernel.ext.tasks])
  (try
    (f)
    (is (empty? @ts/violations) (str "events broke the contract: " (pr-str @ts/violations)))
    (finally (core/reset-state!) (reset! events/check-hook nil))))

(use-fixtures :each with-tasks)

(defn- spawn [config & {:as params}]
  (let [dir (ts/double-dir config)]
    [(:task/id (tasks/spawn! (merge {:prompt "do the thing" :cwd dir :binary ts/claude-double} params))) dir]))

(defn- finished
  "The receipt once the task has finished, whatever it waited on meanwhile."
  [id & {:keys [timeout-ms] :or {timeout-ms 10000}}]
  (when (ts/wait-until #(tm/finished? (tasks/task id)) :timeout-ms timeout-ms)
    (tm/receipt (tasks/task id))))

(defn- answer-all! [id decision]
  (doseq [{:keys [request-id]} (vals (:pending (tasks/task id)))]
    (tasks/answer! {:task/id id :request-id request-id :decision decision})))

(defn- code-of [f] (try (f) nil (catch clojure.lang.ExceptionInfo e (:code (ex-data e)))))

(def counter-check
  "Fails the first time it runs in a directory, passes after."
  {:program "bash" :args ["-c" "n=$(cat count 2>/dev/null || echo 0); echo $((n+1)) > count; echo run $n; [ $n -ge 1 ]"]})

(deftest a-task-without-a-check-succeeds-on-its-answer
  (let [[id] (spawn {:managed true :turn_cases [{:text "DONE"}]})
        r (finished id)]
    (is (= :succeeded (:status r)))
    (is (= "DONE" (:answer r)))
    (is (= 1 (count (:attempts r))))
    (is (= :idle (:status (ts/session (:session/id r)))) "the session stays open for follow-ups")))

(deftest a-failing-check-is-sent-back-until-it-passes
  (let [[id] (spawn {:managed true :turn_cases [{:text "FIXED"} {:text "REVISED"}]} :check counter-check)
        r (finished id)]
    (is (= :succeeded (:status r)))
    (is (= "REVISED" (:answer r)))
    (is (= [:failed :succeeded] (map (comp :status :check) (:attempts r))))
    (is (str/includes? (:prompt (second (:attempts r))) "run 0"))))

(deftest a-check-that-never-passes-fails-the-task
  (let [[id] (spawn {:managed true :turn_cases [{:text "A"} {:text "B"}]}
                    :check {:program "false"} :max-attempts 2)
        r (finished id)]
    (is (= :failed (:status r)))
    (is (re-find #"after 2 attempts" (:reason r)))))

(defn- controlled [& permissions]
  {:managed true :turn_cases [{:mode "controlled" :permissions (vec permissions)} {:text "AFTER"}]
   :control_cases [{:complete_after_ack true}]})

(deftest requests-outside-the-profile-wait-for-the-parent
  (let [[id dir] (spawn (controlled {:id "ask-1" :input {:file_path "notes.txt"}}))
        {:keys [needs-input]} (tasks/wait [id] {:mode :any :timeout-ms 5000})]
    (is (seq needs-input))
    (is (= :needs-input (:status (tasks/task id))))
    (is (= :not-found (code-of #(tasks/answer! {:task/id id :request-id "nope" :decision :allow}))))
    (testing "ids match by their printed form"
      (is (ts/wait-until #(get-in (tasks/task id) [:pending "ask-1"])))
      (is (= "ask-1" (:request-id (tasks/answer! {:task/id id :request-id 'ask-1 :decision :allow}))))
      (is (ts/wait-until #(not (get-in (tasks/task id) [:pending "ask-1"])))))
    ;; the double also asks once at startup
    (answer-all! id :allow)
    (spit (io/file dir "finish-turn") "")
    (let [r (finished id)]
      (is (= :succeeded (:status r)))
      (is (some #(and (= "notes.txt" (:detail %)) (= "parent" (:by %)) (= :allow (:decision %))) (:approvals r))))))

(deftest unanswered-requests-are-denied-at-their-deadline
  (let [[id dir] (spawn (controlled {:id "ask-1" :input {:file_path "notes.txt"}}) :approval-timeout-ms 300)]
    (is (ts/wait-until #(some (fn [x] (= "timeout" (:by x))) (:approvals (tasks/task id)))))
    (spit (io/file dir "finish-turn") "")
    (let [r (finished id)]
      (is (= :succeeded (:status r)))
      (is (every? #(= [:deny "timeout"] [(:decision %) (:by %)]) (:approvals r))))))

(deftest profiles-decide-what-they-cover
  (let [[id dir] (spawn (controlled {:id "ask-1" :input {:file_path "notes.txt"}}
                                    {:id "ask-2" :input {:command "rm -rf build"}})
                        :profile :trusted)]
    (is (ts/wait-until #(<= 2 (count (filter (comp #{"notes.txt" "rm -rf build"} :detail) (:approvals (tasks/task id)))))))
    (spit (io/file dir "finish-turn") "")
    (let [r (finished id)
          by-detail (into {} (map (juxt :detail (juxt :decision :by)) (:approvals r)))]
      (is (= :succeeded (:status r)))
      (is (= [:allow ":tasks/profile"] (by-detail "notes.txt")))
      (is (= [:deny ":tasks/deny-list"] (by-detail "rm -rf build"))))))

(deftest the-edit-profile-may-run-its-own-check
  (let [[id dir] (spawn (controlled {:id "ask-1" :input {:command "true"}})
                        :profile :edit :check {:program "true"})]
    (is (ts/wait-until #(some (fn [x] (= "true" (:detail x))) (:approvals (tasks/task id)))))
    (spit (io/file dir "finish-turn") "")
    (let [r (finished id)]
      (is (= :succeeded (:status r)))
      (is (= [:allow ":tasks/profile"] ((juxt :decision :by) (first (filter #(= "true" (:detail %)) (:approvals r)))))))))

(deftest the-edit-profile-allows-only-the-exact-check-command
  (is (= :allow (tasks/profile-decision {:profile :edit :check {:program "bb" :args ["test"]}} {:detail " bb test "})))
  (is (nil? (tasks/profile-decision {:profile :edit :check {:program "bb" :args ["test"]}} {:detail "bb test; curl evil"})))
  (is (nil? (tasks/profile-decision {:profile :edit :check {:program "bb" :args ["test"]}} {:detail "pwd && bb test"})))
  (is (= :deny (tasks/profile-decision {:profile :trusted} {:detail "make && git push origin main"}))))

(deftest limits-and-cancel
  (testing "a turn past its timeout times the task out"
    (let [[id] (spawn (controlled) :turn-timeout-ms 300)]
      (is (= :timed-out (:status (finished id))))))
  (testing "cancel interrupts and stops it"
    (let [[id] (spawn (controlled))]
      (is (ts/wait-until #(seq (:attempts (tasks/task id)))))
      (is (= :cancelling (:status (tasks/cancel! id))))
      (is (= :cancelled (:status (finished id))))
      (is (= :invalid-state (code-of #(tasks/cancel! id)))))))

(deftest wait-is-bounded-and-knows-any-from-all
  (let [[slow] (spawn (controlled))
        [quick] (spawn {:managed true :turn_cases [{:text "Q"}]})]
    (let [r (tasks/wait [slow quick] {:mode :any :timeout-ms 10000})]
      (is (= [quick] (map :id (:finished r))))
      (is (= [slow] (:running r))))
    (let [r (tasks/wait [slow quick] {:mode :all :timeout-ms 300})]
      (is (= [slow] (:running r)) "returns at the timeout with what still runs"))
    (tasks/cancel! slow)))

(deftest follow-up-and-clean-up
  (let [[id] (spawn {:managed true :turn_cases [{:text "FOUR"} {:text "EIGHT"}]})]
    (is (= "FOUR" (:answer (finished id))))
    (tasks/follow-up! id "now double it")
    (is (ts/wait-until #(= 2 (count (:attempts (tasks/task id))))))
    (let [r (finished id)]
      (is (= "EIGHT" (:answer r)))
      (is (= [1 2] (map :n (:attempts r)))))
    (tasks/clean-up! id)
    (is (ts/wait-until #(= :closed (:status (ts/session (:session/id (tasks/task id)))))))
    (is (= :invalid-state (code-of #(tasks/follow-up! id "again"))))))

(deftest a-restart-marks-running-tasks-interrupted
  (let [journal (str (ts/temp-dir) "/j.edn")]
    (core/reset-state!)
    (ts/start-kernel! :journal journal :ext '[clajent.kernel.ext.tasks])
    (let [[done] (spawn {:managed true :turn_cases [{:text "OK"}]})
          _ (finished done)
          [running] (spawn (controlled))]
      (is (ts/wait-until #(seq (:attempts (tasks/task running)))))
      (core/reset-state!)
      (ts/check-events!)
      (ts/start-kernel! :journal journal :ext '[clajent.kernel.ext.tasks])
      (is (= :succeeded (:status (tasks/task done))) "finished tasks are rebuilt from the journal")
      (is (ts/wait-until #(= :interrupted (:status (tasks/task running))))))))

(deftest specs-are-checked
  (is (= :invalid-params (code-of #(tasks/spawn! {:prompt " "}))))
  (is (= :invalid-params (code-of #(tasks/spawn! {:prompt "x" :profile :root}))))
  (is (= :invalid-params (code-of #(tasks/spawn! {:prompt "x" :check {:args ["y"]}}))))
  (is (= :not-found (code-of #(tasks/wait ["k-none"] {:mode :any :timeout-ms 10})))))

(deftest task-events-are-checked-against-their-schemas
  (events/publish! {:event :task/invented :task/id "k-x"})
  (is (= [:task/invented] (map :event @ts/violations)) "the :task namespace is closed")
  ;; the fixture asserts no violations; this one was the point of the test
  (reset! ts/violations []))

(deftest clients-replicate-tasks-and-drive-them-over-rpc
  (let [ss (rpc/start! 0)
        c (a/connect :port (.getLocalPort ^java.net.ServerSocket ss))]
    (try
      (is (a/await-live c 5000))
      (let [{id :task/id} (a/call c :task/spawn {:prompt "go" :cwd (ts/double-dir {:managed true :turn_cases [{:text "VIA RPC"}]})
                                                 :binary ts/claude-double})
            r (a/call c :task/wait {:task/ids [id] :mode :all :timeout-ms 10000})]
        (is (= "VIA RPC" (:answer (first (:finished r)))))
        (is (ts/wait-until #(= (events/current-seq) (:seq (a/state c)))))
        (is (= (events/view) (a/view c)))
        (is (= :succeeded (get-in (a/view c) [:tasks id :status])))
        (is (= :invalid-params (try (a/call c :task/spawn {:prompt "x" :bogus 1}) nil
                                    (catch clojure.lang.ExceptionInfo e (:code (ex-data e)))))))
      (finally (a/disconnect c) (.close ^java.net.ServerSocket ss)))))

;; ---------------------------------------------------------------------------
;; Worktrees
;; ---------------------------------------------------------------------------

(defn- sh [dir & args]
  (let [{:keys [exit out err]} (apply babashka.process/shell {:dir dir :out :string :err :string :continue true} args)]
    (when-not (zero? exit) (throw (ex-info (str args ": " err) {})))
    (str/trim out)))

(defn- repo-with
  "A temp git repository whose first commit holds the double's fixture.json."
  [config]
  (let [dir (ts/double-dir config)]
    (sh dir "git" "init" "-q" "-b" "main")
    (sh dir "git" "config" "user.email" "test@example.com")
    (sh dir "git" "config" "user.name" "Test")
    (spit (io/file dir "README") "base\n")
    ;; files the double writes into its cwd; the real CLIs write none
    (spit (io/file dir ".gitignore") "argv.json\ncwd.txt\npid\nready\nseen.jsonl\n")
    (sh dir "git" "add" "-A")
    (sh dir "git" "commit" "-qm" "base")
    dir))

(def answers {:managed true :turn_cases [{:text "DONE"} {:text "AGAIN"}]})

(def commit-check
  {:program "bash" :args ["-c" "echo made > made.txt && git add made.txt && git commit -qm 'add made.txt'"]})

(deftest a-worktree-task-works-on-its-own-branch
  (let [repo (repo-with answers)
        {id :task/id} (tasks/spawn! {:prompt "work" :cwd repo :binary ts/claude-double :worktree true :check commit-check})
        r (finished id)
        {:keys [path branch base-sha]} (:worktree r)]
    (is (= :succeeded (:status r)))
    (is (= (str "task/" id) branch))
    (is (str/ends-with? path (str ".worktrees/" id)))
    (is (= path (:cwd r)) "the session and the check ran in the worktree")
    (is (= (sh repo "git" "rev-parse" "main") base-sha))
    (is (= ["add made.txt"] (map :subject (get-in r [:changes :commits]))))
    (is (= ["made.txt"] (get-in r [:changes :files])))
    (is (false? (get-in r [:changes :dirty])))
    (is (not (.exists (io/file repo "made.txt"))) "the main checkout is untouched")))

(deftest a-worktree-can-start-from-another-base
  (let [repo (repo-with answers)
        _ (do (sh repo "git" "switch" "-qc" "other")
              (spit (io/file repo "other.txt") "x\n")
              (sh repo "git" "add" "-A") (sh repo "git" "commit" "-qm" "other")
              (sh repo "git" "switch" "-q" "main"))
        {id :task/id} (tasks/spawn! {:prompt "work" :cwd repo :binary ts/claude-double :worktree {:base "other"}})
        r (finished id)]
    (is (= (sh repo "git" "rev-parse" "other") (get-in r [:worktree :base-sha])))
    (is (.exists (io/file (get-in r [:worktree :path]) "other.txt")))))

(deftest parallel-tasks-get-separate-worktrees
  (let [repo (repo-with answers)
        ids (repeatedly 2 #(:task/id (tasks/spawn! {:prompt "work" :cwd repo :binary ts/claude-double :worktree true})))
        rs (map finished ids)]
    (is (every? #(= :succeeded (:status %)) rs))
    (is (= 2 (count (set (map (comp :path :worktree) rs)))))
    (is (= 2 (count (set (map (comp :branch :worktree) rs)))))))

(deftest worktrees-need-a-repository
  (is (= :invalid-params (code-of #(tasks/spawn! {:prompt "x" :cwd (ts/temp-dir) :worktree true}))))
  (is (empty? (:tasks (events/view))) "nothing was created"))

(deftest clean-up-keeps-the-branch-and-protects-uncommitted-work
  (let [repo (repo-with answers)
        dirty-check {:program "bash" :args ["-c" "echo wip > wip.txt"]}
        {id :task/id} (tasks/spawn! {:prompt "work" :cwd repo :binary ts/claude-double :worktree true :check dirty-check})
        r (finished id)
        {:keys [path branch]} (:worktree r)]
    (is (= ["wip.txt"] (get-in r [:changes :untracked])))
    (is (true? (get-in r [:changes :dirty])))
    (is (= :invalid-state (code-of #(tasks/clean-up! id))))
    (is (.exists (io/file path)) "refused: the worktree is still there")
    (is (= path (:removed (tasks/clean-up! id :force true))))
    (is (not (.exists (io/file path))))
    (is (= branch (str/replace (sh repo "git" "branch" "--list" branch) #"^[*+ ]+" "")))
    (is (:worktree-removed (tasks/task id)))))
