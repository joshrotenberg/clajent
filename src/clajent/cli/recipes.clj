(ns clajent.cli.recipes
  "Running and documenting cj recipes. A recipe's ns metadata may declare
  :cj/args (a vector of argument maps) and :cj/examples (command strings). With
  :cj/args, arguments are parsed and checked before the recipe is loaded and
  -main receives one keyword map; without it, -main receives the raw strings.
  :cj/tier names the model tier the recipe wants; such a recipe also accepts
  --tier, and -main receives :tier resolved from --tier, the config's
  :recipes NAME :tier, then :cj/tier. :cj/durable true makes every cj run of
  the recipe a durable run (see clajent.cli.runs). :cj/capabilities, a set of
  known-capabilities, grants what the recipe's turns may do (see
  clajent.cli.turn/capability-table): recipe-main checks it before loading the
  recipe and binds it as *granted* while the recipe loads and runs, so a turn
  that asks for more fails with :capability-denied (see check-granted!). A
  recipe that declares none is not checked. cj doc and cj doctor show it.

  A recipe may require a built-in recipe's namespace, cj.recipes.NAME, to reuse
  its functions: load-recipe! loads the built-ins it requires first."
  (:require [clajent.cli.config :as config]
            [clajent.cli.receipts :as receipts]
            [clajent.cli.skills :as skills]
            [clajent.cli.src :as src]
            [clojure.java.io :as io]
            [clojure.string :as str]))

