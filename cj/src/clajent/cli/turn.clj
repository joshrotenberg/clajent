(ns clajent.cli.turn
  "One recipe turn that may edit the checkout, as work-issue, work-issues and
  address-review run it; for project and user recipes that run the same kind of
  turn with their own prompt.

  run-turn! runs a request (:prompt, optional :output-schema) in a checkout
  with:

  - the tier's provider and model, and once more on its :fallback tier when the
    turn fails with error kind :capacity and left HEAD and git status as they
    were;
  - the #{:edit} capabilities (see capability-table), write access without
    prompts: Claude gets acceptEdits with Bash allowed, and background tasks
    disabled (CLAUDE_CODE_DISABLE_BACKGROUND_TASKS through --settings env);
    Codex gets the workspace-write sandbox with never approval. :context has
    them as :capabilities, and a recipe whose :cj/capabilities do not grant
    them cannot run the turn;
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
  - a shared budget (see budget), or an item's hold of it (see reserve!),
    capping Claude turns;
  - status :interrupted, not :completed or :failed, when the turn stops at a
    provider usage limit (error kind :usage-limit), with a warning that says
    whether the checkout holds partial, unchecked edits. A batch run shares a
    limit (see usage-limit): the first such turn stops the run, or with
    --wait-for-reset the turn continues its session on its tier once the
    limit resets;
  - the native :session, {:provider :id}, of the last turn and of each of
    :attempts, nil when the provider reported none; each attempt's :model
    (nil: the provider's default) and :turn-id, the id its receipts carry;
  - :envelope, the cj source and provider CLIs the turns ran with (see
    clajent.cli.receipts/envelope);
  - lifecycle receipts on stderr and in the run's receipt file when the cj
    run turned them on, with --receipts or cj.edn's :receipts (see
    clajent.cli.receipts).

  checks-instruction and check-recipe? word the prompt's sentence about the
  project's checks. check-provider! and check-clean! are the usual preflight
  checks, and with-budget adds :budget to a result. A batch recipe counts its
  items and its concurrency on the budget with expect!, runs each item's
  turn with item!, checks stop-error before it starts, holds the item's
  share of the budget with with-hold, reports an item it kept from starting
  with not-started, and ends with stop-report and finish!. set-aside keeps a
  share of the budget for a turn that follows the items.

  capability-table maps the capabilities of a turn to each provider's options
  and turn hooks; capability-options and capability-handlers give them to a
  turn, within what the running recipe's :cj/capabilities grant (see
  clajent.cli.recipes/check-granted!), and merge-options assembles a turn's
  options so that Codex features the fragment disables stay disabled.
  run-capable! runs a turn with its capabilities, and a turn with none as a
  direct API call (clajent.rest) when its tier's :engine is :api."
  (:require [clajent.cli.config :as config]
            [clajent.cli.hooks :as hooks]
            [clajent.cli.receipts :as receipts]
            [clajent.cli.recipes :as recipes]
            [clajent.cli.runs :as runs]
            [clajent.cli.skills :as skills]
            [clajent.durable :as durable]
            [clajent.git :as git]
            [clajent.rest :as rest]
            [clajent.task :as task]
            [clojure.string :as str]))

(def providers "The providers capability-table grants capabilities on." #{:claude :codex})

(def capability-table
  "What a recipe turn may do, by its set of capabilities: each provider's
  options and the :handlers, turn hooks (see clajent.cli.hooks), that grant it.
  A recipe declares every capability its turns use as :cj/capabilities in its
  ns metadata, which cj run grants (see clajent.cli.recipes/check-granted!);
  cj doc and cj doctor show it, and the turn's :context in the result has its
  set as :capabilities.

  - #{} no tools: the prompt carries all the turn needs.
  - #{:read} reading and searching the files.
  - #{:web} searching and fetching the web.
  - #{:read :web} both.
  - #{:edit} editing the checkout, as run-turn! runs a worktree turn.

  Claude: --tools lists the built-in tools of a set without :edit, and
  --allowed-tools those of them that ask for permission (the web tools), with
  dontAsk denying the rest; strict MCP config keeps MCP servers out, since
  --tools limits only built-in tools, even with --ambient; the deny-writes
  PreToolUse hook is a second guard. #{:edit} keeps every tool, with
  acceptEdits and Bash allowed.

  Codex has no tool list. A set without :edit gets the read-only sandbox with
  never approval, which refuses writes but not reads; the git repository
  check skipped, which the sandbox makes safe, so the cwd need not be a
  checkout; live web search with :web, else none; and connectors (apps) and
  sub-agents (multi_agent) disabled, and without :read the shell and image
  viewing (shell_tool, view_image) too. Its other built-in tools stay on,
  such as apply_patch, which the sandbox refuses. #{:edit} gets the
  workspace-write sandbox with never approval. Codex turns run without turn
  hooks (:hooks :unsupported)."
  (let [read-tools ["Read" "Grep" "Glob"]
        web-tools ["WebSearch" "WebFetch"]
        claude {:permission-mode "dontAsk" :strict-mcp-config true}
        codex {:sandbox "read-only" :approval-policy "never" :skip-git-repo-check true}
        no-shell ["shell_tool" "apps" "multi_agent" "view_image"]
        shell ["apps" "multi_agent"]]
    {#{} {:claude (assoc claude :tools [])
          :codex (assoc codex :web-search "disabled" :disabled-features no-shell)
          :handlers [:deny-writes]}
     #{:read} {:claude (assoc claude :tools read-tools)
               :codex (assoc codex :web-search "disabled" :disabled-features shell)
               :handlers [:deny-writes]}
     #{:web} {:claude (assoc claude :tools web-tools :allowed-tools web-tools)
              :codex (assoc codex :web-search "live" :disabled-features no-shell)
              :handlers [:deny-writes]}
     #{:read :web} {:claude (assoc claude :tools (into read-tools web-tools) :allowed-tools web-tools)
                    :codex (assoc codex :web-search "live" :disabled-features shell)
                    :handlers [:deny-writes]}
     #{:edit} {:claude {:permission-mode "acceptEdits" :allowed-tools ["Bash"]}
               :codex {:sandbox "workspace-write" :approval-policy "never"}
               :handlers []}}))

