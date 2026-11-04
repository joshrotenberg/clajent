(ns cj.recipes.prepare-issue
  "Prepare one GitHub issue for work: a worktree and branch with an empty kickoff commit, pushed, and a draft pull request whose body is the issue's plan; print what was made as EDN. Pushes a branch and opens a draft PR; runs no implementation turn.

  Run from a checkout of the repository. The recipe:

  1. Reads the issue with gh.
  2. Refuses when the branch (default issue-NUMBER-title-slug) exists, here or
     on --remote (as the head of an open pull request does), or its worktree
     path (../REPO.worktrees/BRANCH, beside the main checkout) does.
  3. Takes the pull request body from --plan FILE, either a saved
     plan-issues result (the issue's entry under :plans) or a saved plan-issue
     result for this issue, written as plan-issue --markdown writes it.
     Without --plan it runs plan-issue's read-only planning turn (see cj doc
     plan-issue; --provider, --model, --user-settings, --ambient and
     --budget-usd apply to it) and stops, having created nothing, when the
     turn returns no plan (:status :failed) or stops at a provider usage
     limit (:status :interrupted).
  4. Creates the worktree on a new branch from --base (default the current
     HEAD), commits \"chore: start work on #NUMBER\" with no changes, pushes
     the branch to --remote (default origin) with its upstream set, and opens
     a draft pull request titled with the issue's title against the
     repository's default branch (clajent.worktree/prepare!). When a step
     after the worktree fails, the error's :created says what exists.
  5. Returns:

     {:issue 17 :title \"...\" :branch \"issue-17-...\"
      :worktree \"/abs/repo.worktrees/issue-17-...\"
      :base \"<sha>\" :kickoff \"<sha>\" :remote \"origin\"
      :pr {:number 42 :url \"https://github.com/o/r/pull/42\"}
      :plan-source :file           ; or :turn, with the turn's :plan-turn
      :pr-body \"## Summary ...\"}

  cj run work-issue NUMBER --worktree PATH, or --branch BRANCH --existing,
  then works the issue there with this pull request's body and comments in
  its prompt as the plan, and work-issues --plan runs a prepared issue on its
  branch rather than waiting on it."
  {:cj/args [{:name :issue :type :int :positional true :required true :doc "Issue number"}
             {:name :plan :type :string :doc "A saved plan-issues or plan-issue result holding the issue's plan"}
             {:name :branch :type :string :doc "Branch name (default issue-NUMBER-title-slug)"}
             {:name :base :type :string :doc "Commit the branch starts from (default HEAD)"}
             {:name :remote :type :string :default "origin" :doc "Remote to push the branch to"}
             {:name :repo :type :string :doc "OWNER/REPO when not the current repository"}
             {:name :provider :type :keyword :doc "claude or codex for the planning turn; overrides the tier's provider"}
             {:name :model :type :string :doc "Provider model name for the planning turn"}
             {:name :user-settings :type :boolean :doc "Load the user's personal Claude settings or Codex config in the planning turn"}
             {:name :ambient :type :boolean :doc "Run the planning turn with the machine's ambient context"}
             {:name :budget-usd :type :number :doc "Spend cap in US dollars for the planning turn"}]
   :cj/tier :default
   :cj/capabilities #{:read}
   :cj/examples ["cj run plan-issues 17 18 > plan.edn && cj run prepare-issue 17 --plan plan.edn"
                 "cj run prepare-issue 17"
                 "cj run prepare-issue 17 --remote upstream --branch fix-17"]}
  (:require [cj.recipes.plan-issue :as plan-issue]
            [cj.recipes.work-issue :as work-issue]
            [clajent.cli.config :as config]
            [clajent.cli.turn :as turn]
            [clajent.git :as git]
            [clajent.worktree :as worktree]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]))

(defn- invalid! [message data]
  (throw (ex-info message (assoc data :kind :invalid-input :argument :plan))))

(defn saved-plan
  "The issue's plan in the EDN file at path (relative to cwd): a plan-issues
  result's (get-in [:plans issue :plan]) or a plan-issue result's :plan when
  its :issue is issue. Throws :invalid-input otherwise."
  [cwd path issue]
  (let [f (let [f (io/file path)] (if (.isAbsolute f) f (io/file cwd path)))]
    (when-not (.isFile f) (invalid! (str "Plan file not found: " path) {:file path}))
    (let [data (try (edn/read-string {:default tagged-literal} (slurp f))
                    (catch Exception e (invalid! (str "Plan file is not valid EDN: " path ": " (ex-message e)) {:file path})))
          plan (cond (map? (:plans data)) (get-in data [:plans issue :plan])
                     (= issue (:issue data)) (:plan data))]
      (when-not (map? plan)
        (invalid! (str path " holds no plan for issue " issue) {:file path :issue issue}))
      plan)))

(defn kickoff-message [issue] (str "chore: start work on #" issue))

(defn -main [{:keys [issue repo provider model tier user-settings ambient budget-usd branch base remote] plan-file :plan}]
  (let [cwd (System/getProperty "user.dir")
        view (work-issue/issue-view issue cwd repo)
        branch (or branch (work-issue/default-branch issue view))
        path (worktree/default-path cwd branch)]
    (when (worktree/branch-exists? cwd branch)
      (throw (ex-info (str "Branch " branch " already exists") {:kind :already-exists :branch branch})))
    (when (.exists (io/file path))
      (throw (ex-info (str "Worktree path already exists: " path) {:kind :already-exists :path path})))
    ;; A branch pushed before, as an open pull request's head is, would fail
    ;; the push only after the planning turn and the worktree.
    (when-not (str/blank? (git/git cwd "ls-remote" "--heads" remote (str "refs/heads/" branch)))
      (throw (ex-info (str "Branch " branch " already exists on " remote)
                      {:kind :already-exists :branch branch :remote remote})))
    (let [[plan source turn-result]
          (if plan-file
            [(saved-plan cwd plan-file issue) :file nil]
            (let [fragment (config/tier tier {:provider provider :model model})
                  _ (turn/check-provider! (:provider fragment))
                  result (plan-issue/plan! cwd view {:issue issue :fragment fragment :tier tier
                                                     :user-settings (config/user-settings? "prepare-issue" user-settings)
                                                     :ambient ambient
                                                     :budget (turn/budget (config/budget-usd "prepare-issue" tier budget-usd))})]
              [(:plan result) :turn result]))]
      (if-not (and (map? plan) (or (nil? turn-result) (= :completed (:status turn-result))))
        (assoc (select-keys turn-result [:status :error :text :cost-usd :budget])
               :issue issue :plan-source source
               ;; A planning turn stopped at a usage limit stays :interrupted.
               :status (if (= :interrupted (:status turn-result)) :interrupted :failed)
               :error (or (:error turn-result) {:kind :no-plan :message "The planning turn returned no plan; nothing was created"}))
        (let [body (plan-issue/markdown issue plan)
              made (worktree/prepare! cwd {:branch branch :base base :path path :remote remote
                                           :message (kickoff-message issue)
                                           :title (get view "title") :body body :repo repo})]
          (cond-> {:issue issue :title (get view "title") :branch branch :worktree (:path made)
                   :base (:base made) :kickoff (:kickoff made) :remote (:remote made) :pr (:pr made)
                   :plan-source source :pr-body body}
            turn-result (assoc :plan-turn (select-keys turn-result [:status :provider :tier :cost-usd :budget]))))))))
