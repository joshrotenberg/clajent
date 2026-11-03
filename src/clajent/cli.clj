(ns clajent.cli
  "The cj command. Listings and results print as EDN; skills print as their
  SKILL.md text and cj doc prints text."
  (:require [clajent.cli.agent :as agent]
            [clajent.cli.api :as api]
            [clajent.cli.config :as config]
            [clajent.cli.dash :as dash]
            [clajent.cli.doc :as doc]
            [clajent.cli.hook :as hook]
            [clajent.cli.init :as init]
            [clajent.cli.nrepl :as nrepl]
            [clajent.cli.project :as project]
            [clajent.cli.promote :as promote]
            [clajent.cli.query :as query]
            [clajent.cli.recall :as recall]
            [clajent.cli.receipts :as receipts]
            [clajent.cli.recipes :as recipes]
            [clajent.cli.runs :as runs]
            [clajent.cli.skills :as skills]
            [clajent.cli.src :as src]
            [clajent.cli.watch :as watch]
            [clajent.cli.worktree :as worktree]
            [clojure.pprint :as pprint]
            [clojure.string :as str]))

(def usage
  "cj: Clojure agent toolkit

Usage:
  cj skills [--all] [NAME]  list skills, or print one skill's SKILL.md
  cj run [--all] [-q EXPR]  list recipes
  cj run NAME [ARGS...]     run a recipe; --help prints its docs; --durable journals
                            the run so cj resume can continue it, and prints its id
                            on stderr first; --receipts writes a `cj: receipt {...}`
                            line on stderr as each provider turn starts, reports its
                            session, runs and finishes, and appends it to the run's
                            file under $XDG_STATE_HOME/cj/receipts; :receipts in
                            cj.edn turns them on for every run (cj doc
                            clajent.cli.receipts); the result leaves out :usage,
                            :settings-sources, :instructions and :native unless
                            --raw; -q EXPR prints EXPR of it instead (see cj edn)
  cj runs [--all]           durable runs started in this directory (--all for every
                            one) as EDN, newest first
  cj resume ID [--receipts] [--raw] [-q EXPR]
                            run a durable run again with its recorded arguments;
                            completed steps return their stored values, and a
                            completed run prints its stored result
  cj respond ID GATE CHOICE answer a durable run's pending gate, then cj resume ID
  cj dash [--port N] [--project DIR]... [--workspace]
                            serve a read-only page on 127.0.0.1 of each project's
                            durable runs, receipt turns, worktrees, open pull
                            requests and recent sessions, live; prints its URL
                            as EDN (cj doc clajent.cli.dash)
  cj watch [--every 60s] [--once] [--project DIR]... [--stall 20m] [--restart-stalled]
           [--notify CMD] [--install]
                            resume this project's interrupted durable runs, report
                            stalled ones and pending gates, one EDN line per event;
                            --install writes a login agent (cj doc clajent.cli.watch)
  cj promote NAME [--to user|built-in] [--dry-run]
                            copy a recipe one layer up; prints the plan as EDN
  cj copy NAME [--to project|user] [--as NEW] [--dry-run]
                            copy a built-in or user recipe into .cj/recipes (or
                            ~/.config/cj/recipes) to edit; prints the plan as EDN
  cj agent [OPTIONS] PROMPT...|-|'{:prompt ...}'
                            run one Claude or Codex turn, read-only unless --write
                            or --worktree NAME, and print its result as EDN;
                            --text prints only its text, --dry-run its plan;
                            `cj agent --help` lists the options
  cj doc NAME               document a recipe, a namespace, or ns/var
  cj eval 'FORM...'         evaluate Clojure with clajent namespaces aliased
  cj edn EXPR [FILE] [--json|--lines|--table]
                            read one EDN value from FILE or stdin, evaluate EXPR
                            with it bound to % as cj eval would, and print the
                            result; `cj edn --help` shows examples
  cj nrepl [--port N] [--jvm]
                            serve nREPL on 127.0.0.1 in the foreground for REPL
                            clients; writes .nrepl-port; evaluate in cj.user
  cj recall list|show|transcript|search|current|index [ARGS...]
                            past Claude and Codex sessions for this project (--all
                            for every project); `cj recall --help` lists the forms
  cj worktree list|new|path|rm|prune [ARGS...]
                            the repository's worktrees with claims, dirty state and
                            merged pull requests; `cj worktree --help` lists the forms
  cj config [--origin]      print the merged cj.edn config; --origin adds each value's layer
  cj config init [--dry-run]  write ~/.config/cj/cj.edn with tiers for the CLIs found
  cj doctor                 check tools on PATH, provider sign-in, plugin state and config;
                            cj doctor and cj config also take -q EXPR
  cj project init [--dry-run] [--check] [--dir DIR]
                            write the check recipe, .cj/cj.edn and AGENTS.md a
                            repository lacks, on a new branch with a draft pull
                            request; prints the plan as EDN first; --check runs
                            the new check there
  cj hook [--turn NAME]     handle one Claude Code or Codex hook event (JSON on stdin)
  cj init [--dry-run] [--host claude|codex] [--dir DIR] [--stop-timeout-s N]

Each layer holds skills/NAME/SKILL.md and recipes/NAME.clj: the clajent
installation (built-in), ~/.config/cj (user) and .cj (project). Project beats
user beats built-in for the same name, for skills and recipes separately;
--all lists every layer's entries with their paths, shadowed ones included.
Each layer may also hold cj.edn; they merge built-in, user, then project.
Recipes ask for a model tier from its :tiers; --tier overrides it.
A recipe with :cj/durable true runs durably without --durable. Durable runs
are kept under $XDG_STATE_HOME/cj/runs, default ~/.local/state/cj/runs.
run, resume, eval, doc and nrepl add ~/.config/cj/src (user.* namespaces) and .cj/src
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

(def ^:private failed-statuses #{:failed :cancelled :timed-out :interrupted})

(defn result-status
  "Exit status for a recipe result: 1 when a map result has :status in
  #{:failed :cancelled :timed-out :interrupted} (:interrupted: a turn stopped
  at a provider usage limit) or :ok? false, 0 otherwise."
  [result]
  (if (and (map? result)
           (or (failed-statuses (:status result)) (false? (:ok? result))))
    1
    0))

(defn- result!
  "out! value, unless its metadata has :cj/printed true (a recipe printed its
  own output, such as extract --csv)."
  [value]
  (when-not (:cj/printed (meta value)) (out! value)))