(defn check-capabilities!
  "caps when capability-table has that set, else throws :invalid-recipe."
  [caps]
  (when-not (and (set? caps) (contains? capability-table caps))
    (throw (ex-info (str "Capabilities must be one of "
                         (str/join ", " (map pr-str (sort-by (juxt count pr-str) (keys capability-table))))
                         ", not " (pr-str caps))
                    {:kind :invalid-recipe :capabilities caps})))
  caps)

(defn declared-capabilities
  "The :cj/capabilities a recipe namespace declares in its metadata, checked
  by check-capabilities!. A recipe whose turns all have that set calls it as
  it loads, with *ns*."
  [ns]
  (check-capabilities! (:cj/capabilities (meta ns))))

(defn- granted! [caps]
  (recipes/check-granted! (check-capabilities! caps)))

(def tuning-keys
  "The options capability-options takes from a recipe, per provider: the
  tier's model tuning; for Claude the turn limit, spend cap and session
  persistence; for Codex session persistence and features to disable besides
  the set's."
  {:claude (into (config/tier-option-keys :claude) [:max-turns :max-budget-usd :no-session-persistence])
   :codex (into (config/tier-option-keys :codex) [:ephemeral :disabled-features])})

(defn- grant-options [caps more]
  (let [grants (capability-table (check-capabilities! caps))]
    (into {} (for [p providers
                   :let [own (get more p)
                         granted (get grants p)
                         other (remove (tuning-keys p) (keys own))
                         features (distinct (concat (:disabled-features granted) (:disabled-features own)))]]
               (if (seq other)
                 (throw (ex-info (str "A recipe's " (name p) " options for capabilities " (pr-str caps)
                                      " may only tune the turn, not set " (str/join " " (sort other)))
                                 {:kind :invalid-recipe :provider p :keys (vec (sort other)) :capabilities caps}))
                 [p (cond-> (merge own granted) (seq features) (assoc :disabled-features (vec features)))])))))

(defn capability-options
  "Each provider's options for a turn with caps: capability-table's, with the
  recipe's own in more ({provider options}), which may only hold tuning-keys,
  so that they cannot change what caps grant; Codex features more disables
  stay disabled. Throws :invalid-recipe for other options, and
  :capability-denied when the running recipe does not grant caps (see
  clajent.cli.recipes/check-granted!)."
  [caps more]
  (grant-options (granted! caps) more))

(defn capability-handlers
  "The turn handlers (see clajent.cli.hooks) of a turn with caps; throws
  :capability-denied when the running recipe does not grant caps."
  [caps]
  (:handlers (capability-table (granted! caps))))

(defn merge-options
  "One provider's options for a turn from maps, merged left to right as merge
  does, except that Codex :disabled-features accumulate: a feature any of them
  disables stays disabled, in the order first named. A recipe assembles a
  turn's options with it, the tier's or caller's fragment first and its
  capability-options after, so a feature the fragment turns off stays off."
  [& maps]
  (let [features (distinct (mapcat :disabled-features maps))]
    (cond-> (apply merge maps)
      (seq features) (assoc :disabled-features (vec features)))))

