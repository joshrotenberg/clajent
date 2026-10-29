(ns cj.recipes.plan-issue
  "Plan one GitHub issue with one read-only provider turn; print the plan as EDN or as a pull request body. Changes nothing.

  Run from a checkout of the repository. The recipe:

  1. Reads the issue and its comments with gh. Comments follow the body in the
     prompt as work-issue puts them: oldest first, keeping the newest 50,000
     characters.
  2. Runs one turn in the current directory with the provider and model of the
     recipe's tier (:default unless configured; see cj config), with read-only
     tools: Claude gets Read, Grep and Glob with dontAsk; Codex gets the
     read-only sandbox with never approval. As a second guard the Claude turn
     gets a PreToolUse hook (cj hook --turn deny-writes) that denies edit tools
     and Bash commands that write. Codex turns run without it
     (:hooks :unsupported).

     The turn runs without the user's personal provider setup (Claude
     --setting-sources project,local, Codex --ignore-user-config).
     --user-settings, or :recipes plan-issue {:user-settings true} in the
     user's ~/.config/cj/cj.edn, loads them. An AGENTS.md that the checkout's
     CLAUDE.md does not import is appended to the Claude prompt.

     --budget-usd N, or :budget-usd under :recipes plan-issue or on the tier in
     the user's ~/.config/cj/cj.edn, caps a Claude turn with --max-budget-usd.
     Codex reports no cost and has no spend cap; the result warns.
  3. Asks for structured output (see schema) and returns:

     {:issue 17 :title \"...\"
      :comments {:count 2 :truncated? false}
      :status :completed              ; provider status, not a judgment of the plan
      :provider :claude :tier :default
      :plan {\"summary\" \"...\"
             \"files\" [\"src/a.clj\" \"test/a_test.clj\"]  ; every path the plan changes, adds or deletes
             \"steps\" [{\"title\" \"...\" \"files\" [\"src/a.clj\"] \"detail\" \"...\"}]
             \"tests\" [\"...\"] \"risks\" [\"...\"] \"open_questions\" [\"...\"]}
      :hooks :attached                ; :unsupported for Codex
      :denied {:count 0 :last nil}    ; edits the hook denied
      :user-settings false
      :instructions [\"/repo/AGENTS.md\"]
      :settings-sources [\"project\" \"local\"]  ; Claude only
      :usage {...} :cost-usd 0.12
      :budget {:limit 1M :spent 0.12M}}  ; only with a budget; BigDecimal

     Paths in \"files\" are repository-relative: a leading ./ or the checkout's
     absolute path is removed, and every step's files are added to the
     top-level list when the turn left them out.

  --markdown prints the plan as a pull request body (see markdown) instead of
  EDN. When the turn returned no plan the EDN result is printed as usual.

  The plan is provider output. Check it against the code before working from it."
  {:cj/args [{:name :issue :type :int :positional true :required true :doc "Issue number"}
             {:name :provider :type :keyword :doc "claude or codex; overrides the tier's provider"}
             {:name :repo :type :string :doc "OWNER/REPO when not the current repository"}
             {:name :model :type :string :doc "Provider model name; overrides the tier's model"}
             {:name :markdown :type :boolean :doc "Print the plan as a pull request body instead of EDN"}
             {:name :user-settings :type :boolean :doc "Load the user's personal Claude settings or Codex config in the turn"}
             {:name :budget-usd :type :number :doc "Spend cap in US dollars for the turn"}]
   :cj/tier :default
   :cj/examples ["cj run plan-issue 17"
                 "cj run plan-issue 17 --markdown"
                 "cj run plan-issue 17 --repo owner/name --provider codex"
                 "cj run plan-issue 17 --tier strong --budget-usd 1"]}
  (:require [cj.recipes.work-issue :as work-issue]
            [clajent.cli.config :as config]
            [clajent.cli.hooks :as hooks]
            [clajent.cli.turn :as turn]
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

(def provider-options
  {:claude {:tools ["Read" "Grep" "Glob"] :permission-mode "dontAsk" :max-turns 60}
   :codex {:sandbox "read-only" :approval-policy "never"}})

(def turn-handlers "Turn hooks for the planning turn." [:deny-writes])

(defn relative-path
  "path relative to the checkout at cwd: without a leading ./ or cwd/."
  [cwd path]
  (let [prefix (str (str/replace cwd #"/+$" "") "/")
        path (str/trim (str path))]
    (cond (str/starts-with? path prefix) (subs path (count prefix))
          (str/starts-with? path "./") (recur cwd (subs path 2))
          :else path)))

(defn normalize-plan
  "Make the plan's paths relative to cwd and add every step's files to the
  top-level \"files\", keeping its order and dropping duplicates."
  [cwd plan]
  (if (map? plan)
    (let [rel (fn [paths] (vec (distinct (map #(relative-path cwd %) paths))))
          steps (mapv #(cond-> % (sequential? (get % "files")) (update "files" rel))
                      (filter map? (get plan "steps")))]
      (assoc plan
             "steps" steps
             "files" (rel (concat (get plan "files") (mapcat #(get % "files") steps)))))
    plan))

(defn- code [path] (str "`" path "`"))

(defn- bullets [items] (str/join "\n" (map #(str "- " %) items)))

(defn markdown
  "The plan as a pull request body for issue: Summary, Plan, Files, Tests,
  Risks and Open questions sections, leaving out empty ones, then Closes #N."
  [issue plan]
  (let [section (fn [title body] (when-not (str/blank? body) (str "## " title "\n\n" body)))
        step (fn [i {:strs [title files detail]}]
               (str (inc i) ". **" title "**"
                    (when-not (str/blank? detail) (str "\n\n   " (str/replace (str/trim detail) "\n" "\n   ")))
                    (when (seq files) (str "\n\n   Files: " (str/join ", " (map code files))))))]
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

(defn plan!
  "Run the planning turn for view, an issue read with comments, in cwd and
  return the result map. fragment is the resolved tier; budget is nil or
  (clajent.cli.turn/budget limit)."
  [cwd view {:keys [issue fragment tier user-settings budget]}]
  (let [provider (:provider fragment)
        instructions (config/instruction-files provider cwd)
        options (merge (:provider-options fragment) (provider-options provider)
                       (config/settings-options provider user-settings)
                       (config/instruction-options instructions)
                       (turn/budget-options provider budget))
        [result turn-hooks] (hooks/run! (merge fragment
                                               {:cwd cwd
                                                :prompt (prompt view)
                                                :output-schema schema
                                                :timeout-ms 900000
                                                :provider-options options})
                                        turn-handlers)]
    (turn/spend! budget result)
    (-> (cond-> {:issue issue :title (get view "title")
                 :comments (select-keys (work-issue/comments-section (get view "comments")) [:count :truncated?])
                 :status (:status result) :provider provider :tier tier
                 :hooks (:hooks turn-hooks)
                 :user-settings user-settings
                 :instructions instructions
                 :usage (:usage result) :cost-usd (:cost-usd result)}
          (:setting-sources options) (assoc :settings-sources (:setting-sources options))
          (:denied turn-hooks) (assoc :denied (:denied turn-hooks))
          (:hook-events turn-hooks) (assoc :hook-events (:hook-events turn-hooks))
          (contains? result :data) (assoc :plan (normalize-plan cwd (:data result)))
          (not (contains? result :data)) (assoc :text (:text result))
          (:error result) (assoc :error (:error result)))
        (turn/with-budget budget [provider]))))

(defn -main [{:keys [issue repo provider model tier user-settings budget-usd] markdown? :markdown}]
  (let [cwd (System/getProperty "user.dir")
        fragment (config/tier tier {:provider provider :model model})]
    (turn/check-provider! (:provider fragment))
    (let [result (plan! cwd (work-issue/issue-view issue cwd repo)
                        {:issue issue :fragment fragment :tier tier
                         :user-settings (config/user-settings? "plan-issue" user-settings)
                         :budget (turn/budget (config/budget-usd "plan-issue" tier budget-usd))})]
      (if (and markdown? (map? (:plan result)))
        (print (markdown issue (:plan result)))
        result))))