(defn- shown!
  "Print value as EDN, or (f value) when f, a compiled -q expr, is given.
  When f fails, report it, print value instead and return true."
  [value f expr]
  (if-not f
    (do (out! value) false)
    (try (print (query/apply-text f expr value nil)) false
         (catch clojure.lang.ExceptionInfo e
           (report! (str (ex-message e) "; printing the whole result") nil)
           (out! value)
           true))))

(defn- recipe-result!
  "Print a recipe's result and return its exit status: without raw?
  (--raw), with query/raw-keys left out of it (query/trim); through f, the
  compiled -q expr, when given. A result marked :cj/printed is not printed.
  When f fails on the result, the whole result prints after the error and the
  status is 1."
  [result {:keys [raw? f expr]}]
  (let [query-failed? (when-not (:cj/printed (meta result))
                        (shown! (cond-> result (not raw?) query/trim) f expr))
        status (result-status result)]
    (when (pos? status)
      (report! (if (failed-statuses (:status result))
                 (str "recipe reported :status " (:status result))
                 "recipe reported :ok? false")
               nil))
    (if query-failed? 1 status)))

(defn output-args
  "[opts args] for the argument strings of cj run or cj resume: opts
  {:raw? :expr :f}, from --raw and -q EXPR, with :f EXPR compiled (see
  clajent.cli.query/compile-expr) so a bad one fails before anything runs,
  and args without them."
  [cwd args]
  (let [[expr args] (query/query-args args)]
    [{:raw? (boolean (some #{"--raw"} args))
      :expr expr
      :f (when expr (query/compile-expr cwd expr))}
     (vec (remove #{"--raw"} args))]))

(defn- print-value!
  "Print value as EDN, or (f value) when f, a compiled -q expr, is given."
  [value {:keys [f expr]}]
  (if f (print (query/apply-text f expr value nil)) (out! value)))

(defn- query-printer
  "[print! args] for a command that prints one EDN value: args without -q
  EXPR, and a function that prints a value, through EXPR when -q gave one.
  EXPR is compiled first, so a bad one fails before the command runs."
  [args]
  (let [[expr args] (query/query-args args)
        f (when expr (query/compile-expr (cwd) expr))]
    [#(print-value! % {:f f :expr expr}) args]))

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
  "Evaluate every form in text in cj.user (clajent.cli.api/user-ns!), with
  clajent aliases and `cwd` bound to the absolute directory dir; return the
  last value. An anonymous arity error from a call in the form is rethrown
  naming the var and its arglists."
  [dir text]
  (binding [*ns* (api/user-ns! dir)]
    (let [r (java.io.PushbackReader. (java.io.StringReader. text))]
      (loop [value nil]
        (let [form (read {:eof ::eof} r)]
          (if (= ::eof form) value (recur (eval-form form))))))))

(defn- with-receipts
  "(f), with the receipts of the turns it runs on stderr and in their run's
  file when receipts? (--receipts) or cj.edn's :receipts turns them on (see
  clajent.cli.receipts/options)."
  [receipts? f]
  (if-let [options (receipts/options receipts? (receipts/settings (cwd)) *err* (receipts/default-root))]
    (receipts/with-receipts options f)
    (f)))

(defn- arity! [command args n form]
  (when-not (= n (count args))
    (throw (ex-info (str "cj " command " takes " form) {:kind :invalid-input :hint (str "cj " command " " form)}))))

(defn- all-listing [entries]
  (mapv #(select-keys % [:name :layer :active? :shadowed-by :path]) entries))

(defn- agent-command!
  "cj agent ARGS: prints its usage for --help, else runs the turn with
  receipts as cj run has them (see with-receipts) and returns the exit
  status (see clajent.cli.agent/command!)."
  [args]
  (let [parsed (agent/parse-args args)]
    (if (:help? parsed)
      (println agent/usage)
      (with-receipts (get-in parsed [:opts :receipts])
        #(receipts/with-recipe agent/command-name
           (fn [] (agent/command! (cwd) parsed (fn [] (slurp *in*)) out!)))))))

(defn doc-text
  "cj doc output for a recipe name, a namespace, or ns/var."
  [cwd target]
  (if-let [recipe (and (not (str/includes? target "/"))
                       (skills/find-entry (skills/discover cwd :recipes) target))]
    (recipes/recipe-doc recipe)
    (doc/library-doc target)))

(defn dispatch
  "Run one cj command. Returns the exit status for a recipe run or cj agent,
  nil otherwise."
  [[command & args]]
  (when (#{"run" "resume" "eval" "doc" "edn"} command)
    (src/add-to-classpath! (src/roots (cwd))))
  (if (and (#{"skills" "skill" "run" "runs" "resume" "respond" "doc" "config" "promote" "copy" "nrepl" "dash" "watch"} command)
           (#{"--help" "-h"} (first args)))
    (println usage)
    (case command
      (nil "help" "-h" "--help") (println usage)
      "init" (out! (init/init! (assoc (parse-init-args args) :launcher (init/on-path "cj"))))
      "doctor" (let [[print! _] (query-printer args)] (print! (init/doctor (cwd))))
      "config" (let [[print! args] (query-printer args)] (print! (config-command (cwd) args)))
      "edn" (if (some #{"--help" "-h"} args)
              (println query/usage)
              (print (query/edn-command (cwd) args #(slurp *in*))))
      ("skills" "skill") (cond
                           (= ["--all"] args) (out! (all-listing (skills/discover-all (cwd) :skills)))
                           (first args) (print (skills/doc-text (api/find-entry! (cwd) :skills (first args))))
                           :else (out! (api/listing (skills/discover (cwd) :skills))))
      "run" (let [[output args] (output-args (cwd) args)]
              (cond
                (= ["--all"] args) (print-value! (all-listing (skills/discover-all (cwd) :recipes)) output)
                (first args) (let [recipe (api/find-entry! (cwd) :recipes (first args))
                                   [receipts? args] (receipts/receipt-args (rest args))
                                   [durable? recipe-args] (runs/durable-args recipe args)]
                               (if (#{["--help"] ["-h"]} recipe-args)
                                 (println (recipes/recipe-doc recipe))
                                 (recipe-result! (with-receipts receipts?
                                                   #(if durable?
                                                      (runs/run-recipe! {:root (runs/default-root) :cwd (cwd) :entry recipe :args recipe-args})
                                                      (recipes/run-recipe recipe recipe-args)))
                                                 output)))
                :else (print-value! (api/listing (skills/discover (cwd) :recipes)) output)))
      "runs" (out! (case (vec args)
                     [] (runs/list-runs (runs/default-root) (cwd) false)
                     ["--all"] (runs/list-runs (runs/default-root) (cwd) true)
                     (throw (ex-info (str "Unknown runs arguments: " (str/join " " args))
                                     {:kind :invalid-input :hint "cj runs [--all]"}))))
      "resume" (let [[receipts? args] (receipts/receipt-args args)
                     [output args] (output-args (cwd) args)]
                 (arity! "resume" args 1 "ID [--receipts] [--raw] [-q EXPR]")
                 (recipe-result! (with-receipts receipts?
                                   #(runs/resume! {:root (runs/default-root) :cwd (cwd) :id (first args)}))
                                 output))
      "respond" (let [[id gate choice] args]
                  (arity! "respond" args 3 "ID GATE CHOICE")
                  (out! (runs/respond! {:root (runs/default-root) :id id} gate choice)))
      "doc" (if-let [target (first args)]
              (println (doc-text (cwd) target))
              (throw (ex-info "cj doc needs a recipe, namespace, or ns/var" {:kind :invalid-input :hint "cj doc review-pr"})))
      "promote" (let [[n opts] (promote/parse-args args)]
                  (out! (promote/promote! (cwd) n opts)))
      "copy" (let [[n opts] (promote/parse-copy-args args)]
               (out! (promote/copy! (cwd) n opts)))
      "agent" (agent-command! args)
      "eval" (result! (eval-forms (cwd) (str/join " " args)))
      "nrepl" (let [opts (nrepl/parse-args args)]
                (if (:jvm? opts) (nrepl/exec-jvm! opts) (nrepl/serve! (cwd) opts)))
      "dash" (dash/serve! (cwd) (dash/parse-args args))
      "watch" (out! (watch/command (cwd) args))
      "recall" (if (some #{"--help" "-h"} args)
                 (println recall/usage)
                 (let [env (System/getenv)]
                   (out! (recall/command {:cwd (cwd) :env env :home (System/getProperty "user.home")
                                          :zstd (:binary (recall/zstd (config/read-file (config/user-file)) env))
                                          :pod (:binary (recall/pod-sqlite env))
                                          :progress #(report! (str "recall index: " %) nil)}
                                         args))))
      "project" (if (some #{"--help" "-h"} args)
                  (println project/usage)
                  (out! (project/command (cwd) args out!)))
      "worktree" (cond
                   (some #{"--help" "-h"} args) (println worktree/usage)
                   ;; Plain text, for cd "$(cj worktree path NAME)".
                   (= "path" (first args)) (println (worktree/command (cwd) args))
                   :else (out! (worktree/command (cwd) args)))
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