(def edit-capabilities "The capabilities of the turn run-turn! runs." #{:edit})

;; Not checked against a grant: this namespace can load while a recipe does.
(def provider-options
  "Each provider's options for the turn run-turn! runs: edit-capabilities',
  and 200 Claude turns."
  (grant-options edit-capabilities {:claude {:max-turns 200}}))

(def claude-env
  "Disables background Bash tasks, so print mode cannot end a turn waiting on a
  task and then continue the invocation when it finishes."
  {"CLAUDE_CODE_DISABLE_BACKGROUND_TASKS" "1"})

(defn turn-options
  "Provider options for the turn: the tier's (model tuning only, so never
  :settings), then provider-options, then isolation-options (the
  :provider-options of clajent.cli.config/isolation), with merge-options.
  Claude also gets claude-env through --settings."
  [provider tier-options isolation-options]
  (cond-> (merge-options tier-options (provider-options provider) isolation-options)
    (= :claude provider) (assoc :settings {"env" claude-env})))

(defn budget
  "Spend state for a recipe run with a limit in US dollars (config/budget-usd):
  nil without a limit, else {:limit :ledger}, :ledger an atom shared by every
  turn of the run of {:spent :held :pending :holding :concurrency}: :spent is
  the :cost-usd the turns reported, :held what the holds of running turns
  (see reserve!) have not spent, :holding how many holds there are, :pending
  how many of the items the run expects (expect!) have not ended (see
  with-item), and :concurrency how many of those run at a time. Amounts are
  BigDecimal, as provider costs are, so the totals are exact."
  [limit]
  (when limit {:limit (bigdec limit) :ledger (atom {:spent 0M :held 0M :pending 0 :holding 0 :concurrency 1})}))

(defn spent "What the turns on budget reported spending." [budget] (:spent @(:ledger budget)))

(defn- trimmed
  "x without trailing zeros, as 0.05 rather than 0.050000, and never in
  exponent form, for --max-budget-usd and messages."
  [^BigDecimal x]
  (let [x (.stripTrailingZeros x)] (cond-> x (neg? (.scale x)) (.setScale 0))))

(defn- unheld
  "What budget's limit leaves of its ledger once spent and held are taken."
  [{:keys [limit ledger]}]
  (let [{:keys [spent held]} @ledger] (- limit spent held)))

(defn remaining
  "What a turn on budget may still spend: for a hold (see reserve!), what it
  has not spent of its share, less what other turns spent over theirs; else
  what budget has neither spent nor held for running turns."
  [budget]
  (let [left (unheld budget)]
    (trimmed (if-let [hold (:hold budget)]
               (+ (or @hold 0M) (min 0M left))
               left))))

(defn exhausted?
  "Whether a budget, or a hold of one, has nothing left to start another turn
  with."
  [budget]
  (boolean (and budget (not (pos? (remaining budget))))))

(defn budget-report [budget] {:limit (:limit budget) :spent (spent budget)})

(defn budget-error
  "The error of a turn not started because budget, or a hold of it, has
  nothing left; :held, when running turns hold part of budget, says how
  much."
  [budget]
  (let [{:keys [limit spent]} (budget-report budget)
        held (trimmed (:held @(:ledger budget)))]
    (cond-> {:kind :budget :limit limit :spent spent
             :message (str (if (:hold budget) "The turn's share of the budget of " "Budget of ")
                           limit " USD is spent (" spent " USD reported"
                           (when (pos? held) (str ", " held " USD held by running turns"))
                           "); no further turn was started")}
      (pos? held) (assoc :held held))))

