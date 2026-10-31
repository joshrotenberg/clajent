(ns cj.recipes.work-issues
  "Work several GitHub issues concurrently, each in its own git worktree; print the results as EDN. Does not commit, push, open PRs or remove worktrees.

  Run from a clean checkout of the repository. The recipe:

  1. Reads each issue and its comments with gh.
  2. Refuses to start when the checkout has uncommitted changes, an issue is
     given twice, or any worktree path or branch already exists. Nothing is
     created until every issue passes these checks.
  3. Creates one worktree per issue under --dir (default
     ../REPO.worktrees, next to the main checkout), at DIR/BRANCH on a new
     branch issue-NUMBER-title-slug from the current HEAD.
  4. Runs the work-issue turn in each worktree, --concurrency at a time
     (default 2), through clajent.task/map!. Each turn claims its worktree
     (clajent.worktree/claim!) while it runs; one a live process has claimed
     fails with :kind :worktree-claimed. Each turn has the same isolation,
     instructions, Stop gate and comments handling as work-issue (see cj doc
     work-issue): hermetic unless --ambient, with the worktree's own
     instruction files; :recipes work-issues {:user-settings true} in the
     user's cj.edn loads the user's settings, and a turn that fails on provider
     capacity runs once more on the tier's :fallback the same way. A failed
     issue does not stop the others.

     --budget-usd N, or :budget-usd under :recipes work-issues or on the tier
     in the user's ~/.config/cj/cj.edn (not a project's), caps the spend of
     all the turns together, as in work-issue. An issue whose turn starts
     holds a share of the budget: what is left, neither spent nor held by
     running turns, divided among the turns that can start alongside it,
     itself included: --concurrency less the issues holding a share, and no
     more than the issues that have not started. With --concurrency 1 the
     share is all that is left. Its Claude turns, the fallback and any
     continued after a usage limit included, get --max-budget-usd with what
     the share has left, and it returns the rest when it ends; so turns
     running together cannot spend more than the budget between them, beyond
     what a turn spends past its cap. An issue whose turn would start after
     the budget is spent is not run and has :status :failed :error {:kind
     :budget}, unless a usage limit stopped the run (below).

     A turn that stops at a provider usage limit (error kind :usage-limit;
     see cj doc work-issue) has :status :interrupted, and its worktree is
     kept as the turn left it, with partial, unchecked edits. The run then
     starts no further turn: those issues have :status :not-started. Turns
     already running finish. The result adds :status :interrupted and
     :stopped (below), and in a cj run, which is durable, the run stops with
     an error holding the result, so cj resume ID continues it.
     --wait-for-reset instead waits until 30 seconds after the limit's
     :resets-at, when the provider gave one and that is at most 6 hours away,
     and then continues the interrupted turn's native session on its tier,
     in its worktree as it was left, telling it that its previous turn was
     interrupted (clajent.durable/resume-note), and starts the rest. A turn
     that reported no session runs its prompt again. Codex gives no reset time, so a Codex
     limit stops the run; so does one that leaves the budget spent.
  5. Returns, with :issues in input order:

     {:base \"<sha>\" :dir \"/abs/repo.worktrees\" :concurrency 2
      :issues [{:issue 17 :worktree \"/abs/...\" :branch \"issue-17-...\"
                :status :completed :changes {...} :diff-stat [...]
                :gate {...} :cost-usd 0.85 ...}   ; work-issue's result
               {:issue 18 :worktree \"...\" :branch \"...\"
                :status :failed :error {:class ... :message ...}}]
      :cost-usd 1.70                  ; sum of the issues' :cost-usd
      :budget {:limit 5M :spent 1.70M}  ; only with a budget; BigDecimal
      :overlap {\"docs/API.md\" [17 18]} ; paths changed by more than one issue
      :cleanup [\"git worktree remove /abs/...\" \"git branch -D issue-17-...\"]
      :status :interrupted              ; only when a usage limit stopped the run
      :stopped {:kind :usage-limit         ; only when a usage limit stopped the run
                :resets-at \"2026-10-29T20:00:00Z\"  ; when the provider gave one
                :finished [17] :interrupted [18] :not-started [19]
                ;; outside a durable cj run, :hint, how to continue, instead
                :continue \"cj resume work-issues-20261029-153012-3fa2c1\"}}

  :overlap lists the merges to watch. Review each worktree and run the checks
  there before committing. :cleanup lists the commands that remove the
  worktrees and branches; run them yourself when you are done (remove a
  worktree before deleting its branch).

  Every cj run of work-issues is durable (:cj/durable; see cj skills cj): cj
  prints the run's id on stderr first and journals it. After an interruption,
  cj resume ID runs it again with the same arguments, issues (or wave) and
  base. The plan file is not read again, the checkout is not checked for
  changes again, a worktree already made is not created again (one an
  interrupted git worktree add left half made is finished), and an issue
  whose turn finished, failed or not, keeps its result without running
  again; its cost counts against the budget again. An issue whose turn was
  interrupted (the host died, or a usage limit stopped it), or that did not
  start (budget spent, usage limit, worktree claimed), runs in its worktree
  as it was left; one a usage limit stopped continues its native session as
  --wait-for-reset does, without a fallback turn. A turn a usage limit
  stopped is kept, so its cost counts against the budget again too, and the
  issue's result adds its :attempts and :cost-usd. When the budget is spent,
  or the worktree claimed, so that the stopped turn cannot continue, the
  issue has :status :failed, with :error {:kind :budget} or the claim's
  error, and keeps that turn's :session, its warning about partial,
  unchecked edits, and its :changes and :diff-stat; the run then completes,
  and the provider's own resume can continue that session in the worktree.
  When a worktree cannot be made, resume once the cause is fixed, or run
  :cleanup to give the run up: a resume after :cleanup does not make those
  worktrees again.

  --plan FILE, a saved cj run plan-issues result, takes the place of issue
  numbers and runs the plan's next wave not yet done. An issue is done when
  it is closed, or when a local branch issue-NUMBER-... has commits since it
  was created (per its reflog) and is merged into HEAD. Each later wave starts
  from the HEAD it is run on, so merge a wave before running the next. In the
  next wave not done, the issues without a local issue-NUMBER-... branch run,
  and so do prepared issues (see cj doc prepare-issue): a branch with an open
  draft pull request (gh pr list --head) whose head commit is the branch's
  tip, at least one commit, and no file changed relative to HEAD, whose
  worktree, if it has one, is clean and not claimed. A prepared issue runs on its branch in its worktree (created at
  DIR/BRANCH when there is none), keeps the kickoff commit, and diffs against
  the branch's HEAD, which its result reports as :base; it has :prepared?
  true. Any other issue with an unmerged branch, such as one whose turn
  failed or is still in review, does not run again and keeps the wave from
  being done; it is listed under :plan :waiting with a warning. Delete its
  worktree and branch to run it again. The result adds:

     :plan {:file \"/abs/plan.edn\" :wave 1 :waves 3  ; :wave counts from 0
            :prepared [17]   ; only when the wave has prepared issues
            :waiting [18]}   ; only when an issue has an unmerged branch
     :calibration {:issues [{:issue 17 :predicted [...] :changed [...]
                             :hits [...] :missed [...] :unused [...]}]
                   :hit-rate 0.75    ; changed paths the plans predicted
                   :precision 0.6}   ; predicted paths that changed

  and each issue's :pr-body, its plan as a draft pull request body (see
  plan-issue --markdown). :calibration covers the completed issues with a
  plan; its rates are nil when there is nothing to divide by. When every wave
  is done, or its issues not done all have a branch, the result is
  {:plan {...} :issues [] :warnings [...]}, with :wave nil when every wave is
  done."
  {:cj/args [{:name :issue :type :int :positional true :rest true :doc "Issue numbers"}
             {:name :plan :type :string :doc "A plan-issues result file; run its next wave not yet done"}
             {:name :concurrency :type :int :default 2 :doc "Turns run at once"}
             {:name :dir :type :string :doc "Directory for the worktrees (default ../REPO.worktrees)"}
             {:name :provider :type :keyword :doc "claude or codex; overrides the tier's provider"}
             {:name :repo :type :string :doc "OWNER/REPO when not the current repository"}
             {:name :model :type :string :doc "Provider model name; overrides the tier's model"}
             {:name :no-gate :type :boolean :doc "Do not attach the project's :stop check as a Stop hook"}
             {:name :user-settings :type :boolean :doc "Load the user's personal Claude settings or Codex config in the turns"}
             {:name :ambient :type :boolean :doc "Run the turns with the machine's ambient context instead of hermetic"}
             {:name :budget-usd :type :number :doc "Spend cap in US dollars for all the turns together"}
             {:name :wait-for-reset :type :boolean :doc "At a provider usage limit, wait for it to reset (up to 6 hours) instead of stopping"}]
   :cj/tier :default
   :cj/capabilities #{:edit}
   :cj/durable true
   :cj/examples ["cj run work-issues 17 18"
                 "cj run work-issues 17 18 19 --concurrency 3 --provider codex"
                 "cj run work-issues 17 18 --dir /tmp/worktrees"
                 "cj run work-issues 17 18 19 --budget-usd 5"
                 "cj run work-issues 17 18 19 --wait-for-reset"
                 "cj run work-issues --plan plan.edn"
                 "cj resume work-issues-20261029-153012-3fa2c1"]}
  (:require [cj.recipes.plan-issue :as plan-issue]
            [cj.recipes.work-issue :as work-issue]
            [clajent.cli.config :as config]
            [clajent.cli.runs :as runs]
            [clajent.cli.turn :as turn]
            [clajent.gh :as gh]
            [clajent.git :as git]
            [clajent.run :as run]
            [clajent.task :as task]
            [clajent.worktree :as worktree]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]))

(defn plan
  "One {:issue :view :branch :worktree} per issue, or throw :invalid-input /
  :already-exists before anything is created. prepared maps an issue to the
  existing branch it runs on (see prepared-branch); its item has :prepared?
  true, and :existing? true when a worktree already has the branch."
  ([cwd dir views] (plan cwd dir views {}))
  ([cwd dir views prepared]
   (let [issues (map first views)
         repeated (keys (filter #(< 1 (val %)) (frequencies issues)))]
     (when (seq repeated)
       (throw (ex-info "Issue given more than once" {:kind :invalid-input :issues (vec (sort repeated))})))
     (let [items (mapv (fn [[issue view]]
                         (if-let [branch (prepared issue)]
                           (let [existing (worktree/find cwd {:branch branch})]
                             {:issue issue :view view :branch branch :prepared? true :existing? (some? existing)
                              :worktree (or (:path existing) (.getPath (io/file dir branch)))})
                           (let [branch (work-issue/default-branch issue view)]
                             {:issue issue :view view :branch branch
                              :worktree (.getPath (io/file dir branch))})))
                       views)
           taken (vec (concat (for [{:keys [worktree existing?]} items
                                    :when (and (not existing?) (.exists (io/file worktree)))]
                                {:worktree worktree})
                              (for [{:keys [branch prepared?]} items
                                    :when (and (not prepared?) (not (str/blank? (git/git cwd "branch" "--list" branch))))]
                                {:branch branch})))]
       (when (seq taken)
         (throw (ex-info "Worktree path or branch already exists" {:kind :already-exists :existing taken})))
       items))))

(def max-concurrency "task/map!'s limit." 256)

(defn- shell-quote [s] (str "'" (str/replace (str s) "'" "'\\''") "'"))

(defn cleanup-commands
  "Commands that remove items' worktrees, then their branches (a branch checked
  out in a worktree cannot be deleted first). Paths are shell-quoted."
  [items]
  (vec (concat (map #(str "git worktree remove " (shell-quote (:worktree %))) items)
               (map #(str "git branch -D " (shell-quote (:branch %))) items))))

(defn- canonical [path] (.getCanonicalPath (io/file path)))

(defn- add-worktree!
  "Create item's worktree. In a step an earlier attempt of the durable run
  started (clajent.cli.runs/retry?), first take what its git worktree add
  left: git makes the branch before the worktree, so a killed add can leave
  the branch with no worktree, or a worktree still locked \"initializing\"
  with its checkout half done. A worktree at the path on the branch is kept,
  a half-made one is removed, and a branch still at base that no worktree has
  is checked out without -b."
  [cwd base {:keys [branch worktree prepared?]}]
  (let [retry? (runs/retry?)
        listed (when retry? (worktree/parse-list (git/git cwd "worktree" "list" "--porcelain" "-z")))
        at-path? #(= (canonical worktree) (canonical (:path %)))
        entry (first (filter at-path? listed))
        half-made? (= "initializing" (:lock entry))]
    (when half-made?
      (git/git cwd "worktree" "remove" "--force" "--force" worktree))
    (cond
      (and entry (not half-made?) (not (:prunable? entry)) (= branch (:branch entry))) nil
      prepared? (worktree/create! cwd {:branch branch :path worktree})
      (and retry? (worktree/branch-exists? cwd branch)
           (not-any? #(= branch (:branch %)) (remove at-path? listed))
           (= base (git/resolve-commit cwd (str "refs/heads/" branch))))
      (git/git cwd "worktree" "add" "-q" worktree branch)
      :else (git/git cwd "worktree" "add" "-q" "-b" branch worktree base))))

(defn add-worktrees!
  "Create each item's worktree on its new branch from base, or for a prepared
  item on its existing branch unless a worktree has it already. Each is a step
  of a durable cj run (clajent.cli.runs/step), so a resumed run creates none
  twice, and one an interrupted attempt left half made is finished. On a
  failure, throw with the cleanup commands for the worktrees already created."
  [cwd base items]
  (let [created (atom [])]
    (doseq [{:keys [issue existing?] :as item} items
            :when (not existing?)]
      (try
        (runs/step [:worktree issue] (fn [] (add-worktree! cwd base item) nil))
        (swap! created conj item)
        (catch Exception e
          (throw (ex-info (str "Could not create the worktree for issue " issue ": " (ex-message e))
                          (cond-> {:kind :worktree-failed :issue issue
                                   :created (mapv :issue @created) :cleanup (cleanup-commands @created)}
                            ;; The worktrees made are steps, which a resume does not make again.
                            (runs/context)
                            (assoc :hint (str "Fix the cause and cj resume the run (:run-id) to make the rest, or run"
                                              " :cleanup to give it up; a resume after :cleanup cannot make those"
                                              " worktrees again")))
                          e)))))))

(defn- changed-paths
  "Paths a worktree changed relative to base: tracked changes and untracked files,
  whatever the turn's status was. Empty when the worktree cannot be read."
  [{:keys [worktree]}]
  (try
    (let [s (git/status worktree)]
      (distinct (concat (map :path (:changes s)) (:untracked s))))
    (catch Exception _ [])))

(defn overlap
  "Paths changed in more than one issue's worktree (tracked or untracked), mapped
  to those issues."
  [results]
  (->> (for [{:keys [issue] :as r} results, path (or (:changed-paths r) (changed-paths r))] [path issue])
       (reduce (fn [m [path issue]] (update m path (fnil conj []) issue)) {})
       (filter #(< 1 (count (val %))))
       (into (sorted-map))))

(defn total-cost [results]
  (reduce + 0 (keep :cost-usd results)))

(defn- thrown [e]
  (cond-> {:class (.getName (class e)) :message (or (ex-message e) "")}
    (ex-data e) (assoc :data (ex-data e))))

(defn- work-one [cwd opts ctx {:keys [issue view branch worktree prepared?]}]
  (let [where (cond-> {:issue issue :worktree worktree :branch branch} prepared? (assoc :prepared? true))
        budget (:budget opts)]
    (try
      ;; The usage-limit and budget checks and the claim are inside the task,
      ;; so a durable run that stored this issue's result returns it without
      ;; them. A run stopped at a usage limit starts no turn, budget or not.
      (merge where
             (turn/item! ctx [:issue issue] where budget
                         (fn [interrupted]
                           (when-let [error (turn/stop-error (:limit opts))]
                             (throw (turn/skip (turn/not-started error))))
                           (turn/with-hold
                            budget #(throw (turn/skip {:status :failed :error %}))
                            (fn [hold]
                              (try
                                (worktree/with-worktree cwd {:path worktree :what (str "work-issues " issue)}
                                  (fn [_]
                                    ;; A prepared branch keeps its kickoff commit; its turn diffs against it.
                                    ;; A turn an earlier attempt left interrupted continues its session.
                                    (let [opts (cond-> (assoc opts :budget hold)
                                                 prepared? (assoc :base (git/resolve-commit worktree "HEAD"))
                                                 interrupted (assoc :resume interrupted))]
                                      (work-issue/work! worktree view (assoc opts :issue issue :branch branch)))))
                                ;; A worktree another process claimed starts no turn, so item! keeps
                                ;; what an interrupted turn left there.
                                (catch clojure.lang.ExceptionInfo e
                                  (throw (if (= :worktree-claimed (:kind (ex-data e)))
                                           (turn/skip {:status :failed :error (thrown e)})
                                           e)))))))))
      (catch Throwable e
        (assoc where :status :failed :error (thrown e))))))

(defn run-all!
  "Run every planned item in its worktree, concurrency at a time; results in
  input order. cwd is the checkout the recipe runs from. In a durable cj run
  (clajent.cli.runs/context) each issue is a step of that run. Each issue
  whose turn starts holds its share of opts' :budget (see
  clajent.cli.turn/reserve!)."
  [cwd items concurrency opts]
  (turn/expect! (:budget opts) (count items) concurrency)
  (let [work #(task/map! % {:concurrency concurrency} (partial work-one cwd opts) items)]
    (if-let [ctx (runs/context)]
      (work ctx)
      (let [record (run/run! {:name "work-issues" :input (mapv :issue items)} work)]
        (when-not (= :completed (:status record))
          (throw (ex-info "work-issues run did not complete" {:kind :run-failed :run (select-keys record [:status :error])})))
        (:value record)))))

(defn read-plan
  "The plan-issues result in file (relative to cwd): {:file absolute :data}.
  Throws :invalid-input when it is missing, is from a run a usage limit
  stopped, or has no :waves."
  [cwd file]
  (let [f (let [f (io/file file)] (if (.isAbsolute f) f (io/file cwd file)))]
    (when-not (.isFile f)
      (throw (ex-info (str "Plan file not found: " file) {:kind :invalid-input :argument :plan :file file})))
    (let [data (try
                 (edn/read-string {:default tagged-literal} (slurp f))
                 (catch Exception e
                   (throw (ex-info (str "Plan file is not valid EDN: " file ": " (ex-message e))
                                   {:kind :invalid-input :argument :plan :file file} e))))]
      ;; Such a result has no :waves: the issues it did not plan have unknown conflicts.
      (when (and (map? data) (= :interrupted (:status data)))
        (throw (ex-info (str "Plan file is the result of a plan-issues run a usage limit stopped, with issues not"
                             " planned; continue that run or plan them again: " file)
                        {:kind :invalid-input :argument :plan :file file})))
      (when-not (and (map? data) (vector? (:waves data)) (every? sequential? (:waves data)))
        (throw (ex-info "Plan file is not a plan-issues result with :waves" {:kind :invalid-input :argument :plan :file file})))
      {:file (.getCanonicalPath f) :data data})))

(defn next-wave
  "The first of waves with an issue whose (status issue) is not :done:
  {:wave index :issues [the :todo and :prepared issues] :waiting [the :started
  issues]}, with :prepared [the :prepared issues] when there are any, or nil
  when every wave is done. status is not called past that wave."
  [waves status]
  (reduce (fn [_ [i wave]]
            (let [statuses (mapv status wave)
                  of (fn [s] (vec (for [[n st] (map vector wave statuses) :when (s st)] n)))]
              (when (some #(not= :done %) statuses)
                (reduced (cond-> {:wave i :issues (of #{:todo :prepared}) :waiting (of #{:started})}
                           (seq (of #{:prepared})) (assoc :prepared (of #{:prepared})))))))
          nil
          (map-indexed vector waves)))

(defn- lines [s] (vec (remove str/blank? (map str/trim (str/split-lines s)))))

(defn- issue-branches [cwd issue]
  (lines (git/git cwd "branch" "--list" "--format=%(refname:short)" (str "issue-" issue "-*"))))

(defn- kickoff-only?
  "True when branch has commits of its own but changes no file relative to its
  merge base with HEAD, as a branch holding only prepare-issue's empty kickoff
  commit does."
  [cwd branch]
  (try
    (let [ref (str "refs/heads/" branch)
          base (str/trim (git/git cwd "merge-base" "HEAD" ref))
          tree #(str/trim (git/git cwd "rev-parse" (str % "^{tree}")))]
      (and (not= base (git/resolve-commit cwd ref)) (= (tree base) (tree ref))))
    (catch clojure.lang.ExceptionInfo _ false)))

(defn open-drafts
  "A function from branch to the open draft pull requests with that head
  branch (gh pr list --head), each asked of gh once."
  [cwd repo]
  (memoize (fn [branch]
             (filterv #(get % "isDraft")
                      (gh/pr-list (cond-> {:cwd cwd :head branch :state "open"
                                           :fields ["number" "url" "isDraft" "headRefOid"]}
                                    repo (assoc :repo repo)))))))

(defn prepared?
  "Whether branch is a prepared target: kickoff commits only (see
  kickoff-only?), its worktree, if any, clean and not claimed, and an open
  draft pull request in (drafts branch), which is asked last, whose head
  commit is the branch's tip. gh --head matches by name, forks included, so
  the tip check keeps a reused branch name or an unpushed local commit from
  counting."
  [cwd drafts branch]
  (let [entry (worktree/find cwd {:branch branch})]
    (boolean (and (not (:dirty? entry)) (not (:claimed? entry))
                  (kickoff-only? cwd branch)
                  (let [tip (git/resolve-commit cwd (str "refs/heads/" branch))]
                    (some #(= tip (get % "headRefOid")) (drafts branch)))))))

(defn prepared-branch
  "The local issue-NUMBER-... branch of issue that is a prepared target, or nil."
  [cwd drafts issue]
  (first (filter #(prepared? cwd drafts %) (issue-branches cwd issue))))

(defn- merged-work?
  "True when branch has moved since it was created (the oldest entry of its
  reflog) and every commit on it is in HEAD. A branch with no commits of its
  own is not merged work, even once HEAD has moved past it."
  [cwd branch]
  (let [tip (str/trim (git/git cwd "rev-parse" (str "refs/heads/" branch)))
        created (peek (lines (git/git cwd "reflog" "show" "--format=%H" (str "refs/heads/" branch))))]
    (and (some? created) (not= tip created)
         (str/blank? (git/git cwd "rev-list" "--max-count=1" (str "HEAD..refs/heads/" branch))))))

(defn issue-status
  "An issue's state for --plan: :done when a local issue-NUMBER-... branch is
  merged work or the issue is closed (state from view), :prepared when such a
  branch is a prepared target (prepared? with drafts), :started when such a
  branch exists otherwise, :todo when none does."
  [cwd view drafts issue]
  (let [branches (issue-branches cwd issue)]
    (cond (some #(merged-work? cwd %) branches) :done
          (= "CLOSED" (get (view issue) "state")) :done
          (some #(prepared? cwd drafts %) branches) :prepared
          (seq branches) :started
          :else :todo)))

(defn- waiting-warnings [{:keys [wave waiting]}]
  (for [n waiting]
    (str "#" n " has a local issue-" n "-... branch not merged into HEAD, so wave " wave
         " is not done; merge it or close the issue, or delete its worktree and branch to run it again")))

(defn pr-body
  "The issue's plan from plans (issue -> plan-issue result) as a draft pull
  request body, or nil without one."
  [plans issue]
  (let [p (get-in plans [issue :plan])]
    (when (map? p) (plan-issue/markdown issue p))))

(defn calibration
  "Predicted paths of each completed issue's plan against its :changed-paths:
  :hits, :missed (changed, not predicted) and :unused (predicted, unchanged),
  with :hit-rate (hits over changed paths) and :precision (hits over predicted
  paths) over all of them; nil rates when there is nothing to divide by."
  [plans results]
  (let [rows (vec (for [{:keys [issue status changed-paths]} results
                        :let [predicted (get-in plans [issue :plan "files"])]
                        :when (and (= :completed status) (sequential? predicted))
                        :let [changed (vec changed-paths) cs (set changed) ps (set predicted)]]
                    {:issue issue :predicted (vec predicted) :changed changed
                     :hits (filterv cs predicted)
                     :missed (filterv (complement ps) changed)
                     :unused (filterv (complement cs) predicted)}))
        hits (reduce + (map (comp count :hits) rows))
        rate (fn [k] (let [n (reduce + (map (comp count k) rows))] (when (pos? n) (double (/ hits n)))))]
    {:issues rows :hit-rate (rate :changed) :precision (rate :predicted)}))

(defn -main [{:keys [repo provider model tier no-gate user-settings ambient concurrency dir budget-usd wait-for-reset] issues :issue plan-file :plan}]
  (let [cwd (System/getProperty "user.dir")
        fragment (config/tier tier {:provider provider :model model})
        fallback (config/fallback tier {:provider provider :model model})
        budget (turn/budget (config/budget-usd "work-issues" tier budget-usd))]
    (turn/check-provider! (:provider fragment))
    (some-> fallback :fragment :provider turn/check-provider!)
    (when-not (<= 1 concurrency max-concurrency)
      (throw (ex-info (str "--concurrency must be from 1 to " max-concurrency)
                      {:kind :invalid-input :argument :concurrency :concurrency concurrency})))
    (when (= (boolean plan-file) (boolean (seq issues)))
      (throw (ex-info "Give issue numbers or --plan FILE, not both" {:kind :invalid-input :argument :issue})))
    (let [view (memoize #(work-issue/issue-view % cwd repo))
          drafts (open-drafts cwd repo)
          ;; A step, so a resumed durable run keeps the plan, wave and
          ;; worktrees it chose: it does not read the plan file again, or
          ;; check the checkout its worktrees may dirty. A plan may hold tags
          ;; the journal cannot keep, so the step keeps only what the result
          ;; uses of it: the report, each issue's :pr-body and predicted files.
          {:keys [wave dir base items plan-report pr-bodies plans]}
          (runs/step :plan
                     (fn []
                       (turn/check-clean! cwd)
                       (let [{plan-data :data :as saved} (when plan-file (read-plan cwd plan-file))
                             wave (when saved (next-wave (:waves plan-data) (partial issue-status cwd view drafts)))
                             issues (if saved (:issues wave) issues)
                             plans (:plans plan-data)
                             planned (cond-> {:wave wave}
                                       saved (assoc :plan-report (cond-> {:file (:file saved) :wave (:wave wave) :waves (count (:waves plan-data))}
                                                                   (seq (:prepared wave)) (assoc :prepared (:prepared wave))
                                                                   (seq (:waiting wave)) (assoc :waiting (:waiting wave)))
                                                    :pr-bodies (into {} (for [n issues :let [body (pr-body plans n)] :when body] [n body]))
                                                    :plans (into {} (for [n issues :let [files (get-in plans [n :plan "files"])]
                                                                          :when (sequential? files)]
                                                                      [n {:plan {"files" (vec files)}}]))))]
                         (if (and saved (empty? issues))
                           (assoc planned :items [])
                           (let [dir (.getCanonicalPath (if dir (io/file (let [f (io/file dir)] (if (.isAbsolute f) f (io/file cwd dir))))
                                                            (io/file (worktree/default-root cwd))))
                                 prepared (into {} (for [n (:prepared wave)] [n (prepared-branch cwd drafts n)]))]
                             (assoc planned :dir dir :base (str/trim (git/git cwd "rev-parse" "HEAD"))
                                    :items (plan cwd dir (mapv (fn [n] [n (view n)]) issues) prepared)))))))]
      (if (and plan-report (empty? items))
        {:plan plan-report :issues [] :warnings (vec (waiting-warnings wave))}
        (let [_ (add-worktrees! cwd base items)
              results (try
                        (run-all! cwd items concurrency
                                  {:base base :fragment fragment :tier tier :fallback fallback :no-gate no-gate
                                   :user-settings (config/user-settings? "work-issues" user-settings)
                                   :ambient ambient
                                   :budget budget
                                   :limit (turn/usage-limit wait-for-reset)})
                        (catch clojure.lang.ExceptionInfo e
                          (throw (ex-info (ex-message e) (assoc (ex-data e) :cleanup (cleanup-commands items)) e))))
              results (mapv #(if-let [body (get pr-bodies (:issue %))] (assoc % :pr-body body) %) results)
              ;; Outside a durable cj run the worktrees and branches stay, so
              ;; running the same issues again refuses them as existing.
              stopped (turn/stop-report results :issue (runs/id)
                                        (str "Not a durable cj run, so cj resume cannot continue it, and work-issues"
                                             " refuses these issues' existing branches. Continue each interrupted or"
                                             " not-started issue with cj run work-issue NUMBER --branch BRANCH"
                                             " --existing, after committing or discarding an interrupted one's"
                                             " partial edits, or run :cleanup and start again."))]
          (turn/finish!
           "work-issues"
           (turn/with-budget
            (cond-> {:base base :dir dir :concurrency concurrency
                     :issues results
                     :cost-usd (total-cost results)
                     :overlap (overlap results)
                     :cleanup (cleanup-commands items)
                     :warnings (vec (concat (when-let [w (:warning fallback)] [w]) (waiting-warnings wave)))}
              stopped (assoc :stopped stopped)
              plan-report (assoc :plan plan-report
                           :calibration (calibration plans (map #(assoc % :changed-paths (changed-paths %)) results))))
            budget (mapcat #(map :provider (:attempts %)) results))))))))
