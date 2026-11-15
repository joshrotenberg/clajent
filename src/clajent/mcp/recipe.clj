(ns clajent.mcp.recipe
  "Recipes: assignments as data. A recipe is a prompt template, the
  arguments it takes, and a profile:

    {:profile :review-pr
     :args {:repo {:desc \"owner/name\" :require true}
            :pr {:desc \"pull request number\" :require true}}
     :prompt \"Review pull request #{{pr}} in {{repo}} ...\"}

  A template may hold optional sections: {{#name}}...{{/name}} is kept only
  when the argument name is given (and not blank), {{^name}}...{{/name}}
  only when it is not.

  :targets lets a recipe look at one of several things, chosen by which
  argument the caller gives:

    {:profile :review
     :args {:pr {:desc \"pull request number\"} :repo {:desc \"owner/name\"}
            :commit {:desc \"a commit\"}}
     :targets {:pr {:prompt \"Review pull request {{pr}}...\" :profile :review-pr
                    :with [:repo]}
               :commit {:prompt \"Review commit {{commit}}...\"}
               :default {:prompt \"Review this checkout's changes...\"}}
     :prompt \"List bugs ... Do not change anything.\"}

  Each target is named by one of the recipe's arguments, and at most one may
  be given; with none, :default applies (when there is one). The chosen
  target's :prompt comes before the recipe's, and its :profile, when it has
  one, replaces the recipe's. :with lists arguments that belong to that
  target only, so giving one without it is an error.

  :worktree true runs the recipe in a new git worktree (see
  clajent.mcp.engine/spawn), and adds the arguments branch and base.

  It resolves to a spawn, or to a follow_up when the caller passes a
  session, so it runs on the same engine as the agent tools. Every recipe
  also takes the overrides below. `tools` makes MCP tools of recipes;
  `run!` runs one from a command line, as a bb task body, parsing it with
  babashka.cli (built into Babashka; on the JVM, add org.babashka/cli):

    review-pr {:agent/recipe {...}
               :task (recipe/run! engine (:agent/recipe (current-task))
                                  *command-line-args*)}"
  (:refer-clojure :exclude [run!])
  (:require [clojure.string :as str]
            [clajent.mcp.engine :as engine]))

(def overrides
  "Arguments every recipe takes besides its own."
  {:provider {:desc "claude or codex, instead of the profile's"}
   :model {:desc "the model, instead of the profile's"}
   :effort {:desc "the effort, instead of the profile's"}
   :prompt {:desc "text appended to the recipe's prompt"}
   :cwd {:desc "the working directory (default: the project)"}
   :session {:desc "continue this session (from an earlier run) with a follow-up instead of spawning"}
   :affinity {:desc "a lane name: runs with the same affinity, profile and cwd continue one conversation while it stays small"}
   :detached {:desc "run the turn in a worker process that outlives this server (needs a shared sqlite store and a launcher)"
              :type :boolean}})

(def worktree-args
  "Arguments a recipe with :worktree true takes besides the overrides."
  {:branch {:desc "the branch its worktree is made on (default agent/<session>)"}
   :base {:desc "the commit its worktree starts from (default HEAD of cwd)"}})

(defn- common-args
  "The arguments recipe takes besides its own."
  [recipe]
  (cond-> overrides (:worktree recipe) (merge worktree-args)))

(defn- invalid [message & [data]]
  (throw (ex-info message (assoc data :clajent.mcp/invalid true))))

(defn- given? [args k] (not (str/blank? (some-> (get args (keyword k)) str))))

(defn render
  "template with each {{name}} replaced by the argument name, after its
  optional sections are resolved: {{#name}}...{{/name}} is kept when the
  argument is given and not blank, {{^name}}...{{/name}} when it is not.
  Sections do not nest. A placeholder left for an argument that is not
  given, or a section tag without its pair, is an error."
  [template args]
  (-> template
      (str/replace #"(?s)\{\{([#^])([A-Za-z0-9_-]+)\}\}(.*?)\{\{/\2\}\}"
                   (fn [[_ kind k body]]
                     (if (= (= kind "#") (given? args k)) body "")))
      (as-> s (if-let [tag (re-find #"\{\{[#^/][A-Za-z0-9_-]+\}\}" s)]
                (invalid (str "unmatched section tag " tag))
                s))
      (str/replace #"\{\{([A-Za-z0-9_-]+)\}\}"
                   (fn [[_ k]]
                     (let [v (get args (keyword k))]
                       (when (nil? v) (invalid (str "missing argument " k)))
                       (str v))))))

(defn- target-names [recipe] (sort (map name (remove #{:default} (keys (:targets recipe))))))

(defn- choose-target
  "[name target] for the target args choose in recipe, or nil when the
  recipe has no targets or none applies. More than one given, or a :with
  argument given without its target, is an error."
  [recipe args]
  (when-let [targets (:targets recipe)]
    (when-let [undeclared (seq (remove (set (keys (:args recipe))) (remove #{:default} (keys targets))))]
      (invalid (str "targets must be arguments of the recipe: " (str/join ", " (map name (sort undeclared))))))
    (let [chosen (filter #(given? args %) (remove #{:default} (keys targets)))]
      (when (< 1 (count chosen))
        (invalid (str "give at most one of " (str/join ", " (target-names recipe))
                      "; got " (str/join ", " (map name (sort chosen))))))
      (let [[k t] (if-let [k (first chosen)] [k (get targets k)] (when (:default targets) [:default (:default targets)]))]
        (doseq [[other {:keys [with]}] targets
                :when (not= other k)
                w with
                :when (and (given? args w) (not (some #{w} (:with t))))]
          (invalid (str (name w) " goes with " (name other))))
        (when t [k t])))))

(defn- resolve-call*
  "[call target]: the call resolve-call returns, and the name of the target
  chosen (a keyword, :default included), or nil."
  [recipe args project]
  (let [known (merge (common-args recipe) (:args recipe))]
    (when-let [unknown (seq (remove known (keys args)))]
      (invalid (str "unknown arguments: " (str/join ", " (map name unknown)))
               {:known (sort (map name (keys known)))}))
    (when-let [missing (seq (for [[k {:keys [require]}] (:args recipe)
                                  :when (and require (str/blank? (str (get args k))))]
                              (name k)))]
      (invalid (str "missing required arguments: " (str/join ", " missing))))
    (let [[target-key target] (choose-target recipe args)
          profile (or (:profile target) (:profile recipe))
          prompt (str/join "\n\n" (remove str/blank? [(some-> (:prompt target) (render args))
                                                        (some-> (:prompt recipe) (render args))
                                                        (:prompt args)]))]
      (vector
       (if-let [session (:session args)]
         (if-let [conflicts (seq (filter #(contains? args %) [:provider :model :effort :cwd :affinity :branch :base]))]
           (invalid (str "session continues its own conversation; "
                         (str/join ", " (map name conflicts)) " cannot change it (start a fresh run instead)")
                    {:conflicts (vec conflicts)})
           [:follow-up session (cond-> {:prompt prompt} (contains? args :detached) (assoc :detached (:detached args)))])
         [:spawn (cond-> {:prompt prompt :cwd (or (:cwd args) project)}
                   profile (assoc :profile (name profile))
                   (:provider args) (assoc :provider (:provider args))
                   (:model args) (assoc :model (:model args))
                   (:effort args) (assoc :effort (:effort args))
                   (:affinity args) (assoc :affinity (:affinity args))
                   (contains? args :detached) (assoc :detached (:detached args))
                   (:worktree recipe) (assoc :worktree (select-keys args [:branch :base])))])
       target-key))))

(defn resolve-call
  "[:spawn assignment] or [:follow-up session follow-up] for recipe with
  args (a map of keyword to string). Required recipe arguments must be
  present; unknown arguments are an error. project is the default cwd. A
  follow-up continues its session's provider, model and directory, so
  session with provider, model, effort, cwd or affinity is an error."
  [recipe args project]
  (first (resolve-call* recipe args project)))

(defn start!
  "Start recipe with args on engine eng; the run's snapshot. With :name, the
  run records :recipe {:name name :target t}, t the target chosen
  (\"default\" when none was given and the recipe has a default), left out
  when the recipe has no targets or none applies."
  [eng recipe args project & [{:keys [name]}]]
  (let [[[op & more] target] (resolve-call* recipe args project)
        r (when name (cond-> {:name (str name)} target (assoc :target (clojure.core/name target))))]
    (case op
      :spawn (engine/spawn eng (cond-> (first more) r (assoc :recipe r)))
      :follow-up (engine/follow-up eng (first more) (cond-> (second more) r (assoc :recipe r))))))

;; MCP tools

;; underscores only: Codex shows review-pr as review_pr, so both hosts
;; get the same name this way
(defn- tool-name [task] (str/replace (str task) #"[^A-Za-z0-9_]" "_"))

(defn instructions
  "Server instructions that list recipes (a map of name to recipe) by tool
  name and doc."
  [recipes]
  (str "Recipes, prepared assignments run as subagents: "
       (str/join "; " (for [[n recipe] (sort-by (comp str key) recipes)]
                        (str (tool-name n) (when-let [d (:doc recipe)] (str " (" d ")")))))
       ". Each takes its own arguments plus provider, model, effort, cwd, prompt (appended to the "
       "recipe's), session (continue an earlier run), affinity (keep using one conversation for "
       "related calls) and detached (run the turn in a process that outlives this server); pass wait "
       "to get the finished result."))

(defn- targets-note [recipe]
  (when (seq (target-names recipe))
    (str " Give at most one of " (str/join ", " (target-names recipe))
         (if-let [d (get-in recipe [:targets :default :doc])] (str "; with none, " d) "")
         ".")))

(defn tools
  "A tool per recipe in recipes (a map of name to recipe, such as the
  :agent/recipe entries of a bb.edn's tasks), over engine eng. A call
  starts the run and returns its snapshot; with wait true it waits for the
  run first. guarded wraps each call (see clajent.mcp)."
  [eng recipes project {:keys [guarded]}]
  (vec (for [[n recipe] recipes]
         {:name (tool-name n)
          :description (str (or (:doc recipe) (str "Run the " n " recipe."))
                            (targets-note recipe)
                            " Starts a subagent run"
                            " (or continues one with session) and returns its snapshot; pass wait to"
                            " get the finished result. With detached true the turn runs in a worker process"
                            " that outlives this server (the snapshot is starting, then running).")
          :keywordize-args? true
          :input-schema {:type :object
                         :properties (merge (into {} (for [[k {:keys [desc type]}] (merge (common-args recipe) (:args recipe))]
                                                       [k {:type (or type :string) :description desc}]))
                                            {:wait {:type :boolean :description "Wait for the run to finish."}
                                             :wait_ms {:type :integer :description "How long to wait (default 600000)."}})
                         :required (vec (for [[k {:keys [require]}] (:args recipe) :when require] k))}
          :handler (fn [args {:keys [cancelled?]}]
                     (guarded
                      #(let [{:keys [wait wait_ms]} args
                             snap (start! eng recipe (dissoc args :wait :wait_ms) project {:name n})]
                         (if wait
                           (first (:runs (engine/wait eng [(:run snap)] {:timeout-ms (or wait_ms 600000)
                                                                         :cancelled? cancelled?})))
                           snap))))})))

;; Command lines

(defn- arg-entries
  "recipe's arguments, then the overrides it does not redefine, in order:
  [[k spec] ...], every value a string."
  [recipe]
  (for [[k {:keys [desc require type]}] (concat (:args recipe) (remove (comp (set (keys (:args recipe))) key) (common-args recipe)))]
    [k (cond-> (if (= :boolean type)
                 {:desc desc :coerce :boolean}
                 {:desc desc :coerce :string :ref "<value>"})
         require (assoc :require true))]))

(defn- arg-spec
  "A babashka.cli spec for recipe (see arg-entries)."
  [recipe]
  (into {} (arg-entries recipe)))

(defn help?
  "Whether argv asks for help: --help or -h where an option name goes, not
  as the value of the option before it (every recipe option takes a value)."
  [argv]
  (boolean (some (fn [[prev a]]
                   (and (#{"--help" "-h"} a)
                        (not (and prev (str/starts-with? prev "--") (not (str/includes? prev "="))))))
                 (map vector (cons nil argv) argv))))

(defn parse-args
  "recipe's command-line arguments as a map of keyword to string, parsed by
  babashka.cli with the recipe's :args and the overrides as the spec:
  --name value or --name=value. Unknown options, a missing required one, an
  option without a value and positional arguments are errors."
  [recipe argv]
  (let [{:keys [opts args]}
        (try ((requiring-resolve 'babashka.cli/parse-args) argv {:spec (arg-spec recipe) :restrict true})
             (catch clojure.lang.ExceptionInfo e
               (if (= :org.babashka/cli (:type (ex-data e)))
                 (invalid (ex-message e) {:option (:option (ex-data e))})
                 (throw e))))]
    (when (seq args) (invalid (str "unexpected arguments: " (str/join " " args))))
    opts))

(defn usage
  "The help for recipe n: its doc, a usage line and its options."
  [n recipe]
  (let [spec (arg-spec recipe)
        order (mapv first (arg-entries recipe))]
    (str (when-let [d (:doc recipe)] (str d "\n\n"))
         "usage: " n
         (apply str (for [[k {:keys [require]}] (:args recipe) :when require] (str " --" (name k) " <value>")))
         " [options]\n"
         (when-let [note (targets-note recipe)] (str "\n" (str/trim note) "\n"))
         "\n"
         ((requiring-resolve 'babashka.cli/format-opts) {:spec spec :order order}))))

(defn run!
  "Run recipe from a command line (argv) on engine eng: start it, wait,
  print the result's text to stdout and a status line to stderr. Returns
  the finished snapshot. With --detached (a flag, no value) the run is
  started in a worker process of its own: run! prints its reference to stdout
  and returns its starting snapshot without waiting; inspect, wait or
  interrupt it from any server on the same store; exits 1 when the arguments are wrong or the run
  did not succeed, so a task's exit code reflects the run. --help or -h
  prints the recipe's usage and starts nothing."
  [eng recipe argv & [{:keys [name project] :or {name "recipe"} :as opts}]]
  (if (help? argv)
    (println (usage name recipe))
    (try
      (let [project (or project (System/getProperty "user.dir"))
            ;; the run records only a name the caller gave, not the placeholder
            args (parse-args recipe argv)
            snap (start! eng recipe args project (select-keys opts [:name]))]
        (if (true? (:detached args))
          (if (#{"launch-failed" "launch-expired"} (some-> (get-in snap [:result :error :kind]) clojure.core/name))
            ;; admission settled it as a launch that never ran; any other state,
            ;; finished included, is a worker that took the run
            (do (binding [*out* *err*]
                  (println (str name ": " (:outcome snap) ", session " (:session snap))))
                (println (or (get-in snap [:result :text]) (pr-str (get-in snap [:result :error]))))
                (System/exit 1))
            (do (binding [*out* *err*]
                  (println (str name ": detached " (:run snap) ", session " (:session snap))))
                (println (:run snap))
                snap))
          (let [done (loop []
                       (let [{:keys [condition-met runs]} (engine/wait eng [(:run snap)] {:timeout-ms 30000})]
                         (if condition-met
                           (first runs)
                           (do (binding [*out* *err*] (println (str name ": still running " (:run snap))))
                               (recur)))))]
            (binding [*out* *err*]
              (println (str name ": " (:outcome done) " in " (get-in done [:result :duration-ms]) " ms, session "
                            (:session done)))
              (when-let [{:keys [path branch commit commits dirty error not-committed]} (:worktree done)]
                (println (str name ": worktree " path " on " branch
                              (if commit (str ", committed " (subs commit 0 (min 12 (count commit)))) ", nothing committed")
                              (when not-committed (str ": " not-committed))
                              " (" (count commits) " commit" (when (not= 1 (count commits)) "s") " since its base)"
                              (when dirty ", uncommitted changes remain")
                              (when error (str ", " error))))))
            (println (or (get-in done [:result :text]) (pr-str (get-in done [:result :error]))))
            (when (or (not= "succeeded" (:outcome done))
                      (get-in done [:worktree :not-committed])
                      (get-in done [:worktree :error]))
              (System/exit 1))
            done)))
      (catch clojure.lang.ExceptionInfo e
        (if (:clajent.mcp/invalid (ex-data e))
          (do (binding [*out* *err*] (println (ex-message e)) (println) (println (usage name recipe)))
              (System/exit 1))
          (throw e))))))
