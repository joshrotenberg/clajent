(ns cj.recipes.work-issue
  "Work one GitHub issue with one provider turn on a new local branch; print the changes as EDN. Does not commit, push or open a PR.

  Run from a clean checkout of the repository. The recipe:

  1. Reads the issue and its comments with gh. Comments follow the body in the
     prompt, oldest first, keeping the newest 50,000 characters of comments. A
     newest comment over that alone keeps its end and is marked as cut.
  2. Creates and switches to a branch (default issue-NUMBER-title-slug) from the
     current HEAD. It refuses to start on a dirty worktree.
  3. Runs one turn in the checkout with the provider and model of the recipe's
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
  4. Returns:

     {:issue 17 :title \"...\" :branch \"issue-17-...\"
      :comments {:count 2 :truncated? false}
      :status :completed             ; provider status, not acceptance
      :provider :codex :tier :default  ; the tier that finally ran
      :attempts [{:tier :default :provider :codex :status :completed}]
                                     ; every turn, with :error and :cost-usd when present
      :summary \"provider's final message\"
      :changes {...}                 ; clajent.git/status of the worktree
      :diff-stat [...]               ; against the starting HEAD
      :hooks :attached               ; :off, or :unsupported for Codex
      :gate {:ran 2 :blocked 1 :last {}}  ; or :off / :unsupported
      :user-settings false
      :instructions [\"/repo/AGENTS.md\"]  ; instruction files the turn was given
      :context {:mode :hermetic :house-rules [{:path :bytes}]
                :instructions [{:path :bytes}] :keep #{} :env [...]}
      :settings-sources [\"project\" \"local\"]  ; Claude, --ambient only
      :hook-events [...]             ; hooks Claude reported firing
      :usage {...} :cost-usd 0.85    ; usage of the last turn, cost of all turns
      :budget {:limit 2M :spent 0.85M}}  ; only with a budget; BigDecimal

  When the turn completes, new files are marked with git add --intent-to-add so
  they appear in :diff-stat; their content is not staged.

  Review the diff and run the checks yourself before committing. Everything is
  left uncommitted on the branch so you decide what to keep."
  {:cj/args [{:name :issue :type :int :positional true :required true :doc "Issue number"}
             {:name :provider :type :keyword :doc "claude or codex; overrides the tier's provider"}
             {:name :repo :type :string :doc "OWNER/REPO when not the current repository"}
             {:name :branch :type :string :doc "Branch name (default issue-NUMBER-title-slug)"}
             {:name :model :type :string :doc "Provider model name; overrides the tier's model"}
             {:name :no-gate :type :boolean :doc "Do not attach the project's :stop check as a Stop hook"}
             {:name :user-settings :type :boolean :doc "Load the user's personal Claude settings or Codex config in the turn"}
             {:name :ambient :type :boolean :doc "Run the turn with the machine's ambient context instead of hermetic"}
             {:name :budget-usd :type :number :doc "Spend cap in US dollars for the run's turns"}]
   :cj/tier :default
   :cj/examples ["cj run work-issue 17"
                 "cj run work-issue 17 --provider codex --branch fix-17"
                 "cj run work-issue 17 --no-gate"
                 "cj run work-issue 17 --user-settings"
                 "cj run work-issue 17 --ambient"
                 "cj run work-issue 17 --budget-usd 2"]}
  (:require [clajent.cli.config :as config]
            [clajent.cli.turn :as turn]
            [clajent.gh :as gh]
            [clajent.git :as git]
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

(defn comments-section
  "Format issue comments oldest first, keeping the newest that fit in limit
  characters. Returns {:text :count :truncated?}; :text is nil without comments."
  ([comments] (comments-section comments max-comments))
  ([comments limit]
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
              (str "Comments (oldest first; later comments can change or narrow the issue body, "
                   "and the most recent instruction wins):\n\n"
                   (when (pos? omitted) (str "[" omitted " older comments omitted]\n\n"))
                   (str/join "\n\n" kept)))})))

(defn prompt
  ([issue] (prompt issue false))
  ([issue check?]
   (let [{:keys [text]} (comments-section (get issue "comments"))]
     (str "Resolve this GitHub issue in the current repository. Read the code first, make the "
          "smallest complete change, and add or update tests. "
          (turn/checks-instruction check?)
          "Run the checks in the foreground and finish only after they complete; do not "
          "start them as background tasks. "
          "Do not commit, push, or open a pull request. End with a short summary of what "
          "changed and the result of the checks.\n\n"
          "Issue #" (get issue "number") ": " (get issue "title") "\n\n"
          (get issue "body")
          (when text (str "\n\n" text))))))

(defn issue-view
  "The issue with its comments, read with gh from cwd."
  [issue cwd repo]
  (gh/issue-view issue (cond-> {:cwd cwd :fields (conj gh/issue-view-fields "comments")}
                         repo (assoc :repo repo))))

(defn default-branch [issue view]
  (str "issue-" issue "-" (slug (get view "title"))))

(defn work!
  "Run the issue's turn in cwd, a checkout already on branch, and return the
  result map. base is the commit the branch started from; see
  clajent.cli.turn/run-turn! for the other options."
  [cwd view {:keys [issue branch base] :as opts}]
  (merge {:issue issue :title (get view "title") :branch branch :base base
          :comments (select-keys (comments-section (get view "comments")) [:count :truncated?])}
         (dissoc (turn/run-turn! cwd {:prompt (prompt view (turn/check-recipe? cwd))} opts) :data)))

(defn -main [{:keys [issue repo provider branch model tier no-gate user-settings ambient budget-usd]}]
  (let [cwd (System/getProperty "user.dir")
        fragment (config/tier tier {:provider provider :model model})
        fallback (config/fallback tier {:provider provider :model model})
        budget (turn/budget (config/budget-usd "work-issue" tier budget-usd))]
    (turn/check-provider! (:provider fragment))
    (some-> fallback :fragment :provider turn/check-provider!)
    (turn/check-clean! cwd)
    (let [view (issue-view issue cwd repo)
          branch (or branch (default-branch issue view))
          base (str/trim (git/git cwd "rev-parse" "HEAD"))]
      (git/git cwd "switch" "-c" branch)
      (let [result (cond-> (work! cwd view {:issue issue :branch branch :base base :fragment fragment :tier tier
                                            :fallback fallback
                                            :no-gate no-gate
                                            :user-settings (config/user-settings? "work-issue" user-settings)
                                            :ambient ambient
                                            :budget budget})
                     (:warning fallback) (assoc :warnings [(:warning fallback)]))]
        (turn/with-budget result budget (map :provider (:attempts result)))))))
