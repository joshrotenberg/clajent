(ns clajent.cli
  "The cj command. Listings and results print as EDN; skills print as their
  SKILL.md text and cj doc prints text."
  (:require [clajent.cli.config :as config]
            [clajent.cli.doc :as doc]
            [clajent.cli.hook :as hook]
            [clajent.cli.init :as init]
            [clajent.cli.promote :as promote]
            [clajent.cli.recall :as recall]
            [clajent.cli.recipes :as recipes]
            [clajent.cli.skills :as skills]
            [clajent.cli.src :as src]
            [clojure.java.io :as io]
            [clojure.pprint :as pprint]
            [clojure.string :as str]))

(def usage
  "cj: Clojure agent toolkit

Usage:
  cj skills [--all] [NAME]  list skills, or print one skill's SKILL.md
  cj run [--all]            list recipes
  cj run NAME [ARGS...]     run a recipe; --help prints its docs
  cj promote NAME [--to user|built-in] [--dry-run]
                            copy a recipe one layer up; prints the plan as EDN
  cj copy NAME [--to project|user] [--as NEW] [--dry-run]
                            copy a built-in or user recipe into .cj/recipes (or
                            ~/.config/cj/recipes) to edit; prints the plan as EDN
  cj doc NAME               document a recipe, a namespace, or ns/var
  cj eval 'FORM...'         evaluate Clojure with clajent namespaces aliased
  cj recall list|show|transcript|search|current [ARGS...]
                            past Claude and Codex sessions for this project (--all
                            for every project); `cj recall --help` lists the forms
  cj config [--origin]      print the merged cj.edn config; --origin adds each value's layer
  cj config init [--dry-run]  write ~/.config/cj/cj.edn with tiers for the CLIs found
  cj doctor                 check tools on PATH, provider sign-in, plugin state and config
  cj hook [--turn NAME]     handle one Claude Code or Codex hook event (JSON on stdin)
  cj init [--dry-run] [--host claude|codex] [--dir DIR] [--stop-timeout-s N]

Each layer holds skills/NAME/SKILL.md and recipes/NAME.clj: the clajent
installation (built-in), ~/.config/cj (user) and .cj (project). Project beats
user beats built-in for the same name, for skills and recipes separately;
--all lists every layer's entries with their paths, shadowed ones included.
Each layer may also hold cj.edn; they merge built-in, user, then project.
Recipes ask for a model tier from its :tiers; --tier overrides it.
run, eval and doc add ~/.config/cj/src (user.* namespaces) and .cj/src
(project.* namespaces) to the classpath when they exist.
Agents: start with `cj skills cj`.")

(defn- cwd [] (System/getProperty "user.dir"))

(defn- out! [value] (when (some? value) (pprint/pprint value)))

(defn- report! [message data]
  (binding [*out* *err*] (println "cj:" message) (when (seq data) (pprint/pprint data))))

(defn- exit!
  "End the process: flush, stop agent threads, and exit with status when it is nonzero."
  [status]
  (flush)
  (shutdown-agents)
  (when (pos? status) (System/exit status)))

(def ^:private failed-statuses #{:failed :cancelled :timed-out})

(defn result-status
  "Exit status for a recipe result: 1 when a map result has :status in
  #{:failed :cancelled :timed-out} or :ok? false, 0 otherwise."
  [result]
  (if (and (map? result)
           (or (failed-statuses (:status result)) (false? (:ok? result))))
    1
    0))

(defn- recipe-result! [result]
  (out! result)
  (let [status (result-status result)]
    (when (pos? status)
      (report! (if (failed-statuses (:status result))
                 (str "recipe reported :status " (:status result))
                 "recipe reported :ok? false")
               nil))
    status))

(defn- value! [flag more]
  (or (first more) (throw (ex-info (str flag " needs a value") {:kind :invalid-input}))))

(defn parse-init-args [args]
  (loop [args args opts {}]
    (if-let [[a & more] (seq args)]
      (case a
        "--dry-run" (recur more (assoc opts :dry-run? true))
        "--host" (let [h (keyword (value! a more))]
                   (when-not (init/host-fns h)
                     (throw (ex-info (str "Unknown host: " (name h)) {:kind :invalid-input :supported [:claude :codex]})))
                   (recur (rest more) (update opts :hosts (fnil conj #{}) h)))
        "--dir" (recur (rest more) (assoc opts :dir (value! a more)))
        "--stop-timeout-s" (let [n (parse-long (value! a more))]
                             (when-not (and n (pos? n))
                               (throw (ex-info "--stop-timeout-s needs a positive integer" {:kind :invalid-input})))
                             (recur (rest more) (assoc opts :stop-timeout-s n)))
        (throw (ex-info (str "Unknown init option: " a) {:kind :invalid-input})))
      opts)))

(defn- warn-config!
  "Print config problems (see config/fallback-problems) to stderr, leaving the
  EDN on stdout unchanged; returns report."
  [cwd report]
  (doseq [p (config/fallback-problems (config/load-config cwd))]
    (binding [*out* *err*] (println "cj: config:" p)))
  report)

(defn config-command [cwd args]
  (case (vec args)
    [] (warn-config! cwd (config/report cwd false))
    ["--origin"] (warn-config! cwd (config/report cwd true))
    (if (and (= "init" (first args))
             (every? #{"--dry-run" "--no-house-rules"} (rest args)))
      (config/init! {:dry-run? (boolean (some #{"--dry-run"} args))
                     :no-house-rules? (boolean (some #{"--no-house-rules"} args))})
      (throw (ex-info (str "Unknown config arguments: " (str/join " " args))
                      {:kind :invalid-input
                       :hint "cj config [--origin] | cj config init [--dry-run] [--no-house-rules]"})))))

(def eval-preamble
  '(require '[clajent.git :as git] '[clajent.gh :as gh] '[clajent.core :as agent]
            '[clajent.run :as run] '[clajent.task :as task] '[clajent.work :as work]
            '[clajent.proc :as proc] '[clojure.string :as str] '[clojure.java.io :as io]))

(defn- arity-fits? [arglists n]
  (some (fn [arglist]
          (let [[fixed variadic] (split-with #(not= '& %) arglist)]
            (if (seq variadic) (>= n (count fixed)) (= n (count fixed)))))
        arglists))

(defn- calls
  "The lists in form in evaluation order, innermost first and left to right,
  skipping quoted forms."
  [form]
  (cond
    (and (seq? form) (= 'quote (first form))) nil
    (coll? form) (concat (mapcat calls form) (when (seq? form) [form]))))

(defn- misfit-call
  "The first call in form, in evaluation order, to a function var with
  :arglists that takes no n-argument arity, as {:var :arglists}, or nil."
  [form n]
  (some (fn [x]
          (when (and (symbol? (first x)) (= n (count (rest x))))
            (let [v (try (resolve (first x)) (catch Exception _ nil))
                  arglists (and (var? v) (not (:macro (meta v))) (:arglists (meta v)))]
              (when (and arglists (not (arity-fits? arglists n)))
                {:var (symbol v) :arglists arglists}))))
        (calls form)))

(defn- eval-form
  "eval form, rewriting an arity error to name the called var. SCI reports
  only an anonymous sci.impl.fns function."
  [form]
  (try
    (eval form)
    (catch clojure.lang.ArityException e
      (let [n (some->> (ex-message e) (re-find #"^Wrong number of args \((\d+)\)") second parse-long)
            call (when n (misfit-call form n))]
        (if call
          (throw (ex-info (str (:var call) " takes " (str/join " or " (map pr-str (:arglists call)))
                               ", got " n " argument" (when (not= 1 n) "s"))
                          {:kind :invalid-input :hint (str "cj doc " (:var call))
                           :cause-message (ex-message e)}
                          e))
          (throw e))))))

(defn eval-forms
  "Evaluate every form in text in a fresh user namespace with clajent aliases
  and `cwd` bound to the absolute directory dir; return the last value. An
  anonymous arity error from a call in the form is rethrown naming the var and
  its arglists."
  [dir text]
  (binding [*ns* (create-ns 'cj.user)]
    (refer-clojure)
    (eval eval-preamble)
    (intern *ns* 'cwd (.getAbsolutePath (io/file dir)))
    (let [r (java.io.PushbackReader. (java.io.StringReader. text))]
      (loop [value nil]
        (let [form (read {:eof ::eof} r)]
          (if (= ::eof form) value (recur (eval-form form))))))))

(defn- listing [entries]
  (mapv #(select-keys % [:name :description :layer]) entries))

(defn- all-listing [entries]
  (mapv #(select-keys % [:name :layer :active? :shadowed-by :path]) entries))

(defn- unknown! [kind entry-name]
  (throw (ex-info (str "No " (name kind) " named " (pr-str entry-name))
                  {:kind :not-found :hint (if (= kind :skill) "cj skills" "cj run")})))

(defn doc-text
  "cj doc output for a recipe name, a namespace, or ns/var."
  [cwd target]
  (if-let [recipe (and (not (str/includes? target "/"))
                       (skills/find-entry (skills/discover cwd :recipes) target))]
    (recipes/recipe-doc recipe)
    (doc/library-doc target)))

(defn dispatch
  "Run one cj command. Returns the exit status for a recipe run, nil otherwise."
  [[command & args]]
  (when (#{"run" "eval" "doc"} command)
    (src/add-to-classpath! (src/roots (cwd))))
  (if (and (#{"skills" "skill" "run" "doc" "config" "promote" "copy"} command) (#{"--help" "-h"} (first args)))
    (println usage)
    (case command
      (nil "help" "-h" "--help") (println usage)
      "init" (out! (init/init! (assoc (parse-init-args args) :launcher (init/on-path "cj"))))
      "doctor" (out! (init/doctor (cwd)))
      "config" (out! (config-command (cwd) args))
      ("skills" "skill") (cond
                           (= ["--all"] args) (out! (all-listing (skills/discover-all (cwd) :skills)))
                           (first args) (let [n (first args)]
                                          (print (skills/doc-text (or (skills/find-entry (skills/discover (cwd) :skills) n)
                                                                      (unknown! :skill n)))))
                           :else (out! (listing (skills/discover (cwd) :skills))))
      "run" (cond
              (= ["--all"] args) (out! (all-listing (skills/discover-all (cwd) :recipes)))
              (first args) (let [n (first args)
                                 recipe (or (skills/find-entry (skills/discover (cwd) :recipes) n) (unknown! :recipe n))]
                             (if (#{["--help"] ["-h"]} (vec (rest args)))
                               (println (recipes/recipe-doc recipe))
                               (recipe-result! (recipes/run-recipe recipe (rest args)))))
              :else (out! (listing (skills/discover (cwd) :recipes))))
      "doc" (if-let [target (first args)]
              (println (doc-text (cwd) target))
              (throw (ex-info "cj doc needs a recipe, namespace, or ns/var" {:kind :invalid-input :hint "cj doc review-pr"})))
      "promote" (let [[n opts] (promote/parse-args args)]
                  (out! (promote/promote! (cwd) n opts)))
      "copy" (let [[n opts] (promote/parse-copy-args args)]
               (out! (promote/copy! (cwd) n opts)))
      "eval" (out! (eval-forms (cwd) (str/join " " args)))
      "recall" (if (some #{"--help" "-h"} args)
                 (println recall/usage)
                 (out! (recall/command {:cwd (cwd) :env (System/getenv) :home (System/getProperty "user.home")}
                                       args)))
      (throw (ex-info (str "Unknown command: " command)
                      (cond-> {:kind :unknown-command :hint "cj help"}
                        (skills/find-entry (skills/discover (cwd) :recipes) command)
                        (assoc :hint (str "cj run " command))))))))

(defn -main [& args]
  ;; A hook always exits 0 and reports its own errors, so it bypasses exit!.
  (when (= "hook" (first args)) (hook/main! (rest args)))
  (exit! (try
           (or (dispatch args) 0)
           (catch Exception e
             (report! (or (ex-message e) (str (class e))) (ex-data e))
             1))))
