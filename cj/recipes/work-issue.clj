(ns cj.recipes.work-issue
  "Work one GitHub issue with one provider turn on a new branch in its own git worktree; print the changes as EDN. Does not commit, push or open a PR.

  Run from a checkout of the repository. The recipe:

  1. Reads the issue and its comments with gh. Comments follow the body in the
     prompt, oldest first, keeping the newest 50,000 characters of comments. A
     newest comment over that alone keeps its end and is marked as cut.
  2. Creates a worktree at ../REPO.worktrees/BRANCH, beside the main checkout
     (see cj worktree), on a new branch (default issue-NUMBER-title-slug) from
     the current HEAD, so the checkout it runs from stays on its branch.
     Uncommitted changes there are not carried over, and :warnings says so.
     It refuses when the branch or the worktree path already exists.

     --worktree PATH runs in an existing worktree of the repository instead,
     on its branch (which --branch, when given, must name). --branch NAME
     --existing runs on the existing branch NAME, in its worktree, or in a new
     one at the default path when no worktree has it. Either refuses a dirty
     worktree or a detached HEAD, keeps the commits already on the branch,
     such as the kickoff commit of cj run prepare-issue, and diffs against the
     worktree's HEAD when the turn starts.

     Either also reads the branch's open pull request with gh (gh pr list
     --head; its head commit must be the worktree's HEAD or an ancestor of
     it, so a fork's pull request on a branch of the same name does not
     count), such as the draft prepare-issue opened, and adds its body after
     the issue comments, labeled as the plan, keeping its first 50,000
     characters. The pull request's comments follow it, oldest first, with
     the same cap as issue comments. When open pull requests are on the
     branch but not exactly one counts, no plan is added and :warnings says
     why.

     --here creates and switches to the branch in the current checkout
     instead, and refuses to start when that checkout is dirty.

     The recipe claims the checkout it runs in for the turn
     (clajent.worktree/claim!) and releases it afterwards. One that a live
     process has claimed stops it with :kind :worktree-claimed, naming the
     owner, before any turn. The worktree is kept.
  3. Runs one turn in the worktree with the provider and model of the recipe's
     tier (:default unless configured; see cj config). The turn may edit files
     and run commands. Claude gets acceptEdits with Bash allowed, so it can run
     builds and tests without prompts, and runs with background tasks disabled
     (CLAUDE_CODE_DISABLE_BACKGROUND_TASKS through --settings env) so checks run
     in the foreground. Codex gets the workspace-write sandbox with never
     approval.

     The turn is hermetic (see cj skills cj): it gets no ambient context from
     the machine, only the house rules in the user's ~/.config/cj/cj.edn
     :context and the checkout's AGENTS.md, CLAUDE.md and .claude/CLAUDE.md,
     passed explicitly. No user or project settings, CLAUDE.md discovery,
     auto-memory, user skills or Codex config load, and the provider starts
     from an environment allowlist. --user-settings, or :recipes work-issue
     {:user-settings true} in the user's cj.edn (not a project's), loads the
     user's provider settings within that.

     --ambient, or :context {:mode :ambient} in the user's cj.edn, runs the
     turn as before :context: Claude gets --setting-sources project,local and
     Codex --ignore-user-config, so the user's settings and Codex config do not
     load (--user-settings loads them), and a checkout AGENTS.md that its
     CLAUDE.md does not import goes to Claude through
     --append-system-prompt-file.

     When the project defines a check recipe (.cj/recipes/check.clj), the
     prompt tells the turn to run cj run check; otherwise it tells the turn to
     run the test commands the project documents.

     When the project's .cj/cj.edn has :stop {:recipe ...} (see cj skills cj),
     the Claude turn gets that check as its own Stop hook: the turn cannot
     finish while the check returns :ok? false, unless the hook already
     blocked once in a row (stop_hook_active). --no-gate turns this off. Codex
     turns run without it (:gate :unsupported).

     When the tier names a :fallback tier (see cj config) and the turn fails
     with error kind :capacity (the provider reported a rate limit or
     overload in a structured field) while leaving HEAD and git status as they
     were, the recipe runs the turn once more on the fallback tier. A turn that
     changed the checkout is never retried. --provider or --model turns the
     fallback off.

     --budget-usd N, or :budget-usd under :recipes work-issue or on the tier
     in the user's ~/.config/cj/cj.edn (not a project's), caps the run's
     spend. A Claude turn gets --max-budget-usd with what is left, and fails
     with error kind :max-budget when it reaches it. When nothing is left the
     fallback turn is not started and the result has :status :failed and
     :error {:kind :budget}. Codex reports no cost and has no spend cap, so a
     budget does not limit Codex turns; the result warns when one ran.

     When the turn stops at a provider usage limit (error kind :usage-limit,
     from the provider's structured fields, with :resets-at when it gave a
     reset time), the result has :status :interrupted, not :completed or
     :failed, cj exits 1, :warnings says whether the worktree holds the
     turn's partial, unchecked edits, and :session is the turn's native
     session, {:provider :id}, which the provider's own resume can continue
     there. To run the recipe again once the limit resets, commit or discard
     the edits (a dirty worktree is refused), then run the issue on the same
     branch with --branch BRANCH --existing; without --existing the branch
     already exists and the recipe refuses.
  4. Returns:

     {:issue 17 :title \"...\" :branch \"issue-17-...\"
      :worktree \"/abs/repo.worktrees/issue-17-...\"  ; where the turn ran
      :base \"<sha>\"                  ; HEAD when the turn started
      :comments {:count 2 :truncated? false}
      :status :completed             ; provider status, not acceptance; or :failed,
                                     ; or :interrupted at a usage limit
      :provider :codex :tier :default  ; the tier that finally ran
      :session {:provider :codex :id \"...\"}  ; its native session, or nil
      :attempts [{:tier :default :provider :codex :model \"m\" :status :completed
                  :session {:provider :codex :id \"...\"} :turn-id \"...\"}]
                                     ; every turn, with :error and :cost-usd when present,
                                     ; :model nil for the provider's default, :session nil
                                     ; when none was reported, and :turn-id its receipts'
      :envelope {:cj {:revision \"<sha>\" :dirty? false}
                 :providers {:codex {:executable \"/path/codex\" :version \"...\"}}}
                                     ; the cj source and provider CLIs the turns ran with
      :summary \"provider's final message\"
      :changes {...}                 ; clajent.git/status of the worktree
      :diff-stat [...]               ; against the starting HEAD
      :hooks :attached               ; :off, or :unsupported for Codex
      :gate {:ran 2 :blocked 1 :last {}}  ; or :off / :unsupported
      :user-settings false
      :instructions [\"/repo/AGENTS.md\"]  ; instruction files the turn was given
      :context {:mode :hermetic :house-rules [{:path :bytes}]
                :instructions [{:path :bytes}] :keep #{} :env [...]
                :plan {:pr 12 :url \"https://github.com/o/r/pull/12\" :truncated? false
                       :comments {:count 1 :truncated? false}}}
                                     ; :plan only when a pull request's plan was added
      :settings-sources [\"project\" \"local\"]  ; Claude, --ambient only
      :hook-events [...]             ; hooks Claude reported firing
      :usage {...} :cost-usd 0.85    ; usage of the last turn, cost of all turns
      :budget {:limit 2M :spent 0.85M}}  ; only with a budget; BigDecimal

  When the turn completes, new files are marked with git add --intent-to-add so
  they appear in :diff-stat; their content is not staged.

  Review the diff and run the checks yourself before committing. Everything is
  left uncommitted in the worktree so you decide what to keep; cj worktree
  prune --merged removes it once its pull request is merged."
  {:cj/args [{:name :issue :type :int :positional true :required true :doc "Issue number"}
             {:name :provider :type :keyword :doc "claude or codex; overrides the tier's provider"}
             {:name :repo :type :string :doc "OWNER/REPO when not the current repository"}
             {:name :branch :type :string :doc "Branch name (default issue-NUMBER-title-slug)"}
             {:name :worktree :type :string :doc "Run in this existing worktree, on its branch"}
             {:name :existing :type :boolean :doc "With --branch, run on that existing branch in its worktree"}
             {:name :here :type :boolean :doc "Create and switch to the branch in the current checkout"}
             {:name :model :type :string :doc "Provider model name; overrides the tier's model"}
             {:name :no-gate :type :boolean :doc "Do not attach the project's :stop check as a Stop hook"}
             {:name :user-settings :type :boolean :doc "Load the user's personal Claude settings or Codex config in the turn"}
             {:name :ambient :type :boolean :doc "Run the turn with the machine's ambient context instead of hermetic"}
             {:name :budget-usd :type :number :doc "Spend cap in US dollars for the run's turns"}]
   :cj/tier :default
   :cj/capabilities #{:edit}
   :cj/examples ["cj run work-issue 17"
                 "cj run work-issue 17 --provider codex --branch fix-17"
                 "cj run work-issue 17 --worktree ../repo.worktrees/issue-17-fix-it"
                 "cj run work-issue 17 --branch issue-17-fix-it --existing"
                 "cj run work-issue 17 --here"
                 "cj run work-issue 17 --no-gate"
                 "cj run work-issue 17 --user-settings"
                 "cj run work-issue 17 --ambient"
                 "cj run work-issue 17 --budget-usd 2"]}
  (:require [clajent.cli.config :as config]
            [clajent.cli.turn :as turn]
            [clajent.gh :as gh]
            [clajent.git :as git]
            [clajent.worktree :as worktree]
            [clojure.java.io :as io]
            [clojure.string :as str]))

(defn slug
  "Lowercase words of title joined by -, keeping whole words up to 40 characters."
  [title]
  (let [words (remove str/blank? (str/split (str/lower-case title) #"[^a-z0-9]+"))
        kept (reduce (fn [acc w]
                       (let [joined (if (empty? acc) w (str acc "-" w))]
                         (if (<= (count joined) 40) joined (reduced acc))))
                     "" words)
        s (if (and (empty? kept) (seq words)) (subs (first words) 0 (min 40 (count (first words)))) kept)]
    (if (str/blank? s) "work" s)))

(def max-comments
  "Character cap on the comments kept in the Comments: section, newest first. The
  section's header line and omitted-count line are not counted."
  50000)

(defn- comment-header [c]
  (str "--- " (or (get-in c ["author" "login"]) "unknown") " at " (get c "createdAt") "\n"))

(defn- format-comment [c]
  (str (comment-header c) (get c "body")))

(defn- cut-comment
  "The newest comment when it alone is over limit: its header, a marker, and the
  end of its body, which is where the latest instruction usually is."
  [c limit]
  (let [head (str (comment-header c) "[beginning of this comment omitted]\n")
        body (str (get c "body"))
        n (max 0 (- limit (count head)))]
    (str head (subs body (max 0 (- (count body) n))))))

(def issue-comments-heading
  "Comments (oldest first; later comments can change or narrow the issue body, and the most recent instruction wins):")

(def pr-comments-heading
  "Pull request comments (oldest first; later comments can change or narrow the plan, and the most recent instruction wins):")

(defn comments-section
  "Format comments oldest first under heading (default issue-comments-heading),
  keeping the newest that fit in limit characters. Returns {:text :count
  :truncated?}; :text is nil without comments."
  ([comments] (comments-section comments max-comments))
  ([comments limit] (comments-section comments limit issue-comments-heading))
  ([comments limit heading]
   (let [all (vec (sort-by #(str (get % "createdAt")) comments))
         [kept cut?] (loop [kept () size 0 [c & more] (rseq all)]
                       (if-not c
                         [kept false]
                         (let [text (format-comment c)
                               size (+ size (count text) 2)]
                           (cond (<= size limit) (recur (conj kept text) size more)
                                 (empty? kept) [(list (cut-comment c limit)) true]
                                 :else [kept false]))))
         omitted (- (count all) (count kept))]
     {:count (count all)
      :truncated? (or cut? (pos? omitted))
      :text (when (seq all)
              (str heading "\n\n"
                   (when (pos? omitted) (str "[" omitted " older comments omitted]\n\n"))
                   (str/join "\n\n" kept)))})))

(def ^:private plan-cut "\n[rest of the plan omitted]")

(defn plan-section
  "The prompt section for pr, a gh pull request view with \"number\", \"body\"
  and \"comments\": the body labeled as the plan, keeping its start within limit
  characters (default max-comments), then the pull request's comments as
  comments-section formats them under pr-comments-heading, with their own
  limit. Returns {:text :truncated? :comments {:count :truncated?}}, where
  :truncated? says the body was cut, or nil when pr is nil or has a blank body
  and no comments."
  ([pr] (plan-section pr max-comments))
  ([pr limit]
   (let [body (str/trim (str (get pr "body")))
         comments (comments-section (get pr "comments") limit pr-comments-heading)]
     (when (and pr (or (seq body) (:text comments)))
       (let [cut? (> (count body) limit)]
         {:text (str "Plan (the body of pull request #" (get pr "number")
                     ", written for this issue before work started; check it against the code):\n\n"
                     (cond cut? (str (subs body 0 (max 0 (- limit (count plan-cut)))) plan-cut)
                           (seq body) body
                           :else "[The pull request has no body.]")
                     (when-let [text (:text comments)] (str "\n\n" text)))
          :truncated? cut?
          :comments (select-keys comments [:count :truncated?])})))))

(defn prompt
  "The working turn's prompt: the issue, its comments, and, when pr is given,
  the plan in its body and its comments (see plan-section)."
  ([issue] (prompt issue false))
  ([issue check?] (prompt issue check? nil))
  ([issue check? pr]
   (let [{:keys [text]} (comments-section (get issue "comments"))
         plan (:text (plan-section pr))]
     (str "Resolve this GitHub issue in the current repository. Read the code first, make the "
          "smallest complete change, and add or update tests. "
          (turn/checks-instruction check?)
          "Run the checks in the foreground and finish only after they complete; do not "
          "start them as background tasks. "
          "Do not commit, push, or open a pull request. End with a short summary of what "
          "changed and the result of the checks.\n\n"
          "Issue #" (get issue "number") ": " (get issue "title") "\n\n"
          (get issue "body")
          (when text (str "\n\n" text))
          (when plan (str "\n\n" plan))))))

(defn issue-view
  "The issue with its comments, read with gh from cwd."
  [issue cwd repo]
  (gh/issue-view issue (cond-> {:cwd cwd :fields (conj gh/issue-view-fields "comments")}
                         repo (assoc :repo repo))))

(defn- on-head?
  "Whether sha is checkout's HEAD or one of its ancestors."
  [checkout sha]
  (boolean (and (string? sha) (re-matches #"[0-9a-f]{40}|[0-9a-f]{64}" sha)
                (try (git/git checkout "merge-base" "--is-ancestor" sha "HEAD") true
                     (catch clojure.lang.ExceptionInfo _ false)))))

(defn branch-pr
  "The open pull request on branch whose body is the plan, read with gh from
  checkout. gh pr list --head matches by branch name, forks included, so a
  pull request counts only when its head commit is checkout's HEAD or an
  ancestor of it. Returns {:pr view}, view having \"number\", \"url\", \"body\"
  and \"comments\", when exactly one counts; {:warning text} when open pull
  requests are on branch but none or more than one counts; nil when there are
  none. gh failures propagate."
  [checkout branch repo]
  (let [with-repo #(cond-> % repo (assoc :repo repo))
        rows (filterv #(= branch (get % "headRefName"))
                      (gh/pr-list (with-repo {:cwd checkout :head branch :state "open"
                                              :fields ["number" "url" "headRefName" "headRefOid"]})))
        ours (filterv #(on-head? checkout (get % "headRefOid")) rows)
        numbers (fn [rs] (str/join ", " (map #(str "#" (get % "number")) rs)))]
    (cond
      (empty? rows) nil
      (= 1 (count ours))
      {:pr (gh/pr-view (get (first ours) "number")
                       (with-repo {:cwd checkout :fields ["number" "url" "body" "comments"]}))}
      (empty? ours)
      {:warning (if (next rows)
                  (str "Open pull requests " (numbers rows) " on " branch " have head commits that are not on"
                       " the local branch; no plan was added")
                  (str "Open pull request " (numbers rows) " on " branch " has a head commit that is not on"
                       " the local branch; its body was not added as the plan"))}
      :else
      {:warning (str branch " has more than one open pull request on its commits (" (numbers ours)
                     "); no plan was added")})))

(defn default-branch [issue view]
  (str "issue-" issue "-" (slug (get view "title"))))

(defn work!
  "Run the issue's turn in cwd, a checkout already on branch, and return the
  result map. base is the commit the branch started from; pr, when given, is
  the branch's pull request (see branch-pr), whose body and comments go into
  the prompt as the plan, recorded under [:context :plan]. See
  clajent.cli.turn/run-turn! for the other options."
  [cwd view {:keys [issue branch base pr] :as opts}]
  (let [plan (plan-section pr)]
    (cond-> (merge {:issue issue :title (get view "title") :branch branch :base base
                    :comments (select-keys (comments-section (get view "comments")) [:count :truncated?])}
                   (dissoc (turn/run-turn! cwd {:prompt (prompt view (turn/check-recipe? cwd) pr)} opts) :data))
      plan (assoc-in [:context :plan] (merge {:pr (get pr "number") :url (get pr "url")}
                                             (select-keys plan [:truncated? :comments]))))))

(defn- invalid! [message argument]
  (throw (ex-info message {:kind :invalid-input :argument argument})))

(defn check-target-args!
  "Refuse combinations of --here, --worktree, --existing and --branch that name
  no single checkout."
  [{:keys [here existing branch] path :worktree}]
  (when (and here (or path existing)) (invalid! "--here cannot be combined with --worktree or --existing" :here))
  (when (and path existing) (invalid! "Give --worktree PATH or --branch NAME --existing, not both" :existing))
  (when (and existing (not branch)) (invalid! "--existing needs --branch NAME" :existing)))

(defn- absolute [cwd path]
  (let [f (io/file path)] (.getCanonicalPath (if (.isAbsolute f) f (io/file cwd path)))))

(defn in-checkout!
  "Claim the checkout the issue's turn runs in, call (f checkout branch base)
  there before releasing the claim, and return f's value. args are -main's
  :here, :worktree, :existing and :branch (see the ns docstring); base is the
  checkout's HEAD before the turn."
  [cwd issue view {:keys [here existing branch] path :worktree} f]
  (let [what (str "work-issue " issue)]
    (cond
      here
      (let [top (str/trim (git/git cwd "rev-parse" "--show-toplevel"))
            branch (or branch (default-branch issue view))]
        (worktree/with-worktree cwd {:path top :what what}
          (fn [_]
            (let [base (git/resolve-commit top "HEAD")]
              (git/git top "switch" "-c" branch)
              (f top branch base)))))

      (or path existing)
      (do (when (and existing (not (worktree/branch-exists? cwd branch)))
            (throw (ex-info (str "Branch " branch " does not exist") {:kind :not-found :branch branch
                                                                       :hint "cj run prepare-issue NUMBER"})))
          (worktree/with-worktree cwd (if path {:path (absolute cwd path) :what what} {:branch branch :what what})
            (fn [{checkout :path on :branch :as entry}]
              (when (:detached? entry)
                (throw (ex-info (str "Worktree " checkout " has a detached HEAD") {:kind :invalid-input :worktree checkout})))
              (when (and branch (not= branch on))
                (throw (ex-info (str "Worktree " checkout " is on " (pr-str on) ", not " (pr-str branch))
                                {:kind :wrong-branch :worktree checkout :branch on :expected branch})))
              (turn/check-clean! checkout)
              (f checkout on (git/resolve-commit checkout "HEAD")))))

      :else
      (let [branch (or branch (default-branch issue view))]
        (when (worktree/branch-exists? cwd branch)
          (throw (ex-info (str "Branch " branch " already exists") {:kind :already-exists :branch branch
                                                                     :hint "--existing runs on it"})))
        (worktree/with-worktree cwd {:branch branch :base (git/resolve-commit cwd "HEAD") :what what}
          (fn [{checkout :path}] (f checkout branch (git/resolve-commit checkout "HEAD"))))))))

(defn -main [{:keys [issue repo provider model tier no-gate user-settings ambient budget-usd here] :as args}]
  (check-target-args! args)
  (let [cwd (System/getProperty "user.dir")
        fragment (config/tier tier {:provider provider :model model})
        fallback (config/fallback tier {:provider provider :model model})
        budget (turn/budget (config/budget-usd "work-issue" tier budget-usd))]
    (turn/check-provider! (:provider fragment))
    (some-> fallback :fragment :provider turn/check-provider!)
    (when here (turn/check-clean! cwd))
    (let [view (issue-view issue cwd repo)
          left-out (when-not (or here (:worktree args) (:existing args))
                     (let [{:keys [changes untracked]} (git/status cwd)]
                       (when (or (seq changes) (seq untracked))
                         (str cwd " has uncommitted changes; the new worktree starts from HEAD without them"))))]
      (in-checkout! cwd issue view args
                    (fn [checkout branch base]
                      (let [{:keys [pr warning]} (when (or (:worktree args) (:existing args))
                                                   (branch-pr checkout branch repo))
                            result (cond-> (assoc (work! checkout view {:issue issue :branch branch :base base
                                                                        :pr pr
                                                                        :fragment fragment :tier tier
                                                                        :fallback fallback
                                                                        :no-gate no-gate
                                                                        :user-settings (config/user-settings? "work-issue" user-settings)
                                                                        :ambient ambient
                                                                        :budget budget})
                                                  :worktree checkout)
                                     left-out (update :warnings (fnil conj []) left-out)
                                     warning (update :warnings (fnil conj []) warning)
                                     (:warning fallback) (update :warnings (fnil conj []) (:warning fallback)))]
                        (turn/with-budget result budget (map :provider (:attempts result)))))))))
