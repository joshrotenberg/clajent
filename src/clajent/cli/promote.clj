(ns clajent.cli.promote
  "cj promote: copy a recipe one layer up. Project to user copies the recipe to
  the user recipes directory and each project.* namespace it needs (directly or
  through other project.* namespaces) from .cj/src/project/ to
  <config>/src/user/, renaming project.X to user.X in every copied file. User to
  built-in copies the recipe to recipes/ of the clajent checkout containing the
  working directory. Nothing is deleted, and nothing is written when any target
  already exists with different content.

  cj copy goes the other way: it copies a built-in or user recipe into the
  project's .cj/recipes/ or the user recipes directory, under its own name (so
  the copy shadows the original) or a new one, renaming its ns to
  cj.project.NAME or cj.user.NAME."
  (:require [clajent.cli.skills :as skills]
            [clajent.cli.src :as src]
            [clojure.java.io :as io]
            [clojure.string :as str]))

(def ^:private next-layer {:project :user :user :built-in})

(def ^:private source-extensions ["clj" "cljc" "bb"])

;; Characters that may continue a symbol. A ' before a symbol is the quote
;; reader macro (also in #'), so only the lookahead treats ' as part of one.
(def ^:private constituent "A-Za-z0-9_.*+!?<>=\\$&%:#\\-")

(defn- ns-pattern
  "Matches the namespace symbol `ns-name` as a whole symbol or as the namespace
  part of a qualified symbol."
  [ns-name]
  (re-pattern (str "(?<![" constituent "/])" (java.util.regex.Pattern/quote (str ns-name))
                   "(?![" constituent "'])")))

(defn- layer-pattern
  "Matches a namespace under the given layer prefix, such as project.text, but
  not a file name such as project.clj."
  [layer]
  (re-pattern (str "(?<![" constituent "/])" layer "\\.(?!(?:clj[cs]?|edn|bb)(?![" constituent "]))[A-Za-z0-9_\\-]")))

;; A run-time load whose argument is not a literal quoted symbol, string,
;; vector or keyword, or whose arguments start on a later line.
(def ^:private dynamic-load
  #"\((?:require|requiring-resolve|resolve|ns-resolve|load|load-file|load-string)(?:\s*$|\s+(?!['\"\[:]))")

(defn- ns-source
  "The file under root for a namespace symbol, or nil."
  [^java.io.File root ns-sym]
  (let [base (-> (str ns-sym) (str/replace "-" "_") (str/replace "." "/"))]
    (some #(let [f (io/file root (str base "." %))] (when (.isFile f) f)) source-extensions)))

(defn- layer-requires [form prefix]
  (->> (some-> form src/ns-requires) (filter #(str/starts-with? (str %) (str prefix "."))) sort vec))

(defn- rename [ns-sym] (symbol (str "user." (subs (str ns-sym) (count "project.")))))

(defn- project-namespaces
  "The project.* namespaces the recipe file needs, transitively, as
  {ns-sym file}. Throws when one has no source under root."
  [^java.io.File recipe ^java.io.File root]
  (loop [todo (layer-requires (skills/ns-form recipe) "project") found (sorted-map)]
    (if-let [[ns-sym & more] (seq todo)]
      (if (contains? found ns-sym)
        (recur more found)
        (let [f (or (ns-source root ns-sym)
                    (throw (ex-info (str "No source for " ns-sym " under " root)
                                    {:kind :missing-source :namespace ns-sym :root (str root)})))]
          (recur (concat more (layer-requires (skills/ns-form f) "project")) (assoc found ns-sym f))))
      found)))

(defn rewrite
  "Rename each namespace in renames ({old-sym new-sym}) wherever it appears in
  text as a whole symbol, a qualified symbol's namespace, or a whole string."
  [text renames]
  (reduce (fn [t [from to]] (str/replace t (ns-pattern from) (str/re-quote-replacement (str to))))
          text renames))

(defn- ns-form-of-text [text]
  (try
    (let [form (binding [*read-eval* false]
                 (read {:eof nil :read-cond :allow} (java.io.PushbackReader. (java.io.StringReader. text))))]
      (when (and (seq? form) (= 'ns (first form))) form))
    (catch Exception _ nil)))

(defn unrewritten
  "What promotion could not rewrite in text, for the layer prefixes in layers
  (default [\"project\"]): layer namespaces its ns form still requires (a
  prefix list such as [project a b]), each line that still names one
  (:names-project, :names-user), and each line that loads code at run time
  with a computed name (require, requiring-resolve and the like), which may
  name one in a way that cannot be read statically. Names in comments and
  strings are reported too."
  ([path text] (unrewritten path text ["project"]))
  ([path text layers]
   (let [form (ns-form-of-text text)
         still (vec (mapcat #(layer-requires form %) layers))]
     (vec (concat
           (when (seq still) [{:path path :reason :ns-requires :requires still}])
           (for [[i line] (map-indexed vector (str/split-lines text))
                 :let [reason (or (some #(when (re-find (layer-pattern %) line) (keyword (str "names-" %))) layers)
                                  (when (re-find dynamic-load line) :dynamic-load))]
                 :when reason]
             {:path path :line (inc i) :reason reason :text (str/trim line)}))))))

(defn checkout-root
  "The nearest directory at or above cwd that is a clajent checkout (holds
  .git, recipes/ and src/clajent/cli.clj), or nil."
  [cwd]
  (loop [^java.io.File dir (.getCanonicalFile (io/file cwd))]
    (when dir
      (if (and (.exists (io/file dir ".git"))
               (.isDirectory (io/file dir "recipes"))
               (.isFile (io/file dir "src" "clajent" "cli.clj")))
        dir
        (recur (.getParentFile dir))))))

(defn- shell-quote [s]
  (if (re-matches #"[A-Za-z0-9_./=:@+-]+" s) s (str "'" (str/replace s "'" "'\\''") "'")))

(defn- source-entry
  "The recipe entry to promote and the layer it goes to."
  [cwd recipe-name to]
  (let [entries (filter #(= recipe-name (:name %)) (skills/discover-all cwd :recipes))
        _ (when (empty? entries)
            (throw (ex-info (str "No recipe named " (pr-str recipe-name)) {:kind :not-found :hint "cj run --all"})))
        from (if to
               (or (some (fn [[k v]] (when (= v to) k)) next-layer)
                   (throw (ex-info (str "Cannot promote to " (name to)) {:kind :invalid-input :supported [:user :built-in]})))
               (:layer (some #(when (:active? %) %) entries)))
        to (or to (next-layer from)
               (throw (ex-info (str recipe-name " is already built-in") {:kind :invalid-input})))]
    [(or (some #(when (= from (:layer %)) %) entries)
         (throw (ex-info (str "No " (name from) " recipe named " (pr-str recipe-name))
                         {:kind :not-found :layer from :hint "cj run --all"})))
     to]))

(defn- to-user [cwd entry]
  (let [recipe (io/file (:path entry))
        project-root (io/file cwd ".cj" "src")
        user-root (io/file (skills/config-dir) "src")
        namespaces (project-namespaces recipe project-root)
        renames (into (sorted-map) (map (juxt key (comp rename key))) namespaces)
        file-plan (fn [^java.io.File from ^java.io.File to]
                    (let [text (rewrite (slurp from) renames)]
                      {:from (.getCanonicalPath from) :to (.getPath to) :content text
                       :unrewritten (unrewritten (.getPath to) text)}))]
    {:renames renames
     :files (into [(file-plan recipe (io/file (skills/config-dir) "recipes" (.getName recipe)))]
                  (for [[ns-sym ^java.io.File f] namespaces
                        :let [rel (str (.relativize (.toPath (.getCanonicalFile project-root))
                                                    (.toPath (.getCanonicalFile f))))
                              ext (subs rel (inc (str/last-index-of rel ".")))
                              base (-> (str (renames ns-sym)) (str/replace "-" "_") (str/replace "." "/"))]]
                    (file-plan f (io/file user-root (str base "." ext)))))}))

(defn- to-built-in [cwd entry]
  (let [root (or (checkout-root cwd)
                 (throw (ex-info "Promoting to built-in needs a clajent checkout at or above the working directory"
                                 {:kind :not-a-checkout :cwd cwd})))
        recipe (io/file (:path entry))
        to (io/file root "recipes" (.getName recipe))
        layer-libs (into (layer-requires (skills/ns-form recipe) "user")
                         (layer-requires (skills/ns-form recipe) "project"))]
    (when (seq layer-libs)
      (throw (ex-info "A built-in recipe cannot require user.* or project.* code; move it into the recipe or clajent first"
                      {:kind :requires-layer-code :path (:path entry) :requires layer-libs})))
    {:renames {}
     :files [{:from (.getCanonicalPath recipe) :to (.getPath to)
              :content (slurp recipe) :unrewritten (unrewritten (.getPath to) (slurp recipe) ["project" "user"])}]
     :next [(str "Add a test for " (:name entry) " in test/clajent/cli_" (str/replace (:name entry) "-" "_") "_test.clj")]}))

(defn- with-status
  "files with :status :new, or :same when the target already holds the planned
  content. Throws :target-exists with message when a target holds anything else
  or is not a file."
  [files message]
  (let [files (mapv #(let [target (io/file (:to %))]
                       (assoc % :status (cond (not (.exists target)) :new
                                              (and (.isFile target) (= (:content %) (slurp target))) :same
                                              :else :exists)))
                    files)
        existing (filterv #(= :exists (:status %)) files)]
    (when (seq existing)
      (throw (ex-info message {:kind :target-exists :paths (mapv :to existing)})))
    files))

(defn plan
  "The promotion of recipe-name visible from cwd, without writing anything.
  to is :user or :built-in; nil means one layer above where the recipe is
  active. Returns {:recipe :from :to :renames :files :unrewritten :remove
  :next}; each file is {:from :to :status} where :status is :new or :same
  (the target already holds the planned content). Throws :target-exists when a
  target holds anything else or is not a file."
  [cwd recipe-name to]
  (let [[entry to] (source-entry cwd recipe-name to)
        {:keys [files] :as p} (if (= :user to) (to-user cwd entry) (to-built-in cwd entry))
        files (with-status files "Promotion target already exists")]
    (cond-> {:recipe recipe-name
             :from (:layer entry)
             :to to
             :renames (:renames p)
             :files (mapv #(select-keys % [:from :to :status]) files)
             :unrewritten (vec (mapcat :unrewritten files))
             :remove (str "rm " (shell-quote (:path entry)))
             ::contents (into {} (map (juxt :to :content)) files)}
      (:next p) (assoc :next (:next p)))))

(defn- write-plan!
  "Write the :new files of a plan holding ::contents, unless dry-run?. Returns
  the plan with :dry-run? or :written. Throws :write-failed, with the :written
  paths, when a write fails partway."
  [p dry-run?]
  (let [contents (::contents p)
        p (dissoc p ::contents)]
    (if dry-run?
      (assoc p :dry-run? true)
      (let [new-files (filterv #(= :new (:status %)) (:files p))]
        (assoc p :written
               (reduce (fn [written {:keys [to]}]
                         (try
                           (io/make-parents to)
                           (spit to (contents to))
                           (conj written to)
                           (catch java.io.IOException e
                             (throw (ex-info (str "Could not write " to ": " (ex-message e))
                                             {:kind :write-failed :path to :written written} e)))))
                       [] new-files))))))

(defn promote!
  "Plan the promotion (see plan) and, unless dry-run?, write the :new files.
  Returns the plan with :dry-run? or :written. Throws :write-failed, with the
  :written paths, when a write fails partway."
  [cwd recipe-name {:keys [to dry-run?]}]
  (write-plan! (plan cwd recipe-name to) dry-run?))

(defn parse-args
  "[NAME & options] to [name {:to :dry-run?}]."
  [args]
  (loop [args args recipe-name nil opts {}]
    (if-let [[a & more] (seq args)]
      (case a
        "--dry-run" (recur more recipe-name (assoc opts :dry-run? true))
        "--to" (let [v (first more)]
                 (when-not (#{"user" "built-in"} v)
                   (throw (ex-info "--to needs user or built-in" {:kind :invalid-input})))
                 (recur (rest more) recipe-name (assoc opts :to (keyword v))))
        (if (or recipe-name (str/starts-with? a "-"))
          (throw (ex-info (str "Unknown promote argument: " a)
                          {:kind :invalid-input :hint "cj promote NAME [--to user|built-in] [--dry-run]"}))
          (recur more a opts)))
      (if recipe-name
        [recipe-name opts]
        (throw (ex-info "cj promote needs a recipe name"
                        {:kind :invalid-input :hint "cj promote NAME [--to user|built-in] [--dry-run]"}))))))

;; cj copy

(def ^:private layer-order [:built-in :user :project])

(defn- below? [a b] (< (.indexOf ^java.util.List layer-order a) (.indexOf ^java.util.List layer-order b)))

(def copy-prefixes
  "The ns prefix cj copy gives a recipe in each target layer."
  {:project "cj.project." :user "cj.user."})

(defn- recipe-dir [cwd to]
  (case to
    :project (io/file cwd ".cj" "recipes")
    :user (io/file (skills/config-dir) "recipes")))

(defn- rename-ns
  "text with the recipe's ns symbol from renamed to to. A dotted name is
  renamed wherever it appears, as promote renames namespaces; a single-segment
  name only in the ns form, after any metadata, since it may also be a word in
  the docstring. Throws :rename-failed when the result's ns form does not name
  to."
  [text from to]
  (let [renamed (if (str/includes? (str from) ".")
                  (rewrite text {from to})
                  (str/replace-first text (re-pattern (str "(\\(ns\\s+(?:\\^(?:\\{[^{}]*\\}|[^\\s()\\[\\]{}\"]+)\\s+)*)"
                                                           (java.util.regex.Pattern/quote (str from)) "(?![" constituent "])"))
                                     (str "$1" (str/re-quote-replacement (str to)))))]
    (when-not (= to (second (skills/ns-form (java.io.StringReader. renamed))))
      (throw (ex-info (str "Could not rename the ns form from " from " to " to "; copy the file and rename it by hand")
                      {:kind :rename-failed :from from :to to})))
    renamed))

(defn copy-plan
  "The copy of recipe-name into layer to (:project or :user) as new-name
  (default recipe-name), without writing anything. The source is the highest
  layer below to that has the recipe. Returns {:recipe :as :from :to :renames
  :files :unrewritten}, plus :shadows when the copy hides a recipe of the same
  name in a lower layer, :shadowed-by when one in a higher layer hides the copy,
  and a :note saying so and naming recipes that require the original's
  cj.recipes.* namespace and keep using it. Throws :target-exists when the target holds
  anything else."
  [cwd recipe-name to new-name]
  (let [new-name (or new-name recipe-name)
        _ (when-not (re-matches #"[A-Za-z0-9][A-Za-z0-9_-]*" new-name)
            (throw (ex-info (str "--as must be a recipe name (letters, digits, - and _), got " (pr-str new-name))
                            {:kind :invalid-input :argument :as})))
        entries (skills/discover-all cwd :recipes)
        entry (or (last (filter #(and (= recipe-name (:name %)) (below? (:layer %) to)) entries))
                  (throw (ex-info (str "No built-in" (when (= :project to) " or user") " recipe named " (pr-str recipe-name))
                                  {:kind :not-found :to to :hint "cj run --all"})))
        recipe (io/file (:path entry))
        from-ns (second (skills/ns-form recipe))
        _ (when-not from-ns
            (throw (ex-info "A recipe must start with an ns form" {:kind :invalid-recipe :path (:path entry)})))
        to-ns (symbol (str (copy-prefixes to) new-name))
        target (io/file (recipe-dir cwd to) (str new-name ".clj"))
        text (rename-ns (slurp recipe) from-ns to-ns)
        layers (if (= :user (:layer entry)) ["user"] [])
        [file] (with-status [{:from (.getCanonicalPath recipe) :to (.getPath target) :content text}]
                 "Copy target already exists")
        same-name (filter #(= new-name (:name %)) entries)
        shadows (vec (for [e same-name :when (below? (:layer e) to)] (select-keys e [:layer :path])))
        shadowed-by (vec (for [e same-name :when (below? to (:layer e))] (select-keys e [:layer :path])))
        required-by (when (and (seq shadows) (str/starts-with? (str from-ns) "cj.recipes."))
                      (vec (sort (for [e entries
                                       :when (and (not= (:path e) (:path entry))
                                                  (contains? (src/ns-requires (skills/ns-form (io/file (:path e)))) from-ns))]
                                   (:name e)))))
        layer-names #(str/join " and " (map (comp name :layer) %))
        notes (cond-> []
                (seq shadowed-by)
                (conj (str "The " (layer-names shadowed-by) " recipe " new-name " shadows the copy, so cj run "
                           new-name " does not run it (see cj run --all)"))
                (and (seq shadows) (empty? shadowed-by))
                (conj (str "cj run " new-name " now runs the copy; it shadows the "
                           (layer-names shadows) " recipe (see cj run --all)"))
                (seq required-by)
                (conj (str (str/join ", " required-by) " require " from-ns
                           " and keep using the built-in, not the copy")))]
    (cond-> {:recipe recipe-name
             :as new-name
             :from (:layer entry)
             :to to
             :renames {from-ns to-ns}
             :files [(select-keys file [:from :to :status])]
             :unrewritten (unrewritten (.getPath target) text layers)
             ::contents {(:to file) text}}
      (seq shadows) (assoc :shadows shadows)
      (seq shadowed-by) (assoc :shadowed-by shadowed-by)
      (seq notes) (assoc :note (str/join "; " notes)))))

(defn copy!
  "Plan the copy (see copy-plan) and, unless dry-run?, write it. Returns the
  plan with :dry-run? or :written."
  [cwd recipe-name {:keys [to as dry-run?]}]
  (write-plan! (copy-plan cwd recipe-name (or to :project) as) dry-run?))

(def ^:private copy-usage "cj copy NAME [--to project|user] [--as NEW] [--dry-run]")

(defn parse-copy-args
  "[NAME & options] to [name {:to :as :dry-run?}]."
  [args]
  (loop [args args recipe-name nil opts {}]
    (if-let [[a & more] (seq args)]
      (case a
        "--dry-run" (recur more recipe-name (assoc opts :dry-run? true))
        "--to" (let [v (first more)]
                 (when-not (#{"project" "user"} v)
                   (throw (ex-info "--to needs project or user" {:kind :invalid-input :hint copy-usage})))
                 (recur (rest more) recipe-name (assoc opts :to (keyword v))))
        "--as" (let [v (first more)]
                 (when (or (nil? v) (str/starts-with? v "-"))
                   (throw (ex-info "--as needs a recipe name" {:kind :invalid-input :hint copy-usage})))
                 (recur (rest more) recipe-name (assoc opts :as v)))
        (if (or recipe-name (str/starts-with? a "-"))
          (throw (ex-info (str "Unknown copy argument: " a) {:kind :invalid-input :hint copy-usage}))
          (recur more a opts)))
      (if recipe-name
        [recipe-name opts]
        (throw (ex-info "cj copy needs a recipe name" {:kind :invalid-input :hint copy-usage}))))))