(defn expect!
  "Count n more items of the run whose turns share budget, concurrency of
  them at a time (see reserve!)."
  [budget n concurrency]
  (when budget (swap! (:ledger budget) #(-> % (update :pending + n) (assoc :concurrency concurrency)))))

(defn done!
  "Count one item that budget expects (expect!) as ended, whether or not its
  turn ran. with-item does this for an item that ends without a hold."
  [budget]
  (when budget (swap! (:ledger budget) update :pending #(max 0 (dec %)))))

(def ^:private ^:dynamic *item*
  "Within with-item, a volatile that is true once a hold (with-hold) is to
  end the item on its budget when it is released."
  nil)

(defn with-item
  "(f) as one of the items budget expects (expect!), which ends once f
  returns or throws. When f holds a share of budget (with-hold), releasing
  the hold ends the item in the same step, so an item starting then divides
  what it left among the items still to run; otherwise the item ends after
  f (done!). item! runs its item this way."
  [budget f]
  (let [held (volatile! false)]
    (try (binding [*item* held] (f))
         (finally (when-not @held (done! budget))))))

(defn reserve!
  "Hold budget's share for the turns of an item starting now: what budget has
  neither spent nor held, divided among the turns that can start alongside
  it, this one included: the run's concurrency (expect!) less the items that
  hold a share, and no more than the items it expects that have neither
  ended nor hold one. So a run of one turn at a time gives each turn all
  that is left, and turns that start together cannot spend more than budget
  between them. Without expected items the share is all that is left.
  Returns the hold, budget with :hold, an atom of what the share has not
  spent: a budget for budget-options, spend!, exhausted? and run-turn!'s
  :budget, that release! ends. nil without budget or when the share is not
  positive."
  [budget]
  (when budget
    (let [share (volatile! 0M)]
      (swap! (:ledger budget)
             (fn [{:keys [spent held pending holding concurrency] :as ledger}]
               (let [left (- (:limit budget) spent held)
                     n (max 1 (- (min concurrency pending) holding))
                     s (trimmed (if (= 1 n) left (.divide ^BigDecimal left (bigdec n) 6 java.math.RoundingMode/DOWN)))]
                 (vreset! share s)
                 (cond-> ledger (pos? s) (-> (update :held + s) (update :holding inc))))))
      (when (pos? @share) (assoc budget :hold (atom @share))))))

(defn release!
  "Return what hold (see reserve!) has not spent to its budget, once, and
  end its item there when with-hold took it for one (see with-item). Does
  nothing for nil or a budget that is not a hold."
  [hold]
  (when-let [h (some-> (:hold hold) (reset-vals! nil) first)]
    (swap! (:ledger hold) #(cond-> (-> % (update :held - h) (update :holding dec))
                             (::item? hold) (update :pending (fn [p] (max 0 (dec p))))))))

(defn with-hold
  "(f hold), hold being what reserve! holds of budget for an item's turns,
  released once f returns or throws; (f nil) without budget. The first hold
  taken within with-item ends that item when it is released. When budget
  has no share to hold, f is not called and this returns (skipped
  (budget-error budget))."
  [budget skipped f]
  (if-not budget
    (f nil)
    (if-let [hold (reserve! budget)]
      (let [item? (boolean (when-let [item *item*] (when-not @item (vreset! item true))))
            hold (cond-> hold item? (assoc ::item? true))]
        (try (f hold) (finally (release! hold))))
      (skipped (budget-error budget)))))

(defn set-aside
  "budget for n turns that a final turn follows, nil without budget: the same
  ledger, with a limit that sets aside an equal share of what is left,
  1/(n+1), for the final turn, which runs on budget itself."
  [budget n]
  (when budget
    (let [left (max 0M (remaining budget))]
      (update budget :limit - (.divide ^BigDecimal (bigdec left) (bigdec (inc n)) 6 java.math.RoundingMode/UP)))))

(defn budget-options
  "Provider options that cap a turn at what it may spend of budget
  (remaining): Claude's :max-budget-usd. Codex has no spend cap and reports
  no cost, so it gets none; dollars are not converted to a :rollout-budget
  token limit."
  [provider budget]
  (if (and budget (= :claude provider)) {:max-budget-usd (remaining budget)} {}))

(defn max-turns-options
  "Provider options for a read-only recipe run's limit of n turns
  (config/max-turns): Claude's :max-turns. Codex has no turn limit, so it gets
  none, and nil n keeps the recipe's own."
  [provider n]
  (if (and n (= :claude provider)) {:max-turns n} {}))

(defn max-turns-hint
  "The :hint of a read-only recipe's result when any of results, its turns
  that --max-turns limits, stopped at Claude's turn limit (error kind
  :max-turns): it says so and names the two settings that raise the limit.
  nil when none did."
  [recipe results]
  (when (some #(= :max-turns (get-in % [:error :kind])) results)
    (let [[least most] config/max-turns-range]
      (str "A turn used all its turns before it finished; its last text is kept as :text. "
           "Raise the limit with --max-turns N, or :recipes " recipe " {:max-turns N} in cj.edn, "
           "N from " least " to " most "."))))

(defn budget-warnings
  "A warning when a run with a budget had Codex turns among providers that
  the budget could not limit: unless every Codex turn spend! saw on budget
  was a direct API call (see run-capable!), which has a price."
  [budget providers]
  (let [{:keys [codex]} (some-> budget :ledger deref)]
    (if (and budget (some #{:codex} providers) (or (contains? codex :cli) (not (contains? codex :api))))
      ["Codex reports no cost and has no spend cap, so :budget-usd did not limit the Codex turns"]
      [])))

(defn- api-result? [result] (= :api (get-in result [:context :mode])))

(defn spend!
  "Add a turn result's :cost-usd to budget's spent; for a hold (see
  reserve!), what it holds pays for it first. Returns result. The ledger
  also notes whether a Codex result ran through the CLI or the API, for
  budget-warnings."
  [budget result]
  (when (and budget (= :codex (:provider result)))
    (swap! (:ledger budget) update :codex (fnil conj #{}) (if (api-result? result) :api :cli)))
  (when-let [cost (some-> (and budget (:cost-usd result)) bigdec)]
    (let [covered (if-let [hold (:hold budget)]
                    (let [[h] (swap-vals! hold #(when % (max 0M (- % cost))))]
                      (if h (min h cost) 0M))
                    0M)]
      (swap! (:ledger budget) #(-> % (update :spent + cost) (update :held - covered)))))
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

;; API engine

(defn api-endpoint
  "Where provider's API turns go: {:url} with clajent.rest's endpoint, and
  :http, more clajent.http/request options, when there are any."
  [provider]
  {:url (rest/urls provider)})

(defn api-turn
  "How request, a turn with caps on the tier named tier, runs: nil through
  the provider's CLI when caps is not #{}, request continues a :session
  (an API call sends none), or the tier's engine is not :api (see
  clajent.cli.config/engine). Otherwise {:api {:api-key :price :url
  :http}}, a direct API call, when request names a :provider with an API, a
  :model with a price (clajent.rest/price in clajent.rest/prices with the
  user's :api :prices over them) and an API key is found for it
  (clajent.cli.config/api-key); else {:warning W}, which names what is
  missing, never a key, and the turn runs through the CLI. :api holds the
  key: keep it out of results."
  [request caps tier]
  (let [{:keys [provider model]} request]
    (when (and (= #{} caps) (nil? (:session request)) (= :api (config/engine tier)))
      (let [settings (config/api-settings)
            model? (and (string? model) (not (str/blank? model)))
            price (when model? (rest/price model (merge rest/prices (:prices settings))))
            {:keys [key problem]} (when (and price (contains? rest/urls provider)) (config/api-key provider settings))
            fallback #(hash-map :warning (str "Tier " (or tier :default) " has :engine :api, but " %
                                              ", so its turns without tools ran through the provider CLI"))]
        (cond
          (not (contains? rest/urls provider)) (fallback (str "provider " provider " has no API"))
          (not model?) (fallback "the turn names no :model (as when --provider picks another provider's)")
          (nil? price) (fallback (str "no price is known for " model "; give one under :api :prices in ~/.config/cj/cj.edn"))
          key {:api (merge (api-endpoint provider) {:api-key key :price price})}
          problem (fallback problem)
          :else (fallback (str (config/api-key-vars provider) " is not set and :api " provider
                               " :key-command is not given")))))))

(defn- api-run!
  "request as one direct API call with api (see api-turn), capped at what
  budget leaves (see run-capable!), with receipts when they are on."
  [request {:keys [api-key price url http]} budget tier]
  (let [{:keys [provider model prompt output-schema]} request
        left (when budget (remaining budget))
        cap (if left
              (rest/budget-max-tokens request price left rest/default-max-tokens)
              rest/default-max-tokens)]
    (if-not cap
      {:status :failed :provider provider :model model :text "" :session nil :context {:mode :api}
       :error (assoc (budget-error budget)
                     :remaining left
                     :message (str "The " left " USD left of the budget cannot pay for the turn's input and "
                                   rest/min-output-tokens " output tokens at " model "'s price; no turn was started"))}
      (let [result (receipts/record!
                    (receipts/context) {:run (runs/id) :tier tier} request
                    #(rest/run! (cond-> {:provider provider :model model :prompt prompt :api-key api-key
                                         :max-tokens cap :timeout-ms (or (:timeout-ms request) rest/default-timeout-ms)
                                         :url url :price price}
                                  output-schema (assoc :output-schema output-schema)
                                  http (assoc :http http))))]
        ;; The budget set the cap, so the turn stopped at the budget.
        (cond-> result
          (and (< cap rest/default-max-tokens) (= :max-tokens (get-in result [:error :kind])))
          (assoc-in [:error :kind] :max-budget))))))

(defn run-capable!
  "Run request, a turn with caps, and return [result report] as
  clajent.cli.hooks/run! does with (capability-handlers caps), followed by
  the turn handlers in opts' :handlers that they lack, execution-options and
  attach-options. A turn with no capabilities (#{}) runs instead as one
  direct API call through clajent.rest/run! when api-turn finds what it
  needs, on the tier named tier: the request's :prompt, :output-schema,
  :model and :timeout-ms are sent, and its provider options and :context
  are not, since there are no tools and no local context to seal. The
  result is clajent.rest/run!'s, with :context {:mode :api}, and report is
  {:hooks :off}: there is no tool to guard. Its max_tokens is
  clajent.rest/default-max-tokens, or, with budget (nil, a budget or a hold
  of one, see reserve!), what budget's remaining can pay for at the model's
  price (clajent.rest/budget-max-tokens), so the turn cannot spend more;
  when that is too little the turn does not start and fails with :error
  {:kind :budget}, and a turn that uses all of a cap the budget set fails
  with :max-budget. Otherwise the turn runs through the CLI as before, and
  when the tier asked for :api but api-turn found no model, price or key,
  the result's :warnings has api-turn's warning. Throws :capability-denied
  when the running recipe does not grant caps."
  ([request caps opts] (run-capable! request caps opts {} {}))
  ([request caps opts execution-options] (run-capable! request caps opts execution-options {}))
  ([request caps {:keys [tier budget handlers]} execution-options attach-options]
   (let [handlers (vec (distinct (concat (capability-handlers caps) handlers)))
         {:keys [api warning]} (api-turn request caps tier)]
     (if api
       [(api-run! request api budget tier) {:hooks :off}]
       (cond-> (hooks/run! request handlers execution-options attach-options)
         warning (update 0 update :warnings (fnil conj []) warning))))))

(defn usage-limited?
  "Whether a provider result stopped at a provider usage limit."
  [result]
  (= :usage-limit (get-in result [:error :kind])))

(defn interrupted-warning
  "The warning for a turn that stopped at the usage limit error; changed? is
  whether it changed HEAD or git status of the checkout."
  [error changed?]
  (str "The turn stopped at a provider usage limit"
       (when-let [t (:resets-at error)] (str " that resets at " t))
       " before it finished; "
       (if changed?
         "the checkout holds its partial, unchecked edits."
         "it left the checkout as it found it.")))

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

(def reset-margin-ms
  "How long after a usage limit's :resets-at a waiting run starts its next
  turn: 30 seconds, for the reset time's whole seconds and clock skew."
  30000)

(defn- reset-ms
  "Milliseconds from now until error's :resets-at plus reset-margin-ms, or nil
  without one."
  [error]
  (some-> (reset-instant error) .toEpochMilli (+ reset-margin-ms) (- (now-ms))))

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

(defn- stop!
  "Mark the run stopped at the usage limit error, so stop-error keeps further
  turns from starting."
  [limit error]
  (when limit (swap! (:state limit) assoc :error error :stopped? true)))

(defn pause!
  "After a turn of the run ended with the usage limit error: true, once the
  limit has reset (see stop-error), when the run waits for resets and the
  error's :resets-at plus reset-margin-ms is in the future and at most
  max-reset-wait-ms away, so the turn can run again. A later :resets-at from
  another turn of the run extends the wait. Otherwise mark the run stopped
  and return false. Always false without limit."
  [limit error]
  (boolean
   (when limit
     (let [ms (when (:wait? limit) (reset-ms error))]
       (if (and ms (pos? ms) (<= ms max-reset-wait-ms))
         (do (swap! (:state limit) update :error
                    #(if (and (reset-instant %) (pos? (compare (reset-instant %) (reset-instant error)))) % error))
             (nil? (stop-error limit)))
         (do (stop! limit error)
             false))))))

(defn run-again?
  "After a turn of the run ended with result: true when it stopped at a
  provider usage limit that pause! waited out, so it can run again. One that
  stopped at a usage limit with budget, or its item's hold of it, spent
  (exhausted?), before the wait or after it, since other turns of the run can
  spend it meanwhile, marks the run stopped and stays stopped. False for any
  other result."
  [limit budget result]
  (boolean
   (when (usage-limited? result)
     (let [error (:error result)]
       (cond
         (exhausted? budget) (do (stop! limit error) false)
         (not (pause! limit error)) false
         (exhausted? budget) (do (stop! limit error) false)
         :else true)))))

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
  command to continue, cj resume ID, in the durable cj run id; without one,
  :hint, the recipe's hint, which says how to continue it instead."
  [results item-key id hint]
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
        (not id) (assoc :hint hint)))))

(defn finish!
  "result, with :status :interrupted when a usage limit stopped the batch run
  (result has :stopped), so cj exits nonzero. In a durable cj run, a stopped
  result is thrown instead as an error with :kind :usage-limit, so the run
  stays unfinished and cj resume continues it."
  [recipe result]
  (let [result (cond-> result (:stopped result) (assoc :status :interrupted))]
    (if (and (:stopped result) (runs/id))
      (throw (ex-info (str recipe " stopped at a provider usage limit; " (get-in result [:stopped :continue])
                           " continues it")
                      (assoc result :kind :usage-limit)))
      result)))

(defn skip
  "The error a batch item's turn body (see item!) throws for a turn it did not
  start, such as one stop-error or a spent budget keeps from starting; result
  is reported and not stored."
  [result]
  (ex-info "Turn not started" {::skipped result}))

(defn- with-earlier
  "result after the interrupted results earlier of the same item: their
  :attempts first, and their :cost-usd added."
  [result earlier]
  (let [attempts (concat (mapcat :attempts earlier) (:attempts result))
        costs (keep :cost-usd (conj (vec earlier) result))]
    (cond-> result
      (seq attempts) (assoc :attempts (vec attempts))
      (seq costs) (assoc :cost-usd (reduce + costs)))))

(defn- with-interrupted
  "result, of a turn not started, with what interrupted, the latest earlier
  interrupted result of the same item, says about the session and checkout
  it left: its :session, :changes and :diff-stat, and its :warnings before
  result's."
  [result interrupted]
  (let [warnings (concat (:warnings interrupted) (:warnings result))]
    (cond-> (merge (select-keys interrupted [:session :changes :diff-stat]) result)
      (seq warnings) (assoc :warnings (vec warnings)))))

(defn item!
  "One batch item's turn: (f) run as the task key under ctx (task/run!, a
  step of a durable cj run when ctx is one, with input), returning its result.
  A result an earlier attempt of the durable run stored spends its :cost-usd
  on budget again. An :interrupted result is stored like any other, so what
  it spent is counted on resume: when an earlier attempt stored one, f runs
  again as the task (conj key 1), then (conj key 2) and so on, and the result
  adds the earlier turns' :attempts and :cost-usd. (f interrupted) gets the
  latest of those earlier results, or nil, so its turn can continue that
  result's :session (see run-turn!'s resume). f returns a result, or throws
  (skip result) for a turn it did not start. After an earlier interrupted
  result, a :not-started skip (the run stopped at a usage limit again)
  reports that interrupted result instead, so the item stays to continue; any
  other skip, such as a spent budget, is reported with the earlier turns'
  :attempts and :cost-usd, so a resume that cannot run the turn ends instead
  of stopping again, and with the latest interrupted result's :session,
  :changes, :diff-stat and :warnings, since its session and what it left in
  the checkout remain. The item is one of those budget expects (see
  with-item), so items still to start share what it left (see reserve!); f
  takes the item's hold of budget itself (with-hold), after its own checks."
  [ctx key input budget f]
  (let [run (fn [k interrupted]
              (let [ran? (volatile! false)]
                (try
                  (let [result (task/run! ctx {:key k :input input} (fn [_] (vreset! ran? true) (f interrupted)))]
                    (when-not @ran? (spend! budget result))
                    {:result result :stored? (not @ran?)})
                  (catch clojure.lang.ExceptionInfo e
                    (if-let [result (::skipped (ex-data e))]
                      {:result result :skipped? true}
                      (throw e))))))]
    (with-item budget
      #(loop [n 0 earlier []]
         (let [{:keys [result stored? skipped?]} (run (cond-> key (pos? n) (conj n)) (peek earlier))]
           (cond
             (and stored? (= :interrupted (:status result))) (recur (inc n) (conj earlier result))
             (empty? earlier) result
             (and skipped? (= :not-started (:status result))) (with-earlier (peek earlier) (pop earlier))
             skipped? (with-earlier (with-interrupted result (peek earlier)) earlier)
             :else (with-earlier result earlier)))))))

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
  (when-not (providers provider)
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

(defn- moved-from?
  "Whether state, a tree-state of cwd, is not a clean checkout of base."
  [cwd base [head status]]
  (or (not (str/blank? status))
      (and (some? base) (not= head (git/resolve-commit cwd base)))))

(defn- turn!
  "Run one provider turn in cwd with a resolved tier fragment, writing its
  receipts, with tier, when they are on (see clajent.cli.receipts). request
  holds :prompt and optionally :output-schema and :session."
  [cwd request tier fragment {:keys [no-gate user-settings ambient budget]}]
  (let [provider (:provider fragment)
        context (config/turn-context cwd {:ambient ambient :user-settings user-settings})
        {:keys [instructions] isolation-options :provider-options} (config/isolation provider cwd context user-settings)
        options (merge (turn-options provider (:provider-options fragment) isolation-options)
                       (budget-options provider budget))
        handlers (into (capability-handlers edit-capabilities) (gate-handlers cwd no-gate))
        [result turn-hooks] (hooks/run! (merge fragment
                                               (select-keys request [:prompt :output-schema :session])
                                               {:cwd cwd
                                                :timeout-ms 3600000
                                                :context context
                                                :provider-options options})
                                        handlers
                                        {}
                                        {:timeouts (when-let [t (:timeout-s (:stop (project-config cwd)))]
                                                     {:stop-gate t})
                                         :receipt {:tier tier}})]
    (spend! budget result)
    {:provider provider :result result :turn-hooks turn-hooks :options options :instructions instructions}))

(defn- attempt-report [{:keys [tier provider fragment result]}]
  (cond-> {:tier tier :provider provider :model (:model fragment) :status (:status result) :session (:session result)}
    (:run-id result) (assoc :turn-id (:run-id result))
    (:error result) (assoc :error (select-keys (:error result) [:kind :message :resets-at]))
    (:cost-usd result) (assoc :cost-usd (:cost-usd result))))

(defn- continuing
  "The request that continues session, the native session of an interrupted
  turn of request, on provider: clajent.durable/resume-note as the prompt, so
  the turn knows the checkout holds its earlier partial work, and request's
  :output-schema. request itself without a session of provider."
  [request session provider]
  (if (and session (= provider (:provider session)))
    (assoc (select-keys request [:output-schema]) :prompt durable/resume-note :session session)
    request))

(defn run-turn!
  "Run request (:prompt, optional :output-schema) as one turn in cwd and return
  the turn's part of the result map, with :data when the turn returned
  structured output, and :session, the native session of the last turn that
  ran, as each of :attempts has its own; nil when the provider reported none.
  :envelope says what the turns ran with (clajent.cli.receipts/envelope).
  base is the commit to diff against; fragment is the
  resolved tier; fallback is nil or {:tier :fragment}, run once when the turn
  fails with :capacity and left the checkout as it found it; user-settings is
  already resolved against config; ambient is --ambient (see
  clajent.cli.config/turn-context). budget is nil, (budget limit) shared by
  every turn of the run, or a batch item's hold of it (see reserve!): a
  Claude turn is capped at what is left of it (remaining), and when nothing
  is left the fallback turn is not started and the result fails with error
  kind :budget. A turn that stops at a usage limit makes the result
  :status :interrupted with a warning that says whether it changed the
  checkout; :session is the session to continue. limit is nil or (usage-limit
  wait?), shared by the turns of a batch run, and when run-again? says the
  limit has reset the turn continues that session (see continuing) on its
  tier, in the checkout as it was left. A turn that reported no session runs
  request again. resume is nil or an earlier :interrupted result of request
  in cwd: the turn continues its :session on its :tier (the fallback's when
  that ran it), and does not fall back; if it stops at a usage limit again,
  the warning counts what the earlier turn left as well, any difference
  from a clean checkout of base. Throws :capability-denied before anything
  runs when the running recipe does not grant edit-capabilities (see
  clajent.cli.recipes/check-granted!)."
  [cwd request {:keys [base fragment tier fallback no-gate user-settings ambient budget limit resume]}]
  (recipes/check-granted! edit-capabilities)
  ;; cj's revision as it is before a turn can edit cj's own checkout.
  (receipts/cj-source)
  (let [opts {:no-gate no-gate :user-settings user-settings :ambient ambient :budget budget}
        attempt! (fn [tier fragment session]
                   (assoc (turn! cwd (continuing request session (:provider fragment)) tier fragment opts)
                          :tier tier :fragment fragment))
        start (if (and (:tier fallback) (= (:tier resume) (:tier fallback))) fallback {:tier tier :fragment fragment})
        before (tree-state cwd)
        first-try (attempt! (:tier start) (:fragment start) (:session resume))
        retry? (and (:tier fallback)
                    (nil? resume)
                    (= :capacity (get-in first-try [:result :error :kind]))
                    (= before (tree-state cwd)))
        stopped? (and retry? (exhausted? budget))
        attempts (cond-> [first-try]
                   (and retry? (not stopped?)) (conj (attempt! (:tier fallback) (:fragment fallback) nil)))
        attempts (loop [attempts attempts]
                   (let [{:keys [result] :as last-try} (peek attempts)]
                     (if (run-again? limit budget result)
                       (recur (conj attempts (attempt! (:tier last-try) (:fragment last-try) (:session result))))
                       attempts)))
        {:keys [provider result turn-hooks options instructions] final-tier :tier} (peek attempts)
        result (cond-> result stopped? (assoc :status :failed :error (budget-error budget)))
        status (if (usage-limited? result) :interrupted (:status result))
        changed? (and (= :interrupted status)
                      (or (not= before (tree-state cwd))
                          ;; A resumed turn starts in the checkout the earlier
                          ;; turn left, so what that turn left there counts too.
                          (and resume (moved-from? cwd base before))))
        costs (keep (comp :cost-usd :result) attempts)]
    ;; New files then show in :diff-stat, an interrupted turn's partial ones too.
    (when (#{:completed :interrupted} status)
      (git/git cwd "add" "--intent-to-add" "."))
    (cond-> {:status status :provider provider :tier final-tier :summary (:text result)
             :session (:session result)
             :attempts (mapv attempt-report attempts)
             :envelope (receipts/envelope (distinct (map :provider attempts)) cwd)
             :changes (git/status cwd) :diff-stat (git/diff-stat cwd base)
             :hooks (:hooks turn-hooks)
             :gate (case (:hooks turn-hooks) :attached (:gate turn-hooks) :off :off :unsupported :unsupported)
             :user-settings user-settings
             :instructions instructions
             :usage (:usage result) :cost-usd (when (seq costs) (reduce + costs))}
      (:context result) (assoc :context (assoc (:context result) :capabilities edit-capabilities))
      (:setting-sources options) (assoc :settings-sources (:setting-sources options))
      (:hook-events turn-hooks) (assoc :hook-events (:hook-events turn-hooks))
      (contains? result :data) (assoc :data (:data result))
      (:error result) (assoc :error (:error result))
      (= :interrupted status) (assoc :warnings [(interrupted-warning (:error result) changed?)]))))
