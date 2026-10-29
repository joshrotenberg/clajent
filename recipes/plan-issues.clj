(ns cj.recipes.plan-issues
  "Plan several GitHub issues and order them into waves that can be worked concurrently; print the result as EDN. Changes nothing.

  Run from a checkout of the repository. The recipe:

  1. Reads each issue and its comments with gh: the issues given, then the
     open issues with --label NAME (up to 100, lowest number first).
  2. Runs the plan-issue turn for each issue (see cj doc plan-issue),
     --concurrency at a time (default 2). The turns are read-only. A failed
     plan does not stop the others; its issue has no predicted files and the
     result warns.
  3. Computes edges between the issues in code:
     - :files, paths that two plans both predict, leaving out merge-friendly
       paths, where concurrent changes usually merge cleanly. They are
       CHANGELOG.md unless :recipes plan-issues {:merge-friendly [...]} in
       cj.edn names others; an entry matches a path equal to it or ending in
       /ENTRY.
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

  Returns:

     {:issues [99 101 104 113 114] :concurrency 2
      :waves [[99 114] [113 101] [104]]
      :edges [{:issues [101 104] :kind :files :files [\"src/a.clj\"]}
              {:issues [99 113] :kind :depends :reason \"#113 depends on #99\"}
              {:issues [104] :pr 120 :kind :open-pr :files [\"docs/API.md\"]}
              {:issues [113 114] :kind :semantic :reason \"...\"}]
      :plans {99 {...} ...}            ; plan-issue results by issue
      :semantic {:status :completed :provider :claude :cost-usd 0.1}
      :merge-friendly [\"CHANGELOG.md\"]
      :cost-usd 0.62                   ; every turn together
      :budget {:limit 2M :spent 0.62M} ; only with a budget; BigDecimal
      :warnings []}

  Save it to a file and run the waves with cj run work-issues --plan FILE.
  The plans and edges are provider output and predictions; check them."
  {:cj/args [{:name :issue :type :int :positional true :rest true :doc "Issue numbers"}
             {:name :label :type :string :doc "Also plan the open issues with this label"}
             {:name :concurrency :type :int :default 2 :doc "Issues per wave, and planning turns run at once"}
             {:name :provider :type :keyword :doc "claude or codex; overrides the tier's provider"}
             {:name :repo :type :string :doc "OWNER/REPO when not the current repository"}
             {:name :model :type :string :doc "Provider model name; overrides the tier's model"}
             {:name :user-settings :type :boolean :doc "Load the user's personal Claude settings or Codex config in the turns"}
             {:name :ambient :type :boolean :doc "Run the turns with the machine's ambient context instead of hermetic"}
             {:name :budget-usd :type :number :doc "Spend cap in US dollars for all the turns together"}]
   :cj/tier :default
   :cj/examples ["cj run plan-issues 99 101 104 > plan.edn"
                 "cj run plan-issues --label ready --concurrency 3"
                 "cj run plan-issues 17 18 --provider codex --budget-usd 2"]}
  (:require [cj.recipes.plan-issue :as plan-issue]
            [cj.recipes.work-issue :as work-issue]
            [clajent.cli.config :as config]
            [clajent.cli.turn :as turn]
            [clajent.gh :as gh]
            [clajent.run :as run]
            [clajent.task :as task]
            [clojure.string :as str]))

(def default-merge-friendly ["CHANGELOG.md"])

(defn merge-friendly-fn
  "A predicate over paths for entries: true when a path equals an entry or ends
  in /ENTRY."
  [entries]
  (fn [path] (boolean (some #(or (= path %) (str/ends-with? path (str "/" %))) entries))))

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

(defn- shared [files other friendly?]
  (let [other (set other)] (vec (remove friendly? (filter other files)))))

(defn computed-edges
  "Edges between issues (in order) from files, a map of issue to predicted
  paths; depends, a map of issue to the issues it depends on; prs, a seq of
  {:pr :head :files}; and friendly?, the merge-friendly path predicate."
  [issues {:keys [files depends prs friendly?] :or {friendly? (constantly false)}}]
  (let [planned (set issues)]
    (vec (concat
          (for [[a b] (pairs issues)
                :let [paths (shared (get files a) (get files b) friendly?)]
                :when (seq paths)]
            {:issues [a b] :kind :files :files paths})
          (for [n issues, m (sort (get depends n))
                :when (and (planned m) (not= m n))]
            {:issues [m n] :kind :depends :reason (str "#" n " depends on #" m)})
          (for [n issues, {:keys [pr head] pr-files :files} prs
                :when (not (str/starts-with? (str head) (str "issue-" n "-")))
                :let [paths (shared (get files n) pr-files friendly?)]
                :when (seq paths)]
            {:issues [n] :pr pr :kind :open-pr :files paths})))))

(defn semantic-edges
  "Edges from the semantic turn's data: pairs of two different planned issues,
  once each, leaving out pairs already joined by one of edges."
  [issues edges data]
  (let [planned (set issues)
        joined (set (for [{pair :issues} edges :when (= 2 (count pair))] (set pair)))]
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
  (let [before (reduce (fn [m {[a b] :issues}] (update m b (fnil conj #{}) a))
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

(defn- edge-line [{:keys [issues kind files reason pr]}]
  (str "- " (str/join " " (map #(str "#" %) issues)) (when pr (str " and open PR #" pr)) " " (name kind)
       (when (seq files) (str ": " (str/join ", " files)))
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
       "helps; do not modify anything. Return only pairs not already joined by an edge, each "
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
  (try
    (if (turn/exhausted? (:budget opts))
      {:issue issue :title (get view "title") :status :failed :error (turn/budget-error (:budget opts))}
      (task/run! ctx {:key [:plan issue] :input {:issue issue}}
                 (fn [_] (dissoc (plan-issue/plan! cwd view (assoc opts :issue issue)) :budget))))
    (catch Throwable e
      {:issue issue :title (get view "title") :status :failed
       :error (cond-> {:class (.getName (class e)) :message (or (ex-message e) "")}
                (ex-data e) (assoc :data (ex-data e)))})))

(defn plan-all!
  "plan-issue results for [issue view] pairs, concurrency at a time, in order."
  [cwd pairs concurrency opts]
  (let [record (run/run! {:name "plan-issues" :input (mapv first pairs)}
                         (fn [ctx] (task/map! ctx {:concurrency concurrency} (partial plan-one cwd opts) pairs)))]
    (when-not (= :completed (:status record))
      (throw (ex-info "plan-issues run did not complete" {:kind :run-failed :run (select-keys record [:status :error])})))
    (:value record)))

(defn semantic!
  "Run the semantic turn; returns {:report :edges}. Fewer than two plans skip it."
  [cwd issues plans edges opts]
  (if (< (count (filter #(map? (:plan (get plans %))) issues)) 2)
    {:report {:status :skipped} :edges []}
    (if (turn/exhausted? (:budget opts))
      {:report {:status :failed :error (turn/budget-error (:budget opts))} :edges []}
      (let [{:keys [provider result]} (plan-issue/read-only-turn!
                                       cwd (semantic-prompt issues plans edges) semantic-schema opts)]
        {:report (cond-> {:status (:status result) :provider provider :cost-usd (:cost-usd result)}
                   (:error result) (assoc :error (:error result)))
         :edges (if (= :completed (:status result)) (semantic-edges issues edges (:data result)) [])}))))

(def max-concurrency "task/map!'s limit." 256)

(defn -main [{:keys [repo provider model tier user-settings ambient budget-usd concurrency label] issues :issue}]
  (let [cwd (System/getProperty "user.dir")
        fragment (config/tier tier {:provider provider :model model})
        budget (turn/budget (config/budget-usd "plan-issues" tier budget-usd))]
    (turn/check-provider! (:provider fragment))
    (when-not (<= 1 concurrency max-concurrency)
      (throw (ex-info (str "--concurrency must be from 1 to " max-concurrency)
                      {:kind :invalid-input :argument :concurrency :concurrency concurrency})))
    (let [numbers (vec (distinct (concat issues (when label (label-issues cwd repo label)))))]
      (when (empty? numbers)
        (throw (ex-info "Give issue numbers or --label with open issues" {:kind :invalid-input :argument :issue})))
      (let [views (mapv #(work-issue/issue-view % cwd repo) numbers)
            depends (zipmap numbers (map depends-on views))
            _ (check-dependencies! numbers depends)
            opts {:fragment fragment :tier tier :budget budget :ambient ambient
                  :user-settings (config/user-settings? "plan-issues" user-settings)}
            results (plan-all! cwd (mapv vector numbers views) concurrency opts)
            plans (zipmap numbers results)
            entries (or (first (config/recipe-option (config/load-config cwd) "plan-issues" :merge-friendly))
                        default-merge-friendly)
            [prs pr-warnings] (open-prs cwd repo)
            edges (computed-edges numbers {:files (into {} (for [r results] [(:issue r) (get-in r [:plan "files"])]))
                                           :depends depends
                                           :prs prs
                                           :friendly? (merge-friendly-fn entries)})
            semantic (semantic! cwd numbers plans edges opts)
            edges (into edges (:edges semantic))
            unplanned (remove #(map? (:plan (get plans %))) numbers)]
        (turn/with-budget
         {:issues numbers :concurrency concurrency
          :waves (waves numbers edges concurrency)
          :edges edges
          :plans plans
          :semantic (:report semantic)
          :merge-friendly (vec entries)
          :cost-usd (reduce + 0 (keep :cost-usd (conj results (:report semantic))))
          :warnings (vec (concat (for [n unplanned] (str "No plan for #" n "; its file conflicts are unknown"))
                                 pr-warnings
                                 (when-not (#{:completed :skipped} (:status (:report semantic)))
                                   ["The semantic check did not complete; only the computed edges are used"])))}
         budget (cons (:provider fragment) (keep :provider results)))))))
