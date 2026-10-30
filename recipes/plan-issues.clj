(ns cj.recipes.plan-issues
  "Plan several GitHub issues and order them into waves that can be worked concurrently; print the result as EDN. Changes nothing.

  Run from a checkout of the repository. The recipe:

  1. Reads each issue and its comments with gh: the issues given, then the
     open issues with --label NAME (up to 100, lowest number first).
  2. Runs the plan-issue turn for each issue (see cj doc plan-issue),
     --concurrency at a time (default 2). The turns use :fast by default (--tier overrides) and are read-only. A failed
     plan does not stop the others; its issue has no predicted files and the
     result warns.
  3. Computes edges between the issues in code:
     - :files, all paths that two plans both predict, classified in
       :merge-friendly and :conflicting vectors. Only :conflicting paths
       keep issues apart. CHANGELOG.md is friendly by default; configure
       :recipes plan-issues {:merge-friendly [...]} in user or project
       cj.edn. Project vectors replace user vectors; [] disables exemptions.
       Literals match exactly or by /ENTRY suffix. Java NIO globs match
       repository-relative paths: * stays within a directory, ** crosses
       directories, ? matches one character (docs/**/*.md requires a
       directory below docs). Broad patterns can allow real conflicts.
     - :depends, from \"Depends on #N\", \"after #N\" or \"blocked by #N\"
       in an issue's body or comments, when #N is one of the planned issues.
       The first issue in :issues comes first.
     - :open-pr, paths a plan shares with an open pull request
       (gh pr diff --name-only, up to 100 open pull requests). A pull request
       on a branch issue-N-... is not compared with issue N.
  4. Runs one read-only structured turn (the plan-issue turn's tools and
     settings) over the plans and the computed edges that adds :semantic
     edges: overlaps the file lists miss, each with a reason. When it fails
     the computed edges are kept and the result warns. It does not run for
     fewer than two plans.
  5. Orders the issues into waves: by :depends edges first, with an issue that
     has an :open-pr edge no earlier than the second level, then each level
     split into groups of at most --concurrency with no :files or :semantic
     edge inside a group. A dependency cycle is an :invalid-input error,
     found after reading the issues and before any turn runs.

  --budget-usd N, or :budget-usd under :recipes plan-issues or on the tier in
  the user's ~/.config/cj/cj.edn, caps the spend of all the turns together; a
  turn that would start after it is spent fails with :error {:kind :budget}.
  A plan whose turn starts holds a share of the budget: what is left,
  neither spent nor held by running turns, divided among the plans that have
  not started, itself included, and the semantic turn when there are two or
  more issues. Its Claude turn gets --max-budget-usd with that share, and the
  plan returns what it did not spend when it ends, so plans running together
  cannot spend more than the budget between them. The semantic turn gets
  what is left.

  A turn that stops at a provider usage limit (error kind :usage-limit; see
  cj doc work-issue) has :status :interrupted, and the run starts no further
  turn: those plans, and the semantic turn, have :status :not-started. Turns
  already running finish. The result adds :status :interrupted, so cj exits
  1, and :stopped, as work-issues does (see cj doc work-issues), with
  :semantic standing for the semantic turn. It has no :waves, since the
  conflicts of the issues not planned are unknown, so work-issues --plan and
  --from refuse it. With --durable (cj run
  plan-issues --durable ...), each plan is a step of the durable run, the run
  stops with an error holding the result, and cj resume ID plans only what
  did not finish, counting what interrupted plans spent against the budget;
  without it, :stopped has a :hint instead of :continue. --wait-for-reset
  waits for the limit to reset, as in work-issues, and then runs the
  interrupted turn again and starts the rest.

  Returns:

     {:issues [99 101 104 113 114] :concurrency 2
      :waves [[99 114] [113 101] [104]]  ; not when a usage limit stopped the run
      :edges [{:issues [101 104] :kind :files :files [\"src/a.clj\"]
               :merge-friendly [] :conflicting [\"src/a.clj\"]}
              {:issues [99 113] :kind :depends :reason \"#113 depends on #99\"}
              {:issues [104] :pr 120 :kind :open-pr :files [\"docs/API.md\"]}
              {:issues [113 114] :kind :semantic :reason \"...\"}]
      :plans {99 {...} ...}            ; plan-issue results by issue
      :semantic {:status :completed :provider :claude :cost-usd 0.1}
      :merge-friendly [\"CHANGELOG.md\"]
      :cost-usd 0.62                   ; every turn together
      :budget {:limit 2M :spent 0.62M} ; only with a budget; BigDecimal
      :stopped {...}                   ; only when a usage limit stopped the run
      :warnings []}

  Save it to a file and run the waves with cj run work-issues --plan FILE.
  cj run plan-issues --from FILE [--concurrency N] rebuilds file edges and
  waves using current merge-friendly config, without GitHub or provider calls.
  Concurrency defaults to the saved value, then 2. Replay preserves plans,
  historical costs (including each plan's :cost-usd), dependency and semantic
  edges, and uses saved open-PR snapshots, which may be stale. Legacy results
  warn about omitted overlaps that cannot be recovered. Replay adds no spend.
  --from cannot be combined with issue numbers or --label, and refuses the
  result of a run a usage limit stopped.
  The plans and edges are provider output and predictions; check them."
  {:cj/args [{:name :issue :type :int :positional true :rest true :doc "Issue numbers"}
             {:name :from :type :string :doc "Recompute waves from saved EDN without external calls"}
             {:name :label :type :string :doc "Also plan the open issues with this label"}
             {:name :concurrency :type :int :doc "Issues per wave, and planning turns run at once"}
             {:name :provider :type :keyword :doc "claude or codex; overrides the tier's provider"}
             {:name :repo :type :string :doc "OWNER/REPO when not the current repository"}
             {:name :model :type :string :doc "Provider model name; overrides the tier's model"}
             {:name :user-settings :type :boolean :doc "Load the user's personal Claude settings or Codex config in the turns"}
             {:name :ambient :type :boolean :doc "Run the turns with the machine's ambient context instead of hermetic"}
             {:name :budget-usd :type :number :doc "Spend cap in US dollars for all the turns together"}
             {:name :wait-for-reset :type :boolean :doc "At a provider usage limit, wait for it to reset (up to 6 hours) instead of stopping"}]
   :cj/tier :fast
   :cj/examples ["cj run plan-issues 99 101 104 > plan.edn"
                 "cj run plan-issues --label ready --concurrency 3"
                 "cj run plan-issues --from plan.edn --concurrency 3"
                 "cj run plan-issues 17 18 --provider codex --budget-usd 2"
                 "cj run plan-issues --durable --label ready --wait-for-reset"]}
  (:require [cj.recipes.plan-issue :as plan-issue]
            [cj.recipes.work-issue :as work-issue]
            [clajent.cli.config :as config]
            [clajent.cli.runs :as runs]
            [clajent.cli.turn :as turn]
            [clajent.gh :as gh]
            [clajent.run :as run]
            [clajent.task :as task]
            [clojure.string :as str]
            [clojure.edn :as edn]
            [clojure.java.io :as io]))

(def default-merge-friendly ["CHANGELOG.md"])

(defn merge-friendly-fn
  "Literal entries match exactly or by /ENTRY suffix. Globs use Java NIO glob
  syntax against repository-relative paths: * stays within a directory, **
  crosses directories, and ? matches one character."
  [entries]
  (when-not (and (sequential? entries)
                 (every? #(and (string? %) (not (str/blank? %))) entries))
    (throw (ex-info ":merge-friendly must be a sequence of nonblank strings"
                    {:kind :invalid-input :argument :merge-friendly})))
  (let [matchers
        (mapv (fn [entry]
                (if (re-find #"[?*\[{}]" entry)
                  (try
                    (let [matcher (.getPathMatcher (java.nio.file.FileSystems/getDefault)
                                                   (str "glob:" entry))]
                      (fn [path] (.matches matcher (.toPath (io/file path)))))
                    (catch Exception e
                      (throw (ex-info (str "Invalid merge-friendly glob: " entry)
                                      {:kind :invalid-input :argument :merge-friendly} e))))
                  (fn [path] (or (= path entry) (str/ends-with? path (str "/" entry))))))
              entries)]
    (fn [path] (boolean (some #(% path) matchers)))))

(defn- merge-friendly-entries [cwd]
  (or (first (config/recipe-option (config/load-config cwd) "plan-issues" :merge-friendly))
      default-merge-friendly))

(defn- classify [edge friendly?]
  (assoc edge :merge-friendly (vec (filter friendly? (:files edge)))
              :conflicting (vec (remove friendly? (:files edge)))))

(defn- blocking? [edge]
  (or (not (#{:files :open-pr} (:kind edge)))
      (not (contains? edge :conflicting))
      (seq (:conflicting edge))))

(def ^:private depends-pattern
  #"(?i)\b(?:depends\s+on|after|blocked\s+by)((?:\s*(?:,|and|&)?\s*#\d+)+)")

(defn depends-on
  "Issue numbers an issue view says it depends on, in its body or comments:
  \"Depends on #N\", \"after #N\" or \"blocked by #N\", each followed by one or
  more #N separated by commas or and."
  [view]
  (let [texts (cons (get view "body") (map #(get % "body") (get view "comments")))]
    (set (for [text texts
               :when (string? text)
               [_ refs] (re-seq depends-pattern text)
               [_ n] (re-seq #"#(\d+)" refs)]
           (parse-long n)))))

(defn- pairs [xs] (for [[i a] (map-indexed vector xs), b (drop (inc i) xs)] [a b]))

(defn- shared [files other]
  (let [other (set other)] (vec (distinct (filter other files)))))

(defn computed-edges
  "Edges between issues (in order) from files, a map of issue to predicted
  paths; depends, a map of issue to the issues it depends on; prs, a seq of
  {:pr :head :files}; and friendly?, the merge-friendly path predicate."
  [issues {:keys [files depends prs friendly?] :or {friendly? (constantly false)}}]
  (let [planned (set issues)]
    (vec (concat
          (for [[a b] (pairs issues)
                :let [paths (shared (get files a) (get files b))]
                :when (seq paths)]
            (classify {:issues [a b] :kind :files :files paths} friendly?))
          (for [n issues, m (sort (get depends n))
                :when (and (planned m) (not= m n))]
            {:issues [m n] :kind :depends :reason (str "#" n " depends on #" m)})
          (for [n issues, {:keys [pr head] pr-files :files} prs
                :when (not (str/starts-with? (str head) (str "issue-" n "-")))
                :let [paths (vec (remove friendly? (shared (get files n) pr-files)))]
                :when (seq paths)]
            {:issues [n] :pr pr :kind :open-pr :files paths})))))

(defn semantic-edges
  "Edges from the semantic turn's data: pairs of two different planned issues,
  once each, leaving out pairs already joined by one of edges."
  [issues edges data]
  (let [planned (set issues)
        joined (set (for [{pair :issues} (filter blocking? edges) :when (= 2 (count pair))] (set pair)))]
    (->> (get data "edges")
         (filter map?)
         (keep (fn [{pair "issues" reason "reason"}]
                 (when (and (sequential? pair) (= 2 (count pair)) (every? planned pair) (apply not= pair)
                            (not (joined (set pair))))
                   {:issues (vec (sort pair)) :kind :semantic :reason (str reason)})))
         (reduce (fn [acc e] (if (some #(= (:issues %) (:issues e)) acc) acc (conj acc e))) []))))

(defn- levels
  "issue -> level: at least (min-level issue), and after every issue it comes
  after per before (issue -> set of issues). Throws on a cycle."
  [issues before min-level]
  (loop [level {} remaining issues]
    (if (empty? remaining)
      level
      (let [ready (filter #(every? level (before %)) remaining)]
        (when (empty? ready)
          (throw (ex-info "The issues' dependencies form a cycle"
                          {:kind :invalid-input :cycle (vec remaining)})))
        (recur (into level (for [n ready]
                             [n (apply max (min-level n) (map #(inc (level %)) (before n)))]))
               (remove (set ready) remaining))))))

(defn waves
  "Issues ordered into waves: levels by :depends edges (an issue with an
  :open-pr edge no earlier than level 1), each level split, in issue order,
  into groups of at most concurrency with no :files or :semantic edge inside."
  [issues edges concurrency]
  (let [edges (filter blocking? edges)
        before (reduce (fn [m {[a b] :issues}] (update m b (fnil conj #{}) a))
                       {} (filter #(= :depends (:kind %)) edges))
        in-flight (set (mapcat :issues (filter #(= :open-pr (:kind %)) edges)))
        conflict (set (for [{kind :kind [a b] :issues} edges
                            :when (#{:files :semantic} kind)
                            p [[a b] [b a]]]
                        p))
        level (levels issues #(get before % #{}) #(if (in-flight %) 1 0))
        place (fn [groups n]
                (if-let [i (first (keep-indexed (fn [i g]
                                                  (when (and (< (count g) concurrency)
                                                             (not-any? #(conflict [n %]) g))
                                                    i))
                                                groups))]
                  (update groups i conj n)
                  (conj groups [n])))]
    (vec (for [l (sort (distinct (vals level)))
               group (reduce place [] (filter #(= l (level %)) issues))]
           group))))

(defn check-dependencies!
  "Throw :invalid-input when depends (issue -> issues it depends on) forms a
  cycle among issues; run before any turn so a cycle costs nothing."
  [issues depends]
  (waves issues (computed-edges issues {:depends depends}) 1)
  nil)

(def semantic-schema
  "Output schema of the semantic turn, in Codex's strict form."
  {"type" "object"
   "additionalProperties" false
   "required" ["edges"]
   "properties"
   {"edges" {"type" "array"
             "items" {"type" "object"
                      "additionalProperties" false
                      "required" ["issues" "reason"]
                      "properties" {"issues" {"type" "array" "items" {"type" "integer"}}
                                    "reason" {"type" "string"}}}}}})

(defn- edge-line [{:keys [issues kind files reason pr merge-friendly conflicting]}]
  (str "- " (str/join " " (map #(str "#" %) issues)) (when pr (str " and open PR #" pr)) " " (name kind)
       (when (seq files) (str ": " (str/join ", " files)))
       (when (= kind :files) (str " (merge-friendly: " (pr-str merge-friendly)
                                 "; conflicting: " (pr-str conflicting) ")"))
       (when reason (str ": " reason))))

(defn semantic-prompt
  "The semantic turn's prompt over plans (issue -> plan-issue result) and the
  computed edges."
  [issues plans edges]
  (str "These are implementation plans for GitHub issues in the current repository. "
       "Issues are worked concurrently, each on its own branch, unless an edge keeps them apart. "
       "The edges below were computed from the files the plans share, dependencies the issues "
       "state, and files open pull requests change.\n\n"
       "Find pairs of issues that would conflict if worked at the same time and that the edges "
       "miss: two plans changing the same behavior, data format, interface or documentation in "
       "different files, or one plan relying on what another changes. Read the code where it "
       "helps; do not modify anything. Friendly-only file edges are informational and do not keep issues apart. Return only pairs not already joined by a blocking edge, each "
       "with the two issue numbers and the reason. Return an empty list when there are none.\n\n"
       "Plans:\n\n"
       (str/join "\n\n"
                 (for [n issues
                       :let [{:keys [title plan]} (get plans n)]]
                   (str "Issue #" n ": " title "\n"
                        (if (map? plan)
                          (str "Summary: " (get plan "summary") "\n"
                               "Files: " (str/join ", " (get plan "files")) "\n"
                               "Steps:\n"
                               (str/join "\n" (for [{:strs [title detail]} (get plan "steps")]
                                                (str "- " title ": " (str/replace (str detail) "\n" " ")))))
                          "No plan."))))
       "\n\nComputed edges:\n"
       (if (seq edges) (str/join "\n" (map edge-line edges)) "none")))

(defn label-issues
  "Numbers of the open issues with label, lowest first."
  [cwd repo label]
  (->> (gh/issue-list (cond-> {:cwd cwd :labels [label] :state "open" :limit 100 :fields ["number"]}
                        repo (assoc :repo repo)))
       (map #(get % "number"))
       sort
       vec))

(defn open-prs
  "Open pull requests as {:pr :head :files}, files from gh pr diff --name-only.
  Returns [prs warnings]; a diff that cannot be read is left out with a warning."
  [cwd repo]
  (let [prs (gh/pr-list (cond-> {:cwd cwd :state "open" :limit 100 :fields ["number" "headRefName"]}
                          repo (assoc :repo repo)))]
    (reduce (fn [[acc warnings] pr]
              (let [n (get pr "number")]
                (try
                  (let [out (:out (gh/run (cond-> ["pr" "diff" (str n) "--name-only"] repo (into ["--repo" repo]))
                                          {:cwd cwd}))]
                    [(conj acc {:pr n :head (get pr "headRefName")
                                :files (vec (remove str/blank? (map str/trim (str/split-lines out))))})
                     warnings])
                  (catch Exception e
                    [acc (conj warnings (str "Could not read the files of open PR #" n ": " (ex-message e)))]))))
            [[] []]
            prs)))

(defn- plan-one [cwd opts ctx [issue view]]
  (let [where {:issue issue :title (get view "title")}
        budget (:budget opts)]
    (try
      ;; The checks are inside the task, so a durable run that stored this
      ;; issue's plan returns it without them (see clajent.cli.turn/item!).
      ;; A read-only turn left no partial edits, so an interrupted plan starts afresh.
      (turn/item! ctx [:plan issue] {:issue issue} budget
                  (fn [_]
                    (when-let [error (turn/stop-error (:limit opts))]
                      (throw (turn/skip (merge where (turn/not-started error)))))
                    (turn/with-hold
                     budget #(throw (turn/skip (assoc where :status :failed :error %)))
                     (fn [hold]
                       (dissoc (plan-issue/plan! cwd view (assoc opts :issue issue :budget hold)) :budget)))))
      (catch Throwable e
        (assoc where :status :failed
               :error (cond-> {:class (.getName (class e)) :message (or (ex-message e) "")}
                        (ex-data e) (assoc :data (ex-data e))))))))

(defn plan-all!
  "plan-issue results for [issue view] pairs, concurrency at a time, in order.
  In a durable cj run (clajent.cli.runs/context) each plan is a step of that
  run. Each plan whose turn starts holds its share of opts' :budget (see
  clajent.cli.turn/reserve!)."
  [cwd pairs concurrency opts]
  (turn/expect! (:budget opts) (count pairs))
  (let [plan #(task/map! % {:concurrency concurrency} (partial plan-one cwd opts) pairs)]
    (if-let [ctx (runs/context)]
      (plan ctx)
      (let [record (run/run! {:name "plan-issues" :input (mapv first pairs)} plan)]
        (when-not (= :completed (:status record))
          (throw (ex-info "plan-issues run did not complete" {:kind :run-failed :run (select-keys record [:status :error])})))
        (:value record)))))

(defn semantic!
  "Run the semantic turn; returns {:report :edges}. Fewer than two plans skip it."
  [cwd issues plans edges opts]
  ;; A run stopped at a usage limit starts no turn, budget or not.
  (if (< (count (filter #(map? (:plan (get plans %))) issues)) 2)
    {:report {:status :skipped} :edges []}
    (if-let [error (turn/stop-error (:limit opts))]
      {:report (turn/not-started error) :edges []}
      (if (turn/exhausted? (:budget opts))
        {:report {:status :failed :error (turn/budget-error (:budget opts))} :edges []}
        (let [{:keys [status cost-usd] {:keys [provider result]} :turn}
              (plan-issue/read-only-turns! cwd (semantic-prompt issues plans edges) semantic-schema opts)]
          {:report (cond-> {:status status :provider provider :cost-usd cost-usd}
                     (:error result) (assoc :error (:error result)))
           :edges (if (= :completed status) (semantic-edges issues edges (:data result)) [])})))))

(def max-concurrency "task/map!'s limit." 256)

(defn- live! [{:keys [repo provider model tier user-settings ambient budget-usd concurrency label entries friendly? wait-for-reset] issues :issue}]
  (let [cwd (System/getProperty "user.dir")
        fragment (config/tier tier {:provider provider :model model})
        budget (turn/budget (config/budget-usd "plan-issues" tier budget-usd))]
    (turn/check-provider! (:provider fragment))
    (let [numbers (vec (distinct (concat issues (when label (label-issues cwd repo label)))))]
      (when (empty? numbers)
        (throw (ex-info "Give issue numbers or --label with open issues" {:kind :invalid-input :argument :issue})))
      (let [views (mapv #(work-issue/issue-view % cwd repo) numbers)
            depends (zipmap numbers (map depends-on views))
            _ (check-dependencies! numbers depends)
            opts {:fragment fragment :tier tier :budget budget :ambient ambient
                  :user-settings (config/user-settings? "plan-issues" user-settings)
                  :limit (turn/usage-limit wait-for-reset)}
            ;; The plans leave a share for the semantic turn that can follow them.
            _ (when (< 1 (count numbers)) (turn/expect! budget 1))
            results (plan-all! cwd (mapv vector numbers views) concurrency opts)
            plans (zipmap numbers results)
            [prs pr-warnings] (open-prs cwd repo)
            edges (computed-edges numbers {:files (into {} (for [r results] [(:issue r) (get-in r [:plan "files"])]))
                                           :depends depends
                                           :prs prs
                                           :friendly? friendly?})
            semantic (semantic! cwd numbers plans edges opts)
            edges (into edges (:edges semantic))
            unplanned (remove #(map? (:plan (get plans %))) numbers)
            ;; The semantic turn counts as the item :semantic when it was not skipped.
            stopped (turn/stop-report (cond-> (vec results)
                                        (not= :skipped (:status (:report semantic)))
                                        (conj (assoc (:report semantic) :issue :semantic)))
                                      :issue (runs/id)
                                      (str "Run it again to continue; with --durable a stopped run keeps what"
                                           " finished and continues with cj resume ID"))]
        (turn/finish!
         "plan-issues"
         (turn/with-budget
          (cond-> {:issues numbers :concurrency concurrency
                   :edges edges
                   :plans plans
                   :open-prs prs
                   :semantic (:report semantic)
                   :merge-friendly (vec entries)
                   :cost-usd (reduce + 0 (keep :cost-usd (conj results (:report semantic))))
                   :warnings (vec (concat (for [n unplanned] (str "No plan for #" n "; its file conflicts are unknown"))
                                          pr-warnings
                                          (when-not (#{:completed :skipped} (:status (:report semantic)))
                                            ["The semantic check did not complete; only the computed edges are used"])))}
            ;; The issues a usage limit kept from planning have unknown conflicts.
            (not stopped) (assoc :waves (waves numbers edges concurrency))
            stopped (assoc :stopped stopped))
          budget (cons (:provider fragment) (keep :provider results))))))))

(defn- concurrency! [n]
  (when-not (and (integer? n) (<= 1 n max-concurrency))
    (throw (ex-info (str "--concurrency must be from 1 to " max-concurrency)
                    {:kind :invalid-input :argument :concurrency})))
  n)

(defn- read-saved [cwd path]
  (try
    (with-open [r (java.io.PushbackReader. (io/reader (if (.isAbsolute (io/file path))
                                                                    (io/file path) (io/file cwd path))))]
      (let [saved (edn/read {:eof nil} r)
            issues (:issues saved)
            paths? #(and (sequential? %) (every? string? %))]
        (when-not
          (and (map? saved) (vector? issues) (seq issues)
               (every? pos-int? issues) (= (count issues) (count (distinct issues)))
               (map? (:plans saved))
               (every? (fn [n]
                         (let [result (get-in saved [:plans n])]
                           (and (map? result)
                                (or (nil? (:plan result))
                                    (and (map? (:plan result))
                                         (paths? (get-in result [:plan "files"])))))))
                       issues)
               (vector? (:edges saved))
               (every? (fn [e]
                         (and (map? e) (#{:files :depends :semantic :open-pr} (:kind e))
                              (vector? (:issues e))
                              (= (if (= :open-pr (:kind e)) 1 2) (count (:issues e)))
                              (every? (set issues) (:issues e))
                              (or (not (#{:files :open-pr} (:kind e))) (paths? (:files e)))))
                       (:edges saved))
               (or (not (contains? saved :open-prs))
                   (and (vector? (:open-prs saved))
                        (every? #(and (map? %) (pos-int? (:pr %)) (paths? (:files %)))
                                (:open-prs saved))))
               (= ::eof (edn/read {:eof ::eof} r)))
          (throw (ex-info "Expected a plan-issues result with :issues, :plans and :edges" {})))
        (when (or (= :interrupted (:status saved)) (contains? saved :stopped))
          (throw (ex-info (str "It is the result of a run a usage limit stopped, with issues not planned;"
                               " continue that run or plan them again")
                          {})))
        saved))
    (catch Exception e
      (throw (ex-info (str "Cannot replay " path ": " (ex-message e))
                      {:kind :invalid-input :argument :from :file path} e)))))

(defn- replay [cwd {:keys [from concurrency entries friendly?]}]
  (let [saved (read-saved cwd from)
        concurrency (concurrency! (or concurrency (:concurrency saved) 2))
        issues (:issues saved)
        legacy? (not (contains? saved :open-prs))
        relaxed? (some #(and (= :files (:kind %))
                             (blocking? %)
                             (not (blocking? (classify % friendly?))))
                       (:edges saved))
        edges (into (computed-edges issues
                                    {:files (into {} (for [[n r] (:plans saved)]
                                                       [n (get-in r [:plan "files"])]))
                                     :prs (:open-prs saved) :friendly? friendly?})
                    (keep (fn [e]
                            (case (:kind e)
                              (:depends :semantic) e
                              :open-pr (when legacy? (classify e friendly?))
                              nil))
                          (:edges saved)))]
    (assoc saved :concurrency concurrency :merge-friendly (vec entries)
           :edges edges :waves (waves issues edges concurrency)
           :warnings (vec (distinct (concat (:warnings saved)
                                            (when relaxed?
                                              ["Replay relaxed blocking file edges: those pairs were excluded from semantic analysis; missing semantic conflicts cannot be recovered without new planning."])
                                            (when legacy?
                                              ["Legacy result: omitted open-PR overlaps and semantic conflicts cannot be recovered without new planning."])))))))

(defn -main [{:keys [from label] issues :issue :as opts}]
  (when (and from (or (seq issues) label))
    (throw (ex-info "--from cannot be combined with issue numbers or --label"
                    {:kind :invalid-input :argument :from})))
  (let [cwd (System/getProperty "user.dir")
        entries (merge-friendly-entries cwd)
        opts (assoc opts :entries entries :friendly? (merge-friendly-fn entries))]
    (if from
      (replay cwd opts)
      (live! (assoc opts :concurrency (concurrency! (or (:concurrency opts) 2)))))))
