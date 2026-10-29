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

     The turn runs without the user's personal provider setup: Claude gets
     --setting-sources project,local, so ~/.claude/settings.json and the hooks,
     plugins and MCP servers it enables do not load; Codex gets
     --ignore-user-config, so $CODEX_HOME/config.toml, hooks.json and AGENTS.md
     do not load. --user-settings, or :recipes work-issue {:user-settings true}
     in the user's ~/.config/cj/cj.edn (not a project's), loads them.

     Claude reads a repository's CLAUDE.md, not its AGENTS.md. When the
     checkout has an AGENTS.md that its CLAUDE.md does not import with
     @AGENTS.md, the Claude turn gets it through --append-system-prompt-file.
     Codex reads AGENTS.md itself.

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
      :instructions [\"/repo/AGENTS.md\"]  ; files appended to the Claude prompt
      :settings-sources [\"project\" \"local\"]  ; Claude only
      :hook-events [...]             ; hooks Claude reported firing
      :usage {...} :cost-usd 0.85}   ; usage of the last turn, cost of all turns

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
             {:name :user-settings :type :boolean :doc "Load the user's personal Claude settings or Codex config in the turn"}]
   :cj/tier :default
   :cj/examples ["cj run work-issue 17"
                 "cj run work-issue 17 --provider codex --branch fix-17"
                 "cj run work-issue 17 --no-gate"
                 "cj run work-issue 17 --user-settings"]}
  (:require [clajent.cli.config :as config]
            [clajent.cli.hooks :as hooks]
            [clajent.cli.skills :as skills]
            [clajent.gh :as gh]
            [clajent.git :as git]
            [clojure.string :as str]))

(def provider-options
  {:claude {:permission-mode "acceptEdits" :allowed-tools ["Bash"] :max-turns 200}
   :codex {:sandbox "workspace-write" :approval-policy "never"}})

(def claude-env
  "Disables background Bash tasks, so print mode cannot end a turn waiting on a
  task and then continue the invocation when it finishes."
  {"CLAUDE_CODE_DISABLE_BACKGROUND_TASKS" "1"})

(defn turn-options
  "Provider options for the turn: the tier's (model tuning only, so never
  :settings), then the recipe's, then config/settings-options. Claude also gets
  claude-env through --settings."
  [provider tier-options user-settings?]
  (cond-> (merge tier-options (provider-options provider) (config/settings-options provider user-settings?))
    (= :claude provider) (assoc :settings {"env" claude-env})))

(defn gate-handlers
  "Turn handlers for the Stop gate: [:stop-gate] when the project configures
  :stop and the gate is not turned off."
  [cwd no-gate]
  (when (and (not no-gate) (:stop (config/read-file (java.io.File. (str cwd "/.cj") config/file-name))))
    [:stop-gate]))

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

(defn check-recipe?
  "Whether the project at cwd defines a check recipe in .cj/recipes."
  [cwd]
  (= :project (:layer (skills/find-entry (skills/discover cwd :recipes) "check"))))

(defn checks-instruction
  "The sentence telling the turn how to run the project's checks: its check
  recipe when check? is true, otherwise its documented test commands."
  [check?]
  (if check?
    (str "Run the project's checks with `cj run check`, the project's check recipe "
         "(`cj run` lists the project's recipes). The checks pass when it reports :ok? true. "
         "When they fail, its output says what failed. ")
    "Run the project's checks with the test commands the project documents. "))

(defn prompt
  ([issue] (prompt issue false))
  ([issue check?]
   (let [{:keys [text]} (comments-section (get issue "comments"))]
     (str "Resolve this GitHub issue in the current repository. Read the code first, make the "
          "smallest complete change, and add or update tests. "
          (checks-instruction check?)
          "Run the checks in the foreground and finish only after they complete; do not "
          "start them as background tasks. "
          "Do not commit, push, or open a pull request. End with a short summary of what "
          "changed and the result of the checks.\n\n"
          "Issue #" (get issue "number") ": " (get issue "title") "\n\n"
          (get issue "body")
          (when text (str "\n\n" text))))))

(defn check-provider! [provider]
  (when-not (provider-options provider)
    (throw (ex-info "provider must be claude or codex" {:kind :invalid-input :provider provider}))))

(defn check-clean! [cwd]
  (when-not (str/blank? (git/git cwd "status" "--porcelain"))
    (throw (ex-info "Worktree has uncommitted changes" {:kind :dirty-worktree :cwd cwd}))))

(defn issue-view
  "The issue with its comments, read with gh from cwd."
  [issue cwd repo]
  (gh/issue-view issue (cond-> {:cwd cwd :fields (conj gh/issue-view-fields "comments")}
                         repo (assoc :repo repo))))

(defn default-branch [issue view]
  (str "issue-" issue "-" (slug (get view "title"))))

