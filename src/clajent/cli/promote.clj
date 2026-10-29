(ns clajent.cli.promote
  "cj promote: copy a recipe one layer up. Project to user copies the recipe to
  the user recipes directory and each project.* namespace it needs (directly or
  through other project.* namespaces) from .cj/src/project/ to
  <config>/src/user/, renaming project.X to user.X in every copied file. User to
  built-in copies the recipe to recipes/ of the clajent checkout containing the
  working directory. Nothing is deleted, and nothing is written when any target
  already exists with different content."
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
     :next [(str "Add a test for " (:name entry) " in test/clajent/cli_test.clj")]}))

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
        files (mapv #(let [target (io/file (:to %))]
                       (assoc % :status (cond (not (.exists target)) :new
                                              (and (.isFile target) (= (:content %) (slurp target))) :same
                                              :else :exists)))
                    files)
        existing (filterv #(= :exists (:status %)) files)]
    (when (seq existing)
      (throw (ex-info "Promotion target already exists" {:kind :target-exists :paths (mapv :to existing)})))
    (cond-> {:recipe recipe-name
             :from (:layer entry)
             :to to
             :renames (:renames p)
             :files (mapv #(select-keys % [:from :to :status]) files)
             :unrewritten (vec (mapcat :unrewritten files))
             :remove (str "rm " (shell-quote (:path entry)))
             ::contents (into {} (map (juxt :to :content)) files)}
      (:next p) (assoc :next (:next p)))))

(defn promote!
  "Plan the promotion (see plan) and, unless dry-run?, write the :new files.
  Returns the plan with :dry-run? or :written. Throws :write-failed, with the
  :written paths, when a write fails partway."
  [cwd recipe-name {:keys [to dry-run?]}]
  (let [p (plan cwd recipe-name to)
        contents (::contents p)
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
