(ns clajent.cli.api
  "cj from a REPL. user-ns! prepares cj.user, the namespace cj eval and
  cj nrepl evaluate in. run-recipe, recipe-doc, skills and recipes do what
  cj run, cj doc and cj skills do and return the value instead of printing it.
  They find recipes and skills from the directory the process runs in
  (user.dir), as cj run does. cj nrepl refers them into cj.user."
  (:require [clajent.cli.recipes :as recipe]
            [clajent.cli.runs :as runs]
            [clajent.cli.skills :as discovery]
            [clajent.cli.src :as src]
            [clojure.java.io :as io]))

(def preamble
  "The require that gives cj.user its aliases."
  '(require '[clajent.git :as git] '[clajent.gh :as gh] '[clajent.core :as agent]
            '[clajent.run :as run] '[clajent.task :as task] '[clajent.work :as work]
            '[clajent.proc :as proc] '[clojure.string :as str] '[clojure.java.io :as io]))

(defn user-ns!
  "Create or refresh the cj.user namespace: clojure.core referred, the aliases
  git, gh, agent, run, task, work, proc, str and io, and cwd bound to the
  absolute path of dir. Returns the namespace."
  [dir]
  (let [the-ns (create-ns 'cj.user)]
    (binding [*ns* the-ns]
      (refer-clojure)
      (eval preamble)
      (intern the-ns 'cwd (.getAbsolutePath (io/file dir))))
    the-ns))

(defn- cwd [] (System/getProperty "user.dir"))

(defn listing
  "Entries as cj skills and cj run list them: :name, :description and :layer."
  [entries]
  (mapv #(select-keys % [:name :description :layer]) entries))

(defn find-entry!
  "The active entry of kind (:skills or :recipes) named entry-name visible from
  dir. Throws :kind :not-found, with the command that lists them as :hint, when
  there is none."
  [dir kind entry-name]
  (or (discovery/find-entry (discovery/discover dir kind) entry-name)
      (throw (ex-info (str "No " (if (= kind :skills) "skill" "recipe") " named " (pr-str entry-name))
                      {:kind :not-found :hint (if (= kind :skills) "cj skills" "cj run")}))))

(defn- arg-text
  "x as argument text: a string as is, a number or boolean through str, a
  keyword without its colon. Anything else is :invalid-input naming the
  argument k when there is one."
  [k x]
  (cond
    (string? x) x
    (keyword? x) (str (symbol x))
    (or (number? x) (boolean? x)) (str x)
    :else (throw (ex-info (str (if k (str "--" (name k)) "A recipe argument")
                               " must be a string, number, keyword or boolean"
                               (when k ", or a vector of them") ", got " (pr-str x))
                          (cond-> {:kind :invalid-input :hint "(run-recipe \"review-pr\" {:pr 42})"}
                            k (assoc :argument k))))))

(defn recipe-args
  "cj run argument strings for args. A map of argument name to value gives
  --name=VALUE per entry, one per element for a sequential value, and leaves
  out entries whose value is nil. :durable true gives the bare --durable flag
  that makes cj run durable, and :durable false nothing. A sequence is taken as
  the argument strings themselves. Values are strings, numbers, booleans or
  keywords (written without the colon); any other value, a set or map
  included, is :invalid-input."
  [args]
  (cond
    (map? args) (let [durable (:durable args)
                      args (cond-> args (boolean? durable) (dissoc :durable))]
                  (into (if (true? durable) ["--durable"] [])
                        (for [[k v] args :when (some? v) x (if (sequential? v) v [v])]
                          (str "--" (name k) "=" (arg-text k x)))))
    (or (nil? args) (sequential? args)) (mapv #(arg-text nil %) args)
    :else (throw (ex-info "Recipe arguments must be a map or a sequence of argument strings"
                          {:kind :invalid-input :args args :hint "(run-recipe \"review-pr\" {:pr 42})"}))))

(defn run-recipe
  "Run the recipe named recipe-name as cj run does from the REPL's directory
  and return its result. args is a map of argument name to value, such as
  {:pr 42 :tier :strong}, or a sequence of cj run's argument strings (see
  recipe-args). Lookup, argument checks and their errors, the tier and
  :user-settings go through the same code as cj run. A result with
  :status :failed is returned, not thrown. A recipe with :cj/durable true, or
  args with :durable true, runs as a durable run as cj run does (see
  clajent.cli.runs): its id is printed on *err*, and a failed durable run
  throws with its :run-id."
  ([recipe-name] (run-recipe recipe-name {}))
  ([recipe-name args]
   (let [dir (cwd)
         entry (find-entry! dir :recipes recipe-name)
         [durable? argv] (runs/durable-args entry (recipe-args args))]
     (src/add-to-classpath! (src/roots dir))
     (if durable?
       (runs/run-recipe! {:root (runs/default-root) :cwd dir :entry entry :args argv})
       (recipe/run-recipe entry argv)))))

(defn recipe-doc
  "cj doc's text for the recipe named recipe-name: layer, path, usage,
  docstring, arguments and examples. (println (recipe-doc NAME)) prints it."
  [recipe-name]
  (recipe/recipe-doc (find-entry! (cwd) :recipes recipe-name)))

(defn skills
  "The skills visible from the REPL's directory, as cj skills lists them, or
  the SKILL.md text of the one named skill-name."
  ([] (listing (discovery/discover (cwd) :skills)))
  ([skill-name] (discovery/doc-text (find-entry! (cwd) :skills skill-name))))

(defn recipes
  "The recipes visible from the REPL's directory, as cj run lists them."
  []
  (listing (discovery/discover (cwd) :recipes)))