(def types #{:string :int :number :keyword :boolean})

(defn- invalid! [message data]
  (throw (ex-info message (merge {:kind :invalid-input} data))))

(defn check-spec!
  "Throw :invalid-recipe unless specs is a vector of argument maps with a keyword
  :name and a known :type, and :rest appears only on the last positional."
  [specs path]
  (when-not (and (vector? specs)
                 (every? #(and (map? %) (keyword? (:name %)) (types (:type % :string))) specs))
    (throw (ex-info ":cj/args must be a vector of maps with a keyword :name and :type in :string :int :number :keyword :boolean"
                    {:kind :invalid-recipe :path path})))
  (let [positionals (filter :positional specs)]
    (when (some :rest (butlast positionals))
      (throw (ex-info ":rest is allowed only on the last positional argument"
                      {:kind :invalid-recipe :path path}))))
  specs)

(defn- flag [spec] (str "--" (name (:name spec))))

(defn- label
  "How an argument is named in messages: NAME for positionals, --name otherwise."
  [spec]
  (if (:positional spec)
    (cond-> (str/upper-case (name (:name spec))) (:rest spec) (str "..."))
    (flag spec)))

(defn- coerce [spec value]
  (case (:type spec :string)
    :string value
    :int (or (parse-long value)
             (invalid! (str (label spec) " must be an integer, got " (pr-str value))
                       {:argument (:name spec) :value value}))
    :number (let [n (when (re-matches #"[+-]?(\d+\.?\d*|\.\d+)([eE][+-]?\d+)?" value) (parse-double value))
                  n (when (and n (Double/isFinite n)) n)]
              (or n (invalid! (str (label spec) " must be a number, got " (pr-str value))
                              {:argument (:name spec) :value value})))
    :keyword (if (str/blank? value)
               (invalid! (str (label spec) " must not be blank") {:argument (:name spec)})
               (keyword (str/replace value #"^:" "")))
    :boolean (case value
               "true" true
               "false" false
               (invalid! (str (label spec) " must be true or false, got " (pr-str value))
                         {:argument (:name spec) :value value}))))

(defn parse-args
  "Parse argument strings against :cj/args specs into a keyword map. Positional
  arguments fill in spec order; any argument may also be given as --name VALUE or
  --name=VALUE. :boolean arguments are flags. A last positional with :rest true
  collects every remaining positional (and each --name VALUE) into a vector; a
  non-positional argument with :rest true may be repeated and collects each
  --name VALUE into a vector. Defaults are applied after parsing. Giving any other argument twice is an
  error. Errors are :invalid-input naming the argument."
  [specs args]
  (let [by-flag (into {} (map (juxt flag identity)) specs)
        once (fn [opts spec]
               (when (and (not (:rest spec)) (contains? opts (:name spec)))
                 (invalid! (str (label spec) " given more than once") {:argument (:name spec)}))
               opts)
        put (fn [opts spec value]
              (if (:rest spec)
                (update opts (:name spec) (fnil conj []) value)
                (assoc opts (:name spec) value)))]
    (loop [[a & more] args positionals (filter :positional specs) opts {}]
      (cond
        (nil? a)
        (let [opts (reduce (fn [m {n :name :as s}]
                             (if (and (not (contains? m n)) (contains? s :default))
                               (assoc m n (:default s)) m))
                           opts specs)]
          (doseq [s specs :when (and (:required s) (not (contains? opts (:name s))))]
            (invalid! (str "Missing required argument " (label s))
                      {:argument (:name s)}))
          opts)

        (str/starts-with? a "--")
        (let [[f inline] (str/split a #"=" 2)
              spec (or (by-flag f) (invalid! (str "Unknown option " f) {:argument f}))
              opts (once opts spec)]
          (cond
            (and (= :boolean (:type spec)) (nil? inline))
            (recur more positionals (assoc opts (:name spec) true))
            inline
            (recur more positionals (put opts spec (coerce spec inline)))
            (nil? (first more))
            (invalid! (str f " needs a value") {:argument (:name spec)})
            :else
            (recur (rest more) positionals (put opts spec (coerce spec (first more))))))

        :else
        (let [[spec & rest-positionals] (drop-while #(and (not (:rest %)) (contains? opts (:name %))) positionals)]
          (when-not spec
            (invalid! (str "Unexpected argument " (pr-str a)) {:argument a}))
          (recur more (if (:rest spec) positionals rest-positionals) (put opts spec (coerce spec a))))))))

(def known-capabilities
  "What a recipe's :cj/capabilities may hold: every capability its turns use."
  #{:read :web :edit})

(def ^:dynamic *granted*
  "The :cj/capabilities of the recipe recipe-main runs, while it loads and
  runs; nil outside cj run and for a recipe that declares none, whose turns
  are not checked."
  nil)

(def built-in-prefix "The namespace prefix of built-in recipes." "cj.recipes.")

(defn built-in-file
  "The file of built-in recipe namespace cj.recipes.NAME, recipes/NAME.clj in
  the clajent installation, or nil."
  [ns-sym]
  (let [n (str ns-sym)]
    (when (str/starts-with? n built-in-prefix)
      (let [f (some-> (skills/source-root) (io/file "recipes" (str (subs n (count built-in-prefix)) ".clj")))]
        (when (and f (.isFile ^java.io.File f)) f)))))

(defn load-built-ins!
  "Load each built-in recipe namespace that the ns form requires and that is
  not loaded yet, after the built-ins it requires in turn. Built-in recipes are
  not on the classpath, so this is what lets (:require [cj.recipes.review-pr
  :as review-pr]) in another recipe resolve. A cj.recipes.* name with no
  built-in file is left for require to report."
  ([form] (load-built-ins! form (atom #{})))
  ([form seen]
   (doseq [lib (sort (src/ns-requires form))
           :let [f (built-in-file lib)]
           :when (and f (not (find-ns lib)) (not (@seen lib)))]
     (swap! seen conj lib)
     (load-built-ins! (skills/ns-form f) seen)
     (load-file (.getPath ^java.io.File f)))))

(defn load-recipe!
  "Load the recipe file at path after the built-in recipes it requires (see
  load-built-ins!). Those load without a grant (*granted* nil): a built-in
  loads once, for whichever recipe needs it first."
  [path]
  (binding [*granted* nil] (load-built-ins! (skills/ns-form (io/file path))))
  (load-file (str path)))

(defn- recipe-ns [entry]
  (let [form (skills/ns-form (io/file (:path entry)))]
    (when-not form
      (throw (ex-info "A recipe must start with an ns form" {:kind :invalid-recipe :path (:path entry)})))
    form))

(def tier-spec {:name :tier :type :keyword :doc "Model tier from cj.edn (cj config)"})

(defn arg-specs
  "A recipe's argument specs from its ns attributes: :cj/args, plus --tier when it
  declares :cj/tier. nil when it declares neither."
  [attrs path]
  (let [specs (some-> (:cj/args attrs) (check-spec! path))]
    (if (and (:cj/tier attrs) (not-any? #(= :tier (:name %)) specs))
      (conj (vec specs) tier-spec)
      specs)))

(defn durable?
  "Whether a recipe entry declares :cj/durable true in its ns metadata."
  [entry]
  (true? (:cj/durable (skills/ns-attrs (recipe-ns entry)))))

(defn declared
  "The :cj/capabilities of ns attributes as read, unevaluated, from a recipe at
  path, or nil when they have none; throws :invalid-recipe unless it is a set
  of known-capabilities, so a form such as (set [:read]) is refused."
  [attrs path]
  (when (contains? attrs :cj/capabilities)
    (let [caps (:cj/capabilities attrs)]
      (when-not (and (set? caps) (every? known-capabilities caps))
        (throw (ex-info (str ":cj/capabilities must be a set of " (str/join " " (sort known-capabilities))
                             ", not " (pr-str caps))
                        {:kind :invalid-recipe :path (str path) :capabilities caps})))
      caps)))

(defn check-granted!
  "caps, the capabilities of a turn about to be built or run, when *granted*
  is nil or holds every one of them; else throws :capability-denied."
  [caps]
  (when (and *granted* (not (every? *granted* caps)))
    (throw (ex-info (str "A turn with capabilities " (pr-str caps) " is not granted by the recipe's :cj/capabilities "
                         (pr-str *granted*))
                    {:kind :capability-denied :requested caps :granted *granted*})))
  caps)

(defn recipe-main
  "Check a recipe entry's argument strings and :cj/capabilities as run-recipe
  does, before loading anything, and return a function of no arguments that
  loads the recipe and calls its -main with its :cj/capabilities as
  *granted*."
  [entry args]
  (let [form (recipe-ns entry)
        attrs (skills/ns-attrs form)
        granted (declared attrs (:path entry))
        specs (arg-specs attrs (:path entry))
        opts (when specs
               (try (parse-args specs args)
                    (catch clojure.lang.ExceptionInfo e
                      (throw (ex-info (ex-message e) (assoc (ex-data e) :hint (str "cj doc " (:name entry))))))))
        opts (if (:cj/tier attrs)
               (let [cfg (config/load-config (System/getProperty "user.dir"))
                     ;; Only a --tier on the command line is explicit; a default from
                     ;; the recipe's own :tier spec must not outrank config.
                     given? (some #(or (= "--tier" %) (str/starts-with? % "--tier=")) args)
                     explicit (when given? (config/check-tier-name! cfg (:tier opts)))]
                 (assoc opts :tier (config/recipe-tier cfg (:name entry) explicit (:cj/tier attrs))))
               opts)]
    (fn []
      (binding [*granted* granted]
        (load-recipe! (:path entry))
        (if-let [main (ns-resolve (the-ns (second form)) '-main)]
          (receipts/with-recipe (:name entry) #(if specs (main opts) (apply main args)))
          (throw (ex-info "The recipe defines no -main" {:kind :invalid-recipe :path (:path entry)})))))))

(defn run-recipe
  "Run a recipe entry with argument strings. With :cj/args or :cj/tier, parse them
  first, then load the file and call (-main opts); otherwise load it and call
  (apply -main args). With :cj/tier, opts :tier is config/recipe-tier's result."
  [entry args]
  ((recipe-main entry args)))

(defn- table [rows]
  (let [widths (apply map (fn [& cells] (apply max (map count cells))) rows)]
    (map (fn [row]
           (str/trimr (str/join "  " (map #(str %2 (apply str (repeat (- %1 (count %2)) " "))) widths row))))
         rows)))

(defn- arg-label [spec]
  (cond-> (label spec)
    (not (or (:positional spec) (= :boolean (:type spec))))
    (str " " (str/upper-case (name (:type spec :string))))))

(defn- usage-line [entry specs]
  (str/join " " (concat ["cj run" (:name entry)]
                        (for [s specs]
                          (if (and (:positional s) (:required s)) (arg-label s) (str "[" (arg-label s) "]"))))))

(defn recipe-doc
  "Text documentation for a recipe: name, layer and path, usage, docstring,
  argument table and examples. Reads the file without evaluating it."
  [entry]
  (let [form (recipe-ns entry)
        attrs (skills/ns-attrs form)
        specs (arg-specs attrs (:path entry))
        examples (:cj/examples attrs)]
    (str/join "\n\n"
              (remove str/blank?
                      [(str (:name entry) " (" (name (:layer entry)) ": " (:path entry) ")")
                       (if specs (str "Usage: " (usage-line entry specs)) (str "Usage: cj run " (:name entry) " [ARGS...]"))
                       (when-let [t (:cj/tier attrs)]
                         (str "Tier: " t " (--tier or :recipes " (:name entry) " :tier in cj.edn overrides it)"))
                       (when-let [caps (declared attrs (:path entry))]
                         (str "Capabilities: " (pr-str caps)
                              " (cj doc clajent.cli.turn/capability-table says what each grants)"))
                       (when (true? (:cj/durable attrs))
                         "Durable: every run is journaled; cj runs lists runs and cj resume ID continues one")
                       (some-> (skills/ns-doc form) skills/dedent)
                       (when (seq specs)
                         (str "Arguments:\n"
                              (str/join "\n" (map #(str "  " %)
                                                  (table (for [s specs]
                                                           [(arg-label s)
                                                            (name (:type s :string))
                                                            (cond (:required s) "required"
                                                                  (contains? s :default) (str "default " (pr-str (:default s)))
                                                                  :else "")
                                                            (or (:doc s) "")]))))))
                       (when (seq examples)
                         (str "Examples:\n" (str/join "\n" (map #(str "  " %) examples))))]))))
