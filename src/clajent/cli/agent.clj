(ns clajent.cli.agent
  "cj agent: one Claude or Codex turn from the command line, without a recipe
  or code. See usage for the arguments.

  The prompt is the words after the options (all of them after --), stdin
  with -, or :prompt in a request map. A request map is a first argument that
  starts with {, or the EDN file --request names (stdin for --request -, so
  the prompt is then words or the map's :prompt), in the library's own shape
  (see clajent.core and docs/API.md): :prompt, :provider, :model, :cwd,
  :session, :output-schema, :timeout-ms, :provider-options and :metadata;
  :context is refused, since cj agent builds the turn's context itself. Flags
  are merged over it, and core/plan validates the request
  before anything starts. A --provider other than the map's drops the map's
  :model, :provider-options and :session, as a tier's are dropped.

  The turn runs as a recipe turn does (see clajent.cli.turn):

  - on the tier --tier names, else :recipes agent :tier in cj.edn, else
    :default, with --provider and --model (or the map's) over the tier's; once
    more on the tier's :fallback when it fails with error kind :capacity and,
    for a turn that may write, left the checkout as it found it. A turn that
    names its provider, model, session, provider options or --tools runs
    without the fallback.
  - hermetic unless --ambient or the user's :context :mode :ambient (see
    clajent.cli.config/turn-context), with the house rules and the project's
    instruction files given explicitly; --user-settings, or :recipes agent
    {:user-settings true} in the user's own cj.edn, keeps the user's provider
    settings.
  - read-only by default, with the #{:read} capabilities (see
    clajent.cli.turn/capability-table): Claude gets Read, Grep and Glob with
    dontAsk, no MCP servers and the deny-writes turn hook; Codex gets the
    read-only sandbox with never approval. --tools LIST (or a map's Claude
    :tools) picks other read-only capabilities: the tools must be among
    read-only-tools, and Claude gets just those, so #{} for none, #{:web} for
    WebSearch, and so on. A turn with #{} runs as a direct API call when its
    tier's :engine is :api (see clajent.cli.turn/run-capable!), unless it
    continues a session. --write gives the #{:edit} capabilities: Claude gets
    acceptEdits with Bash allowed and background tasks disabled, Codex the
    workspace-write sandbox; the turn edits the working directory and claims
    its git checkout for the turn (see clajent.worktree/with-worktree), and a
    checkout a live process claims stops it with :worktree-claimed.
    --worktree NAME creates branch NAME from HEAD in a new worktree
    (../REPO.worktrees/NAME, see clajent.worktree), claims it, runs the turn
    there with --write, and reports :worktree and :diff-stat; nothing is
    committed or pushed.
  - provider options from, in order: the tier's model tuning, the
    capabilities' (with Claude's turn limit, narrowed to the turn's tools;
    the limit is max-turns unless :recipes agent {:max-turns N} in cj.edn
    sets another, see clajent.cli.config/max-turns),
    the isolation's, and the budget's cap; later ones win, and Codex
    :disabled-features accumulate. A map's :provider-options may tune the
    turn (clajent.cli.turn/tuning-keys, over the tier's), narrow Claude's
    :tools and :disallowed-tools, and repeat what the capabilities set at the
    same value; any other key is refused (see options-for), so a map cannot
    give a turn more than its capabilities.
  - --tools LIST takes Claude's tool names; Codex has no tool list and takes
    only --tools none. --hooks LIST names the turn hooks
    (clajent.cli.hooks/turn-hooks): a read-only turn always has deny-writes,
    and a turn that may write has stop-gate by default when the project's
    .cj/cj.edn sets :stop. Codex turns run without hooks.
  - --budget-usd N, else :recipes agent :budget-usd or the tier's :budget-usd
    in the user's own cj.edn, caps a Claude turn's spend; Codex reports no
    cost, and the result warns.
  - --schema FILE, a JSON Schema as JSON (.json) or EDN, made strict as Codex
    requires (clajent.cli.schema/strict), is the :output-schema. It is
    checked as extract checks its schema (clajent.cli.schema/check), so
    $ref, $defs, oneOf, allOf and the other keywords strict cannot reach
    under are :invalid-input before any turn. A map's :output-schema is
    passed as given.

  The result is trimmed to result-keys; --raw prints all of it, and --text
  only the text (see text-of). A turn that stops at a provider usage limit
  has :status :interrupted. cj exits 1 when :status is not :completed."
  (:refer-clojure :exclude [run!])
  (:require [clajent.cli.config :as config]
            [clajent.cli.hooks :as hooks]
            [clajent.cli.schema :as schema]
            [clajent.cli.turn :as turn]
            [clajent.core :as agent]
            [clajent.git :as git]
            [clajent.worktree :as worktree]
            [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]))

(def usage
  "cj agent: run one Claude or Codex turn and print its result as EDN

Usage:
  cj agent [OPTIONS] PROMPT...      the words are the prompt
  cj agent [OPTIONS] -              read the prompt from stdin
  cj agent '{:prompt \"...\"}' [OPTIONS]   a request map, as clajent.core takes
  cj agent --request FILE [OPTIONS]  a request map from an EDN file, - for stdin

Options:
  --tier NAME          model tier from cj.edn (default :default)
  --provider P         claude or codex; overrides the tier's
  --model M            provider model; overrides the tier's
  --cwd DIR            where the turn runs (default the current directory)
  --write              let the turn edit files (default read-only)
  --worktree NAME      create branch NAME in ../REPO.worktrees/NAME and run
                       there with --write; reports :worktree and :diff-stat
  --schema FILE        JSON Schema (.json, else EDN) for :data; made strict
  --tools LIST         Claude's tools, comma-separated, none for none; without
                       --write only Read, Grep, Glob, WebSearch and WebFetch
  --hooks LIST         turn hooks: deny-writes, stop-gate, or none
  --resume ID          continue the provider's session ID
  --timeout-s N        stop the turn after N seconds (default 600, 3600 to write)
  --budget-usd N       spend cap in US dollars (Claude)
  --user-settings      load the user's own Claude settings or Codex config
  --ambient            run with the machine's ambient context, not hermetic
  --dry-run            print the plan, with the provider argv, and run nothing
  --text               print only the final text, the data as JSON, or the error
  --raw                print the full result
  --receipts           write lifecycle receipts on stderr (cj doc clajent.cli.receipts)
  --                   the remaining words are the prompt

Prints :status :text :data :error :session :usage :cost-usd :budget, and
:worktree :diff-stat :warnings when there are any. Exits 1 when the turn did
not complete. Flags override a request map's fields. cj doc clajent.cli.agent
has the details.")

(def command-name
  "The name cj agent reads its cj.edn settings under, as a recipe's: :recipes
  agent {:tier :user-settings :budget-usd :max-turns}."
  "agent")

(def max-turns
  "Claude's turn limit for a cj agent turn, as recipe turns that edit get;
  :recipes agent {:max-turns N} in cj.edn (clajent.cli.config/max-turns), or
  a request map's :provider-options :max-turns over that, sets another."
  200)

(def read-timeout-ms "A read-only turn's default :timeout-ms." 600000)
(def write-timeout-ms "The default :timeout-ms of a turn that may write." 3600000)

(def result-keys
  "The keys of a trimmed result, those it has."
  [:status :text :data :error :session :usage :cost-usd :budget :worktree :diff-stat :warnings])

;; Arguments

(defn- invalid! [message data]
  (throw (ex-info message (merge {:kind :invalid-input :hint "cj agent --help"} data))))

(def ^:private valued
  {"--tier" :tier "--provider" :provider "--model" :model "--cwd" :cwd "--schema" :schema
   "--tools" :tools "--hooks" :hooks "--resume" :resume "--timeout-s" :timeout-s
   "--budget-usd" :budget-usd "--request" :request "--worktree" :worktree})

(def ^:private switches
  {"--write" :write "--user-settings" :user-settings "--ambient" :ambient "--dry-run" :dry-run
   "--text" :text "--raw" :raw "--receipts" :receipts})

(defn- names
  "The comma-separated names in v, trimmed; [] for blank or none."
  [v]
  (if (#{"" "none"} (str/trim v))
    []
    (vec (remove str/blank? (map str/trim (str/split v #","))))))

(defn- coerce [k flag v]
  (case k
    (:tier :provider) (if (str/blank? v)
                        (invalid! (str flag " must not be blank") {:argument k})
                        (keyword (str/replace v #"^:" "")))
    :timeout-s (let [n (parse-long v)]
                 (if (and n (pos? n)) n (invalid! (str flag " must be a positive whole number of seconds, got " (pr-str v))
                                                  {:argument k})))
    :budget-usd (let [n (when (re-matches #"[+-]?(\d+\.?\d*|\.\d+)([eE][+-]?\d+)?" v) (parse-double v))]
                  (if (and n (Double/isFinite n)) n (invalid! (str flag " must be a number, got " (pr-str v)) {:argument k})))
    :tools (names v)
    :hooks (let [hs (mapv keyword (names v))]
             (when-let [unknown (seq (remove hooks/turn-hooks hs))]
               (invalid! (str flag " takes " (str/join ", " (sort (map name (keys hooks/turn-hooks))))
                              " or none, not " (str/join ", " (map name unknown)))
                         {:argument k}))
             hs)
    (if (str/blank? v) (invalid! (str flag " needs a value") {:argument k}) v)))

(defn parse-args
  "cj agent's argument strings as {:opts :words :stdin? :edn}: :opts the
  options by keyword (see usage), :words the prompt words, :stdin? true for
  -, and :edn the first argument when it starts with {. {:help? true} for
  --help before --, or -h alone. Throws :invalid-input for an unknown option,
  a missing or bad value, words with -, a request map with --request, or -
  with --request -, since stdin can give only one of them."
  [args]
  (let [args (vec args)
        edn? (some-> (first args) str/triml (str/starts-with? "{"))
        [edn args] (if edn? [(first args) (rest args)] [nil args])]
    (if (= ["-h"] args)
      {:help? true}
      (loop [args (seq args) opts {} words [] stdin? false]
        (if-let [[a & more] args]
          (cond
            (= "--" a) (recur nil opts (into words more) stdin?)
            (= "-" a) (recur more opts words true)
            (= "--help" a) {:help? true}
            (str/starts-with? a "--")
            (let [i (str/index-of a "=")
                  flag (if i (subs a 0 i) a)
                  inline (when i (subs a (inc i)))]
              (cond
                (switches flag)
                (if inline
                  (invalid! (str flag " takes no value") {:argument (switches flag)})
                  (recur more (assoc opts (switches flag) true) words stdin?))
                (valued flag)
                (let [v (or inline (first more))]
                  (when (nil? v) (invalid! (str flag " needs a value") {:argument (valued flag)}))
                  (recur (if inline more (next more)) (assoc opts (valued flag) (coerce (valued flag) flag v))
                         words stdin?))
                :else
                (invalid! (str "Unknown option " flag "; put the prompt after -- to pass words that start with --")
                          {:argument flag})))
            :else (recur more opts (conj words a) stdin?))
          (do (when (and stdin? (seq words))
                (invalid! "Give the prompt as words or as - for stdin, not both" {:argument :prompt}))
              (when (and edn (:request opts))
                (invalid! "Give a request map as the first argument or with --request, not both" {:argument :request}))
              (when (and stdin? (= "-" (:request opts)))
                (invalid! "Stdin can give the prompt (-) or the request map (--request -), not both" {:argument :request}))
              (cond-> {:opts opts :words words :stdin? stdin?} edn (assoc :edn edn))))))))

;; Request

(defn- file-in [cwd path]
  (let [f (io/file path)] (if (.isAbsolute f) f (io/file cwd path))))

(defn- base-request
  "The request map of the first argument or --request, read from stdin with
  read-stdin for --request -, or {}."
  [cwd {:keys [request]} edn read-stdin]
  (let [[text source] (cond edn [edn "The request map"]
                            (= "-" request) [(read-stdin) "--request -"]
                            request (let [f (file-in cwd request)]
                                      (when-not (.isFile f)
                                        (invalid! (str "--request " request ": not a file") {:argument :request}))
                                      [(slurp f :encoding "UTF-8") (str "--request " request)]))]
    (if-not text
      {}
      (let [v (try (schema/read-one text false)
                   (catch Exception e
                     (invalid! (str source " is not one EDN value: " (ex-message e)) {:argument :request})))]
        (when-not (map? v)
          (invalid! (str source " must be an EDN map, such as {:prompt \"...\"}, got " (pr-str v)) {:argument :request}))
        (when (and (contains? v :provider-options) (not (map? (:provider-options v))))
          (invalid! (str source " :provider-options must be a map") {:argument :request}))
        (when (contains? v :context)
          (invalid! (str source " cannot set :context: cj agent builds the turn's context from cj.edn,"
                         " --ambient and --user-settings")
                    {:argument :request :key :context}))
        v))))

(defn- prompt-of [{:keys [words stdin?]} base read-stdin]
  (let [prompt (cond stdin? (read-stdin)
                     (seq words) (str/join " " words)
                     :else (:prompt base))]
    (when-not (and (string? prompt) (not (str/blank? prompt)))
      (invalid! (if stdin?
                  "cj agent - read no prompt from stdin"
                  "cj agent needs a prompt: words, - to read it from stdin, or :prompt in a request map")
                {:argument :prompt}))
    prompt))

(defn- turn-dir
  "Where the turn runs: --cwd against cwd, else the map's :cwd as given, else
  cwd. Throws :invalid-input unless that is an existing absolute directory."
  [cwd opts base]
  (let [dir (cond (:cwd opts) (.getCanonicalPath (file-in cwd (:cwd opts)))
                  (contains? base :cwd) (:cwd base)
                  :else cwd)]
    (when-not (and (string? dir) (.isAbsolute (io/file dir)) (.isDirectory (io/file dir)))
      (invalid! (str "The turn's directory must be an existing absolute directory, got " (pr-str dir))
                {:argument :cwd :cwd dir}))
    dir))

(defn- output-schema
  "The strict schema in --schema's file, checked as extract checks its own
  (clajent.cli.schema/check), or nil."
  [cwd path]
  (when path
    (schema/strict (schema/read-schema cwd "--schema" path "cj agent"))))

(def read-only-tools
  "The Claude tools a turn without --write may have, each with the capability
  that grants it (see clajent.cli.turn/capability-table)."
  (array-map "Read" :read "Grep" :read "Glob" :read "WebSearch" :web "WebFetch" :web))

(defn- tools-of
  "The Claude tools a turn on provider names: --tools, else a Claude map's
  :provider-options :tools; nil when neither does."
  [provider opts base]
  (or (:tools opts)
      (when (= :claude provider)
        (when-let [[_ tools] (find (:provider-options base) :tools)]
          (when-not (and (sequential? tools) (every? string? tools))
            (invalid! (str "The request map's :provider-options :tools must be a vector of tool names, got "
                           (pr-str tools))
                      {:argument :provider-options}))
          (vec tools)))))

(defn- capabilities
  "The capabilities of a turn on provider: #{:edit} when it may write; else
  those tools, its Claude tools or nil, need (#{} for none); else #{:read}.
  Throws :invalid-input for tools other than read-only-tools without --write,
  and for tools on Codex, which has no tool list and takes only none."
  [provider write? tools]
  (cond
    (and (not= :claude provider) (seq tools))
    (invalid! "--tools lists Claude's built-in tools; Codex has no tool list and takes only --tools none"
              {:argument :tools :provider provider})
    write? turn/edit-capabilities
    (nil? tools) #{:read}
    :else (if-let [other (seq (remove read-only-tools tools))]
            (invalid! (str "A turn without --write may have only the tools " (str/join ", " (keys read-only-tools))
                           ", not " (str/join ", " other))
                      {:argument :tools :tools (vec other) :hint "--write"})
            (set (map read-only-tools tools)))))

(defn- tool-options
  "Claude's options for tools, its tool list or nil, on a turn with caps,
  given granted, the options caps grant: :tools, and without :edit
  granted's :allowed-tools among them."
  [provider caps tools granted]
  (cond
    (or (nil? tools) (not= :claude provider)) {}
    (contains? caps :edit) {:tools tools}
    :else (cond-> {:tools tools}
            (contains? granted :allowed-tools) (assoc :allowed-tools (filterv (set tools) (:allowed-tools granted))))))

(defn options-for
  "provider's options for a turn with caps and tools, Claude's tool list or
  nil: the capability set's (clajent.cli.turn/capability-options), with
  limit as Claude's :max-turns, narrowed to tools (tool-options), and own, a
  request map's :provider-options, in it. own may only tune the turn
  (clajent.cli.turn/tuning-keys), narrow Claude's :tools (which tools gives)
  and :disallowed-tools, and repeat a key the set gives at the same value.
  Throws :invalid-input naming any other key, so a map cannot give a turn
  more than its capabilities, nor one without --write write access."
  [caps provider own tools limit]
  (let [own (or own {})
        claude? (= :claude provider)
        tuning (select-keys own (turn/tuning-keys provider))
        set-options (get (turn/capability-options caps {provider (merge (when claude? {:max-turns limit}) tuning)})
                         provider)
        granted (merge set-options (tool-options provider caps tools set-options))
        narrowing (if claude? #{:tools :disallowed-tools} #{})
        bad (sort (for [[k v] own
                        :when (not (or (contains? tuning k) (narrowing k) (= v (get granted k))))]
                    k))]
    (when (seq bad)
      (invalid! (str "The request map's :provider-options cannot set " (str/join ", " (map pr-str bad))
                     " on this " (name provider) " turn" (when-not (contains? caps :edit) " without --write")
                     "; they may tune it (" (str/join ", " (map pr-str (sort (turn/tuning-keys provider)))) ")"
                     (when claude? ", narrow :tools and :disallowed-tools")
                     " and repeat what its capabilities " (pr-str caps) " set")
                {:argument :provider-options :keys (vec bad) :capabilities caps}))
    (cond-> granted
      (and claude? (contains? own :disallowed-tools)) (assoc :disallowed-tools (:disallowed-tools own)))))

(defn prepare
  "Everything a cj agent turn needs, from parse-args' result, run from cwd
  (the current directory, whose cj.edn gives the tier); read-stdin is called
  for - and --request -. Reads files and config but starts nothing. Throws
  :invalid-input for a bad argument, request map or schema, and
  :invalid-config for a :recipes agent :max-turns outside
  clajent.cli.config/max-turns-range."
  [cwd {:keys [opts edn] :as parsed} read-stdin]
  (let [base (base-request cwd opts edn read-stdin)
        base (cond-> base
               (and (:provider opts) (contains? base :provider) (not= (:provider opts) (:provider base)))
               (dissoc :model :provider-options :session))
        prompt (prompt-of parsed base read-stdin)
        cfg (config/load-config cwd)
        explicit (config/check-tier-name! cfg (:tier opts))
        tier (config/recipe-tier cfg command-name explicit :default)
        overrides {:provider (or (:provider opts) (:provider base)) :model (or (:model opts) (:model base))}
        fragment (config/resolve-tier cfg tier overrides (config/path-env))
        _ (turn/check-provider! (:provider fragment))
        dir (turn-dir cwd opts base)
        write? (boolean (or (:write opts) (:worktree opts)))
        tools (tools-of (:provider fragment) opts base)
        caps (capabilities (:provider fragment) write? tools)
        limit (or (config/max-turns cfg command-name nil) max-turns)
        _ (options-for caps (:provider fragment) (:provider-options base) tools limit)
        fallback (when-not (or (:resume opts) (:tools opts) (contains? base :session) (contains? base :provider-options))
                   (config/resolve-fallback cfg tier overrides (config/path-env)))
        project (config/read-file (io/file dir ".cj" config/file-name))
        chosen (or (:hooks opts) (when write? (turn/gate-handlers dir false)))]
    (some-> fallback :fragment :provider turn/check-provider!)
    (when-let [branch (:worktree opts)]
      (when-not (try (git/resolve-commit dir "HEAD") (catch Exception _ nil))
        (invalid! (str "--worktree needs a git checkout with a commit; " dir " is not one") {:argument :worktree}))
      (when (worktree/branch-exists? dir branch)
        (throw (ex-info (str "Branch " branch " already exists") {:kind :already-exists :branch branch
                                                                   :hint "cj worktree list"}))))
    {:opts opts :base base :prompt prompt :dir dir :tier tier :fragment fragment
     :fallback fallback :write? write? :caps caps :tools tools :max-turns limit
     :user-settings (config/user-settings? command-name (:user-settings opts))
     :budget (turn/budget (config/budget-usd command-name tier (:budget-usd opts)))
     :output-schema (output-schema cwd (:schema opts))
     :handlers (vec (distinct (concat (turn/capability-handlers caps) chosen)))
     :timeouts (when-let [t (get-in project [:stop :timeout-s])] {:stop-gate t})}))

(defn request-for
  "The core request of prepared's turn in dir on fragment, a resolved tier,
  as {:request :instructions}, :instructions the instruction files the turn
  is given."
  [{:keys [opts base prompt caps tools write? budget user-settings output-schema] limit :max-turns} dir fragment]
  (let [provider (:provider fragment)
        context (config/turn-context dir {:ambient (:ambient opts) :user-settings user-settings})
        isolation (config/isolation provider dir context user-settings)
        options (turn/merge-options (:provider-options fragment)
                                    (options-for caps provider (:provider-options base) tools limit)
                                    (when (and write? (= :claude provider)) {:settings {"env" turn/claude-env}})
                                    (:provider-options isolation)
                                    (turn/budget-options provider budget))
        session (if-let [id (:resume opts)] {:provider provider :id id} (:session base))
        timeout-ms (cond (:timeout-s opts) (* 1000 (:timeout-s opts))
                         (contains? base :timeout-ms) (:timeout-ms base)
                         write? write-timeout-ms
                         :else read-timeout-ms)]
    {:request (cond-> (merge (dissoc base :model :session :output-schema)
                             {:provider provider :prompt prompt :cwd dir :timeout-ms timeout-ms
                              :context context :provider-options options})
                (:model fragment) (assoc :model (:model fragment))
                session (assoc :session session)
                output-schema (assoc :output-schema output-schema)
                (and (nil? output-schema) (contains? base :output-schema)) (assoc :output-schema (:output-schema base)))
     :instructions (:instructions isolation)}))

(def hook-log-placeholder
  "The turn hook log path a planned (not run) turn's hook commands name."
  "{cj:turn-hook-log}")

(defn- planned
  "core/plan of request with the turn hooks attached as they will be, and
  hooks/attach's :hooks and :reason."
  [request handlers timeouts]
  (let [{:keys [provider-options hooks reason]}
        (hooks/attach (:provider request) (:provider-options request) handlers
                      {:log hook-log-placeholder :timeouts timeouts})]
    (cond-> {:plan (agent/plan (assoc request :provider-options provider-options)) :hooks hooks}
      reason (assoc :hooks-reason reason))))

(defn- worktree-plan [{:keys [dir opts]}]
  (when-let [branch (:worktree opts)]
    {:path (worktree/default-path dir branch) :branch branch :base (git/resolve-commit dir "HEAD")}))

(defn dry-run
  "What prepared's turn would run, run nothing: {:dry-run true :tier :provider
  :model :capabilities :turn-hooks :hooks :plan}, :plan core/plan's (with
  :argv), and :fallback, :worktree, :budget and :warnings when they apply.
  :engine :api says the turn runs as a direct API call when a price and an
  API key are found for its model (not looked for here), else through the
  CLI as :plan has it (see clajent.cli.turn/api-turn)."
  [{:keys [dir fragment tier fallback caps handlers timeouts budget] :as prepared}]
  (let [{:keys [request instructions]} (request-for prepared dir fragment)
        {:keys [plan hooks hooks-reason]} (planned request handlers timeouts)
        wt (worktree-plan prepared)]
    (cond-> {:dry-run true :tier tier :provider (:provider request) :model (:model request)
             :capabilities caps :turn-hooks handlers :hooks hooks :instructions instructions :plan plan}
      (and (= #{} caps) (nil? (:session request)) (= :api (config/engine tier))) (assoc :engine :api)
      hooks-reason (assoc :hooks-reason hooks-reason)
      (:tier fallback) (assoc :fallback (:tier fallback))
      (:warning fallback) (assoc :warnings [(:warning fallback)])
      wt (assoc :worktree wt)
      budget (assoc :budget {:limit (:limit budget)}))))

;; Turn

(defn- tree-state [dir] (try (turn/tree-state dir) (catch Exception _ nil)))

(defn- api? [result] (= :api (get-in result [:context :mode])))

(defn- run-on!
  "One turn of prepared in dir on fragment, the tier named tier, run as
  clajent.cli.turn/run-capable! runs it: a turn with no capabilities as a
  direct API call when the tier's engine is :api."
  [{:keys [caps handlers timeouts budget] :as prepared} dir tier fragment]
  (let [{:keys [request instructions]} (request-for prepared dir fragment)
        [result report] (turn/run-capable! request caps {:tier tier :budget budget :handlers handlers}
                                           {} {:timeouts timeouts :receipt {:tier tier}})]
    (turn/spend! budget result)
    ;; An API call sends only the prompt, so no instruction file reached it.
    {:tier tier :request request :instructions (if (api? result) [] instructions) :result result :report report}))

(defn- attempt-report [{:keys [tier request result]}]
  (cond-> {:tier tier :provider (:provider request) :model (:model request) :status (:status result)
           :session (:session result)}
    (:error result) (assoc :error (select-keys (:error result) [:kind :message :resets-at]))
    (:cost-usd result) (assoc :cost-usd (:cost-usd result))))

(defn- result-of
  "The full result of prepared's attempts: the last provider result, with
  cj's facts about the turn."
  [{:keys [caps fallback budget user-settings]} attempts]
  (let [{:keys [tier request instructions result report]} (peek attempts)
        costs (keep (comp :cost-usd :result) attempts)
        ;; Each attempt's own, such as a tier's :engine :api that ran through the CLI.
        warnings (cond-> (vec (distinct (mapcat (comp :warnings :result) attempts)))
                   (:warning fallback) (conj (:warning fallback))
                   (next attempts) (conj (str "The turn failed with error kind :capacity on tier " (:tier (first attempts))
                                              "; it ran again on fallback tier " tier)))]
    (-> (merge result (select-keys report [:hooks-reason :gate :denied :hook-events]))
        (assoc :status (if (turn/usage-limited? result) :interrupted (:status result))
               :provider (:provider request) :tier tier :hooks (:hooks report)
               :user-settings user-settings :instructions instructions)
        (cond->
          (:model request) (assoc :model (:model request))
          (:context result) (assoc-in [:context :capabilities] caps)
          (next attempts) (assoc :attempts (mapv attempt-report attempts))
          (and (next attempts) (seq costs)) (assoc :cost-usd (reduce + costs))
          (seq warnings) (assoc :warnings warnings))
        (turn/with-budget budget (map (comp :provider :request) attempts)))))

(defn- run-in!
  "Run prepared's turn in dir, and once more on its fallback tier when the
  first fails with :capacity, budget is left, and a turn that may write left
  dir's checkout as it found it. Returns the full result."
  [{:keys [tier fragment fallback write? budget] :as prepared} dir]
  (let [before (when write? (tree-state dir))
        first-try (run-on! prepared dir tier fragment)
        retry? (and (:tier fallback)
                    (= :capacity (get-in first-try [:result :error :kind]))
                    (not (turn/exhausted? budget))
                    (or (not write?) (and before (= before (tree-state dir)))))]
    (result-of prepared (cond-> [first-try]
                          retry? (conj (run-on! prepared dir (:tier fallback) (:fragment fallback)))))))

(defn- in-worktree!
  "Run prepared's turn in a new worktree on branch --worktree NAME, from the
  HEAD of its dir, and report :worktree and :diff-stat against that HEAD."
  [{:keys [dir opts] :as prepared}]
  (let [branch (:worktree opts)
        base (git/resolve-commit dir "HEAD")
        {:keys [changes untracked]} (git/status dir)]
    (worktree/with-worktree dir {:branch branch :base base :what (str "cj agent " branch)}
      (fn [{path :path}]
        (let [result (run-in! prepared path)]
          ;; New files then show in :diff-stat; their content is not staged.
          (git/git path "add" "--intent-to-add" ".")
          (cond-> (assoc result :worktree path :diff-stat (git/diff-stat path base))
            (or (seq changes) (seq untracked))
            (update :warnings (fnil conj [])
                    (str dir " has uncommitted changes; the worktree starts from HEAD without them"))))))))

(defn- checkout-top
  "The top directory of the git checkout dir is in, or nil outside one."
  [dir]
  (try (str/trim (git/git dir "rev-parse" "--show-toplevel")) (catch Exception _ nil)))

(def claim-what "What a --write turn's claim on its checkout says it is for." "cj agent --write")

(defn run!
  "Run prepared's turn and return the full result. core/plan validates the
  request before anything starts, a worktree included. A turn that may write
  in place claims its git checkout for the turn, as work-issue --here does,
  so that it does not edit a checkout another cj turn is working in; a
  checkout a live process claims stops it with :worktree-claimed before it
  starts. Outside a git checkout there is nothing to claim."
  [{:keys [dir fragment handlers timeouts opts write?] :as prepared}]
  (planned (:request (request-for prepared dir fragment)) handlers timeouts)
  (let [top (when (and write? (not (:worktree opts))) (checkout-top dir))]
    (cond
      (:worktree opts) (in-worktree! prepared)
      top (worktree/with-worktree dir {:path top :what claim-what} (fn [_] (run-in! prepared dir)))
      :else (run-in! prepared dir))))

;; Output

(defn trim "result with only result-keys." [result] (select-keys result result-keys))

(defn text-of
  "What --text prints for result: for a completed turn its :data as JSON when
  it returned structured data, else its :text; for any other, the error's
  message, else its :text."
  [{:keys [status text data error] :as result}]
  (cond
    (and (= :completed status) (contains? result :data)) (json/write-str data)
    (= :completed status) (str text)
    (:message error) (:message error)
    error (str "The turn ended with :status " status " and error kind " (:kind error))
    :else (str text)))

(defn exit-status "0 for a completed turn, else 1." [result] (if (= :completed (:status result)) 0 1))

(defn command!
  "cj agent with parsed (parse-args) run from cwd: prints the result with
  out! (EDN), or text-of with println for --text, and returns the exit
  status. read-stdin gives the prompt for -."
  [cwd {:keys [opts] :as parsed} read-stdin out!]
  (let [prepared (prepare cwd parsed read-stdin)]
    (if (:dry-run opts)
      (do (out! (dry-run prepared)) 0)
      (let [result (run! prepared)
            status (exit-status result)]
        (cond (:text opts) (println (text-of result))
              (:raw opts) (out! result)
              :else (out! (trim result)))
        (when (pos? status)
          (binding [*out* *err*] (println "cj: agent turn reported :status" (:status result))))
        status))))
