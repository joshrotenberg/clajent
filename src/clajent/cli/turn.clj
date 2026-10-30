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
  - a shared budget (see budget) capping Claude turns;
  - status :interrupted, not :completed or :failed, when the turn stops at a
    provider usage limit (error kind :usage-limit), with a warning that the
    checkout holds partial, unchecked edits. A batch run shares a limit (see
    usage-limit): the first such turn stops the run, or with --wait-for-reset
    the turn runs again on its tier once the limit resets.

  checks-instruction and check-recipe? word the prompt's sentence about the
  project's checks. check-provider! and check-clean! are the usual preflight
  checks, and with-budget adds :budget to a result. A batch recipe checks
  stop-error before each item's turn, reports an item it kept from starting
  with not-started, and ends with stop-report and finish!."
  (:require [clajent.cli.config :as config]
            [clajent.cli.hooks :as hooks]
            [clajent.cli.runs :as runs]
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

(defn usage-limited?
  "Whether a provider result stopped at a provider usage limit."
  [result]
  (= :usage-limit (get-in result [:error :kind])))

(defn interrupted-warning
  "The warning for a turn that stopped at the usage limit error."
  [error]
  (str "The turn stopped at a provider usage limit"
       (when-let [t (:resets-at error)] (str " that resets at " t))
       " before it finished; the checkout holds its partial, unchecked edits."))

(def max-reset-wait-ms
  "The longest a run waits for a usage limit to reset (--wait-for-reset): six
  hours. A limit that resets later, or gives no reset time, stops the run."
  (* 6 60 60 1000))

(defn usage-limit
  "Usage-limit state shared by the turns of a batch run: {:wait? :state}, with
  :state an atom of {:error :stopped?}. wait? is --wait-for-reset."
  [wait?]
  {:wait? (boolean wait?) :state (atom {})})

(defn now-ms [] (System/currentTimeMillis))

(defn sleep! [ms] (Thread/sleep (long ms)))

(defn- reset-instant [error]
  (some-> (:resets-at error) java.time.Instant/parse))

(defn- reset-ms
  "Milliseconds from now until error's :resets-at, or nil without one."
  [error]
  (some-> (reset-instant error) .toEpochMilli (- (now-ms))))

(defn stop-error
  "The :usage-limit error that keeps a turn of the run from starting, or nil
  when it may start. While the run waits for a limit to reset, this sleeps
  until it has."
  [limit]
  (loop []
    (let [{:keys [error stopped?]} (some-> (:state limit) deref)
          ms (when error (reset-ms error))]
      (cond (nil? error) nil
            stopped? error
            (and ms (pos? ms)) (do (sleep! ms) (recur))
            :else nil))))

(defn pause!
  "After a turn of the run ended with the usage limit error: true, once the
  limit has reset, when the run waits for resets and the error's :resets-at
  is in the future and at most max-reset-wait-ms away, so the turn can run
  again. Otherwise mark the run stopped, so stop-error keeps further turns
  from starting, and return false. Always false without limit."
  [limit error]
  (boolean
   (when limit
     (let [ms (when (:wait? limit) (reset-ms error))]
       (if (and ms (pos? ms) (<= ms max-reset-wait-ms))
         (do (swap! (:state limit) update :error
                    #(if (and (reset-instant %) (pos? (compare (reset-instant %) (reset-instant error)))) % error))
             (nil? (stop-error limit)))
         (do (swap! (:state limit) assoc :error error :stopped? true)
             false))))))

(defn not-started
  "A batch item's result fields when stop-error kept its turn from starting."
  [error]
  {:status :not-started
   :error (assoc (select-keys error [:kind :resets-at])
                 :message "Not started: the run stopped at a provider usage limit")})

(defn stop-report
  "The :stopped part of a batch run's result when a usage limit stopped it,
  else nil: the items (by item-key) that :finished, were :interrupted, or
  were :not-started, the latest :resets-at they report, and :continue, the
  command to continue, cj resume ID, in the durable cj run id; without one, a
  :hint."
  [results item-key id]
  (let [of (fn [pred] (vec (keep #(when (pred (:status %)) (item-key %)) results)))
        stopped #{:interrupted :not-started}
        resets (keep #(when (stopped (:status %)) (get-in % [:error :resets-at])) results)]
    (when (some #(stopped (:status %)) results)
      (cond-> {:kind :usage-limit
               :finished (of (complement stopped))
               :interrupted (of #{:interrupted})
               :not-started (of #{:not-started})}
        (seq resets) (assoc :resets-at (last (sort-by #(java.time.Instant/parse %) resets)))
        id (assoc :continue (str "cj resume " id))
        (not id) (assoc :hint (str "Run it again to continue; with --durable a stopped run keeps what"
                                   " finished and continues with cj resume ID"))))))

(defn finish!
  "result, unless a usage limit stopped the batch run (result has :stopped) in
  a durable cj run: then throw it as an error with :kind :usage-limit, so the
  run stays unfinished and cj resume continues it."
  [recipe result]
  (if (and (:stopped result) (runs/id))
    (throw (ex-info (str recipe " stopped at a provider usage limit; " (get-in result [:stopped :continue])
                         " continues it")
                    (assoc result :kind :usage-limit)))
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
    (:error result) (assoc :error (select-keys (:error result) [:kind :message :resets-at]))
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
  with error kind :budget. A turn that stops at a usage limit makes the result
  :status :interrupted with a warning; limit is nil or (usage-limit wait?),
  shared by the turns of a batch run, and when pause! says the limit has reset
  the turn runs again on its tier, in the checkout as it was left."
  [cwd request {:keys [base fragment tier fallback no-gate user-settings ambient budget limit]}]
  (let [opts {:no-gate no-gate :user-settings user-settings :ambient ambient :budget budget}
        attempt! (fn [tier fragment] (assoc (turn! cwd request fragment opts) :tier tier :fragment fragment))
        before (tree-state cwd)
        first-try (attempt! tier fragment)
        retry? (and (:tier fallback)
                    (= :capacity (get-in first-try [:result :error :kind]))
                    (= before (tree-state cwd)))
        stopped? (and retry? (exhausted? budget))
        attempts (cond-> [first-try]
                   (and retry? (not stopped?)) (conj (attempt! (:tier fallback) (:fragment fallback))))
        attempts (loop [attempts attempts]
                   (let [{:keys [result] :as last-try} (peek attempts)]
                     (if (and (usage-limited? result) (not (exhausted? budget)) (pause! limit (:error result)))
                       (recur (conj attempts (attempt! (:tier last-try) (:fragment last-try))))
                       attempts)))
        {:keys [provider result turn-hooks options instructions] final-tier :tier} (peek attempts)
        result (cond-> result stopped? (assoc :status :failed :error (budget-error budget)))
        status (if (usage-limited? result) :interrupted (:status result))
        costs (keep (comp :cost-usd :result) attempts)]
    (when (= :completed status)
      (git/git cwd "add" "--intent-to-add" "."))
    (cond-> {:status status :provider provider :tier final-tier :summary (:text result)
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
      (:error result) (assoc :error (:error result))
      (= :interrupted status) (assoc :warnings [(interrupted-warning (:error result))]))))
