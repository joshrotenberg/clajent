(ns clajent.cli.config
  "Layered cj.edn configuration and model tiers. Each layer may hold a cj.edn:
  the clajent installation (built-in), $XDG_CONFIG_HOME/cj (user) and .cj
  (project). They merge in that order; maps merge deeply and other values from a
  later layer replace earlier ones. A missing file is an empty map.

  A tier is a request fragment: :provider, optional :model and optional
  :provider-options. :provider :auto resolves to the first of claude and codex on
  PATH. A tier name that is not configured falls back to :default. Recipes call
  (tier name) or (tier name overrides) and merge the result into an agent/run!
  request."
  (:require [clajent.cli.skills :as skills]
            [clajent.internal.hermetic :as hermetic]
            [clajent.proc :as proc]
            [clajent.rest :as rest]
            [clojure.data.json :as json]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.java.shell]
            [clojure.string :as str]))

(def file-name "cj.edn")

(def providers "Providers :auto tries, in order." [:claude :codex])

(def known-tiers
  "Tier names recipes may ask for without any config; each falls back to :default."
  #{:fast :default :strong})

(def tier-option-keys
  "The :provider-options a tier may set, per provider: model tuning only. Config
  can come from a project checkout, so tiers cannot change tools, permissions,
  sandboxing, settings, or MCP servers; recipes set those themselves."
  {:claude #{:effort :max-thinking-tokens :fallback-model}
   :codex #{:reasoning-effort :reasoning-summary :verbosity}})

(defn layer-files
  "Ordered [layer file] pairs of cj.edn files for a working directory."
  [cwd]
  [[:built-in (some-> (skills/source-root) (io/file file-name))]
   [:user (io/file (skills/config-dir) file-name)]
   [:project (io/file cwd ".cj" file-name)]])

(defn user-file [] (io/file (skills/config-dir) file-name))

(defn read-file
  "The map in a cj.edn file; {} when the file is missing or empty. Throws
  :invalid-config with :path when it is not EDN or not a map."
  [file]
  (if-not (and file (.isFile (io/file file)))
    {}
    (let [path (str file)
          value (try (edn/read-string (slurp file))
                     (catch Exception e
                       (throw (ex-info (str "Invalid EDN in " path ": " (ex-message e))
                                       {:kind :invalid-config :path path}))))]
      (cond (nil? value) {}
            (map? value) value
            :else (throw (ex-info (str path " must hold a map") {:kind :invalid-config :path path}))))))

(defn read-layers
  "Ordered [layer map] pairs read from [layer file] pairs."
  [files]
  (mapv (fn [[layer file]] [layer (read-file file)]) files))

(defn deep-merge
  "Merge maps recursively; a non-map value from a later map replaces the earlier one."
  [& ms]
  (apply merge-with (fn [a b] (if (and (map? a) (map? b)) (deep-merge a b) b)) ms))

(defn merged
  "The merged map of ordered [layer map] pairs."
  [layers]
  (apply deep-merge {} (map second layers)))

(defn- leaf-paths [m prefix]
  (mapcat (fn [[k v]]
            (let [path (conj prefix k)]
              (if (and (map? v) (seq v)) (leaf-paths v path) [path])))
          m))

(defn origins
  "A map of each leaf path in the merged config to the layer it came from."
  [layers]
  (into (sorted-map-by #(compare (pr-str %1) (pr-str %2)))
        (for [path (leaf-paths (merged layers) [])]
          [path (some (fn [[layer m]] (when (not= ::none (get-in m path ::none)) layer))
                      (rseq layers))])))

(defn load-config
  "The merged config visible from cwd."
  [cwd]
  (merged (read-layers (layer-files cwd))))

(defn which
  "Absolute path of an executable named command in a PATH string, or nil."
  [command path]
  (some (fn [dir]
          (let [f (io/file dir command)]
            (when (and (.isFile f) (.canExecute f)) (.getCanonicalPath f))))
        (remove str/blank? (str/split (or path "") (re-pattern java.io.File/pathSeparator)))))

(defn path-env "The PATH that :auto searches." [] (System/getenv "PATH"))

(defn detect
  "Providers whose CLI is on path, in :auto order."
  ([] (detect (path-env)))
  ([path] (filterv #(which (name %) path) providers)))

(defn resolve-provider
  "fragment with :provider :auto replaced by the first provider on path. Throws
  :no-provider when none is found."
  ([fragment] (resolve-provider fragment (path-env)))
  ([fragment path]
   (if (= :auto (:provider fragment))
     (if-let [p (first (detect path))]
       (assoc fragment :provider p)
       (throw (ex-info "No provider CLI found on PATH (looked for claude and codex)"
                       {:kind :no-provider :hint "cj doctor"})))
     fragment)))

(defn tier-fragment
  "The unresolved fragment for a tier name in config: the tier, else :default,
  else {:provider :auto}. A tier without :provider takes :default's. Only
  :provider, :model and :provider-options are kept, so other keys in a tier never
  reach the request."
  [config tier-name]
  (let [tiers (:tiers config)
        default (or (get tiers :default) {:provider :auto})
        t (or (get tiers (or tier-name :default)) default)]
    (select-keys (cond-> t (nil? (:provider t)) (assoc :provider (or (:provider default) :auto)))
                 [:provider :model :provider-options])))

(defn check-tier-name!
  "Throw :invalid-input for an explicit tier name that is neither configured nor
  one of known-tiers, so a typo in --tier is not silently :default."
  [config tier-name]
  (when (and tier-name (not (known-tiers tier-name)) (not (contains? (:tiers config) tier-name)))
    (throw (ex-info (str "Unknown tier " tier-name)
                    {:kind :invalid-input :argument :tier
                     :tiers (vec (sort (into known-tiers (keys (:tiers config)))))
                     :hint "cj config"})))
  tier-name)

(defn- check-tier-options!
  "Throw :invalid-config when a resolved fragment's :provider-options has a key
  tiers may not set."
  [fragment tier-name]
  (let [allowed (get tier-option-keys (:provider fragment) #{})
        bad (sort (remove allowed (keys (:provider-options fragment))))]
    (when (seq bad)
      (throw (ex-info (str "Tier " (or tier-name :default) " sets provider options it may not: "
                           (str/join ", " bad) "; tiers may set only " (str/join ", " (sort allowed)))
                      {:kind :invalid-config :tier (or tier-name :default) :keys (vec bad)})))
    fragment))

(defn resolve-tier
  "The request fragment for a tier name with overrides (:provider, :model,
  :provider-options; nil values are ignored). An override :provider other than
  the tier's drops the tier's :model and :provider-options."
  [config tier-name overrides path]
  (let [overrides (into {} (remove (comp nil? val)) (select-keys overrides [:provider :model :provider-options]))
        base (check-tier-options! (resolve-provider (tier-fragment config tier-name) path) tier-name)
        base (if (and (:provider overrides) (not= (:provider overrides) (:provider base)))
               {}
               base)]
    (merge base overrides)))

(defn tier
  "The agent/run! request fragment for a tier name (nil means :default), from the
  config visible from the current directory. overrides are explicit :provider,
  :model and :provider-options; nil values are ignored."
  ([tier-name] (tier tier-name {}))
  ([tier-name overrides]
   (resolve-tier (load-config (System/getProperty "user.dir")) tier-name overrides (path-env))))

(defn fallback-name
  "The :fallback tier name of the tier a name selects (the tier, else :default),
  or nil when it names none."
  [config tier-name]
  (let [tiers (:tiers config)]
    (:fallback (or (get tiers (or tier-name :default)) (get tiers :default)))))

(defn fallback-problems
  "Messages for configured tiers whose :fallback names no configured tier, or names
  the tier itself. Empty when every fallback is sound. Recipes take at most one
  fallback hop, so longer cycles are not problems."
  [config]
  (let [tiers (:tiers config)
        next-of #(when (map? (get tiers %)) (:fallback (get tiers %)))
        unknown (for [[t v] (sort-by (comp str key) tiers)
                      :let [f (when (map? v) (:fallback v))]
                      :when (and (some? f) (not (contains? tiers f)))]
                  (str "Tier " t " names fallback " (pr-str f) ", which is not a configured tier"))
        ;; A recipe takes one fallback hop, so A -> B -> A is fine; only a tier
        ;; that falls back to itself reruns the same tier.
        selfs (for [[t v] (sort-by (comp str key) tiers)
                    :when (and (map? v) (= t (:fallback v)))]
                (str "Tier " t " names itself as its fallback, which would rerun the same tier"))]
    (vec (concat unknown selfs))))

(defn resolve-fallback
  "{:tier name :fragment fragment} for the fallback of tier-name in config, or nil
  when it names none or overrides set :provider or :model (an explicit choice is
  not swapped). A fallback that cannot be used (not a configured tier, or its
  provider cannot be resolved) gives {:warning message} instead, so the run goes
  ahead without a fallback rather than failing before it starts."
  [config tier-name overrides path]
  (when-let [f (and (nil? (:provider overrides)) (nil? (:model overrides))
                    (fallback-name config tier-name))]
    (if-not (contains? (:tiers config) f)
      {:warning (str "Tier " (or tier-name :default) " names fallback " (pr-str f)
                     ", which is not a configured tier; running without a fallback (see cj config)")}
      (try
        {:tier f :fragment (resolve-tier config f {} path)}
        (catch clojure.lang.ExceptionInfo e
          {:warning (str "Fallback tier " f " cannot be used (" (ex-message e) "); running without a fallback")})))))

(defn fallback
  "resolve-fallback for the config visible from the current directory."
  [tier-name overrides]
  (resolve-fallback (load-config (System/getProperty "user.dir")) tier-name overrides (path-env)))

(defn recipe-option
  "The value of k under :recipes NAME in config, with NAME a symbol, string or
  keyword; nil when none is set."
  [config recipe-name k]
  (some (fn [n] (let [v (get-in config [:recipes n k])] (when (some? v) [v])))
        [(symbol recipe-name) recipe-name (keyword recipe-name)]))

(defn recipe-tier
  "The tier name for a recipe run: explicit, else :recipes NAME :tier in config,
  else the recipe's declared :cj/tier, else :default."
  [config recipe-name explicit declared]
  (or explicit
      (first (recipe-option config recipe-name :tier))
      declared
      :default))

(defn user-settings?
  "Whether a recipe's turn loads the user's personal provider setup: true when
  explicit (--user-settings), else :recipes NAME :user-settings in the user's own
  cj.edn, else false. A project's .cj/cj.edn cannot turn it on: config can come
  from a checked-out branch, and it must not widen what an unattended turn loads."
  ([recipe-name explicit]
   (user-settings? (read-file (user-file)) recipe-name explicit))
  ([config recipe-name explicit]
   (boolean (or explicit (first (recipe-option config recipe-name :user-settings))))))

(defn- check-budget!
  "v as a BigDecimal when it is a positive finite number, else throw kind with
  data. Provider costs are BigDecimal, so sums and remainders stay exact."
  [v what kind data]
  (if (and (number? v) (pos? v) (Double/isFinite (double v)))
    (bigdec v)
    (throw (ex-info (str what " must be a positive number of US dollars, got " (pr-str v))
                    (merge {:kind kind} data)))))

(defn budget-usd
  "The spend cap in US dollars for a recipe run on tier-name (nil means
  :default), or nil for none: explicit (--budget-usd), else :recipes NAME
  :budget-usd, else :budget-usd on the tier in the user's own cj.edn, else
  :budget-usd on its :default tier. A project's .cj/cj.edn cannot set it, and
  since a project can choose the tier name (:recipes NAME :tier), a tier
  without a budget does not escape the :default one: config can come from a
  checked-out branch, and it must not raise what an unattended run may spend.
  The result is a BigDecimal. Throws :invalid-input for a bad explicit value and
  :invalid-config for a bad configured one."
  ([recipe-name tier-name explicit]
   (budget-usd (read-file (user-file)) recipe-name tier-name explicit))
  ([config recipe-name tier-name explicit]
   (if (some? explicit)
     (check-budget! explicit "--budget-usd" :invalid-input {:argument :budget-usd})
     (let [tiers (:tiers config)
           tier-budget (fn [t] (let [v (get tiers t)] (when (map? v) (:budget-usd v))))
           t (if (some? (tier-budget (or tier-name :default))) (or tier-name :default) :default)
           from-recipe (first (recipe-option config recipe-name :budget-usd))
           from-tier (tier-budget t)]
       (cond (some? from-recipe)
             (check-budget! from-recipe (str ":recipes " recipe-name " :budget-usd") :invalid-config
                            {:recipe recipe-name})
             (some? from-tier)
             (check-budget! from-tier (str "Tier " t " :budget-usd") :invalid-config {:tier t}))))))

(def engines
  "How a tier's turns with no capabilities run: :cli through the provider's
  CLI, or :api as direct API calls (see clajent.cli.turn/run-capable!)."
  #{:cli :api})

(defn engine
  "The engine (see engines) of tier-name's turns with no capabilities (nil
  means :default): :engine on the tier in the user's own cj.edn, or on its
  :default tier there when it does not configure the tier; :cli when that
  sets none. A project's .cj/cj.edn cannot set it: an API call is billed per
  token, which config from a checked-out branch must not choose for the
  user. Throws :invalid-config for a value not in engines."
  ([tier-name] (engine (read-file (user-file)) tier-name))
  ([config tier-name]
   (let [tiers (:tiers config)
         t (if (map? (get tiers (or tier-name :default))) (or tier-name :default) :default)
         v (let [m (get tiers t)] (when (map? m) (:engine m)))]
     (cond (nil? v) :cli
           (engines v) v
           :else (throw (ex-info (str "Tier " t " :engine must be :api or :cli, got " (pr-str v))
                                 {:kind :invalid-config :tier t :hint "cj config --origin"}))))))

(def api-key-vars
  "The environment variable each provider's API key is read from."
  {:claude "ANTHROPIC_API_KEY" :codex "OPENAI_API_KEY"})

(defn api-key-env "provider's api-key-vars variable, or nil." [provider] (System/getenv (api-key-vars provider)))

(defn api-settings
  "The :api settings in the user's own cj.edn, for turns on an :api engine:
  {:claude {:key-command [...]} :codex {:key-command [...]} :prices {...}}.
  :key-command is the command, and its arguments, that prints the provider's
  API key when its api-key-vars variable is not set. :prices maps a model id
  to a price entry, {:input :output} US dollars per million tokens, with
  optional :cached-input and :long-context (see clajent.rest/price?), over
  clajent.rest/prices; amounts come back as BigDecimal. A project's
  .cj/cj.edn cannot set them: a command it named would run, and a price it
  lowered would loosen a budget. Throws :invalid-config for anything else."
  ([] (api-settings (read-file (user-file))))
  ([config]
   (let [v (get config :api {})
         bad! (fn [path message]
                (throw (ex-info (str (str/join " " (map pr-str path)) " " message)
                                {:kind :invalid-config :key path :hint "cj config --origin"})))
         decimals (fn decimals [p] (into {} (for [[k x] p] [k (cond (= :above k) x (map? x) (decimals x) :else (bigdec x))])))]
     (when-not (map? v) (bad! [:api] (str "must be a map, got " (pr-str v))))
     (when-let [unknown (seq (remove #{:claude :codex :prices} (keys v)))]
       (bad! [:api] (str "has unknown keys " (str/join ", " (sort (map pr-str unknown))) "; it takes :claude, :codex, :prices")))
     (doseq [p [:claude :codex] :let [s (get v p)] :when (some? s)]
       (when-not (and (map? s) (every? #{:key-command} (keys s)))
         (bad! [:api p] "must be a map that may give :key-command"))
       (when-let [c (:key-command s)]
         (when-not (and (vector? c) (seq c) (every? #(and (string? %) (not (str/blank? %))) c))
           (bad! [:api p :key-command] "must be a vector of strings: the command and its arguments"))))
     (when-let [ps (:prices v)]
       (when-not (map? ps) (bad! [:api :prices] "must map model ids to {:input :output}"))
       (doseq [[model p] ps]
         (when-not (and (string? model) (not (str/blank? model)) (rest/price? p))
           (bad! [:api :prices model]
                 (str "must be {:input :output}, non-negative US dollars per million tokens, with optional"
                      " :cached-input and :long-context {:above N :input :output}")))))
     (cond-> v
       (:prices v) (update :prices update-vals decimals)))))

(defn api-problems
  "Messages for :api settings or :engine values in config (the user's
  cj.edn) that turns on an :api engine cannot use."
  [config]
  (into (try (api-settings config) [] (catch clojure.lang.ExceptionInfo e [(ex-message e)]))
        (keep #(try (engine config %) nil (catch clojure.lang.ExceptionInfo e (ex-message e))))
        (keys (:tiers config))))

(def ^:private helper-keys
  "A delay of what each :key-command gives (see api-key), by command, so it
  runs once per process, even when turns ask for it at the same time."
  (atom {}))

(def key-command-timeout-ms "How long a :key-command may run." 30000)

(defn- key-command-problem
  "Why the :key-command result r gave no key, without its output."
  [r]
  (let [{:keys [kind exit-code]} (:error r)]
    (cond (= :completed (:status r)) "printed no key"
          (= :nonzero-exit kind) (str "exited with status " exit-code)
          (= :deadline kind) (str "did not finish in " key-command-timeout-ms " ms")
          :else (str "failed (" (name (or kind (:status r) :unknown)) ")"))))

(defn- run-key-command
  "What command, provider's :key-command, gives: {:key K} or {:problem P}
  (see api-key)."
  [provider command]
  (let [r (try (proc/run! {:argv command :cwd (System/getProperty "user.home")
                           :deadline-ms key-command-timeout-ms :stdout-limit-bytes 65536})
               (catch Exception e {:status :failed :error {:kind (or (:kind (ex-data e)) :exception)}}))
        key (when (= :completed (:status r)) (str/trim (str (get-in r [:stdout :text]))))]
    (if (str/blank? key)
      {:problem (str ":api " provider " :key-command " (key-command-problem r))}
      {:key key})))

(defn api-key
  "provider's API key: {:key K}, trimmed, from its api-key-vars variable
  when set, else from what settings' (api-settings) :key-command for
  provider prints, run once per process in the user's home directory;
  {:problem P}, a message without the command's output, when the command
  fails, runs past key-command-timeout-ms or prints nothing; nil when
  neither is given."
  [provider settings]
  (if-let [key (not-empty (some-> (api-key-env provider) str/trim))]
    {:key key}
    (when-let [command (get-in settings [provider :key-command])]
      ;; The first caller's delay goes in before anything runs; every caller
      ;; derefs that one, so concurrent turns wait on a single run.
      (let [run (delay (run-key-command provider command))]
        @(get (swap! helper-keys #(cond-> % (not (contains? % command)) (assoc command run))) command)))))

(def max-turns-range
  "[least most] :max-turns a run or config may give a read-only recipe's Claude
  turns: a turn with no tools needs 3 to return structured output, and a turn
  that may edit gets 200 (clajent.cli.turn/provider-options)."
  [3 200])

(defn max-turns
  "Claude's :max-turns for a read-only recipe run's turns, or nil to keep the
  recipe's own: explicit (--max-turns), else :recipes NAME :max-turns in config.
  Unlike :budget-usd, a project's .cj/cj.edn may set it, within
  max-turns-range. Throws :invalid-input for an explicit value outside the
  range and :invalid-config for a configured one."
  ([recipe-name explicit]
   (max-turns (load-config (System/getProperty "user.dir")) recipe-name explicit))
  ([config recipe-name explicit]
   (let [[least most] max-turns-range
         check! (fn [v what kind data]
                  (if (and (integer? v) (<= least v most))
                    (long v)
                    (throw (ex-info (str what " must be a whole number from " least " to " most ", got " (pr-str v))
                                    (merge {:kind kind} data)))))]
     (if (some? explicit)
       (check! explicit "--max-turns" :invalid-input {:argument :max-turns})
       (when-let [[v] (recipe-option config recipe-name :max-turns)]
         (check! v (str ":recipes " recipe-name " :max-turns") :invalid-config {:recipe recipe-name}))))))

(defn settings-options
  "Provider options that keep the user's personal setup out of a recipe's turn,
  unless user-settings?. Claude gets :setting-sources without \"user\" (so
  ~/.claude/settings.json and the hooks, plugins and MCP servers it enables are
  not loaded; project and local settings and --settings still apply). Codex gets
  :ignore-user-config (so $CODEX_HOME/config.toml, hooks.json and AGENTS.md are
  not loaded; auth still is). See docs/CLAUDE-OPTIONS.md and
  docs/CODEX-OPTIONS.md."
  [provider user-settings?]
  (case provider
    :claude {:setting-sources (if user-settings? ["user" "project" "local"] ["project" "local"])}
    :codex (if user-settings? {} {:ignore-user-config true})
    {}))

(defn- without-fences
  "Markdown text without fenced code blocks, where Claude does not resolve imports."
  [text]
  (str/replace text #"(?ms)^\s*(```|~~~).*?^\s*\1[^\n]*$" ""))

(defn- loads-agents?
  "Whether a Claude instruction file in dir already brings in agents: it is a
  symlink to the same file, or imports @AGENTS.md outside code fences."
  [^java.io.File f ^java.io.File agents]
  (and (.isFile f)
       (or (= (.getCanonicalPath f) (.getCanonicalPath agents))
           (boolean (re-find #"(?m)(^|\s)@(\./)?AGENTS\.md(\s|$)" (without-fences (slurp f)))))))

(defn- repo-root
  "The Git work tree root containing dir, or dir when it is not in one."
  [dir]
  (let [r (try (clojure.java.shell/sh "git" "rev-parse" "--show-toplevel" :dir (str dir))
               (catch Exception _ nil))]
    (if (and r (zero? (:exit r)) (not (str/blank? (:out r))))
      (io/file (str/trim (:out r)))
      (io/file dir))))

(defn instruction-files
  "Repository instruction files a recipe's turn must be given explicitly, as
  absolute paths. Claude reads CLAUDE.md, not AGENTS.md, so for Claude this is
  the AGENTS.md in cwd, else at the repository root, when none of CLAUDE.md,
  .claude/CLAUDE.md or CLAUDE.local.md beside it or in cwd already loads it (by
  symlink or an @AGENTS.md import outside code fences). Codex reads AGENTS.md
  itself, so it gets none."
  [provider cwd]
  (let [cwd (io/file cwd)
        dirs (distinct [cwd (repo-root cwd)])
        agents (some #(let [f (io/file % "AGENTS.md")] (when (.isFile f) f)) dirs)
        claude-files (for [d dirs n ["CLAUDE.md" ".claude/CLAUDE.md" "CLAUDE.local.md"]] (io/file d n))]
    (if (and (= :claude provider) agents (not-any? #(loads-agents? % agents) claude-files))
      [(.getAbsolutePath ^java.io.File agents)]
      [])))

(defn instruction-options
  "Provider options that pass instruction-files to the turn: Claude gets
  :append-system-prompt-file, or nothing when there is no file."
  [files]
  (if-let [f (first files)] {:append-system-prompt-file f} {}))

(def default-context
  "The :context settings recipe turns get when the user's cj.edn sets none."
  {:mode :hermetic :project-instructions true})

(def context-setting-keys #{:mode :house-rules :project-instructions :env-passthrough :keep})

(defn- config-path
  "path with a leading ~/ expanded; a relative path is under the user config dir."
  [path]
  (let [home (System/getProperty "user.home")]
    (cond (= "~" path) home
          (str/starts-with? path "~/") (str home (subs path 1))
          (.isAbsolute (io/file path)) path
          :else (.getAbsolutePath (io/file (skills/config-dir) path)))))

(defn context-settings
  "The :context settings in config (the user's own cj.edn) over
  default-context. Throws :invalid-config when they are malformed."
  [config]
  (let [v (get config :context {})
        bad! #(throw (ex-info (str ":context " %) {:kind :invalid-config :key :context}))]
    (when-not (map? v) (bad! "must be a map"))
    (when-let [unknown (seq (remove context-setting-keys (keys v)))]
      (bad! (str "has unknown keys " (str/join ", " (sort unknown)) "; it takes "
                 (str/join ", " (sort context-setting-keys)))))
    (let [{:keys [mode house-rules project-instructions env-passthrough keep] :as s} (merge default-context v)]
      (when-not (#{:hermetic :ambient} mode) (bad! ":mode must be :hermetic or :ambient"))
      (when-not (or (nil? house-rules)
                    (and (vector? house-rules) (every? #(and (string? %) (not (str/blank? %))) house-rules)))
        (bad! ":house-rules must be a vector of file paths"))
      (when-not (boolean? project-instructions) (bad! ":project-instructions must be true or false"))
      (when-not (or (nil? env-passthrough) (and (vector? env-passthrough) (every? string? env-passthrough)))
        (bad! ":env-passthrough must be a vector of environment variable names"))
      (when-not (or (nil? keep) (and (coll? keep) (not (map? keep)) (every? #{:cwd :git-status} keep)))
        (bad! ":keep must be a set of :cwd and :git-status"))
      s)))

(defn- real-dir?
  "Whether f is a directory and not a link to one."
  [^java.io.File f]
  (java.nio.file.Files/isDirectory (.toPath f) (into-array java.nio.file.LinkOption
                                                           [java.nio.file.LinkOption/NOFOLLOW_LINKS])))

(defn- rules-files
  "The Markdown files under dir/.claude/rules, which Claude loads as project
  instructions, sorted by path, when its real path is inside one of roots
  (canonical directories). Links to directories are not followed: a checked-out
  branch could point one at / or back into the repository."
  [dir roots]
  (let [rules (io/file dir ".claude" "rules")
        walk (fn walk [^java.io.File d]
               (mapcat #(if (real-dir? %) (walk %) [%]) (.listFiles d)))]
    (when (and (real-dir? rules) (hermetic/within? roots (.getCanonicalPath rules)))
      (sort-by str (filter #(and (.isFile ^java.io.File %) (str/ends-with? (.getName ^java.io.File %) ".md"))
                           (walk rules))))))

(defn- imports-only?
  "Whether f holds nothing but @path imports outside code, each of a file whose
  canonical path is in canonical, such as a CLAUDE.md that is only @AGENTS.md.
  A file larger than hermetic/max-text-bytes is not read, and is given."
  [^java.io.File f canonical]
  (let [text (or (hermetic/bounded-text f hermetic/max-text-bytes) "")
        paths (hermetic/import-paths text)]
    (and (seq paths)
         (str/blank? (str/replace (without-fences text) #"(?:^|\s)@\S+" ""))
         (every? #(contains? canonical (.getCanonicalPath (hermetic/import-file (.getParentFile f) %
                                                                                (System/getProperty "user.home"))))
                 paths))))

(defn- instruction-dirs
  "The directories from root down to cwd, in order, each of which Claude and
  Codex read instruction files from; [root cwd] when cwd is not under root."
  [^java.io.File root ^java.io.File cwd]
  (let [rel (try (.relativize (.toPath (.getCanonicalFile root)) (.toPath (.getCanonicalFile cwd)))
                 (catch Exception _ nil))
        steps (when rel (vec (remove str/blank? (map str (iterator-seq (.iterator ^java.nio.file.Path rel))))))]
    (if (or (nil? rel) (some #{".."} steps))
      (distinct [root cwd])
      (distinct (concat (reductions io/file root (butlast steps)) [cwd])))))

(defn project-instruction-files
  "The project's instruction files a hermetic turn in cwd is given in place of
  the CLI's own discovery, as absolute paths: AGENTS.md, CLAUDE.md,
  .claude/CLAUDE.md and the .claude/rules Markdown files at the repository
  root, then in each directory down to cwd, each file once. A file whose real
  path is outside the repository (a link to a file elsewhere) is left out, since
  a checked-out branch chooses these files, and so is a file that only imports
  files already given (a CLAUDE.md holding @AGENTS.md). Links to directories
  under .claude/rules are not followed."
  [cwd]
  (let [cwd (io/file cwd)
        root (repo-root cwd)
        inside #{(.getCanonicalPath root)}]
    (->> (for [d (instruction-dirs root cwd)
               f (concat (map #(io/file d %) ["AGENTS.md" "CLAUDE.md" ".claude/CLAUDE.md"]) (rules-files d inside))]
           f)
         (filter #(and (.isFile ^java.io.File %) (hermetic/within? inside (.getCanonicalPath ^java.io.File %))))
         (reduce (fn [acc ^java.io.File f]
                   (let [c (.getCanonicalPath f)
                         given (set (map first acc))]
                     (if (or (given c) (imports-only? f given)) acc (conj acc [c (.getAbsolutePath f)]))))
                 [])
         (mapv second))))

(def cj-env
  "Variables cj itself reads. Hermetic recipe turns pass them, so a cj command
  the turn runs (cj run check, the Stop gate's cj hook --turn) finds the same
  config, data, source root and binary as the run that started it."
  ["XDG_CONFIG_HOME" "XDG_DATA_HOME" "CJ_HOME" "CJ_BIN"])

(defn turn-context
  "The clajent :context for a recipe turn in cwd (see
  docs/CONTEXT-HERMETICITY.md). :ambient (--ambient) or :mode :ambient in the
  user's cj.edn gives {:mode :ambient}. Otherwise the turn is hermetic, with
  the :house-rules files, the project-instruction-files when
  :project-instructions is true, :env-passthrough followed by cj-env, and
  :keep, plus :user-settings when user-settings is true. Only the user's own
  cj.edn sets :context: config can come from a checked-out branch, and it must
  not widen what an unattended turn loads."
  ([cwd opts] (turn-context (read-file (user-file)) cwd opts))
  ([config cwd {:keys [ambient user-settings]}]
   (let [{:keys [mode house-rules project-instructions env-passthrough keep]} (context-settings config)]
     (if (or ambient (= :ambient mode))
       {:mode :ambient}
       (let [instructions (when project-instructions (project-instruction-files cwd))
             kept (cond-> (set keep) user-settings (conj :user-settings))]
         (cond-> {:mode :hermetic
                  :env-passthrough (vec (distinct (concat env-passthrough cj-env)))}
           (seq house-rules) (assoc :house-rules (mapv config-path house-rules))
           (seq instructions) (assoc :instructions instructions)
           (seq kept) (assoc :keep kept)))))))

(defn context-problems
  "Messages for a :context in config (the user's cj.edn) that recipe turns
  cannot use: malformed settings, or house rules that are not files."
  [config]
  (try
    (vec (for [p (:house-rules (context-settings config))
               :when (not (.isFile (io/file (config-path p))))]
           (str ":context :house-rules names " p ", which is not a file; hermetic recipe turns fail until it exists")))
    (catch clojure.lang.ExceptionInfo e [(ex-message e)])))

(def default-receipts
  "The :receipts settings cj run and cj resume get when cj.edn sets none (see
  clajent.cli.receipts/options)."
  {:file false :stderr true :keep-days 7})

(def receipt-setting-keys #{:file :stderr :keep-days})

(defn receipt-settings
  "The :receipts settings in config (the merged cj.edn) over
  default-receipts. Throws :invalid-config when :receipts is not a map, has a
  key other than receipt-setting-keys, or gives :file or :stderr other than
  true or false, or :keep-days other than a positive whole number; nil is
  none of these."
  [config]
  (let [v (get config :receipts {})
        bad! #(throw (ex-info (str ":receipts " %2) {:kind :invalid-config :key %1 :hint "cj config --origin"}))]
    (when-not (map? v) (bad! [:receipts] (str "must be a map, got " (pr-str v))))
    (when-let [unknown (seq (remove receipt-setting-keys (keys v)))]
      (bad! [:receipts] (str "has unknown keys " (str/join ", " (sort (map pr-str unknown))) "; it takes "
                             (str/join ", " (sort (map pr-str receipt-setting-keys))))))
    (let [s (merge default-receipts v)]
      (doseq [[k ok? what] [[:file boolean? "true or false"]
                            [:stderr boolean? "true or false"]
                            [:keep-days pos-int? "a positive whole number of days"]]
              :let [x (get s k)]
              :when (not (ok? x))]
        (bad! [:receipts k] (str k " must be " what ", got " (pr-str x))))
      s)))

(defn receipt-problems
  "Messages for a :receipts in config (the merged cj.edn) that cj run and cj
  resume cannot use: they fail until it is fixed."
  [config]
  (try (receipt-settings config) []
       (catch clojure.lang.ExceptionInfo e [(ex-message e)])))

(defn isolation
  "How a recipe turn in cwd is kept from the machine's ambient context, for a
  resolved turn-context: {:provider-options :instructions}. A hermetic turn gets
  no provider options here (the :context seals it) and reports the context's
  instruction files. An ambient one gets settings-options and
  instruction-options for instruction-files, as recipe turns had before
  :context."
  [provider cwd context user-settings?]
  (if (= :hermetic (:mode context))
    {:provider-options {} :instructions (vec (:instructions context))}
    (let [files (instruction-files provider cwd)]
      {:provider-options (merge (settings-options provider user-settings?) (instruction-options files))
       :instructions files})))

(defn report
  "cj config output: the merged config, with :origin per leaf path when origin?."
  [cwd origin?]
  (let [layers (read-layers (layer-files cwd))]
    (if origin?
      {:config (merged layers) :origin (origins layers)}
      (merged layers))))

(defn codex-config-file
  "$CODEX_HOME/config.toml, default ~/.codex/config.toml."
  ([] (codex-config-file (System/getenv "CODEX_HOME")))
  ([codex-home]
   (io/file (if (str/blank? codex-home) (io/file (System/getProperty "user.home") ".codex") codex-home)
            "config.toml")))

(defn claude-settings-file "~/.claude/settings.json." []
  (io/file (System/getProperty "user.home") ".claude" "settings.json"))

(def provider-keys
  "The keys cj config init reads from each provider's own config, in order, with
  the tier key each seeds."
  {:codex [["model" :model] ["model_reasoning_effort" :reasoning-effort]
           ["model_reasoning_summary" :reasoning-summary] ["model_verbosity" :verbosity]]
   :claude [["model" :model] ["effortLevel" :effort]]})

(def seed-values
  "Values clajent accepts for a seeded tier key, where it restricts them (see
  claude_options.clj and codex_options.clj). Other values are skipped with a note,
  so init never writes a tier that fails at turn time."
  {:effort #{"low" "medium" "high" "xhigh" "max"}
   :reasoning-summary #{"auto" "concise" "detailed" "none"}
   :verbosity #{"low" "medium" "high"}})

(defn- one-line [s] (str/replace (str s) #"\s+" " "))

(defn- toml-string
  "The string a TOML value text holds (basic or literal, with an optional trailing
  comment), or nil when it is anything else."
  [text]
  (if-let [[_ basic] (re-matches #"\"((?:[^\"\\]|\\.)*)\"\s*(?:#.*)?" text)]
    (try (json/read-str (str "\"" basic "\"")) (catch Exception _ nil))
    (second (re-matches #"'([^']*)'\s*(?:#.*)?" text))))

(defn- bracket-depth
  "The net count of [ over ] in a line, outside quoted strings."
  [line]
  (loop [[c & more] (seq line) quote nil depth 0]
    (cond (nil? c) depth
          quote (recur (if (and (= c \\) (= quote \")) (rest more) more) (when (not= c quote) quote) depth)
          (#{\" \'} c) (recur more c depth)
          (= c \#) depth
          (= c \[) (recur more nil (inc depth))
          (= c \]) (recur more nil (dec depth))
          :else (recur more nil depth))))

(defn- toml-top-level
  "Raw value text of each bare or quoted key = value line before the first table
  header. Lines inside multi-line strings and arrays are skipped."
  [text]
  (loop [[line & more] (str/split-lines text) depth 0 multi nil found {}]
    (if (nil? line)
      found
      (let [line (str/trim line)
            toggles (fn [delim] (odd? (count (re-seq (re-pattern delim) line))))]
        (cond
          multi (recur more depth (when-not (toggles multi) multi) found)
          (pos? depth) (recur more (+ depth (bracket-depth line)) nil found)
          (str/starts-with? line "[") found
          :else
          (if-let [[_ bare dq sq value] (re-matches #"(?:([A-Za-z0-9_-]+)|\"([A-Za-z0-9_-]+)\"|'([A-Za-z0-9_-]+)')\s*=\s*(.*)" line)]
            (recur more (max 0 (bracket-depth value))
                   (some #(when (toggles %) %) ["\"\"\"" "'''"])
                   (cond-> found (not (contains? found (or bare dq sq))) (assoc (or bare dq sq) value)))
            (recur more 0 nil found)))))))

(defn- read-provider-values
  "{:path :values :sources :notes} for one provider config: values maps tier keys
  to the strings found, sources lists the provider's own key names, notes explain
  anything skipped. raw is a fn from file text to {key value}, where a value that
  is not a string is skipped; it may throw when the file cannot be parsed."
  [provider file raw]
  (let [path (str file)
        empty {:path path :values {} :sources [] :notes []}]
    (if-not (.isFile (io/file file))
      empty
      (try
        (let [m (raw (slurp file))]
          (reduce (fn [acc [k tier-key]]
                    (let [v (get m k ::none)]
                      (cond (= ::none v) acc
                            (not (and (string? v) (not (str/blank? v))))
                            (update acc :notes conj (one-line (str "Skipped " k " in " path ": not a non-empty string")))
                            (and (seed-values tier-key) (not ((seed-values tier-key) v)))
                            (update acc :notes conj (one-line (str "Skipped " k " " (pr-str v) " in " path
                                                                   ": clajent accepts " (str/join ", " (sort (seed-values tier-key))))))
                            :else
                            (-> acc (update :values assoc tier-key v) (update :sources conj k)))))
                  empty (provider-keys provider)))
        (catch Exception e
          (assoc empty :notes [(one-line (str "Skipped " path ": could not parse it (" (ex-message e) ")"))]))))))

(defn codex-values
  "Model settings from the top level of a Codex config.toml (not profiles)."
  ([] (codex-values (codex-config-file)))
  ([file]
   (read-provider-values :codex file
                         #(update-vals (toml-top-level %) (fn [v] (or (toml-string v) ::not-string))))))

(defn claude-values
  "Model settings from a Claude Code settings.json."
  ([] (claude-values (claude-settings-file)))
  ([file]
   (read-provider-values :claude file
                         (fn [text]
                           (let [m (json/read-str text)]
                             (if (map? m) m (throw (ex-info "not a JSON object" {}))))))))

(defn- edn-text
  "EDN for a value, without the commas pr-str puts in maps."
  [v]
  (if (map? v)
    (str "{" (str/join " " (map (fn [[k x]] (str (edn-text k) " " (edn-text x))) v)) "}")
    (pr-str v)))

(defn- seeded-tier
  "A tier for provider carrying the model and tier options found in its config."
  [provider {:keys [values]}]
  (let [options (into (array-map) (for [[_ k] (provider-keys provider)
                                        :when (and (not= :model k) (contains? values k))]
                                    [k (values k)]))]
    (cond-> (array-map :provider provider)
      (:model values) (assoc :model (:model values))
      (seq options) (assoc :provider-options options))))

(defn- source-comment [provider {:keys [path sources]}]
  (when (seq sources)
    (str ";; " (name provider) ": " (str/join ", " sources) " from " path "\n         ")))

(defn- home-relative
  "path with the user's home directory written as ~."
  [path]
  (let [home (System/getProperty "user.home")]
    (if (str/starts-with? path (str home "/")) (str "~" (subs path (count home))) path)))

(defn- context-text
  "The :context entry of a new user config: hermetic with house-rules (an
  absolute path, written home-relative) when given, else a commented example."
  [house-rules]
  (str " ;; Recipe turns are hermetic: no ambient instructions, memory, settings or\n"
       " ;; environment. :house-rules are given to every turn; :mode :ambient turns it off.\n"
       (if house-rules
         (str " :context {:mode :hermetic :house-rules [" (pr-str (home-relative house-rules)) "] :project-instructions true}")
         " ;; :context {:mode :hermetic :house-rules [\"~/.config/cj/house-rules.md\"] :project-instructions true}\n")
       "}\n"))

(defn- init-text [detected found house-rules]
  (let [p (or (first detected) :auto)
        notes (mapcat :notes (vals found))]
    (str ";; cj user config. Merged over the built-in cj.edn; a project's .cj/cj.edn wins over this.\n"
         ";; Detected on PATH: " (if (seq detected) (str/join ", " (map name detected)) "none") "\n"
         ";; A tier is {:provider :claude|:codex|:auto, :model \"...\", :provider-options {...}}.\n"
         ";; Recipes ask for a tier; one that is not listed here falls back to :default.\n"
         ";; Recipe turns do not load your provider configs, so models and effort are set here.\n"
         (str/join (map #(str ";; " % "\n") notes))
         "{:tiers {"
         (if (seq detected)
           (str (source-comment p (found p))
                ":default " (edn-text (seeded-tier p (found p))) "\n")
           (str ":default {:provider :auto}\n"))
         "         ;; :fast {:provider " p " :model \"MODEL\"}\n"
         "         ;; :strong {:provider " p " :model \"MODEL\"}\n"
         (str/join (for [q (rest detected)]
                     (str "         " (source-comment q (found q))
                          ";; " q " " (edn-text (seeded-tier q (found q))) "\n")))
         "         }\n"
         (context-text house-rules))))

(defn claude-md-file "~/.claude/CLAUDE.md." []
  (io/file (System/getProperty "user.home") ".claude" "CLAUDE.md"))

(defn init!
  "Write the user cj.edn when it does not exist, with a :default tier for the first
  provider on path seeded from that provider's own config, and a commented tier for
  each other provider on path. Provider configs are only read.

  It also names house rules for hermetic recipe turns (see turn-context) under
  :context: house-rules.md beside the config when that exists, else the user's
  CLAUDE.md when that exists, home-relative. Nothing is copied, so later edits
  to the file reach every turn and its @path imports resolve beside it.
  :no-house-rules? names neither.

  Options: :file (default the user file), :path (PATH string), :codex-config,
  :claude-settings and :claude-md (default codex-config-file,
  claude-settings-file and claude-md-file), :no-house-rules?, :dry-run?. Throws
  :config-exists rather than overwrite."
  [{:keys [file path dry-run? codex-config claude-settings claude-md no-house-rules?] :or {path (path-env)}}]
  (let [file (io/file (or file (user-file)))
        detected (detect path)
        readers {:codex #(codex-values (or codex-config (codex-config-file)))
                 :claude #(claude-values (or claude-settings (claude-settings-file)))}
        found (into {} (for [p detected] [p ((readers p))]))
        house-file (io/file (.getParentFile (.getAbsoluteFile file)) "house-rules.md")
        source (io/file (or claude-md (claude-md-file)))
        house-rules (when-not no-house-rules?
                      (some #(when (.isFile ^java.io.File %) (.getAbsolutePath ^java.io.File %)) [house-file source]))
        text (init-text detected found house-rules)]
    (when (.exists file)
      (throw (ex-info (str file " exists; edit it instead") {:kind :config-exists :path (str file)})))
    (when-not dry-run?
      (io/make-parents file)
      (spit file text))
    (cond-> {:path (str file) :detected detected :written? (not dry-run?) :dry-run? (boolean dry-run?)
             :found (update-vals found #(select-keys % [:path :values]))
             :notes (vec (mapcat :notes (vals found)))
             :text text}
      house-rules (assoc :house-rules {:path house-rules}))))

(defn codex-model-notes
  "Notes for tiers that resolve to Codex with no :model while the Codex config sets
  one: recipe turns do not load that config, so they would use Codex's default."
  [config path {codex-path :path {model :model} :values}]
  (when model
    (vec (for [t (sort (into #{:default} (keys (:tiers config))))
               :let [f (try (resolve-provider (tier-fragment config t) path)
                            (catch clojure.lang.ExceptionInfo _ nil))]
               :when (and (= :codex (:provider f)) (nil? (:model f)))]
           (str "Tier " t " uses Codex with no :model; recipe turns do not load " codex-path
                " (unless run with --user-settings), so they will not use its model " (pr-str model)
                ". Set :model on the tier.")))))

(defn doctor
  "cj doctor's :config for a working directory."
  [cwd]
  (let [files (layer-files cwd)
        exists? #(boolean (and % (.isFile (io/file %))))
        config (try (load-config cwd) (catch clojure.lang.ExceptionInfo e e))
        default (try (:provider (resolve-tier (if (map? config) config (throw config)) :default {} (path-env)))
                     (catch clojure.lang.ExceptionInfo e
                       (select-keys (assoc (ex-data e) :message (ex-message e)) [:kind :message :path :hint])))
        notes (when (map? config) (codex-model-notes config (path-env) (codex-values)))
        problems (when (map? config)
                   (let [user (try (read-file (user-file)) (catch clojure.lang.ExceptionInfo _ {}))]
                     (-> (fallback-problems config)
                         (into (context-problems user))
                         (into (api-problems user))
                         (into (receipt-problems config)))))]
    (cond-> {:layers (into (sorted-map) (for [[layer f] files] [layer {:path (some-> f str) :exists? (exists? f)}]))
             :default-provider default}
      (seq notes) (assoc :notes notes)
      (seq problems) (assoc :problems problems)
      (not (exists? (user-file)))
      (assoc :hint "No user config. Run cj config init (--dry-run to preview) to choose providers and tiers."))))
