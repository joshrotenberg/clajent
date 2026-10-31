(ns cj.recipes.plan-issue
  "Plan one GitHub issue with one read-only provider turn; print the plan as EDN or as a pull request body. Changes nothing.

  Run from a checkout of the repository. The recipe:

  1. Reads the issue and its comments with gh. Comments follow the body in the
     prompt as work-issue puts them: oldest first, keeping the newest 50,000
     characters.
  2. Runs one turn in the current directory with the provider and model of the
     recipe's tier (:default unless configured; see cj config), with the
     #{:read} capabilities (see cj doc clajent.cli.turn/capability-table):
     Claude gets Read, Grep and Glob with dontAsk and no MCP servers; Codex
     gets the read-only sandbox with never approval and no web search,
     connectors or sub-agents. As a second guard the Claude turn gets a
     PreToolUse hook (cj hook --turn deny-writes) that denies edit tools and
     Bash commands that write. Codex turns run without it
     (:hooks :unsupported).

     The turn is hermetic, as in work-issue (see cj doc work-issue): only the
     house rules in the user's cj.edn :context and the checkout's instruction
     files, passed explicitly, and an environment allowlist.
     --user-settings, or :recipes plan-issue {:user-settings true} in the
     user's ~/.config/cj/cj.edn, loads the user's provider settings within
     that. --ambient runs it as before :context (Claude --setting-sources
     project,local, Codex --ignore-user-config, and an AGENTS.md that the
     checkout's CLAUDE.md does not import appended to the Claude prompt).

     --budget-usd N, or :budget-usd under :recipes plan-issue or on the tier in
     the user's ~/.config/cj/cj.edn, caps a Claude turn with --max-budget-usd.
     Codex reports no cost and has no spend cap; the result warns.

     A Claude turn gets 60 turns. --max-turns N, or :recipes plan-issue
     {:max-turns N} in a user or project cj.edn, sets another limit from 3 to
     200; Codex has no turn limit. A turn that reaches it fails with error
     kind :max-turns, keeps its last text as :text, and the result has a
     :hint naming both settings.
  3. Asks for structured output (see schema) and returns:

     {:issue 17 :title \"...\"
      :comments {:count 2 :truncated? false}
      :status :completed              ; provider status, not a judgment of the plan;
                                      ; :interrupted at a provider usage limit
      :provider :claude :tier :default
      :plan {\"summary\" \"...\"
             \"files\" [\"src/a.clj\" \"test/a_test.clj\"]  ; every path the plan changes, adds or deletes
             \"steps\" [{\"title\" \"...\" \"files\" [\"src/a.clj\"] \"detail\" \"...\"}]
             \"tests\" [\"...\"] \"risks\" [\"...\"] \"open_questions\" [\"...\"]}
      :hooks :attached                ; :unsupported for Codex
      :denied {:count 0 :last nil}    ; edits the hook denied
      :user-settings false
      :instructions [\"/repo/AGENTS.md\"]
      :context {:mode :hermetic ... :capabilities #{:read}}  ; what the turn was given, as in work-issue
      :settings-sources [\"project\" \"local\"]  ; Claude, --ambient only
      :usage {...} :cost-usd 0.12
      :budget {:limit 1M :spent 0.12M}}  ; only with a budget; BigDecimal

     Paths in \"files\" are repository-relative: a leading ./ or the checkout's
     absolute path is removed, and every step's files are added to the
     top-level list when the turn left them out.

  --markdown prints the plan as a pull request body (see markdown) instead of
  EDN. When the turn did not complete or returned no plan the EDN result is
  printed as usual.

  The plan is provider output. Check it against the code before working from it."
  {:cj/args [{:name :issue :type :int :positional true :required true :doc "Issue number"}
             {:name :provider :type :keyword :doc "claude or codex; overrides the tier's provider"}
             {:name :repo :type :string :doc "OWNER/REPO when not the current repository"}
             {:name :model :type :string :doc "Provider model name; overrides the tier's model"}
             {:name :markdown :type :boolean :doc "Print the plan as a pull request body instead of EDN"}
             {:name :user-settings :type :boolean :doc "Load the user's personal Claude settings or Codex config in the turn"}
             {:name :ambient :type :boolean :doc "Run the turn with the machine's ambient context instead of hermetic"}
             {:name :budget-usd :type :number :doc "Spend cap in US dollars for the turn"}
             {:name :max-turns :type :int :doc "Most turns for a Claude turn, from 3 to 200; default 60"}]
   :cj/tier :default
   :cj/capabilities #{:read}
   :cj/examples ["cj run plan-issue 17"
                 "cj run plan-issue 17 --markdown"
                 "cj run plan-issue 17 --repo owner/name --provider codex"
                 "cj run plan-issue 17 --tier strong --budget-usd 1"]}
  (:require [cj.recipes.work-issue :as work-issue]
            [clajent.cli.config :as config]
            [clajent.cli.hooks :as hooks]
            [clajent.cli.turn :as turn]
            [clojure.java.io :as io]
            [clojure.string :as str]))

(def schema
  "Output schema in the strict form Codex requires: every object sets
  additionalProperties false and lists all of its properties in required."
  (let [strings {"type" "array" "items" {"type" "string"}}]
    {"type" "object"
     "additionalProperties" false
     "required" ["summary" "files" "steps" "tests" "risks" "open_questions"]
     "properties"
     {"summary" {"type" "string"}
      "files" strings
      "steps" {"type" "array"
               "items" {"type" "object"
                        "additionalProperties" false
                        "required" ["title" "files" "detail"]
                        "properties" {"title" {"type" "string"}
                                      "files" strings
                                      "detail" {"type" "string"}}}}
      "tests" strings
      "risks" strings
      "open_questions" strings}}))

(defn prompt [issue]
  (let [{:keys [text]} (work-issue/comments-section (get issue "comments"))]
    (str "Write an implementation plan for this GitHub issue in the current repository. "
         "Read the issue and the code it touches before planning; do not modify anything. "
         "The plan is the draft pull request body written before any code changes.\n\n"
         "Return:\n"
         "- summary: what the change does and why, in a few sentences.\n"
         "- files: every path the plan expects to change, add or delete, relative to the "
         "repository root. List all of them; other tools build conflict checks from this list.\n"
         "- steps: the steps in order, each with a title, the repository-relative files it "
         "touches, and detail saying what changes.\n"
         "- tests: the tests to add or update.\n"
         "- risks: what could break or needs care.\n"
         "- open_questions: what the issue leaves undecided. Use an empty list when nothing is.\n\n"
         "Issue #" (get issue "number") ": " (get issue "title") "\n\n"
         (get issue "body")
         (when text (str "\n\n" text)))))

(def capabilities "What the planning turn may do (see clajent.cli.turn/capability-table)."
  (turn/declared-capabilities *ns*))

;; Tiers may tune the model but not loosen these.
(def provider-options (turn/capability-options capabilities {:claude {:max-turns 60}}))

(def turn-handlers "Turn hooks for the planning turn." (turn/capability-handlers capabilities))

(defn relative-path
  "path relative to the checkout at cwd: without a leading ./ or cwd/, tried
  with cwd as given and canonical. A path equal to the checkout is \"\"."
  [cwd path]
  (let [roots (distinct (map #(str/replace % #"/+$" "") [cwd (.getCanonicalPath (io/file cwd))]))
        path (str/trim path)]
    (if-let [root (some #(when (or (= path %) (str/starts-with? path (str % "/"))) %) roots)]
      (recur cwd (subs path (min (count path) (inc (count root)))))
      (if (str/starts-with? path "./") (recur cwd (subs path 2)) path))))

(defn normalize-plan
  "Make the plan's paths relative to cwd and add every step's files to the
  top-level \"files\", keeping its order and dropping duplicates, blanks and
  entries that are not strings."
  [cwd plan]
  (if (map? plan)
    (let [paths (fn [v] (when (sequential? v) (filter string? v)))
          rel (fn [v] (vec (distinct (remove str/blank? (map #(relative-path cwd %) (paths v))))))
          steps (mapv #(cond-> % (sequential? (get % "files")) (update "files" rel))
                      (filter map? (get plan "steps")))]
      (assoc plan
             "steps" steps
             "files" (rel (concat (paths (get plan "files")) (mapcat #(paths (get % "files")) steps)))))
    plan))

(defn- code [path] (str "`" path "`"))

(defn- indent [text] (str/replace (str/trim text) "\n" "\n   "))

(defn- bullets [items] (str/join "\n" (map #(str "- " (str/replace (str/trim (str %)) "\n" "\n  ")) items)))

(defn markdown
  "The plan as a pull request body for issue: Summary, Plan, Files, Tests,
  Risks and Open questions sections, leaving out empty ones, then Closes #N."
  [issue plan]
  (let [section (fn [title body] (when-not (str/blank? body) (str "## " title "\n\n" body)))
        step (fn [i {:strs [title files detail]}]
               (str (inc i) "." (when-not (str/blank? title) (str " **" (str/trim title) "**"))
                    (when-not (str/blank? detail) (str (if (str/blank? title) " " "\n\n   ") (indent detail)))
                    (when (and (sequential? files) (seq files)) (str "\n\n   Files: " (str/join ", " (map code files))))))]
    (str (str/join "\n\n"
                   (remove nil?
                           [(section "Summary" (get plan "summary"))
                            (section "Plan" (str/join "\n\n" (map-indexed step (get plan "steps"))))
                            (section "Files" (bullets (map code (get plan "files"))))
                            (section "Tests" (bullets (get plan "tests")))
                            (section "Risks" (bullets (get plan "risks")))
                            (section "Open questions" (bullets (get plan "open_questions")))
                            (when issue (str "Closes #" issue "."))]))
         "\n")))

(defn read-only-turn!
  "Run one read-only turn in cwd with prompt and output-schema: the planning
  turn's tools, sandbox, deny-writes hook and settings. fragment is the resolved
  tier; budget is nil or (clajent.cli.turn/budget limit) and gets the turn's
  cost; ambient is --ambient (see clajent.cli.config/turn-context); max-turns
  is nil or clajent.cli.config/max-turns. Returns
  {:provider :result :turn-hooks :options :instructions}."
  [cwd prompt output-schema {:keys [fragment user-settings ambient budget max-turns]}]
  (let [provider (:provider fragment)
        context (config/turn-context cwd {:ambient ambient :user-settings user-settings})
        {:keys [instructions] isolation-options :provider-options} (config/isolation provider cwd context user-settings)
        options (merge (:provider-options fragment) (provider-options provider)
                       (turn/max-turns-options provider max-turns)
                       isolation-options
                       (turn/budget-options provider budget))
        [result turn-hooks] (hooks/run! (merge fragment
                                               {:cwd cwd
                                                :prompt prompt
                                                :output-schema output-schema
                                                :timeout-ms 900000
                                                :context context
                                                :provider-options options})
                                        turn-handlers)]
    (turn/spend! budget result)
    {:provider provider :result result :turn-hooks turn-hooks :options options :instructions instructions}))

(defn read-only-turns!
  "read-only-turn!, run again each time it stops at a provider usage limit
  that clajent.cli.turn/run-again? says has reset (opts :limit, nil or shared
  by a batch run's turns), while the budget lasts. Returns
  {:turn the last read-only-turn! :status :cost-usd}: :status is
  :interrupted when the last turn stopped at a usage limit, and :cost-usd
  sums every turn's."
  [cwd prompt output-schema {:keys [budget limit] :as opts}]
  (let [turns (loop [turns [(read-only-turn! cwd prompt output-schema opts)]]
                (let [result (:result (peek turns))]
                  (if (turn/run-again? limit budget result)
                    (recur (conj turns (read-only-turn! cwd prompt output-schema opts)))
                    turns)))
        result (:result (peek turns))
        costs (keep (comp :cost-usd :result) turns)]
    {:turn (peek turns)
     :status (if (turn/usage-limited? result) :interrupted (:status result))
     :cost-usd (when (seq costs) (reduce + costs))}))

(defn plan!
  "Run the planning turn for view, an issue read with comments, in cwd and
  return the result map. fragment is the resolved tier; budget is nil or
  (clajent.cli.turn/budget limit); limit is as in read-only-turns!."
  [cwd view {:keys [issue tier user-settings budget] :as opts}]
  (let [{:keys [status cost-usd] {:keys [provider result turn-hooks options instructions]} :turn}
        (read-only-turns! cwd (prompt view) schema opts)]
    (-> (cond-> {:issue issue :title (get view "title")
                 :comments (select-keys (work-issue/comments-section (get view "comments")) [:count :truncated?])
                 :status status :provider provider :tier tier
                 :hooks (:hooks turn-hooks)
                 :user-settings user-settings
                 :instructions instructions
                 :usage (:usage result) :cost-usd cost-usd}
          (:context result) (assoc :context (assoc (:context result) :capabilities capabilities))
          (:setting-sources options) (assoc :settings-sources (:setting-sources options))
          (:denied turn-hooks) (assoc :denied (:denied turn-hooks))
          (:hook-events turn-hooks) (assoc :hook-events (:hook-events turn-hooks))
          (contains? result :data) (assoc :plan (normalize-plan cwd (:data result)))
          (not (contains? result :data)) (assoc :text (:text result))
          (:error result) (assoc :error (:error result)))
        (turn/with-budget budget [provider]))))

(defn -main [{:keys [issue repo provider model tier user-settings ambient budget-usd max-turns] markdown? :markdown}]
  (let [cwd (System/getProperty "user.dir")
        fragment (config/tier tier {:provider provider :model model})
        max-turns (config/max-turns "plan-issue" max-turns)]
    (turn/check-provider! (:provider fragment))
    (let [result (plan! cwd (work-issue/issue-view issue cwd repo)
                        {:issue issue :fragment fragment :tier tier
                         :user-settings (config/user-settings? "plan-issue" user-settings)
                         :ambient ambient
                         :budget (turn/budget (config/budget-usd "plan-issue" tier budget-usd))
                         :max-turns max-turns})
          hint (turn/max-turns-hint "plan-issue" [result])]
      (if (and markdown? (= :completed (:status result)) (map? (:plan result)))
        (print (markdown issue (:plan result)))
        (cond-> result hint (assoc :hint hint))))))
