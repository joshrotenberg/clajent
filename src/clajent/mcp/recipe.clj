(ns clajent.mcp.recipe
  "Recipes: assignments as data. A recipe is a prompt template, the
  arguments it takes, and a profile:

    {:profile :review-pr
     :args {:repo {:desc \"owner/name\" :require true}
            :pr {:desc \"pull request number\" :require true}}
     :prompt \"Review pull request #{{pr}} in {{repo}} ...\"}

  It resolves to a spawn, or to a follow_up when the caller passes a
  session, so it runs on the same engine as the agent tools. Every recipe
  also takes the overrides below. `tools` makes MCP tools of recipes;
  `run!` runs one from a command line, as a bb task body:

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
   :session {:desc "continue this session (from an earlier run) with a follow-up instead of spawning"}})

(defn- invalid [message & [data]]
  (throw (ex-info message (assoc data :clajent.mcp/invalid true))))

(defn render
  "template with each {{name}} replaced by the argument name. A name with
  no argument is an error."
  [template args]
  (str/replace template #"\{\{([A-Za-z0-9_-]+)\}\}"
               (fn [[_ k]]
                 (let [v (get args (keyword k))]
                   (when (nil? v) (invalid (str "missing argument " k)))
                   (str v)))))

(defn resolve-call
  "[:spawn assignment] or [:follow-up session follow-up] for recipe with
  args (a map of keyword to string). Required recipe arguments must be
  present; unknown arguments are an error. project is the default cwd."
  [recipe args project]
  (let [known (merge overrides (:args recipe))]
    (when-let [unknown (seq (remove known (keys args)))]
      (invalid (str "unknown arguments: " (str/join ", " (map name unknown)))
               {:known (sort (map name (keys known)))}))
    (when-let [missing (seq (for [[k {:keys [require]}] (:args recipe)
                                  :when (and require (str/blank? (str (get args k))))]
                              (name k)))]
      (invalid (str "missing required arguments: " (str/join ", " missing))))
    (let [prompt (cond-> (render (:prompt recipe) args)
                   (not (str/blank? (:prompt args))) (str "\n\n" (:prompt args)))]
      (if-let [session (:session args)]
        [:follow-up session {:prompt prompt}]
        [:spawn (cond-> {:prompt prompt :cwd (or (:cwd args) project)}
                  (:profile recipe) (assoc :profile (name (:profile recipe)))
                  (:provider args) (assoc :provider (:provider args))
                  (:model args) (assoc :model (:model args))
                  (:effort args) (assoc :effort (:effort args)))]))))

(defn start!
  "Start recipe with args on engine eng; the run's snapshot."
  [eng recipe args project]
  (let [[op & more] (resolve-call recipe args project)]
    (case op
      :spawn (engine/spawn eng (first more))
      :follow-up (engine/follow-up eng (first more) (second more)))))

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
       "recipe's) and session (continue an earlier run); pass wait to get the finished result."))

(defn tools
  "A tool per recipe in recipes (a map of name to recipe, such as the
  :agent/recipe entries of a bb.edn's tasks), over engine eng. A call
  starts the run and returns its snapshot; with wait true it waits for the
  run first. guarded wraps each call (see clajent.mcp)."
  [eng recipes project {:keys [guarded]}]
  (vec (for [[n recipe] recipes]
         {:name (tool-name n)
          :description (str (or (:doc recipe) (str "Run the " n " recipe.")) " Starts a subagent run"
                            " (or continues one with session) and returns its snapshot; pass wait to"
                            " get the finished result.")
          :keywordize-args? true
          :input-schema {:type :object
                         :properties (merge (into {} (for [[k {:keys [desc]}] (merge overrides (:args recipe))]
                                                       [k {:type :string :description desc}]))
                                            {:wait {:type :boolean :description "Wait for the run to finish."}
                                             :wait_ms {:type :integer :description "How long to wait (default 600000)."}})
                         :required (vec (for [[k {:keys [require]}] (:args recipe) :when require] k))}
          :handler (fn [args {:keys [cancelled?]}]
                     (guarded
                      #(let [{:keys [wait wait_ms]} args
                             snap (start! eng recipe (dissoc args :wait :wait_ms) project)]
                         (if wait
                           (first (:runs (engine/wait eng [(:run snap)] {:timeout-ms (or wait_ms 600000)
                                                                         :cancelled? cancelled?})))
                           snap))))})))

;; Command lines

(defn parse-args
  "--name value and --name=value pairs as a map of keyword to string; a bare
  --flag is \"true\". Anything else is an error."
  [argv]
  (loop [[a & more :as argv] argv acc {}]
    (cond
      (empty? argv) acc
      (str/starts-with? a "--")
      (let [[k v] (str/split (subs a 2) #"=" 2)]
        (cond
          (some? v) (recur more (assoc acc (keyword k) v))
          (and (seq more) (not (str/starts-with? (first more) "--"))) (recur (rest more) (assoc acc (keyword k) (first more)))
          :else (recur more (assoc acc (keyword k) "true"))))
      :else (invalid (str "expected --name value, got " a)))))

(defn usage [n recipe]
  (str/join "\n" (concat [(str "usage: " n " " (str/join " " (for [[k {:keys [require]}] (:args recipe)]
                                                                 (if require (str "--" (name k) " ...")
                                                                     (str "[--" (name k) " ...]"))))
                               " [overrides]")]
                         (for [[k {:keys [desc require]}] (merge (:args recipe) overrides)]
                           (format "  --%-10s %s%s" (name k) desc (if require " (required)" ""))))))

(defn run!
  "Run recipe from a command line (argv) on engine eng: start it, wait,
  print the result's text to stdout and a status line to stderr. Returns
  the finished snapshot; exits 1 when the arguments are wrong or the run
  did not succeed, so a task's exit code reflects the run."
  [eng recipe argv & [{:keys [name project] :or {name "recipe"}}]]
  (try
    (let [project (or project (System/getProperty "user.dir"))
          snap (start! eng recipe (parse-args argv) project)
          done (loop []
                 (let [{:keys [condition-met runs]} (engine/wait eng [(:run snap)] {:timeout-ms 30000})]
                   (if condition-met
                     (first runs)
                     (do (binding [*out* *err*] (println (str name ": still running " (:run snap))))
                         (recur)))))]
      (binding [*out* *err*]
        (println (str name ": " (:outcome done) " in " (get-in done [:result :duration-ms]) " ms, session "
                      (:session done))))
      (println (or (get-in done [:result :text]) (pr-str (get-in done [:result :error]))))
      (when-not (= "succeeded" (:outcome done)) (System/exit 1))
      done)
    (catch clojure.lang.ExceptionInfo e
      (if (:clajent.mcp/invalid (ex-data e))
        (do (binding [*out* *err*] (println (ex-message e)) (println (usage name recipe)))
            (System/exit 1))
        (throw e)))))
