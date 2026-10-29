(ns clajent.cli.turn
  "One recipe turn that may edit the checkout, as work-issue, work-issues and
  address-review run it; for project and user recipes that run the same kind of
  turn with their own prompt.

  run-turn! runs a request (:prompt, optional :output-schema) in a checkout
  with:

  - the tier's provider and model, and once more on its :fallback tier when the
    turn fails with error kind :capacity and left HEAD and git status as they
    were;
  - write access without prompts: Claude gets acceptEdits with Bash allowed
    and background tasks disabled (CLAUDE_CODE_DISABLE_BACKGROUND_TASKS through
    --settings env); Codex gets the workspace-write sandbox with never approval;
  - a hermetic :context unless ambient is true or the user's cj.edn sets
    :context :mode :ambient (clajent.cli.config/turn-context): no ambient
    instructions, memory, settings or environment, with the configured house
    rules and the project's instruction files given explicitly; user-settings
    keeps the user's provider settings;
  - for an ambient turn, no user provider setup unless user-settings is true
    (Claude --setting-sources project,local, Codex --ignore-user-config; see
    clajent.cli.config/settings-options), and an AGENTS.md that no CLAUDE.md
    imports appended for Claude (clajent.cli.config/instruction-files);
  - the project's :stop check as a Stop hook unless no-gate (Claude only);
  - a shared budget (see budget) capping Claude turns.

  checks-instruction and check-recipe? word the prompt's sentence about the
  project's checks. check-provider! and check-clean! are the usual preflight
  checks, and with-budget adds :budget to a result."
  (:require [clajent.cli.config :as config]
            [clajent.cli.hooks :as hooks]
            [clajent.cli.skills :as skills]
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
  :settings), then the recipe's, then isolation-options (the :provider-options
  of clajent.cli.config/isolation). Claude also gets claude-env through
  --settings."
  [provider tier-options isolation-options]
  (cond-> (merge tier-options (provider-options provider) isolation-options)
    (= :claude provider) (assoc :settings {"env" claude-env})))

(defn budget
  "Spend state for a recipe run with a limit in US dollars (config/budget-usd):
  nil without a limit, else {:limit :spent} with :spent an atom that every turn
  of the run adds its :cost-usd to. Both are BigDecimal, as provider costs are,
  so the running total is exact."
  [limit]
  (when limit {:limit (bigdec limit) :spent (atom 0M)}))

(defn remaining [{:keys [limit spent]}] (- limit @spent))

(defn exhausted?
  "Whether a budget has nothing left to start another turn with."
  [budget]
  (boolean (and budget (not (pos? (remaining budget))))))

(defn budget-report [{:keys [limit spent]}] {:limit limit :spent @spent})

(defn budget-error [budget]
  (let [{:keys [limit spent]} (budget-report budget)]
    {:kind :budget :limit limit :spent spent
     :message (str "Budget of " limit " USD is spent (" spent " USD reported); no further turn was started")}))

(defn budget-options
  "Provider options that cap a turn at what is left of budget: Claude's
  :max-budget-usd. Codex has no spend cap and reports no cost, so it gets none;
  dollars are not converted to a :rollout-budget token limit."
  [provider budget]
  (if (and budget (= :claude provider)) {:max-budget-usd (remaining budget)} {}))

(defn budget-warnings
  "A warning when a run with a budget used Codex, which the budget cannot limit."
  [budget providers]
  (if (and budget (some #{:codex} providers))
    ["Codex reports no cost and has no spend cap, so :budget-usd did not limit the Codex turns"]
    []))

(defn spend!
  "Add a turn result's :cost-usd to budget; returns result."
  [budget result]
  (when-let [cost (and budget (:cost-usd result))]
    (swap! (:spent budget) + (bigdec cost)))
  result)

(defn with-budget
  "result with :budget {:limit :spent} and any budget-warnings for providers,
  when budget is set."
  [result budget providers]
  (if budget
    (let [warnings (budget-warnings budget providers)]
      (cond-> (assoc result :budget (budget-report budget))
        (seq warnings) (update :warnings (fnil into []) warnings)))
    result))

(defn- project-config [cwd]
  (config/read-file (java.io.File. (str cwd "/.cj") config/file-name)))

(defn gate-handlers
  "Turn handlers for the Stop gate: [:stop-gate] when the project configures
  :stop and the gate is not turned off."
  [cwd no-gate]
  (when (and (not no-gate) (:stop (project-config cwd)))
    [:stop-gate]))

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

(defn check-provider! [provider]
  (when-not (provider-options provider)
    (throw (ex-info "provider must be claude or codex" {:kind :invalid-input :provider provider}))))

(defn check-clean! [cwd]
  (when-not (str/blank? (git/git cwd "status" "--porcelain"))
    (throw (ex-info "Worktree has uncommitted changes" {:kind :dirty-worktree :cwd cwd}))))

(defn tree-state
  "HEAD and git status --porcelain with every untracked file, to tell whether a
  turn changed the checkout."
  [cwd]
  [(str/trim (git/git cwd "rev-parse" "HEAD"))
   (git/git cwd "status" "--porcelain" "--untracked-files=all")])

(defn- turn!
  "Run one provider turn in cwd with a resolved tier fragment. request holds
  :prompt and optionally :output-schema."
  [cwd request fragment {:keys [no-gate user-settings ambient budget]}]
  (let [provider (:provider fragment)
        context (config/turn-context cwd {:ambient ambient :user-settings user-settings})
        {:keys [instructions] isolation-options :provider-options} (config/isolation provider cwd context user-settings)
        options (merge (turn-options provider (:provider-options fragment) isolation-options)
                       (budget-options provider budget))
        handlers (gate-handlers cwd no-gate)
        [result turn-hooks] (hooks/run! (merge fragment
                                               (select-keys request [:prompt :output-schema])
                                               {:cwd cwd
                                                :timeout-ms 3600000
                                                :context context
                                                :provider-options options})
                                        handlers
                                        {}
                                        {:timeouts (when-let [t (:timeout-s (:stop (project-config cwd)))]
                                                     {:stop-gate t})})]
    (spend! budget result)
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
  already resolved against config; ambient is --ambient (see
  clajent.cli.config/turn-context). budget is nil or (budget limit), shared by
  every turn of the run: a Claude turn is capped at what is left of it, and
  when nothing is left the fallback turn is not started and the result fails
  with error kind :budget."
  [cwd request {:keys [base fragment tier fallback no-gate user-settings ambient budget]}]
  (let [opts {:no-gate no-gate :user-settings user-settings :ambient ambient :budget budget}
        before (tree-state cwd)
        first-try (assoc (turn! cwd request fragment opts) :tier tier)
        retry? (and (:tier fallback)
                    (= :capacity (get-in first-try [:result :error :kind]))
                    (= before (tree-state cwd)))
        stopped? (and retry? (exhausted? budget))
        attempts (cond-> [first-try]
                   (and retry? (not stopped?))
                   (conj (assoc (turn! cwd request (:fragment fallback) opts) :tier (:tier fallback))))
        {:keys [provider result turn-hooks options instructions] final-tier :tier} (peek attempts)
        result (cond-> result stopped? (assoc :status :failed :error (budget-error budget)))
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
      (:context result) (assoc :context (:context result))
      (:setting-sources options) (assoc :settings-sources (:setting-sources options))
      (:hook-events turn-hooks) (assoc :hook-events (:hook-events turn-hooks))
      (contains? result :data) (assoc :data (:data result))
      (:error result) (assoc :error (:error result)))))
