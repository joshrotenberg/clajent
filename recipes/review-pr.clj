(ns cj.recipes.review-pr
  "Review one GitHub PR with one read-only provider turn; print findings as EDN.

  Run from a checkout of the repository. The recipe:

  1. Reads the PR (title, body, branches, head commit, URL) and its checks
     with gh.
  2. Reads the diff with gh pr diff. Stops with :kind :empty-diff when it is
     blank. Replaces each fully deleted file with `deleted: PATH (N lines)`,
     then truncates at 200,000 characters.
  3. Runs one turn in the current directory with the provider and model of the
     recipe's tier (:strong unless configured; see cj config), with the
     #{:read} capabilities (see cj doc clajent.cli.turn/capability-table):
     Claude gets Read, Grep and Glob with dontAsk and no MCP servers; Codex
     gets the read-only sandbox with never approval and no web search,
     connectors or sub-agents. As a second guard the Claude turn gets a
     PreToolUse hook (cj hook --turn deny-writes) that denies edit tools and
     Bash commands that write. Codex turns run without it
     (:hooks :unsupported).

     The turn is hermetic, as in work-issue (see cj doc work-issue): only the
     house rules in the user's cj.edn :context and the checkout's instruction
     files, passed explicitly, and an environment allowlist. --user-settings,
     or :recipes review-pr {:user-settings true} in the user's
     ~/.config/cj/cj.edn (not a project's), loads the user's provider settings
     within that.

     --ambient runs the turn as before :context: Claude gets
     --setting-sources project,local and Codex --ignore-user-config, and a
     checkout AGENTS.md that its CLAUDE.md does not import with @AGENTS.md
     goes to Claude through --append-system-prompt-file.

     --add-dir PATH (repeatable) lets the Claude turn read a directory outside
     the checkout, such as a dependency's source or a sibling checkout. Each
     PATH must be absolute and exist. It is passed as Claude's --add-dir; the
     tools stay read-only and the deny-writes hook stays attached. Codex has
     no read-only equivalent (its --add-dir adds writable roots), so it is not
     passed and the result has :add-dir :unsupported; Codex's read-only
     sandbox does not confine reads to the checkout.

     --budget-usd N, or :budget-usd under :recipes review-pr or on the tier in
     the user's ~/.config/cj/cj.edn (not a project's), caps the turn: Claude
     gets --max-budget-usd and fails with error kind :max-budget when it
     reaches it. Codex reports no cost and has no spend cap, so a budget does
     not limit a Codex turn; the result warns.

     A Claude turn gets 80 turns (--max-turns). --max-turns N, or :recipes
     review-pr {:max-turns N} in a user or project cj.edn, sets another
     limit from 3 to 200. A turn that reaches it fails with error kind
     :max-turns, and the result keeps the turn's last text as :text and has
     a :hint naming both settings. Codex has no turn limit.
  4. Asks for structured output and returns:

     {:pr 42 :title \"...\"
      :repo \"OWNER/REPO\"            ; from the PR's URL; absent when it has none
      :head \"<sha>\"                 ; the PR's head commit when the PR was read
      :checks {:state :pass :counts {...}}
      :diff {:chars 1234 :deleted-files 0 :truncated? false}
      :status :completed            ; provider status, not a judgment of the review
      :review {\"verdict\" \"approve|comment|request-changes\"
               \"summary\" \"...\"
               \"findings\" [{\"severity\" \"high|medium|low\" \"file\" \"...\" \"line\" 10 \"summary\" \"...\"}]}
                                    ; \"line\" is absent when a finding has none
      :hooks :attached              ; :unsupported for Codex
      :denied {:count 0 :last nil}  ; edits the hook denied
      :user-settings false
      :add-dir [\"/abs/dep\"]           ; with --add-dir; :unsupported for Codex
      :instructions [\"/repo/AGENTS.md\"]  ; instruction files the turn was given
      :context {:mode :hermetic ... :capabilities #{:read}}  ; what the turn was given, as in work-issue
      :settings-sources [\"project\" \"local\"]  ; Claude, --ambient only
      :usage {...} :cost-usd 0.12
      :budget {:limit 1M :spent 0.12M}}  ; only with a budget; BigDecimal

  The result is a review packet that cj run address-review --review reads (see
  cj doc address-review); it refuses one whose :head is no longer the PR's
  head commit unless given --allow-stale-review.

  The review is provider output. Check findings against the code before acting
  on them. Nothing is posted to GitHub; to comment, use gh pr review yourself."
  {:cj/args [{:name :pr :type :int :positional true :required true :doc "PR number"}
             {:name :provider :type :keyword :doc "claude or codex; overrides the tier's provider"}
             {:name :repo :type :string :doc "OWNER/REPO when not the current repository"}
             {:name :focus :type :string :doc "What the review should focus on"}
             {:name :model :type :string :doc "Provider model name; overrides the tier's model"}
             {:name :user-settings :type :boolean :doc "Load the user's personal Claude settings or Codex config in the turn"}
             {:name :ambient :type :boolean :doc "Run the turn with the machine's ambient context instead of hermetic"}
             {:name :add-dir :type :string :rest true
              :doc "Absolute existing directory the Claude turn may also read; repeatable"}
             {:name :budget-usd :type :number :doc "Spend cap in US dollars for the turn"}
             {:name :max-turns :type :int :doc "Most turns for a Claude turn, from 3 to 200; default 80"}]
   :cj/tier :strong
   :cj/capabilities #{:read}
   :cj/examples ["cj run review-pr 42"
                 "cj run review-pr 42 --provider codex"
                 "cj run review-pr 42 --tier fast"
                 "cj run review-pr 42 --repo owner/name --focus \"error handling\""
                 "cj run review-pr 42 --add-dir /home/me/src/dep --add-dir /home/me/src/sibling"]}
  (:require [clajent.cli.config :as config]
            [clajent.cli.diff :as diff]
            [clajent.cli.hooks :as hooks]
            [clajent.cli.turn :as turn]
            [clajent.gh :as gh]
            [clojure.java.io :as io]
            [clojure.string :as str]))

(def schema
  "Output schema in the strict form Codex requires: every object sets
  additionalProperties false and lists all of its properties in required, so
  a finding without a line has \"line\" null."
  {"type" "object"
   "additionalProperties" false
   "required" ["verdict" "summary" "findings"]
   "properties"
   {"verdict" {"type" "string" "enum" ["approve" "comment" "request-changes"]}
    "summary" {"type" "string"}
    "findings" {"type" "array"
                "items" {"type" "object"
                         "additionalProperties" false
                         "required" ["severity" "file" "line" "summary"]
                         "properties" {"severity" {"type" "string" "enum" ["high" "medium" "low"]}
                                       "file" {"type" "string"}
                                       "line" {"type" ["integer" "null"]}
                                       "summary" {"type" "string"}}}}}})

(defn normalize-review
  "Drop a null \"line\" from each finding, so a finding without a line has no
  \"line\" key."
  [review]
  (if (sequential? (get review "findings"))
    (update review "findings"
            (fn [findings]
              (mapv #(if (and (map? %) (contains? % "line") (nil? (get % "line"))) (dissoc % "line") %)
                    findings)))
    review))

(def capabilities "What the review turn may do (see clajent.cli.turn/capability-table)."
  (turn/declared-capabilities *ns*))

;; Tiers may tune the model but not loosen these.
(def provider-options (turn/capability-options capabilities {:claude {:max-turns 80}}))

(def turn-handlers "Turn hooks for the review turn." (turn/capability-handlers capabilities))

(defn check-add-dirs!
  "Throw :invalid-input unless every path is an absolute, existing directory."
  [paths]
  (doseq [path paths
          :let [file (io/file path)]]
    (when-not (and (.isAbsolute file) (.isDirectory file))
      (throw (ex-info (str "--add-dir must be an absolute, existing directory, got " (pr-str path))
                      {:kind :invalid-input :argument :add-dir :path path}))))
  paths)

(defn add-dir-options
  "Provider options for --add-dir paths: Claude's :add-dir, nothing for Codex."
  [provider paths]
  (when (and (seq paths) (= :claude provider))
    {:add-dir (vec paths)}))

(def max-diff "See clajent.cli.diff." diff/max-diff)

(defn check-diff!
  "Throw :empty-diff when the PR's diff is blank (see clajent.cli.diff)."
  [pr diff]
  (diff/check-diff! pr diff))

(defn prepare-diff
  "The diff for a prompt as {:text :chars :deleted-files :truncated?}: fully
  deleted files summarized, truncated at max-diff (see clajent.cli.diff)."
  [diff]
  (diff/prepare-diff diff))

(defn prompt
  ([pr diff focus] (prompt pr diff focus nil))
  ([pr {:keys [text truncated?]} focus add-dirs]
  (str "Review this pull request for correctness bugs, regressions and missing tests. "
       "Report only issues you can point to in the code; read surrounding files when the diff is not enough. "
       "Do not modify anything.\n\n"
       (when focus (str "Focus: " focus "\n\n"))
       (when (seq add-dirs)
         (str "You may also read these directories outside the checkout, for example dependencies: "
              (str/join ", " add-dirs) "\n\n"))
       "Title: " (get pr "title") "\n"
       "Branch: " (get pr "headRefName") " -> " (get pr "baseRefName") "\n\n"
       "Description:\n" (get pr "body") "\n\n"
       "Diff" (when truncated? " (truncated)") ":\n"
       text)))

(defn budget-options
  "Provider options for a budget in US dollars: Claude's :max-budget-usd, nothing
  for Codex (see clajent.cli.turn/budget-options)."
  [provider budget-usd]
  (if (and budget-usd (= :claude provider)) {:max-budget-usd budget-usd} {}))

(defn budget-report
  "The result's :budget and warnings for a run with budget-usd, with BigDecimal
  :limit and :spent as in clajent.cli.turn/budget-report."
  [provider budget-usd result]
  (when budget-usd
    (cond-> {:budget {:limit (bigdec budget-usd) :spent (bigdec (or (:cost-usd result) 0))}}
      (= :codex provider)
      (assoc :warnings ["Codex reports no cost and has no spend cap, so :budget-usd did not limit the Codex turn"]))))

(defn- view-repository
  "OWNER/REPO of the PR whose view has this URL, or nil."
  [view]
  (some->> (get view "url") (re-matches #"https://[^/]+/([^/]+/[^/]+)/pull/[0-9]+") second))

(defn review!
  "Review the PR in cwd, a checkout of its repository, and return the result
  map -main prints. args are -main's, with :tier resolved."
  [cwd {:keys [pr repo provider focus model tier user-settings ambient add-dir budget-usd max-turns]}]
  (let [ghopts (cond-> {:cwd cwd} repo (assoc :repo repo))
        fragment (config/tier tier {:provider provider :model model})
        provider (:provider fragment)]
    (turn/check-provider! provider)
    (check-add-dirs! add-dir)
    (let [user-settings (config/user-settings? "review-pr" user-settings)
          budget-usd (config/budget-usd "review-pr" tier budget-usd)
          max-turns (config/max-turns "review-pr" max-turns)
          context (config/turn-context cwd {:ambient ambient :user-settings user-settings})
          {:keys [instructions] isolation-options :provider-options} (config/isolation provider cwd context user-settings)
          options (turn/merge-options (:provider-options fragment) (provider-options provider)
                                      (turn/max-turns-options provider max-turns)
                                      isolation-options
                                      (add-dir-options provider add-dir)
                                      (budget-options provider budget-usd))
          ;; Read before the diff, so a push in between makes :head older than
          ;; the reviewed code (a false :stale-review), never newer.
          view (gh/pr-view pr (assoc ghopts :fields (conj gh/pr-view-fields "headRefOid")))
          reviewed-repo (view-repository view)
          diff (:out (gh/run (cond-> ["pr" "diff" (str pr)] repo (into ["--repo" repo])) {:cwd cwd}))
          _ (check-diff! pr diff)
          diff (prepare-diff diff)
          checks (gh/pr-checks pr ghopts)
          [result turn-hooks] (hooks/run! (merge fragment
                                                 {:cwd cwd
                                                  :prompt (prompt view diff focus (when (= :claude provider) add-dir))
                                                  :output-schema schema
                                                  :timeout-ms 900000
                                                  :context context
                                                  :provider-options options})
                                          (turn/capability-handlers capabilities))
          hint (turn/max-turns-hint "review-pr" [result])]
      (cond-> {:pr pr :title (get view "title") :checks (select-keys checks [:state :counts])
               :diff (dissoc diff :text)
               :status (:status result) :provider provider :tier tier
               :hooks (:hooks turn-hooks)
               :user-settings user-settings
               :instructions instructions
               :usage (:usage result) :cost-usd (:cost-usd result)}
        reviewed-repo (assoc :repo reviewed-repo)
        (get view "headRefOid") (assoc :head (get view "headRefOid"))
        (seq add-dir) (assoc :add-dir (if (= :claude provider) (vec add-dir) :unsupported))
        (:context result) (assoc :context (assoc (:context result) :capabilities capabilities))
        (:setting-sources options) (assoc :settings-sources (:setting-sources options))
        (:denied turn-hooks) (assoc :denied (:denied turn-hooks))
        (:hook-events turn-hooks) (assoc :hook-events (:hook-events turn-hooks))
        (contains? result :data) (assoc :review (normalize-review (:data result)))
        (not (contains? result :data)) (assoc :text (:text result))
        (:error result) (assoc :error (:error result))
        hint (assoc :hint hint)
        budget-usd (merge (budget-report provider budget-usd result))))))

(defn -main [args]
  (review! (System/getProperty "user.dir") args))
