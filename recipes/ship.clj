(ns cj.recipes.ship
  "Take worktrees that work-issue or work-issues left to reviewed pull requests marked ready, and with --merge merge them; print one result per pull request as EDN. Commits, pushes, opens or updates pull requests and marks them ready; with --merge, merges them and removes their worktrees and branches.

  Run from a checkout of the repository, usually the main one, whose project
  defines a check recipe (.cj/recipes/check.clj; cj project init writes one).
  Give the worktrees as paths, or --issues N (comma-separated or repeated) for
  the worktree on each issue's issue-N-... branch. Each must be a worktree of
  the repository on a branch, not the main checkout or the one ship runs from,
  not on --base or the branch --remote names as its default
  (refs/remotes/REMOTE/HEAD), and not claimed by a live process (a turn still
  running there).

  The branches go one at a time, in the order given. For each, in order, the
  branch stops at its first failure, with :state :failed, the :step and the
  :error, and the other branches go on:

  1. :commit. Commits the worktree's changes, new files included, with a
     conventional message from the issue's title: the title when it is a
     conventional subject, else feat: TITLE, or fix: TITLE for an issue
     labeled bug. The issue is N of an issue-N-... branch, else the work
     result's :issue. A clean worktree commits nothing; a dirty one with no
     issue stops with :kind :no-issue.
  2. :merge-main. Fetches --base (default main) from --remote (default
     origin) and merges it into the branch. A conflict aborts the merge and
     stops with :kind :merge-conflict and the :paths; a branch that then
     changes nothing relative to it stops with :kind :nothing-to-ship.
  3. :check. Runs the project's check recipe in the worktree as
     cj run check, with :recipes ship {:check-args [...]} from cj.edn, such
     as [\"--require-pod\"]. A report without :ok? true stops the branch with
     :kind :check-failed, so nothing is pushed.
  4. :push and :pr. Pushes the branch to --remote and finds its open pull
     request into --base from that branch of the remote's repository, such
     as the draft cj run prepare-issue opened (a fork's branch of the same
     name, or a pull request into another base, is not it); only when there
     is none does it open a draft one against --base, titled with the issue's title, whose body comes from the work
     result: the turn's summary, provider and cost, and the paths it changed
     that other issues of the same run changed too.
  5. :head. Waits until GitHub reports the pushed commit as the pull
     request's head, reading it up to 60 times 2 seconds apart, else stops
     with :kind :head-not-reported. A review never starts on an older head.
  6. :review and :address. Runs review-pr on the pull request in the
     worktree, on its :tier (:strong unless configured), then address-review
     on the review's findings of the --findings severities (default
     high,medium) on its tier. A review or address turn that does not
     complete stops the branch. An address turn that stops at a provider
     usage limit stops it with :kind :address-interrupted and leaves its
     partial edits in the worktree; under --durable, cj resume continues that
     turn's session on them, so leave them uncommitted. When the address turn
     changed files, commits them (fix: address review findings on #PR), runs
     the check again and pushes and waits for the head again.
  7. :result. With every branch that got this far: appends a Result section
     to the pull request's body (the findings and what was done with each,
     the last check's counts and the commit it ran on, the batch, choices
     waiting on a person, and the cost) between the lines
     <!-- cj ship: result --> and <!-- /cj ship: result -->, replacing the
     section an earlier ship run wrote there and keeping the rest of the body,
     and marks a draft ready (gh pr ready) unless a choice for a person holds
     it (below); a held pull request that is ready, as after an earlier run,
     is made a draft again (gh pr ready --undo). When --merge brings a branch
     up to REMOTE/BASE and checks it again, the section is written again, so
     its check is the merged commit's.

  Work results. The PR body, the cost and the choices come from the
  work-issue result of each worktree: --result FILE, a saved work-issue or
  work-issues result, or else the newest completed durable work-issues (or
  work-issue --durable) run whose result has that worktree, under cj runs'
  state directory. Without one, the body holds the issue reference only.

  Batches. With two or more branches past step 6, before step 7, ship makes a
  temporary branch from REMOTE/BASE in a worktree, merges each branch into it
  in order, runs the check there, and removes it. :batch reports :ok?, the
  commit of each branch it tested (:heads), the check, the first :conflict,
  and :any-order?: true when the merges were
  clean and no two branches change the same path (:shared lists those
  that do). Each pull request's Result says whether it merges with the others
  in any order or in the order listed. A batch that fails, by a conflict or a
  failing check, stops each of its branches at :step :batch with :kind
  :batch-failed: its Result says how, and its pull request stays, or is
  made, a draft. The failed batch is not stored as a step, so cj resume runs
  it again, from REMOTE/BASE as it is then. Before the batch, a branch whose
  worktree has moved past the commit it was prepared at, as when a fix was
  committed there after a failed batch, is checked, pushed and waited for at
  its new commit, and the batch tests that commit; a worktree with
  uncommitted changes then fails its branch with :kind :dirty-worktree.

  Merging (--merge). After step 7, the pull requests merge in order, each
  only when all of these hold, checked in code right before the merge:

  - the worktree has no uncommitted changes. Ship does not merge, check or
    push one that has, since a check there would not test the commit that
    merges;
  - the branch includes current REMOTE/BASE. A branch behind it, as one is
    after an earlier pull request of the batch merged, first merges it again,
    runs the check and pushes and waits for the head;
  - GitHub reports the branch's commit as the pull request's head;
  - the last check passed on that commit;
  - every selected finding is :fixed, or :declined with a reason;
  - for a batch, the batch passed, and the branch has no commit since the
    one the batch tested other than merges of REMOTE/BASE;
  - no choice for a person is open (below);
  - no GitHub check of the pull request (gh pr checks) fails, is pending or
    is in a state gh does not name; one with no checks passes this. Ship
    reads them last, once the others hold, up to 60 times 10 seconds apart
    while one is pending.

  A pull request that fails one has :state :blocked and :blockers, each with
  a :kind (:dirty-worktree, :merge-conflict, :nothing-to-ship, :behind-main, :head-not-reported,
  :check-not-passed, :unresolved-findings, :batch-failed, :batch-stale,
  :decision-open, :ci-failing, :ci-pending, :ci-unknown). One that passes is
  merged with gh pr merge --match-head-commit, by squash unless
  :recipes ship {:merge-method :merge}
  (or :rebase) in cj.edn says otherwise, and ship reads its state up to 30
  times 2 seconds apart until GitHub reports it merged. Then its worktree and
  local branch are removed, and :plugin-changed? says whether it changed
  plugin/, so that cj init is due; the result's :hint says so too. A pull
  request gh pr merge accepted that GitHub does not report merged, as when a
  merge queue holds it, has :state :queued and keeps its worktree and branch.

  Choices for a person. A finding the address turn declined with a reason,
  and the items under a heading or line in the work turn's summary that
  starts with Decisions, Choices or Open questions, are choices a person
  makes. They are listed under :waiting-on and in the Result section, and
  they hold that pull request as a draft with :state :held. With --merge, in
  a durable run (--durable), ship
  opens a gate, :pr-NUMBER, with the choices, merge or hold, and a
  recommendation (merge for declined findings, hold for the turn's own
  choices) in its data, and goes on with the other branches. The run then
  waits at the gate: cj runs lists it, cj dash and cj watch show it, and its
  summary has the :result so far. cj respond ID :pr-NUMBER merge (or hold)
  answers it from any shell, and cj resume ID continues: merge marks the
  pull request ready and lands it under the same rules, hold leaves it a
  draft with :state :held. Without --merge, or outside a durable run, there
  is no gate.

  Durable. With --durable, each step of each branch, the batch, the Result
  and the merge are steps of the run, so cj resume ID after a crash starts at
  the step it reached; a step that failed, such as a failing check, runs
  again. A run in which a branch failed ends :failed, not completed, and cj
  prints its summary with the result so far under :result, with each failed
  branch's :error (a failed check, a failed batch and an interrupted address
  turn have a :hint): commit the fix of a failed check in the branch's
  worktree, leave an interrupted address turn's edits as they are, then cj
  resume ID. The batch is a step keyed by the
  heads it tests, so a resume that prepares another branch tests a new batch.
  The merge step works out what is left from the branch: a resume after it
  merged REMOTE/BASE in runs the check on the new commit and pushes it.

  Returns, with :prs in the order given:

     {:base \"main\" :remote \"origin\" :merge? true :merge-method :squash
      :prs [{:pr 42 :url \"https://github.com/o/r/pull/42\" :state :merged
             :branch \"issue-17-...\" :worktree \"/abs/...\" :issue 17
             :opened? false                 ; true when ship opened it
             :head \"<sha>\"                  ; the commit it shipped
             :checks [{:ok? true :revision \"<sha>\"
                       :counts {:passed 8 :failed 0 :skipped 1} :skipped [:plugin]}]
             :review {:verdict \"comment\" :findings 3 :head \"<sha>\"}
             :findings {:selected 2 :severities [\"high\" \"medium\"]
                        :addressed [{:number 1 :severity \"high\" :file \"src/a.clj\"
                                     :status :fixed :note \"...\"}]}
             :cost-usd 1.2 :costs {:work 0.85 :review 0.12 :address 0.23}
             :waiting-on [{:kind :declined-finding :finding 3 ...}]  ; choices for a person
             :decision \"merge\"             ; the gate's answer
             :plugin-changed? false :cleanup {:path ... :branch-deleted? true}}
            {:pr 43 :state :held :gate {:path [:pr-43] :respond \"cj respond ID :pr-43 merge\"} ...}
            {:branch \"issue-18-...\" :state :failed :step :check :error {:kind :check-failed ...}}]
      :batch {:ok? true :prs [42 43] :heads {\"issue-17-...\" \"<sha>\" ...} :check {...}
              :any-order? true :shared {}}
      :cost-usd 2.4
      :status :completed}            ; :failed when a branch failed

  :state is :ready or :held without --merge, and with it :merged, :queued,
  :held or :blocked; :failed is a branch that stopped at a step. The main checkout is not
  updated, and remote branches are not deleted."
  {:cj/args [{:name :worktree :type :string :positional true :rest true
              :doc "Worktrees work-issue or work-issues left, in the order to ship"}
             {:name :issues :type :string :rest true
              :doc "Issue numbers whose issue-N-... worktrees to ship; comma-separated or repeated"}
             {:name :merge :type :boolean :doc "Merge each pull request that meets the merge conditions"}
             {:name :findings :type :string :default "high,medium"
              :doc "Comma-separated severities address-review takes: high, medium, low"}
             {:name :result :type :string :doc "A saved work-issue or work-issues result for the PR bodies"}
             {:name :remote :type :string :default "origin" :doc "Remote to fetch the base from and push to"}
             {:name :base :type :string :default "main" :doc "Branch the pull requests merge into"}
             {:name :repo :type :string :doc "OWNER/REPO when not the current repository"}
             {:name :provider :type :keyword :doc "claude or codex for the review and address turns"}
             {:name :model :type :string :doc "Provider model name for the review and address turns"}]
   :cj/capabilities #{:read :edit}
   :cj/examples ["cj run ship ../repo.worktrees/issue-17-fix-it"
                 "cj run ship --issues 17,18 --findings high,medium,low"
                 "cj run ship --issues 17 --issues 18 --merge --durable"
                 "cj run ship ../repo.worktrees/issue-17-fix-it --result work.edn"
                 "cj respond ship-20261031-120000-3fa2c1 :pr-42 merge"]}
  (:require [cj.recipes.address-review :as address-review]
            [cj.recipes.review-pr :as review-pr]
            [clajent.checks :as checks]
            [clajent.cli.config :as config]
            [clajent.cli.hooks :as hooks]
            [clajent.cli.runs :as runs]
            [clajent.cli.turn :as turn]
            [clajent.durable :as durable]
            [clajent.gh :as gh]
            [clajent.git :as git]
            [clajent.proc :as proc]
            [clajent.worktree :as worktree]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.walk :as walk]))

;; Settings and arguments

(def merge-methods "The values :recipes ship :merge-method takes." #{:squash :merge :rebase})

(defn settings
  "ship's settings from config: :merge-method (default :squash) and
  :check-args (default []) under :recipes ship. Throws :invalid-config."
  [config]
  (let [method (or (first (config/recipe-option config "ship" :merge-method)) :squash)
        args (or (first (config/recipe-option config "ship" :check-args)) [])]
    (when-not (merge-methods method)
      (throw (ex-info (str ":recipes ship :merge-method must be one of " (str/join " " (sort merge-methods))
                           ", got " (pr-str method))
                      {:kind :invalid-config :key :merge-method :value method})))
    (when-not (and (vector? args) (every? string? args))
      (throw (ex-info (str ":recipes ship :check-args must be a vector of strings, got " (pr-str args))
                      {:kind :invalid-config :key :check-args :value args})))
    {:merge-method method :check-args args}))

(defn- invalid! [message data]
  (throw (ex-info message (assoc data :kind :invalid-input))))

(defn parse-issues
  "Issue numbers from --issues values, each one number or several separated
  by commas."
  [values]
  (vec (for [v values
             part (str/split (str v) #",")
             :let [t (str/trim part)]
             :when (not (str/blank? t))]
         (or (some-> (re-matches #"[1-9][0-9]*" t) parse-long)
             (invalid! (str "--issues takes issue numbers, got " (pr-str t)) {:argument :issues :value t})))))

(defn branch-issue
  "N of an issue-N-... branch name, or nil."
  [branch]
  (some->> branch (re-matches #"issue-([0-9]+)-.*") second parse-long))

(defn- canonical [path] (.getCanonicalPath (io/file path)))

(defn- absolute [cwd path]
  (let [f (io/file path)] (canonical (if (.isAbsolute f) f (io/file cwd path)))))

(defn- remote-default
  "The branch remote names as its default (refs/remotes/REMOTE/HEAD), or nil."
  [cwd remote]
  (let [b (str/trim (git/git cwd "for-each-ref" "--format=%(symref:lstrip=3)" (str "refs/remotes/" remote "/HEAD")))]
    (when-not (str/blank? b) b)))

(defn targets
  "One {:worktree :branch} per worktree path, then per issue's issue-N-...
  worktree, refusing anything ship cannot work on (see the ns doc), such as a
  worktree on base or on remote's default branch, which ship would push to."
  [cwd {:keys [base remote]} paths issues]
  (let [here (canonical (str/trim (git/git cwd "rev-parse" "--show-toplevel")))
        protected (set (remove nil? [base (remote-default cwd remote)]))
        listed (remove :prunable? (worktree/list cwd))
        at (fn [p] (first (filter #(= (absolute cwd p) (canonical (:path %))) listed)))
        entries (vec (concat
                      (for [p paths]
                        (or (at p) (throw (ex-info (str "Not a worktree of this repository: " p)
                                                   {:kind :worktree-not-found :worktree p}))))
                      (for [n issues
                            :let [found (filter #(some-> (:branch %) (str/starts-with? (str "issue-" n "-"))) listed)]]
                        (case (count found)
                          1 (first found)
                          0 (throw (ex-info (str "No worktree is on an issue-" n "-... branch")
                                            {:kind :worktree-not-found :issue n :hint (str "cj run work-issue " n)}))
                          (throw (ex-info (str "More than one worktree is on an issue-" n "-... branch; give its path")
                                          {:kind :invalid-input :issue n :worktrees (mapv :path found)}))))))]
    (when (empty? entries) (invalid! "Give worktree paths or --issues N" {:argument :worktree}))
    (doseq [{:keys [path branch] :as e} entries]
      (cond
        (:main? e) (invalid! (str path " is the main checkout; ship takes the worktrees work-issue makes") {:worktree path})
        (= here (canonical path)) (invalid! (str path " is the checkout ship runs from") {:worktree path})
        (nil? branch) (invalid! (str path " has a detached HEAD") {:worktree path})
        (protected branch) (invalid! (str path " is on " branch ", the branch pull requests merge into")
                                     {:worktree path :branch branch})
        (:claimed? e) (throw (ex-info (str path " is claimed by a live process: " (get-in e [:owner :what]))
                                      {:kind :worktree-claimed :worktree path :owner (:owner e)}))))
    (when-let [repeated (seq (keep (fn [[b n]] (when (< 1 n) b)) (frequencies (map :branch entries))))]
      (invalid! "A worktree is given more than once" {:argument :worktree :branches (vec repeated)}))
    (mapv (fn [{:keys [path branch]}] {:worktree (canonical path) :branch branch}) entries)))

;; Work results

(defn work-entries
  "The per-worktree results in a saved work-issue or work-issues result, each
  with :overlap, the paths it changed that other issues of that run changed
  too, mapped to those issues."
  [value]
  (cond
    (and (map? value) (vector? (:issues value)))
    (for [r (:issues value) :when (and (map? r) (:worktree r))]
      (assoc r :overlap (into (sorted-map)
                              (for [[path issues] (:overlap value)
                                    :when (some #{(:issue r)} issues)]
                                [path (vec (remove #{(:issue r)} issues))]))))
    (and (map? value) (:worktree value)) [value]
    :else []))

(defn read-work-result
  "The work entries (see work-entries) of the saved result in file, relative
  to cwd. Throws :invalid-input when it is missing, not EDN or holds none."
  [cwd file]
  (let [f (io/file (absolute cwd file))]
    (when-not (.isFile f) (invalid! (str "--result file not found: " file) {:argument :result :file file}))
    (let [value (try (edn/read-string {:default tagged-literal} (slurp f))
                     (catch Exception e
                       (invalid! (str "--result is not EDN: " file ": " (ex-message e)) {:argument :result :file file})))
          entries (work-entries value)]
      (when (empty? entries)
        (invalid! (str file " is not a work-issue or work-issues result") {:argument :result :file file}))
      entries)))

(defn saved-work-results
  "The work entries of the completed durable work-issues and work-issue runs
  under root, newest run first."
  [root]
  (->> (try (durable/runs root) (catch Exception _ []))
       (filter #(and (= :completed (:status %)) (#{"work-issues" "work-issue"} (get-in % [:input :recipe]))))
       (sort-by #(str (:started-at %)) #(compare %2 %1))
       (mapcat #(work-entries (:value %)))))

(defn work-for
  "The first of entries whose :worktree is worktree, as the facts ship keeps."
  [entries worktree]
  (some-> (first (filter #(= worktree (some-> (:worktree %) canonical)) entries))
          (select-keys [:issue :title :summary :status :provider :tier :cost-usd :overlap])))

;; Git steps

(defn commit-message
  "A conventional commit subject from an issue view (\"title\", \"labels\"),
  or nil without a title."
  [{:strs [title labels]}]
  (when-not (str/blank? title)
    (if (re-find checks/conventional-subject title)
      title
      (str (if (some #(= "bug" (get % "name")) labels) "fix" "feat") ": " title))))

(defn commit!
  "Commit every change in checkout with message. Returns {:commit sha :head
  sha}, :commit nil when the checkout was clean."
  [checkout message]
  (if (str/blank? (git/git checkout "status" "--porcelain"))
    {:commit nil :head (git/resolve-commit checkout "HEAD")}
    (do (when-not message
          (throw (ex-info (str checkout " has changes to commit, but no issue to name the commit after")
                          {:kind :no-issue :worktree checkout})))
        (git/git checkout "add" "-A")
        (git/git checkout "commit" "-q" "-m" message)
        (let [sha (git/resolve-commit checkout "HEAD")] {:commit sha :head sha}))))

(defn- remote-base [{:keys [remote base]}] (str remote "/" base))

(defn- fetch-base! [checkout {:keys [remote base]}]
  (git/git checkout "fetch" "-q" "--no-tags" remote (str "+refs/heads/" base ":refs/remotes/" remote "/" base))
  (git/resolve-commit checkout (str remote "/" base)))

(defn- includes? [checkout commit]
  (= "0" (str/trim (git/git checkout "rev-list" "--count" (str "HEAD.." commit)))))

(defn- dirty
  "The paths git status reports changed or untracked in checkout."
  [checkout]
  (let [{:keys [changes untracked]} (git/status checkout)]
    (into (mapv :path changes) untracked)))

(defn- conflicted [checkout]
  (vec (remove str/blank? (str/split-lines (git/git checkout "diff" "--name-only" "--diff-filter=U")))))

(defn- merge-in!
  "Merge rev into checkout's branch; nil when it merged, else abort and
  return the conflicting paths."
  [checkout rev]
  (try (git/git checkout "merge" "-q" "--no-edit" rev) nil
       (catch clojure.lang.ExceptionInfo _
         (let [paths (conflicted checkout)]
           (try (git/git checkout "merge" "--abort") (catch clojure.lang.ExceptionInfo _ nil))
           paths))))

(defn merge-main!
  "Fetch REMOTE/BASE and merge it into checkout's branch when the branch does
  not include it. Returns {:main sha :merged? bool}. Throws :merge-conflict,
  or :nothing-to-ship when the branch then changes nothing."
  [checkout opts]
  (let [main (fetch-base! checkout opts)
        merged? (not (includes? checkout main))]
    (when merged?
      (when-let [paths (merge-in! checkout (remote-base opts))]
        (throw (ex-info (str "Merging " (remote-base opts) " into " checkout " conflicts in " (str/join ", " paths))
                        {:kind :merge-conflict :paths paths}))))
    (when (str/blank? (git/git checkout "diff" "--name-only" main "HEAD"))
      (throw (ex-info (str checkout " changes nothing relative to " (remote-base opts)) {:kind :nothing-to-ship})))
    {:main main :merged? merged?}))

(defn push!
  "Push checkout's branch to the remote, with its upstream set. Returns
  {:pushed sha :subject}."
  [checkout {:keys [remote]} branch]
  (git/git checkout "push" "-q" "-u" remote (str "refs/heads/" branch ":refs/heads/" branch))
  {:pushed (git/resolve-commit checkout "HEAD")
   :subject (str/trim (git/git checkout "log" "-1" "--format=%s"))})

(defn changed-paths
  "Paths rev, a branch or commit, changes relative to its merge base with
  REMOTE/BASE."
  [cwd opts rev]
  (vec (remove str/blank? (str/split-lines (git/git cwd "diff" "--name-only" (str (remote-base opts) "..." rev))))))

(defn- remote-head
  "The commit branch is at on the remote, or nil when the remote lacks it."
  [checkout {:keys [remote]} branch]
  (let [ref (str "refs/heads/" branch)]
    (some (fn [line] (let [[sha name] (str/split (str/trim line) #"\s+")] (when (= ref name) sha)))
          (str/split-lines (git/git checkout "ls-remote" remote ref)))))

(defn- untested
  "The commits checkout's HEAD has that neither tested, the head a batch
  tested, nor REMOTE/BASE has, merge commits aside: what HEAD brings that the
  batch did not test. Ship's own merges of REMOTE/BASE add none."
  [checkout opts tested]
  (vec (remove str/blank? (str/split-lines (git/git checkout "rev-list" "--no-merges" "HEAD"
                                                    (str "^" tested) (str "^" (remote-base opts)))))))

;; Checks

(defn run-check!
  "Run the project's check recipe in checkout as cj run check args, in a
  child process, and return the report it printed, or {:ok? false :error}
  when it printed none."
  [checkout args]
  (let [r (proc/run! {:argv (into [(hooks/cj-command) "run" "check"] args) :cwd checkout
                      :stdout-limit-bytes 16777216 :stderr-limit-bytes 1048576})
        out (str (get-in r [:stdout :text]))
        report (try (edn/read-string {:default tagged-literal} out) (catch Exception _ nil))]
    (if (and (map? report) (contains? report :ok?))
      report
      {:ok? false
       :error (str "cj run check printed no report (exit " (get-in r [:process :exit-code]) "): "
                   (let [err (str (get-in r [:stderr :text]) (:execution-error r))]
                     (subs err (max 0 (- (count err) 2000)))))})))

(defn check-summary
  "What ship keeps of a check report: :ok?, the :revision it ran on, and the
  :counts of passed, failed and skipped steps, with the :failed and :skipped
  step names."
  [report revision]
  (let [failed (vec (:failed report))
        skipped (vec (:skipped report))]
    (cond-> {:ok? (true? (:ok? report)) :revision revision
             :counts {:passed (max 0 (- (count (:steps report)) (count failed) (count skipped)))
                      :failed (count failed) :skipped (count skipped)}}
      (seq failed) (assoc :failed failed)
      (seq skipped) (assoc :skipped skipped)
      (:error report) (assoc :error (str (:error report))))))

(defn- checked [checkout {:keys [check-args]}]
  (let [revision (git/resolve-commit checkout "HEAD")]
    (check-summary (run-check! checkout check-args) revision)))

(defn- check! [checkout opts]
  (let [summary (checked checkout opts)]
    (when-not (:ok? summary)
      (throw (ex-info (str "The check failed on " (:revision summary))
                      {:kind :check-failed :check summary
                       :hint (if-let [id (runs/id)]
                               (str "Commit the fix in the worktree, then cj resume " id " runs the check again")
                               "Commit the fix in the worktree and run ship again")})))
    summary))

;; GitHub steps

(defn- gh-opts
  "Options for gh/pr-view and gh/pr-list, which take :repo."
  [cwd repo]
  (cond-> {:cwd cwd} repo (assoc :repo repo)))

(defn- repo-args [repo] (when repo ["--repo" repo]))

(defn- gh!
  "Run gh args in cwd with --repo repo in the argv; gh/run takes execution
  options only."
  [cwd repo args]
  (gh/run (into (vec args) (repo-args repo)) {:cwd cwd}))

(defn- pr-number [url] (some->> url (re-find #"/pull/([0-9]+)") second parse-long))

(defn- money [x] (format "$%.2f" (double x)))

(defn pr-body
  "A new pull request's body from the issue and the work facts (work-for)."
  [issue {:keys [summary provider tier status cost-usd overlap] :as work}]
  (str/join "\n"
            (concat ["## Summary" ""
                     (cond (nil? work) "No work-issue result was found for this branch."
                           (str/blank? summary) "The work result has no summary."
                           :else (str/trim summary))
                     ""]
                    (when issue [(str "Closes #" issue ".") ""])
                    (when work
                      (concat ["## Work" ""
                               (str "- Turn: " (if provider (name provider) "unknown provider")
                                    (when tier (str ", tier " (name tier)))
                                    (when status (str ", " (name status)))
                                    (when cost-usd (str ", " (money cost-usd))))]
                              (for [[path issues] overlap]
                                (str "- Also changed by " (str/join ", " (map #(str "#" %) issues)) ": `" path "`"))
                              [""])))))

(defn remote-repository
  "The repository remote's URL names, in address-review/repository-id's form
  (host/owner/name), or nil."
  [cwd remote]
  (address-review/repository-id (str/trim (git/git cwd "remote" "get-url" remote))))

(defn find-or-open-pr!
  "The open pull request from branch of the remote's repository into base,
  or a new draft one titled title with body. gh pr list --head matches the
  branch name only, so a pull request from a fork's branch of that name, or
  into another base, is not this one. Returns {:number :url :opened?}."
  [cwd {:keys [repo base remote]} branch title body]
  (let [head-repo (or (remote-repository cwd remote)
                      (throw (ex-info (str "The URL of remote " remote " names no GitHub repository, so its pull"
                                           " request cannot be told apart from a fork's")
                                      {:kind :unknown-head-repository :remote remote})))
        found (first (filter #(and (= branch (get % "headRefName"))
                                   (= base (get % "baseRefName"))
                                   (= head-repo (address-review/head-repository-id %)))
                             (gh/pr-list (assoc (gh-opts cwd repo) :head branch :state "open"
                                                :fields ["number" "url" "headRefName" "baseRefName"
                                                         "headRepository" "isDraft"]))))]
    (if found
      {:number (get found "number") :url (get found "url") :opened? false}
      (let [out (:out (gh! cwd repo ["pr" "create" "--draft" "--head" branch "--base" base
                                     "--title" title "--body" body]))
            url (last (remove str/blank? (map str/trim (str/split-lines (str out)))))]
        (when-not (pr-number url)
          (throw (ex-info (str "gh pr create printed no pull request URL: " (pr-str out)) {:kind :pr-not-opened})))
        {:number (pr-number url) :url url :opened? true}))))

(def head-polls "How many times ship reads a pull request's head after a push." 60)

(def head-poll-ms "How long ship waits between those reads." 2000)

(def merge-polls "How many times ship reads a pull request's state after gh pr merge." 30)

(def merge-poll-ms "How long ship waits between those reads." 2000)

(def ci-polls "How many times ship reads a pull request's checks before a merge while one is pending." 60)

(def ci-poll-ms "How long ship waits between those reads." 10000)

(defn sleep! [ms] (Thread/sleep (long ms)))

(defn wait-for-head!
  "Read the head of pull request number until it is sha, up to head-polls
  times head-poll-ms apart. Returns {:head sha :polls n}; throws
  :head-not-reported."
  [cwd {:keys [repo]} number sha]
  (loop [n 1]
    (let [head (get (gh/pr-view number (assoc (gh-opts cwd repo) :fields ["headRefOid"])) "headRefOid")]
      (cond
        (= sha head) {:head sha :polls n}
        (< n head-polls) (do (sleep! head-poll-ms) (recur (inc n)))
        :else (throw (ex-info (str "GitHub reports " head " as the head of PR " number ", not the pushed " sha
                                   ", after " n " reads")
                              {:kind :head-not-reported :pr number :sha sha :head head}))))))

;; Review turns

(defn- sub-args
  "Arguments for running recipe-name's -main from ship: its configured tier,
  else declared, and ship's --provider, --model and --repo."
  [cwd recipe-name declared {:keys [provider model repo]} more]
  (merge (cond-> {:tier (config/recipe-tier (config/load-config cwd) recipe-name nil declared)}
           provider (assoc :provider provider)
           model (assoc :model model)
           repo (assoc :repo repo))
         more))

(defn review-turn!
  "Run review-pr on a pull request in checkout, a worktree of its branch."
  [checkout args]
  (review-pr/review! checkout args))

(defn address-turn!
  "Run address-review (address-pr!) from the current directory with packet, a
  review-pr result, saved to a temporary file for its --review. args may hold
  :resume, an earlier :interrupted result to continue. The call is :full, so
  each :addressed entry keeps its :finding, which ship's decisions read."
  [packet args]
  (let [f (java.io.File/createTempFile "cj-ship-review-" ".edn")]
    (try (spit f (pr-str packet))
         (address-review/address-pr! (System/getProperty "user.dir") (assoc args :review (.getPath f) :full true))
         (finally (io/delete-file f true)))))

(defn- reviewed [result]
  (when-not (and (= :completed (:status result)) (sequential? (get-in result [:review "findings"])))
    (throw (ex-info "The review turn did not complete with findings"
                    {:kind :review-failed :status (:status result) :error (:error result)})))
  (select-keys result [:pr :repo :head :status :provider :tier :review :cost-usd]))

(defn- addressed
  "What ship keeps of an address-review result. One that stopped at a usage
  limit (:interrupted) keeps its :pr, :session and :tier, which continue it."
  [result]
  (when-not (#{:completed :nothing-to-do :interrupted} (:status result))
    (throw (ex-info "The address-review turn did not complete"
                    {:kind :address-failed :status (:status result) :error (:error result)})))
  (select-keys result [:pr :status :findings :addressed :summary :cost-usd :provider :tier :session :error :warnings]))

(defn- with-costs
  "result with :cost-usd the sum of its own and the earlier results'."
  [result earlier]
  (let [cs (keep :cost-usd (conj (vec earlier) result))]
    (cond-> result (seq cs) (assoc :cost-usd (reduce + cs)))))

;; Choices for a person and the merge rules

(defn- choice-heading? [line]
  (let [t (str/trim line)
        bare (-> t (str/replace #"^#{1,6}\s+" "") (str/replace #"^(\*\*|__)\s*" ""))]
    (boolean (and (< (count t) 80)
                  (or (str/starts-with? t "#") (re-find #"^(\*\*|__)" t) (str/ends-with? t ":"))
                  (re-find #"(?i)^(decisions?|choices|open questions)\b" bare)))))

(def ^:private list-item #"^\s*(?:[-*+]|[0-9]+[.)])\s+(.*\S)\s*$")

(defn summary-choices
  "The list items under each heading or line of summary that starts with
  Decisions, Choices or Open questions (a markdown heading, bold text, or a
  line ending in a colon), up to the next line that is neither an item nor
  blank. Items that say there are none are left out."
  [summary]
  (loop [lines (str/split-lines (str summary)) in? false acc []]
    (if-let [[line & more] (seq lines)]
      (let [item (second (re-matches list-item line))]
        (cond
          (choice-heading? line) (recur more true acc)
          (and in? item) (recur more true (cond-> acc
                                             (not (re-matches #"(?i)(none|n/?a|nothing)\b.*" item)) (conj item)))
          (and in? (str/blank? line)) (recur more true acc)
          :else (recur more false acc)))
      acc)))

(defn decisions
  "The choices for a person in a branch's results: each finding addressed
  declined with a reason, and each of summary-choices of the work turn's
  summary, with the recommended answer."
  [summary addressed]
  (vec (concat
        (for [{:keys [number finding status note]} addressed
              :when (and (= :declined status) (not (str/blank? note)))]
          {:kind :declined-finding :finding number :severity (get finding "severity") :file (get finding "file")
           :summary (get finding "summary") :reason note :recommendation "merge"})
        (for [c (summary-choices summary)]
          {:kind :turn-choice :choice c :recommendation "hold"}))))

(defn recommendation
  "The answer recommended for a set of decisions: hold when any recommends it."
  [ds]
  (if (some #(= "hold" (:recommendation %)) ds) "hold" "merge"))

(defn unresolved
  "Numbers of the addressed findings that are neither :fixed nor :declined
  with a reason."
  [addressed]
  (vec (for [{:keys [number status note]} addressed
             :when (not (or (= :fixed status) (and (= :declined status) (not (str/blank? note)))))]
         number)))

(defn merge-blockers
  "What keeps a pull request from merging, one map with :kind each; empty
  when it may merge. head is the branch's commit and pr-head the head GitHub
  reports; problem :dirty-worktree (with paths) when the worktree has
  uncommitted changes, or :merge-conflict (with paths) or :nothing-to-ship
  when merging REMOTE/BASE in again failed; check the last check; batch nil for a
  single branch, else with the :heads it tested by branch; untested the
  commits head brings that the batch did not test (see untested); decision
  the answer to decisions; ci the summary gh/pr-checks returns for the pull
  request, nil when it was not read. Its :state :pass and :none (no checks)
  do not block, :fail, :pending and :unknown do."
  [{:keys [head pr-head includes-main? problem paths check addressed branch batch untested decisions decision ci]}]
  (cond-> []
    (= :dirty-worktree problem) (conj {:kind :dirty-worktree :paths (vec paths)})
    (= :merge-conflict problem) (conj {:kind :merge-conflict :paths (vec paths)})
    (= :nothing-to-ship problem) (conj {:kind :nothing-to-ship})
    (not includes-main?) (conj {:kind :behind-main})
    (not= head pr-head) (conj {:kind :head-not-reported :head head :pr-head pr-head})
    (not (and (true? (:ok? check)) (= head (:revision check))))
    (conj {:kind :check-not-passed :head head :revision (:revision check) :ok? (boolean (:ok? check))})
    (seq (unresolved addressed)) (conj {:kind :unresolved-findings :findings (unresolved addressed)})
    (and batch (not (true? (:ok? batch)))) (conj {:kind :batch-failed})
    (and batch (or (not (contains? (:heads batch) branch)) (seq untested)))
    (conj {:kind :batch-stale :tested (get (:heads batch) branch) :commits (vec untested)})
    (and (seq decisions) (not= "merge" decision)) (conj {:kind :decision-open :decision decision})
    (= :fail (:state ci)) (conj {:kind :ci-failing :counts (:counts ci)})
    (= :pending (:state ci)) (conj {:kind :ci-pending :counts (:counts ci)})
    (= :unknown (:state ci)) (conj {:kind :ci-unknown :counts (:counts ci)})))

;; The Result section

(def result-marker
  "The line before the Result section ship writes."
  "<!-- cj ship: result -->")

(def result-end
  "The line after the Result section ship writes."
  "<!-- /cj ship: result -->")

(defn with-result
  "body with section between result-marker and result-end, in place of the
  section an earlier run wrote there (the last result-marker before the first
  result-end), else appended. What is outside the markers is kept as it is."
  [body section]
  (let [body (str body)
        block (str result-marker "\n" section "\n" result-end)
        end (str/index-of body result-end)
        start (when end (str/last-index-of body result-marker end))]
    (if start
      (str (subs body 0 start) block (subs body (+ end (count result-end))))
      (let [kept (str/trimr body)]
        (str (when-not (str/blank? kept) (str kept "\n\n")) block "\n")))))

(defn- one-line [s] (str/trim (str/replace (str s) #"\s+" " ")))

(defn- short-sha [sha] (subs (str sha) 0 (min 7 (count (str sha)))))

(defn check-line [{:keys [ok? revision counts failed]}]
  (str "Check " (if ok? "passed" "failed") " on `" (short-sha revision) "`: "
       (:passed counts 0) " passed, " (:failed counts 0) " failed, " (:skipped counts 0) " skipped"
       (when (seq failed) (str " (" (str/join ", " (map name failed)) ")"))
       "."))

(defn- location [{:strs [file line]}] (str file (when line (str ":" line))))

(defn- review-lines [review address]
  (let [total (count (get-in review [:review "findings"]))
        {:keys [selected severities]} (:findings address)]
    (concat
     [(str "- Review: " (get-in review [:review "verdict"] "no verdict") ", " total
           (if (= 1 total) " finding" " findings")
           (if (= :nothing-to-do (:status address))
             (str ", none of them " (str/join " or " (or severities [])) ".")
             (str ", " selected " addressed (" (str/join ", " severities) "):")))]
     (for [{:keys [number finding status note]} (:addressed address)]
       (str "  - " number ". [" (get finding "severity") "] `" (location finding) "`: " (name status)
            (when-not (str/blank? note) (str ". " (one-line note))))))))

(defn batch-line
  "What a batch says about the pull request number."
  [base {:keys [ok? prs check conflict any-order? shared]} number]
  (let [others (str/join ", " (map #(str "#" %) (remove #{number} prs)))]
    (cond
      conflict (str "Batch: merging the branches onto " base " in order (" (str/join ", " (map #(str "#" %) prs))
                    ") conflicts at #" (:pr conflict) " in " (str/join ", " (map #(str "`" % "`") (:paths conflict))) ".")
      (not ok?) (str "Batch: the branches merge onto " base " with " others ", but the check failed there"
                     (when check (str ": " (check-line check))) )
      any-order? (str "Batch: merges onto " base " with " others " in any order; the check passed on all of them.")
      :else (str "Batch: merges onto " base " with " others " in the order listed ("
                 (str/join ", " (map #(str "#" %) prs)) "); the check passed on all of them. They change the same "
                 (if (= 1 (count shared)) "file" "files") ": " (str/join ", " (map #(str "`" % "`") (keys shared))) "."))))

(defn decision-text [{:keys [kind finding severity file reason choice recommendation]}]
  (case kind
    :declined-finding (str "Finding " finding " [" severity "] `" file "` was declined: " (one-line reason)
                           " (recommended: " recommendation ")")
    (str (one-line choice) " (recommended: " recommendation ")")))

(defn- costs [{:keys [work review address]}]
  (into {} (for [[k x] [[:work (:cost-usd work)] [:review (:cost-usd review)] [:address (:cost-usd address)]]
                 :when (number? x)]
             [k x])))

(defn result-section
  "The Result section for a prepared branch p."
  [{:keys [base]} batch {:keys [checks review address decisions pr] :as p}]
  (let [cs (costs p)]
    (str/join "\n"
              (concat ["## Result" ""
                       (str "- " (check-line (peek checks)))]
                      (review-lines review address)
                      (when batch [(str "- " (batch-line base batch (:number pr)))])
                      (when (seq decisions)
                        (cons "- Waiting on a person:" (map #(str "  - " (decision-text %)) decisions)))
                      [(str "- Cost: " (if (seq cs)
                                         (str (money (reduce + (vals cs))) " ("
                                              (str/join ", " (for [[k x] cs] (str (name k) " " (money x)))) ")")
                                         "not reported")
                            ".")]))))

;; Branches

(defn- step!
  "(f) as the durable step key (clajent.cli.runs/step); an error thrown
  carries the step's name, key's first element, as ::step."
  [key f]
  (try (runs/step key f)
       (catch clojure.lang.ExceptionInfo e
         (throw (if (contains? (ex-data e) ::step) e (ex-info (ex-message e) (assoc (ex-data e) ::step (first key)) e))))))

(defn- in-worktree
  "A function that claims worktree for ship, calls f and releases it."
  [cwd worktree what f]
  (fn [] (worktree/with-worktree cwd {:path worktree :what what} (fn [_] (f)))))

(def ^:private stop-kinds
  "Error kinds a branch does not catch: the run itself is stopping."
  #{:durable-waiting :workflow-cancelled})

(defn- failed [p e]
  (let [data (ex-data e)]
    (when (stop-kinds (:kind data)) (throw e))
    (cond-> (assoc p :state :failed :step (::step data)
                   :error (merge {:message (ex-message e)}
                                 (select-keys data [:kind :paths :pr :sha :head :status :error :owner :worktree :hint])))
      (:check data) (update :checks (fnil conj []) (:check data))
      (::address data) (assoc :address (::address data)))))

(defn- address-step!
  "(f resume), the address turn, as the step [:address branch]. A turn that
  stops at a usage limit is stored like a finished one, so its session and
  cost are kept, and the branch stops with :kind :address-interrupted; its
  partial edits stay in worktree. When an earlier attempt of the durable run
  stored one, f runs again as [:address branch N], with resume that result, so
  the turn continues its session on those edits. The result adds the earlier
  turns' :cost-usd."
  [worktree branch f]
  (loop [n 0 earlier []]
    (let [ran? (volatile! false)
          result (step! (cond-> [:address branch] (pos? n) (conj n))
                        #(do (vreset! ran? true) (addressed (f (peek earlier)))))]
      (cond
        (not= :interrupted (:status result)) (with-costs result earlier)
        (not @ran?) (recur (inc n) (conj earlier result))
        :else (throw (ex-info "The address-review turn stopped at a provider usage limit"
                              {:kind :address-interrupted ::step :address ::address (with-costs result earlier)
                               :error (:error result) :worktree worktree
                               :hint (if (runs/id)
                                       (str "Once the limit resets, cj resume " (runs/id) " continues the turn;"
                                            " leave its partial edits in the worktree as they are")
                                       (str "The worktree holds the turn's partial, unchecked edits; discard them"
                                            " before running ship again, whose first step commits what it holds,"
                                            " or run it with --durable to continue such a turn"))}))))))

(defn- issue-facts [cwd repo issue]
  (select-keys (gh/issue-view issue (cond-> {:cwd cwd :fields ["number" "title" "labels"]} repo (assoc :repo repo)))
               ["number" "title" "labels"]))

(defn prepare-branch!
  "Steps 1 to 6 for one target; returns it with :state :prepared, or :failed."
  [cwd {:keys [repo findings] :as opts} {:keys [worktree branch issue work] :as target}]
  (let [p (atom (assoc target :checks []))
        in-wt #(in-worktree cwd worktree (str "ship " branch) %)]
    (try
      (let [view (when issue (step! [:issue branch] #(issue-facts cwd repo issue)))
            _ (step! [:commit branch 1] (in-wt #(commit! worktree (commit-message view))))
            _ (step! [:merge-main branch 1] (in-wt #(merge-main! worktree opts)))
            _ (swap! p update :checks conj (step! [:check branch 1] (in-wt #(check! worktree opts))))
            {:keys [pushed subject]} (step! [:push branch 1] (in-wt #(push! worktree opts branch)))
            title (or (get view "title") subject)
            pr (step! [:pr branch] #(find-or-open-pr! cwd opts branch title (pr-body issue work)))
            _ (swap! p assoc :pr pr :head pushed :title title)
            _ (step! [:head branch 1] #(wait-for-head! cwd opts (:number pr) pushed))
            review (step! [:review branch] #(reviewed (review-turn! worktree (sub-args cwd "review-pr" :strong opts {:pr (:number pr)}))))
            _ (swap! p assoc :review review)
            address (address-step! worktree branch
                                   #(address-turn! review (sub-args cwd "address-review" :default opts
                                                                    (cond-> {:pr (:number pr) :findings findings}
                                                                      % (assoc :resume %)))))
            _ (swap! p assoc :address address)
            fixes (step! [:commit branch 2]
                         (in-wt #(commit! worktree (str "fix: address review findings on #" (:number pr)))))]
        ;; The address turn is told not to commit; a commit it made anyway is shipped the same way.
        (when (not= pushed (:head fixes))
          (swap! p update :checks conj (step! [:check branch 2] (in-wt #(check! worktree opts))))
          (let [{again :pushed} (step! [:push branch 2] (in-wt #(push! worktree opts branch)))]
            (swap! p assoc :head again)
            (step! [:head branch 2] #(wait-for-head! cwd opts (:number pr) again))))
        (assoc @p :state :prepared
               :decisions (decisions (:summary work) (:addressed address))))
      (catch clojure.lang.ExceptionInfo e (failed @p e)))))

(defn refresh-branch!
  "A prepared branch p at the commit its worktree is at now. In a resumed
  durable run, prepare-branch!'s steps replay the head an earlier attempt
  pushed; a fix committed in the worktree since, as after a failed batch, is
  checked, pushed and waited for here, in steps keyed by that commit, so the
  batch tests it. Moved means HEAD has a commit, merges aside, that neither
  the prepared head nor REMOTE/BASE has (untested), so ship's own merges of
  REMOTE/BASE are not a move. A worktree with uncommitted changes fails the
  branch with :dirty-worktree; one already removed, as after its pull request
  merged, leaves p as it is. Returns p, with the new :head and check when it
  moved."
  [cwd opts {:keys [worktree branch pr head] :as p}]
  (try
    (let [now (when (.exists (io/file worktree))
                ((in-worktree cwd worktree (str "ship " branch)
                              #(if-let [paths (not-empty (dirty worktree))]
                                 (throw (ex-info (str worktree " has uncommitted changes; commit or discard them first")
                                                 {:kind :dirty-worktree :paths paths :worktree worktree}))
                                 (when (seq (untested worktree opts head))
                                   (git/resolve-commit worktree "HEAD"))))))]
      (if-not now
        p
        (let [check (step! [:check branch now] (in-worktree cwd worktree (str "ship " branch) #(check! worktree opts)))
              _ (step! [:push branch now] (in-worktree cwd worktree (str "ship " branch) #(push! worktree opts branch)))]
          (step! [:head branch now] #(wait-for-head! cwd opts (:number pr) now))
          (-> p (update :checks conj check) (assoc :head now)))))
    (catch clojure.lang.ExceptionInfo e (failed p e))))

(defn batch-heads
  "The commit each prepared branch of ps is at, by branch: the batch tests
  these, and its step key has them."
  [ps]
  (into (sorted-map) (for [{:keys [branch head]} ps] [branch head])))

(defn batch!
  "Merge the prepared branches ps, in order, into a temporary branch from
  REMOTE/BASE in its own worktree, run the check there unless a merge
  conflicts, and remove the worktree and branch. Returns the :batch report,
  with the commit of each branch it merged under :heads, so a branch that
  moves after it is not taken as tested (merge-blockers' :batch-stale).
  Each branch is its prepared :head (batch-heads), not its ref: on a resume, a
  branch an earlier attempt merged has no local branch left."
  [cwd opts ps id]
  (fetch-base! cwd opts)
  (let [name (str "ship-batch-" id)
        prs (mapv #(get-in % [:pr :number]) ps)
        heads (batch-heads ps)
        changed (for [{:keys [branch pr]} ps, path (changed-paths cwd opts (get heads branch))] [path (:number pr)])
        shared (->> changed
                    (reduce (fn [m [path n]] (update m path (fnil conj []) n)) {})
                    (filter #(< 1 (count (val %))))
                    (into (sorted-map)))]
    ;; A step an earlier attempt started may have left its worktree or branch.
    (when-let [e (worktree/find cwd {:branch name})] (worktree/remove! cwd (:path e) {:force? true}))
    (when (worktree/branch-exists? cwd name) (git/git cwd "branch" "-q" "-D" name))
    (let [{wt :path} (worktree/create! cwd {:branch name :base (remote-base opts)})]
      (try
        (let [conflict (reduce (fn [_ {:keys [branch pr]}]
                                 (when-let [paths (merge-in! wt (get heads branch))]
                                   (reduced {:pr (:number pr) :branch branch :paths paths})))
                               nil ps)
              check (when-not conflict (checked wt opts))]
          (cond-> {:prs prs :heads heads :ok? (boolean (and (not conflict) (:ok? check)))
                   :any-order? (boolean (and (not conflict) (:ok? check) (empty? shared)))
                   :shared shared}
            check (assoc :check check)
            conflict (assoc :conflict conflict)))
        (finally
          (worktree/remove! cwd wt {:force? true :delete-branch :force}))))))

(defn batch-step!
  "batch! for the prepared branches ps as the step [:batch HEADS], keyed by
  the heads it tests, so a resume that prepares a branch that failed before
  tests a new batch. A batch that fails is returned but not stored: the step
  fails, so cj resume runs it again."
  [cwd opts ps]
  (try (runs/step [:batch (batch-heads ps)]
                  #(let [b (batch! cwd opts ps (or (runs/id) (System/currentTimeMillis)))]
                     (if (:ok? b) b (throw (ex-info "The batch failed" {:kind :batch-failed ::batch b})))))
       (catch clojure.lang.ExceptionInfo e
         (or (::batch (ex-data e)) (throw e)))))

(defn- write-result!
  "Write p's Result section into its pull request's body (with-result).
  Returns the view of the pull request it read, with \"body\" and \"isDraft\"."
  [cwd {:keys [repo] :as opts} batch p]
  (let [number (get-in p [:pr :number])
        view (gh/pr-view number (assoc (gh-opts cwd repo) :fields ["body" "isDraft"]))]
    (gh! cwd repo ["pr" "edit" (str number) "--body" (with-result (get view "body") (result-section opts batch p))])
    view))

(defn finish!
  "Step 7 for a prepared branch p: the Result section in its pull request's
  body, and, when ready?, a draft marked ready. A pull request that is not to
  be ready (ready? false), as one a decision holds, is left a draft, or made
  one again (gh pr ready --undo) when it is ready, as after an earlier run."
  [cwd {:keys [repo] :as opts} batch p ready?]
  (let [number (get-in p [:pr :number])
        view (write-result! cwd opts batch p)
        draft? (boolean (get view "isDraft"))]
    (cond
      (and ready? draft?) (gh! cwd repo ["pr" "ready" (str number)])
      (and (not ready?) (not draft?)) (gh! cwd repo ["pr" "ready" (str number) "--undo"]))
    {:was-draft? draft? :ready? (boolean ready?)}))

(defn- merge-flag [method] (str "--" (name method)))

(defn- await-merged!
  "Read pull request number's state until it is MERGED, up to merge-polls
  times merge-poll-ms apart. gh pr merge exits 0 when it only queues the
  merge (a merge queue, or a merge GitHub defers). Returns whether it merged."
  [cwd {:keys [repo]} number]
  (loop [n 1]
    (let [merged? (= "MERGED" (get (gh/pr-view number (assoc (gh-opts cwd repo) :fields ["state"])) "state"))]
      (cond
        merged? true
        (< n merge-polls) (do (sleep! merge-poll-ms) (recur (inc n)))
        :else false))))

(defn- await-checks!
  "The :state and :counts of pull request number's GitHub checks
  (gh/pr-checks), read up to ci-polls times ci-poll-ms apart while one is
  pending."
  [cwd {:keys [repo]} number]
  (loop [n 1]
    (let [ci (select-keys (gh/pr-checks number (gh-opts cwd repo)) [:state :counts])]
      (if (and (= :pending (:state ci)) (< n ci-polls))
        (do (sleep! ci-poll-ms) (recur (inc n)))
        ci))))

(defn land!
  "Merge the ready pull request of p when merge-blockers finds nothing, after
  bringing its branch up to REMOTE/BASE when it is behind; then, once GitHub
  reports it merged, remove its worktree and branch. GitHub's checks are read
  (await-checks!) right before the merge, once nothing else blocks it, and
  are part of the rules then. Returns {:state :merged
  ...}; throws :merge-blocked, with ::blocked holding :blockers and any new
  :check, when it does not merge, and :merge-queued, with ::queued, when gh
  pr merge succeeded but GitHub did not report the pull request merged. A
  check this call ran is written into the Result section before the merge,
  so the section's check is the one at the head that merges.

  What remains to do follows from the branch, not from what this call did,
  so a retry after a crash finishes it: the check runs unless one at HEAD
  passed, the push runs unless the remote has HEAD, and the head wait runs
  until GitHub reports HEAD. A worktree with uncommitted changes is not
  merged with REMOTE/BASE, checked or pushed: a check there would test those
  changes while HEAD is what merges, so it blocks as :dirty-worktree."
  [cwd {:keys [repo merge-method] :as opts} batch decision
   {:keys [worktree branch pr head checks address decisions] :as p}]
  (let [number (:number pr)
        state #(gh/pr-view number (assoc (gh-opts cwd repo) :fields ["state" "headRefOid"]))
        cleanup! #(try (select-keys (worktree/remove! cwd worktree {:delete-branch :force})
                                    [:path :branch :branch-deleted? :branch-error])
                       (catch clojure.lang.ExceptionInfo e {:path worktree :error (ex-message e)}))]
    (if (= "MERGED" (get (state) "state"))
      ;; An earlier attempt merged it and stopped before it finished.
      {:state :merged :head head :merge-method merge-method :cleanup (when (.exists (io/file worktree)) (cleanup!))}
      (let [facts ((in-worktree
                    cwd worktree (str "ship " branch)
                    (fn []
                      (let [main (fetch-base! worktree opts)
                            changes (dirty worktree)
                            up (if (seq changes)
                                 {:problem :dirty-worktree :paths changes}
                                 (try (merge-main! worktree opts)
                                      (catch clojure.lang.ExceptionInfo e
                                        (if (#{:merge-conflict :nothing-to-ship} (:kind (ex-data e)))
                                          {:problem (:kind (ex-data e)) :paths (:paths (ex-data e))}
                                          (throw e)))))
                            now (git/resolve-commit worktree "HEAD")
                            prior (last (filter #(= now (:revision %)) checks))
                            fresh (when-not (or prior (:problem up)) (checked worktree opts))
                            check (or prior fresh)
                            on-remote? (= now (remote-head worktree opts branch))
                            pushed? (and (not on-remote?) (not (:problem up)) (:ok? check)
                                         (do (push! worktree opts branch) true))]
                        (assoc up :check check :fresh fresh :head now :on-remote? (or on-remote? pushed?)
                               :includes-main? (includes? worktree main)
                               :untested (when-let [tested (get-in batch [:heads branch])]
                                           (untested worktree opts tested))
                               :plugin-changed? (boolean (seq (str/trim (git/git worktree "diff" "--name-only"
                                                                                 (str (remote-base opts) "...HEAD")
                                                                                 "--" "plugin/")))))))))
            pr-head (let [reported (get (state) "headRefOid")]
                      (if (and (:on-remote? facts) (not= reported (:head facts)))
                        (:head (wait-for-head! cwd opts number (:head facts)))
                        reported))
            rules {:head (:head facts) :pr-head pr-head
                   :includes-main? (:includes-main? facts)
                   :problem (:problem facts) :paths (:paths facts)
                   :check (or (:check facts) (peek checks)) :addressed (:addressed address)
                   :branch branch :batch batch :untested (:untested facts)
                   :decisions decisions :decision decision}
            others (merge-blockers rules)
            ;; GitHub's checks last, right before the merge: no wait on them when something else blocks.
            ci (when (empty? others) (await-checks! cwd opts number))
            blockers (if ci (merge-blockers (assoc rules :ci ci)) others)
            fresh (:fresh facts)]
        (when (or (seq blockers) (nil? ci))
          (throw (ex-info (str "PR " number " was not merged") {:kind :merge-blocked
                                                               ::blocked (cond-> {:blockers blockers}
                                                                           fresh (assoc :check fresh))})))
        (when fresh (write-result! cwd opts batch (update p :checks conj fresh)))
        (gh! cwd repo ["pr" "merge" (str number) (merge-flag merge-method) "--match-head-commit" (:head facts)])
        (when-not (await-merged! cwd opts number)
          (throw (ex-info (str "gh pr merge accepted PR " number ", but GitHub does not report it merged")
                          {:kind :merge-queued
                           ::queued (cond-> {:head (:head facts) :merge-method merge-method}
                                      fresh (assoc :check fresh))})))
        (cond-> {:state :merged :head (:head facts) :merge-method merge-method
                 :plugin-changed? (:plugin-changed? facts) :cleanup (cleanup!)}
          fresh (assoc :check fresh))))))

(defn gate-key
  "The key of the gate that holds pull request number: :pr-NUMBER."
  [number]
  (keyword (str "pr-" number)))

(defn- gate-message [{:keys [pr branch decisions]}]
  (str "PR #" (:number pr) " (" branch ") has " (count decisions)
       (if (= 1 (count decisions)) " choice" " choices") " for a person before it merges: "
       (str/join "; " (map decision-text decisions))
       ". Answer merge to merge it under the merge rules, or hold to leave it open. Recommended: "
       (recommendation decisions) "."))

(defn decide!
  "The answer to p's decisions: \"merge\" when it has none. In a durable run,
  the choice of its gate (gate-key), or {:gate {...}} while it waits; outside
  one, {:decision nil}."
  [p]
  (let [ds (:decisions p)
        number (get-in p [:pr :number])]
    (cond
      (empty? ds) {:decision "merge"}
      (runs/context)
      (try {:decision (durable/gate! (runs/context)
                                     {:key (gate-key number) :message (gate-message p) :choices ["merge" "hold"]
                                      :data {:pr number :url (get-in p [:pr :url]) :branch (:branch p)
                                             :decisions ds :recommendation (recommendation ds)}})}
           (catch clojure.lang.ExceptionInfo e
             (if (= :durable-waiting (:kind (ex-data e)))
               {:gate {:path (:gate (ex-data e))
                       :respond (str "cj respond " (runs/id) " " (gate-key number) " " (recommendation ds))}}
               (throw e))))
      :else {:decision nil})))

(defn finish-branch!
  "Step 7 for a prepared branch p, after its decision: with --merge, decide!;
  without it, a branch with decisions is held. Writes the Result section, and
  marks the pull request ready unless a decision holds it, so a held pull
  request stays a draft. Returns p with :state :ready or :held, or :failed."
  [cwd opts merge? batch p]
  (try
    (let [ds (:decisions p)
          {:keys [decision gate]} (if (and merge? (seq ds)) (decide! p) {})
          ready? (or (empty? ds) (= "merge" decision))
          p (cond-> p decision (assoc :decision decision) gate (assoc :gate gate))]
      ;; ready? is in the key: a pull request held on one attempt is marked ready on
      ;; the resume after its gate is answered merge.
      (step! [:result (:branch p) ready?] #(finish! cwd opts batch p ready?))
      (assoc p :state (if ready? :ready :held)))
    (catch clojure.lang.ExceptionInfo e (failed p e))))

(defn batch-failed!
  "A prepared branch p of a batch that failed: its Result section says how,
  its pull request stays, or is made, a draft, and p stops at :step :batch.
  Not a step: each attempt that runs the batch again and sees it fail writes
  what it saw."
  [cwd opts batch p]
  (try
    (finish! cwd opts batch p false)
    (assoc p :state :failed :step :batch
           :error {:kind :batch-failed :message (batch-line (:base opts) batch (get-in p [:pr :number]))
                   :hint (if-let [id (runs/id)]
                           (str "Commit any fix in the branch's worktree; cj resume " id " checks and pushes a"
                                " branch that moved, then runs the batch again from " (remote-base opts)
                                " as it is then, on each branch's current commit")
                           (str "Running ship again prepares each branch again, review turns included;"
                                " under --durable, cj resume runs only the batch again"))})
    (catch clojure.lang.ExceptionInfo e (failed p e))))

(defn land-branch!
  "The merge for a ready branch p (land!)."
  [cwd opts batch p]
  (try
    (let [merged (step! [:land (:branch p)] #(land! cwd opts batch (:decision p) p))]
      (cond-> (merge p (dissoc merged :check))
        (:check merged) (update :checks conj (:check merged))))
    (catch clojure.lang.ExceptionInfo e
      (let [data (ex-data e)]
        (if-let [{:keys [blockers check]} (::blocked data)]
          (cond-> (assoc p :state :blocked :blockers blockers)
            check (update :checks conj check))
          (if-let [{:keys [head check]} (::queued data)]
            (cond-> (assoc p :state :queued :head head)
              check (update :checks conj check))
            (failed p e)))))))

;; Results

(defn- shown
  "What the result shows of a branch p."
  [{:keys [pr review address decisions work] :as p}]
  (let [cs (costs p)]
    (cond-> (select-keys p [:state :branch :worktree :issue :head :checks :step :error :gate :decision :blockers
                            :plugin-changed? :cleanup])
      pr (assoc :pr (:number pr) :url (:url pr) :opened? (:opened? pr))
      review (assoc :review {:verdict (get-in review [:review "verdict"])
                             :findings (count (get-in review [:review "findings"])) :head (:head review)})
      address (assoc :findings (assoc (select-keys (:findings address) [:selected :severities])
                                      :addressed (vec (for [{:keys [number finding status note]} (:addressed address)]
                                                        {:number number :severity (get finding "severity")
                                                         :file (get finding "file") :status status :note note}))))
      (seq decisions) (assoc :waiting-on decisions)
      (seq cs) (assoc :cost-usd (reduce + (vals cs)) :costs cs)
      (and (nil? pr) (:cost-usd work)) (assoc :cost-usd (:cost-usd work)))))

(defn report
  "The recipe's result over the branches ps."
  [{:keys [base remote merge-method]} merge? batch ps]
  (let [prs (mapv shown ps)
        plugin (vec (keep #(when (and (= :merged (:state %)) (:plugin-changed? %)) (:pr %)) prs))
        waiting (vec (for [p prs :when (seq (:waiting-on p)) :when (not= :merged (:state p))]
                       (cond-> {:pr (:pr p) :choices (count (:waiting-on p))}
                         (:gate p) (assoc :respond (get-in p [:gate :respond])))))]
    (cond-> {:base base :remote remote :merge? (boolean merge?) :merge-method merge-method
             :prs prs
             :cost-usd (reduce + 0 (keep :cost-usd prs))
             :status (if (some #(= :failed (:state %)) prs) :failed :completed)}
      batch (assoc :batch batch)
      (seq waiting) (assoc :waiting waiting)
      (seq plugin) (assoc :plugin-changed plugin :hint "plugin/ changed in a merged pull request; run cj init"))))

(defn -main [{:keys [worktree issues findings result remote base repo provider model] merge? :merge}]
  (let [cwd (System/getProperty "user.dir")
        {:keys [merge-method check-args]} (settings (config/load-config cwd))
        _ (address-review/parse-severities findings)
        _ (some-> provider turn/check-provider!)
        _ (when-not (turn/check-recipe? cwd)
            (throw (ex-info "The project defines no check recipe (.cj/recipes/check.clj), which ship runs on every branch"
                            {:kind :no-check-recipe :hint "cj project init"})))
        opts {:remote remote :base base :repo repo :provider provider :model model :findings findings
              :merge-method merge-method :check-args check-args}
        ;; A step, so a resumed run ships the same worktrees, even once a merged one is removed.
        chosen (runs/step :targets
                          (fn []
                            (let [found (targets cwd opts worktree (parse-issues issues))
                                  entries (if result (read-work-result cwd result) (saved-work-results (runs/default-root)))]
                              (mapv (fn [{:keys [worktree branch] :as t}]
                                      (let [work (work-for entries worktree)
                                            issue (or (branch-issue branch) (:issue work))]
                                        (cond-> t issue (assoc :issue issue) work (assoc :work work))))
                                    found))))
        ps (mapv #(prepare-branch! cwd opts %) chosen)
        ;; Only a batch that has not passed needs this: land! checks and pushes a single
        ;; branch at its HEAD, and a branch that moves after a passing batch is :batch-stale.
        ps (let [prepared (filterv #(= :prepared (:state %)) ps)]
             (if (and (< 1 (count prepared)) (not (runs/stored? [:batch (batch-heads prepared)])))
               (mapv #(if (= :prepared (:state %)) (refresh-branch! cwd opts %) %) ps)
               ps))
        prepared (filterv #(= :prepared (:state %)) ps)
        batch (when (< 1 (count prepared)) (batch-step! cwd opts prepared))
        ps (mapv #(cond (not= :prepared (:state %)) %
                        (and batch (not (:ok? batch))) (batch-failed! cwd opts batch %)
                        :else (finish-branch! cwd opts merge? batch %))
                 ps)
        ps (if merge? (mapv #(if (= :ready (:state %)) (land-branch! cwd opts batch %) %) ps) ps)
        result (report opts merge? batch ps)
        ;; Only plain EDN, vectors for seqs, keeps the error's data, and so its :kind, in the journal.
        plain #(walk/postwalk (fn [x] (if (seq? x) (vec x) x)) %)
        failures (count (filter #(= :failed (:state %)) ps))]
    (cond
      ;; The others went on; the run waits at the first open gate (cj respond, then cj resume).
      (seq (keep :gate ps))
      (throw (ex-info (str "Waiting for a person to answer " (count (keep :gate ps)) " gate(s); cj runs lists them")
                      {:kind :durable-waiting :gate (:path (first (keep :gate ps))) :cj/result (plain result)}))
      ;; A returned value would complete the run, and cj resume does not run a completed run
      ;; again. Failing it keeps the failed steps to run again, and :cj/result says what was done.
      (and (pos? failures) (runs/context))
      (throw (ex-info (str failures (if (= 1 failures) " branch" " branches") " failed; see each one's :error,"
                           " then cj resume " (runs/id) " runs the failed steps again")
                      {:kind :branches-failed :cj/result (plain result)}))
      :else result)))
