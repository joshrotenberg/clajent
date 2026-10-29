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
            [clojure.edn :as edn]
            [clojure.java.io :as io]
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

(defn report
  "cj config output: the merged config, with :origin per leaf path when origin?."
  [cwd origin?]
  (let [layers (read-layers (layer-files cwd))]
    (if origin?
      {:config (merged layers) :origin (origins layers)}
      (merged layers))))

(defn- init-text [detected]
  (let [p (or (first detected) :auto)]
    (str ";; cj user config. Merged over the built-in cj.edn; a project's .cj/cj.edn wins over this.\n"
         ";; Detected on PATH: " (if (seq detected) (str/join ", " (map name detected)) "none") "\n"
         ";; A tier is {:provider :claude|:codex|:auto, :model \"...\", :provider-options {...}}.\n"
         ";; Recipes ask for a tier; one that is not listed here falls back to :default.\n"
         "{:tiers {:default {:provider " p "}\n"
         "         ;; :fast {:provider " p " :model \"MODEL\"}\n"
         "         ;; :strong {:provider " p " :model \"MODEL\"}\n"
         "         }}\n")))

(defn init!
  "Write the user cj.edn when it does not exist, with a :default tier for the first
  provider on path. Options: :file (default the user file), :path (PATH string),
  :dry-run?. Throws :config-exists rather than overwrite."
  [{:keys [file path dry-run?] :or {path (path-env)}}]
  (let [file (io/file (or file (user-file)))
        detected (detect path)
        text (init-text detected)]
    (when (.exists file)
      (throw (ex-info (str file " exists; edit it instead") {:kind :config-exists :path (str file)})))
    (when-not dry-run?
      (io/make-parents file)
      (spit file text))
    {:path (str file) :detected detected :written? (not dry-run?) :dry-run? (boolean dry-run?) :text text}))

(defn doctor
  "cj doctor's :config for a working directory."
  [cwd]
  (let [files (layer-files cwd)
        exists? #(boolean (and % (.isFile (io/file %))))
        default (try (:provider (resolve-tier (load-config cwd) :default {} (path-env)))
                     (catch clojure.lang.ExceptionInfo e
                       (select-keys (assoc (ex-data e) :message (ex-message e)) [:kind :message :path :hint])))]
    (cond-> {:layers (into (sorted-map) (for [[layer f] files] [layer {:path (some-> f str) :exists? (exists? f)}]))
             :default-provider default}
      (not (exists? (user-file)))
      (assoc :hint "No user config. Run cj config init (--dry-run to preview) to choose providers and tiers."))))
