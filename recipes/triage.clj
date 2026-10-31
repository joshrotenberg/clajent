(ns cj.recipes.triage
  "Propose labels for open GitHub issues and flag likely duplicates; print the proposals and the gh commands that would apply them as EDN. Changes nothing.

  Run from a checkout of the repository. The recipe:

  1. Reads the repository's labels (name and description) and up to --limit
     open issues (default 50, newest first) with gh: all of them, those with
     --label NAME, or with --unlabeled those with no label. Issues are
     triaged oldest first.
  2. Splits the issues into batches of at most 20 issues and 40,000
     characters of issue text, each body cut to 4,000 characters
     (batch-issues, batch-chars and body-chars), and runs one structured
     turn per batch, one after another, in the current directory. The turns
     use :fast by default (--tier overrides). The prompt carries the issue
     text (the recipe reads it; the turn does not call gh), the repository's
     labels and, when there is more than one batch, the number and title of
     every issue read, so duplicates across batches can be found. The labels
     and that index are not counted in the 40,000 characters, so every prompt
     is longer by their size. The turn may read the code to judge area and
     size, with the #{:read} capabilities (see cj doc
     clajent.cli.turn/capability-table): Claude gets Read, Grep and Glob with
     dontAsk, no MCP servers and the deny-writes PreToolUse hook; Codex gets
     the read-only sandbox with never approval, no web search, connectors or
     sub-agents, and the git repository check skipped (:hooks :unsupported).
     Turns are hermetic unless --ambient (see cj doc work-issue);
     --user-settings, or :recipes triage {:user-settings true} in the user's
     ~/.config/cj/cj.edn, loads the user's provider settings.
     --budget-usd N, or :budget-usd under :recipes triage or on the tier in
     the user's cj.edn, caps the spend of all the turns together; a batch that
     would start after it is spent fails with :error {:kind :budget}.
     A Claude turn gets 60 turns. --max-turns N, or :recipes triage
     {:max-turns N} in a user or project cj.edn, sets another limit from 3 to
     200; Codex has no turn limit. A batch whose turn reaches it fails with
     error kind :max-turns and keeps the turn's last text as :text, and the
     result has a :hint naming both settings.
  3. Keeps, per issue, labels that exist in the repository (matched without
     case and written as the repository has them) and a duplicate_of that
     names another issue read, and returns:

     {:issues [12 14 15]               ; issues read, oldest first
      :labels [\"bug\" \"docs\" ...]       ; the repository's labels
      :triage [{\"number\" 12 \"title\" \"...\"
                \"kind\" \"bug\"           ; bug, feature, docs, chore or question
                \"area\" \"cli\"
                \"priority\" \"high\"      ; high, medium or low
                \"size\" \"small\"         ; small, medium or large
                \"labels\" [\"bug\"]       ; only labels the repository has
                \"duplicate_of\" nil     ; or the number of another issue read
                \"reason\" \"...\"}]
      :commands [\"gh issue edit 12 --add-label bug\"]
      :dropped [{:issue 14 :labels [\"perf\"]}] ; proposed labels the repository lacks
      :batches [{:issues [12 14 15] :status :completed :provider :claude
                 :hooks :attached :denied {:count 0 :last nil} :cost-usd 0.1}]
      :provider :claude :tier :fast
      :cost-usd 0.1
      :budget {:limit 1M :spent 0.1M}  ; only with a budget; BigDecimal
      :warnings []}

  :commands holds one gh issue edit per issue with proposed labels it does
  not have yet (with --repo when given), for the caller to run or not. gh
  reads --add-label values as comma-separated, so a label with a comma or a
  double quote is left out of :commands with a warning. Nothing marks
  duplicates. A failed batch, or one whose turn throws, does not stop the
  others; its issues get no proposal and the result warns, as it does for an
  issue a turn left out and for a repository with no labels.

  The proposals are provider output. Check them before running the commands."
  {:cj/args [{:name :repo :type :string :doc "OWNER/REPO when not the current repository"}
             {:name :label :type :string :doc "Only open issues with this label"}
             {:name :limit :type :int :default 50 :doc "Most open issues to read, newest first"}
             {:name :unlabeled :type :boolean :doc "Only open issues with no label"}
             {:name :provider :type :keyword :doc "claude or codex; overrides the tier's provider"}
             {:name :model :type :string :doc "Provider model name; overrides the tier's model"}
             {:name :user-settings :type :boolean :doc "Load the user's personal Claude settings or Codex config in the turns"}
             {:name :ambient :type :boolean :doc "Run the turns with the machine's ambient context instead of hermetic"}
             {:name :budget-usd :type :number :doc "Spend cap in US dollars for all the turns together"}
             {:name :max-turns :type :int :doc "Most turns for each Claude turn, from 3 to 200; default 60"}]
   :cj/tier :fast
   :cj/capabilities #{:read}
   :cj/examples ["cj run triage"
                 "cj run triage --unlabeled --limit 20"
                 "cj run triage --label needs-triage --repo owner/name"
                 "cj run triage --provider codex --budget-usd 1"]}
  (:require [clajent.cli.config :as config]
            [clajent.cli.hooks :as hooks]
            [clajent.cli.turn :as turn]
            [clajent.gh :as gh]
            [clojure.string :as str]))

(def body-chars "Characters of each issue body the prompt keeps." 4000)
(def batch-chars "Characters of issue text in one turn's prompt, at most." 40000)
(def batch-issues "Issues in one turn, at most." 20)
(def max-limit "Largest --limit." 500)

;; Strict form, as Codex requires: every object sets additionalProperties
;; false and lists all of its properties in required.
(def schema
  {"type" "object"
   "additionalProperties" false
   "required" ["issues"]
   "properties"
   {"issues" {"type" "array"
              "items" {"type" "object"
                       "additionalProperties" false
                       "required" ["number" "kind" "area" "priority" "size" "labels" "duplicate_of" "reason"]
                       "properties" {"number" {"type" "integer"}
                                     "kind" {"type" "string" "enum" ["bug" "feature" "docs" "chore" "question"]}
                                     "area" {"type" "string"}
                                     "priority" {"type" "string" "enum" ["high" "medium" "low"]}
                                     "size" {"type" "string" "enum" ["small" "medium" "large"]}
                                     "labels" {"type" "array" "items" {"type" "string"}}
                                     "duplicate_of" {"type" ["integer" "null"]}
                                     "reason" {"type" "string"}}}}}})

(defn- label-names [issue] (keep #(get % "name") (get issue "labels")))

(defn issue-text
  "One issue as the prompt shows it: number, title, current labels and the
  body cut to body-chars."
  [issue]
  (let [body (str/trim (str (get issue "body")))
        labels (label-names issue)]
    (str "Issue #" (get issue "number") ": " (get issue "title") "\n"
         "Labels: " (if (seq labels) (str/join ", " labels) "none") "\n\n"
         (if (< body-chars (count body)) (str (subs body 0 body-chars) "\n[truncated]") body))))

(defn batches
  "issues in order, split into batches of at most batch-issues issues and
  batch-chars characters of issue-text. An issue longer than batch-chars is a
  batch of its own."
  [issues]
  (reduce (fn [acc issue]
            (let [size (count (issue-text issue))
                  current (peek acc)]
              (if (and current
                       (< (count current) batch-issues)
                       (<= (+ size (reduce + (map (comp count issue-text) current))) batch-chars))
                (conj (pop acc) (conj current issue))
                (conj acc [issue]))))
          []
          issues))

(defn prompt
  "The prompt for one batch: labels are the repository's labels and index the
  issues to list for duplicates (nil for none)."
  [batch labels index]
  (str "Triage these open GitHub issues. You may read the code in the current directory "
       "to judge area and size; do not modify anything.\n\n"
       "For each issue return:\n"
       "- number: the issue number.\n"
       "- kind: bug, feature, docs, chore or question.\n"
       "- area: the part of the project it concerns, in a word or two (a directory, module or command).\n"
       "- priority: high, medium or low.\n"
       "- size: small, medium or large, for the work to resolve it.\n"
       "- labels: the repository labels below that fit the issue, written exactly as listed. "
       "Use no other labels; return an empty list when none fit.\n"
       "- duplicate_of: the number of another open issue listed here that this one duplicates, or null.\n"
       "- reason: one or two sentences on the classification and any duplicate.\n\n"
       "Return one entry for every issue below.\n\n"
       "Repository labels:\n"
       (if (seq labels)
         (str/join "\n" (for [{:strs [name description]} labels]
                          (str "- " name (when-not (str/blank? description) (str ": " description)))))
         "none")
       (when (seq index)
         (str "\n\nAll open issues being triaged, for duplicates:\n"
              (str/join "\n" (for [issue index] (str "- #" (get issue "number") ": " (get issue "title"))))))
       "\n\nIssues:\n\n"
       (str/join "\n\n" (map issue-text batch))))

(def capabilities "What the turns may do (see clajent.cli.turn/capability-table)."
  (turn/declared-capabilities *ns*))

;; Tiers may tune the model but not loosen these.
(def provider-options (turn/capability-options capabilities {:claude {:max-turns 60}}))

(defn proposals
  "The turn's data as {:proposals :dropped} for the issues of batch.
  :proposals, in batch order, has one entry per issue the turn returned, labels
  limited to label-names (the repository's, matched without case),
  duplicate_of to another number in numbers, and the issue's title added.
  :dropped has {:issue N :labels [...]} for the labels it proposed that the
  repository does not have."
  [batch data label-names numbers]
  (let [canonical (into {} (for [n label-names] [(str/lower-case n) n]))
        known (fn [label] (canonical (str/lower-case (str/trim label))))
        by-number (reduce (fn [m p]
                            (let [n (get p "number")]
                              (if (or (not (integer? n)) (contains? m n)) m (assoc m n p))))
                          {} (filter map? (get data "issues")))
        entries (for [issue batch
                      :let [n (get issue "number")
                            p (get by-number n)]
                      :when p
                      :let [dup (get p "duplicate_of")
                            proposed (filter string? (get p "labels"))
                            unknown (vec (distinct (remove known proposed)))]]
                  {:proposal (assoc p
                                    "title" (get issue "title")
                                    "labels" (vec (distinct (keep known proposed)))
                                    "duplicate_of" (when (and (integer? dup) (not= dup n) (contains? numbers dup)) dup))
                   :dropped (when (seq unknown) {:issue n :labels unknown})})]
    {:proposals (mapv :proposal entries)
     :dropped (vec (keep :dropped entries))}))

(defn- shell-word [s]
  (if (re-matches #"[A-Za-z0-9_./:=@%+,-]+" s) s (str "'" (str/replace s "'" "'\\''") "'")))

;; gh reads each --add-label value as comma-separated values, so it would
;; split a label with a comma and misread one with a double quote.
(defn- gh-splits? [label] (boolean (re-find #"[,\"]" label)))

(defn commands
  "{:commands :warnings}: gh issue edit commands that add each proposal's
  labels its issue (in issues, by number) does not have yet, none for a
  proposal with nothing to add, and a warning for each label left out because
  gh would split it (see gh-splits?)."
  [triage issues repo]
  (let [current (into {} (for [i issues] [(get i "number") (set (map str/lower-case (label-names i)))]))
        adds (for [{n "number" labels "labels"} triage]
               [n (remove #((get current n #{}) (str/lower-case %)) labels)])]
    {:commands (vec (for [[n add] adds
                          :let [add (remove gh-splits? add)]
                          :when (seq add)]
                      (str/join " " (concat ["gh" "issue" "edit" (str n)]
                                            (when repo ["--repo" (shell-word repo)])
                                            (mapcat #(vector "--add-label" (shell-word %)) add)))))
     :warnings (vec (for [[n add] adds
                          label (filter gh-splits? add)]
                      (str "Label " (pr-str label) " for #" n " is not in :commands: "
                           "gh reads --add-label values as comma-separated")))}))

(defn issue-args
  "gh argv for the open issues to triage."
  [{:keys [repo label limit unlabeled]}]
  (cond-> ["issue" "list" "--state" "open" "--limit" (str limit) "--json" "number,title,body,labels"]
    repo (into ["--repo" repo])
    label (into ["--label" label])
    unlabeled (into ["--search" "no:label sort:created-desc"])))

(defn label-args "gh argv for the repository's labels." [repo]
  (cond-> ["label" "list" "--limit" "1000" "--json" "name,description"]
    repo (into ["--repo" repo])))

(defn- gh-json [cwd args] (or (gh/parse (:out (gh/run args {:cwd cwd}))) []))

(defn triage-batch!
  "Run one read-only turn over batch in cwd and return {:report :data}.
  fragment is the resolved tier; budget is nil or (clajent.cli.turn/budget
  limit) and gets the turn's cost; max-turns is nil or
  clajent.cli.config/max-turns. A spent budget or a turn that throws gives a
  :failed report with the :error."
  [cwd batch labels index {:keys [fragment user-settings ambient budget max-turns]}]
  (let [numbers (mapv #(get % "number") batch)]
    (try
      (if (turn/exhausted? budget)
        {:report {:issues numbers :status :failed :error (turn/budget-error budget)}}
        (let [provider (:provider fragment)
              context (config/turn-context cwd {:ambient ambient :user-settings user-settings})
              options (turn/merge-options (:provider-options fragment) (provider-options provider)
                                          (turn/max-turns-options provider max-turns)
                                          (:provider-options (config/isolation provider cwd context user-settings))
                                          (turn/budget-options provider budget))
              [result turn-hooks] (hooks/run! (merge fragment
                                                     {:cwd cwd
                                                      :prompt (prompt batch labels index)
                                                      :output-schema schema
                                                      :timeout-ms 600000
                                                      :context context
                                                      :provider-options options})
                                              (turn/capability-handlers capabilities))]
          (turn/spend! budget result)
          {:report (cond-> {:issues numbers :status (:status result) :provider provider
                            :hooks (:hooks turn-hooks) :cost-usd (:cost-usd result)}
                     (:hooks-reason turn-hooks) (assoc :hooks-reason (:hooks-reason turn-hooks))
                     (:denied turn-hooks) (assoc :denied (:denied turn-hooks))
                     (:context result) (assoc :context (assoc (:context result) :capabilities capabilities))
                     (not (contains? result :data)) (assoc :text (:text result))
                     (:error result) (assoc :error (:error result)))
           :data (when (= :completed (:status result)) (:data result))}))
      (catch Throwable e
        {:report {:issues numbers :status :failed :provider (:provider fragment)
                  :error (cond-> {:class (.getName (class e)) :message (or (ex-message e) "")}
                           (ex-data e) (assoc :data (ex-data e)))}}))))

(defn- failure
  "Why a batch report that did not complete has no proposals."
  [{:keys [status error]}]
  (cond
    (= :budget (:kind error)) "the budget was spent before its turn started"
    (:class error) (str "the turn threw " (:class error)
                        (when-not (str/blank? (:message error)) (str ": " (:message error))))
    :else (str "the turn ended " (name (or status :unknown))
               (when (keyword? (:kind error)) (str " (" (name (:kind error)) ")")))))

(defn triage!
  "Triage issues (gh issue list maps) against labels (gh label list maps) in
  cwd and return the result map."
  [cwd issues labels {:keys [repo tier fragment budget] :as opts}]
  (let [groups (batches issues)
        index (when (< 1 (count groups)) issues)
        numbers (set (map #(get % "number") issues))
        names (keep #(get % "name") labels)
        runs (mapv (fn [batch]
                     (let [{:keys [report data]} (triage-batch! cwd batch labels index opts)]
                       (merge {:report report} (when data (proposals batch data names numbers)))))
                   groups)
        triage (vec (mapcat :proposals runs))
        proposed (set (map #(get % "number") triage))
        edits (commands triage issues repo)
        hint (turn/max-turns-hint "triage" (map :report runs))]
    (turn/with-budget
     (cond->
      {:issues (mapv #(get % "number") issues)
       :labels (vec names)
       :triage triage
       :commands (:commands edits)
       :dropped (vec (mapcat :dropped runs))
       :batches (mapv :report runs)
       :provider (:provider fragment) :tier tier
       :cost-usd (reduce + 0 (keep (comp :cost-usd :report) runs))
       :warnings (vec (concat
                       (when (empty? names)
                         ["The repository has no labels, so no labels are proposed and :commands is empty"])
                       (for [{:keys [report]} runs
                             :when (not= :completed (:status report))]
                         (str "No proposals for " (str/join ", " (map #(str "#" %) (:issues report)))
                              ": " (failure report)))
                       (for [{:keys [report]} runs
                             :when (= :completed (:status report))
                             n (:issues report)
                             :when (not (proposed n))]
                         (str "No proposal for #" n ": the turn left it out"))
                       (:warnings edits)))}
       hint (assoc :hint hint))
     budget [(:provider fragment)])))

(defn -main [{:keys [repo label limit unlabeled provider model tier user-settings ambient budget-usd max-turns]
              :or {limit 50}}]
  (when (and label unlabeled)
    (throw (ex-info "--label and --unlabeled cannot be combined" {:kind :invalid-input :argument :unlabeled})))
  (when-not (<= 1 limit max-limit)
    (throw (ex-info (str "--limit must be from 1 to " max-limit) {:kind :invalid-input :argument :limit})))
  (let [cwd (System/getProperty "user.dir")
        fragment (config/tier tier {:provider provider :model model})
        max-turns (config/max-turns "triage" max-turns)]
    (turn/check-provider! (:provider fragment))
    (let [labels (gh-json cwd (label-args repo))
          issues (vec (sort-by #(get % "number")
                               (gh-json cwd (issue-args {:repo repo :label label :limit limit :unlabeled unlabeled}))))]
      (triage! cwd issues labels
               {:repo repo :tier tier :fragment fragment :ambient ambient
                :user-settings (config/user-settings? "triage" user-settings)
                :budget (turn/budget (config/budget-usd "triage" tier budget-usd))
                :max-turns max-turns}))))