(defn tree-state
  "HEAD and git status --porcelain with every untracked file, to tell whether a
  turn changed the checkout."
  [cwd]
  [(str/trim (git/git cwd "rev-parse" "HEAD"))
   (git/git cwd "status" "--porcelain" "--untracked-files=all")])

(defn- turn!
  "Run one provider turn in cwd with a resolved tier fragment. request holds
  :prompt and optionally :output-schema."
  [cwd request fragment {:keys [no-gate user-settings]}]
  (let [provider (:provider fragment)
        instructions (config/instruction-files provider cwd)
        options (merge (turn-options provider (:provider-options fragment) user-settings)
                       (config/instruction-options instructions))
        handlers (gate-handlers cwd no-gate)
        [result turn-hooks] (hooks/run! (merge fragment
                                               (select-keys request [:prompt :output-schema])
                                               {:cwd cwd
                                                :timeout-ms 3600000
                                                :provider-options options})
                                        handlers
                                        {}
                                        {:timeouts (when-let [t (:timeout-s (:stop (config/read-file (java.io.File. (str cwd "/.cj") config/file-name))))]
                                                     {:stop-gate t})})]
    {:provider provider :result result :turn-hooks turn-hooks :options options :instructions instructions}))

(defn- attempt-report [{:keys [tier provider result]}]
  (cond-> {:tier tier :provider provider :status (:status result)}
    (:error result) (assoc :error (select-keys (:error result) [:kind :message]))
    (:cost-usd result) (assoc :cost-usd (:cost-usd result))))

(defn run-turn!
  "Run request (:prompt, optional :output-schema) as one turn in cwd and return
  the turn's part of the result map, with :data when the turn returned
  structured output. base is the commit to diff against; fragment is the
  resolved tier; fallback is nil or {:tier :fragment}, run once when the turn
  fails with :capacity and left the checkout as it found it; user-settings is
  already resolved against config."
  [cwd request {:keys [base fragment tier fallback no-gate user-settings]}]
  (let [opts {:no-gate no-gate :user-settings user-settings}
        before (tree-state cwd)
        first-try (assoc (turn! cwd request fragment opts) :tier tier)
        retry? (and (:tier fallback)
                    (= :capacity (get-in first-try [:result :error :kind]))
                    (= before (tree-state cwd)))
        attempts (cond-> [first-try]
                   retry? (conj (assoc (turn! cwd request (:fragment fallback) opts) :tier (:tier fallback))))
        {:keys [provider result turn-hooks options instructions] final-tier :tier} (peek attempts)
        costs (keep (comp :cost-usd :result) attempts)]
    (when (= :completed (:status result))
      (git/git cwd "add" "--intent-to-add" "."))
    (cond-> {:status (:status result) :provider provider :tier final-tier :summary (:text result)
             :attempts (mapv attempt-report attempts)
             :changes (git/status cwd) :diff-stat (git/diff-stat cwd base)
             :hooks (:hooks turn-hooks)
             :gate (case (:hooks turn-hooks) :attached (:gate turn-hooks) :off :off :unsupported :unsupported)
             :user-settings user-settings
             :instructions instructions
             :usage (:usage result) :cost-usd (when (seq costs) (reduce + costs))}
      (:setting-sources options) (assoc :settings-sources (:setting-sources options))
      (:hook-events turn-hooks) (assoc :hook-events (:hook-events turn-hooks))
      (contains? result :data) (assoc :data (:data result))
      (:error result) (assoc :error (:error result)))))

(defn work!
  "Run the issue's turn in cwd, a checkout already on branch, and return the
  result map. base is the commit the branch started from; see run-turn! for the
  other options."
  [cwd view {:keys [issue branch base] :as opts}]
  (merge {:issue issue :title (get view "title") :branch branch :base base
          :comments (select-keys (comments-section (get view "comments")) [:count :truncated?])}
         (dissoc (run-turn! cwd {:prompt (prompt view (check-recipe? cwd))} opts) :data)))

(defn -main [{:keys [issue repo provider branch model tier no-gate user-settings]}]
  (let [cwd (System/getProperty "user.dir")
        fragment (config/tier tier {:provider provider :model model})
        fallback (config/fallback tier {:provider provider :model model})]
    (check-provider! (:provider fragment))
    (some-> fallback :fragment :provider check-provider!)
    (check-clean! cwd)
    (let [view (issue-view issue cwd repo)
          branch (or branch (default-branch issue view))
          base (str/trim (git/git cwd "rev-parse" "HEAD"))]
      (git/git cwd "switch" "-c" branch)
      (cond-> (work! cwd view {:issue issue :branch branch :base base :fragment fragment :tier tier
                               :fallback fallback
                               :no-gate no-gate
                               :user-settings (config/user-settings? "work-issue" user-settings)})
        (:warning fallback) (assoc :warnings [(:warning fallback)])))))
