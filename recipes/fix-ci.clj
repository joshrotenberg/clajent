(ns cj.recipes.fix-ci
  "Fix a pull request's failing CI checks with one provider turn on the PR's branch; print the changes as EDN. Does not commit, push or rerun CI.

  Run from any checkout of the repository. Like address-review, the turn runs
  in the worktree that has the PR's head branch checked out (the current
  checkout when it does), so the checkout the recipe runs from is not
  switched. The recipe:

  1. Reads the PR's head commit, then its checks with gh pr checks. A check
     is failing when gh puts it in its fail bucket (FAILURE, ERROR, TIMED_OUT,
     ACTION_REQUIRED); cancelled, skipped and pending checks are not. --check
     NAME, repeatable, keeps only the failing checks with exactly that name,
     and :warnings names each NAME that no failing check has. When no failing
     check is left, no turn runs, nothing is changed, and the result has
     :status :nothing-to-do and a :reason. :warnings says when checks are
     still pending.
  2. Finds or makes the worktree of the PR's head branch and claims it for the
     turn, as address-review does (see cj doc address-review): it refuses a
     worktree with uncommitted changes or whose HEAD is not the PR's head
     commit, and when it stops before the turn it removes a worktree it made.
     The PR's head is read again before the worktree is made, and the head
     the worktree is checked against is compared too: when either is not the
     head read before the checks, the checks may belong to another commit, and
     the recipe stops with :kind :stale-checks (:checks-head, :head-sha)
     before any log is read or any turn runs.
  3. Reads the failed steps' log of each selected check with gh run view
     --job ID --log-failed, ID being the job in the check's link. Terminal
     color codes are removed, and only the end of each log is kept, starting
     at a whole line: up to 20,000 bytes, or an equal share of 120,000 bytes
     when more than six checks are read. A check that is not a GitHub Actions
     job, or whose log gh cannot read or prints empty, is given to the turn
     without a log, and its :checks entry has :log-error saying why.
  4. Runs one turn with the same isolation, instructions, Stop gate and
     capacity fallback as work-issue (see cj doc work-issue), and the same
     --budget-usd, or :budget-usd under :recipes fix-ci or on the tier in the
     user's cj.edn. The prompt gives the PR, the failing checks and their log
     excerpts, and asks for the smallest change that fixes them, then a run
     of the project's checks (cj run check when the project defines a check
     recipe, as in work-issue). A failure the branch's code does not cause,
     such as a flaky test or a missing secret, is left as it is and
     explained.
  5. Returns:

     {:pr 42 :title \"...\" :branch \"issue-17-...\" :base \"<sha>\"
      :worktree \"/abs/repo.worktrees/issue-17-...\"  ; where the turn ran
      :created? true                  ; only when the recipe made the worktree
      :ci {:state :fail :counts {:pass 3 :fail 2 :pending 0 :skipping 0 :cancel 0}}
      :checks [{:name \"test\" :workflow \"CI\" :conclusion \"FAILURE\"
                :link \"https://github.com/o/r/actions/runs/1/job/2\"
                :log-bytes 20000 :log-truncated? true}  ; log bytes in the prompt
               {:name \"coverage\" :workflow \"\" :conclusion \"FAILURE\" :link \"...\"
                :log-bytes 0 :log-error \"Not a GitHub Actions job, so it has no job log\"}]
      :status :completed              ; provider status, not acceptance; or :failed,
                                      ; or :interrupted at a usage limit
      :summary \"provider's final message\"
      :changes {...} :diff-stat [...]  ; against the starting HEAD
      :gate {...} :attempts [...] :usage {...} :cost-usd 0.40
      :budget {:limit 2M :spent 0.40M} ...}  ; as work-issue

  :ci is gh's summary of all the PR's checks (clajent.gh/summarize-checks),
  where a cancelled check also makes :state :fail. :checks lists the checks
  the turn was given. When no check is failing:

     {:pr 42 :status :nothing-to-do :reason \"No check of PR 42 is failing.\"
      :ci {:state :pass :counts {...}} :checks []}

  When the turn stops at a provider usage limit, :status is :interrupted and
  cj exits 1, as in work-issue. Review the diff and run the checks yourself,
  then commit and push to run CI again."
  {:cj/args [{:name :pr :type :int :positional true :required true :doc "PR number"}
             {:name :check :type :string :rest true
              :doc "Fix only the failing check with this exact name; repeatable"}
             {:name :provider :type :keyword :doc "claude or codex; overrides the tier's provider"}
             {:name :repo :type :string :doc "OWNER/REPO when not the current repository"}
             {:name :model :type :string :doc "Provider model name; overrides the tier's model"}
             {:name :no-gate :type :boolean :doc "Do not attach the project's :stop check as a Stop hook"}
             {:name :user-settings :type :boolean :doc "Load the user's personal Claude settings or Codex config in the turn"}
             {:name :ambient :type :boolean :doc "Run the turn with the machine's ambient context instead of hermetic"}
             {:name :budget-usd :type :number :doc "Spend cap in US dollars for the run's turns"}]
   :cj/tier :default
   :cj/capabilities #{:edit}
   :cj/examples ["cj run fix-ci 42"
                 "cj run fix-ci 42 --check test --check lint"
                 "cj run fix-ci 42 --repo owner/repo --provider codex --budget-usd 2"]}
  (:require [cj.recipes.address-review :as address-review]
            [clajent.cli.config :as config]
            [clajent.cli.turn :as turn]
            [clajent.gh :as gh]
            [clajent.git :as git]
            [clajent.worktree :as worktree]
            [clojure.string :as str]))

(def max-log-bytes "UTF-8 bytes kept from the end of one check's log." 20000)

(def max-logs-bytes
  "UTF-8 bytes kept across the logs of all checks read; each log gets an equal
  share, up to max-log-bytes."
  120000)

(defn- check-section [i {:keys [name workflow conclusion link log log-bytes log-truncated? log-error]}]
  (str (inc i) ". " name (when-not (str/blank? workflow) (str " (workflow " workflow ")")) ": " conclusion "\n"
       (when-not (str/blank? link) (str "Link: " link "\n"))
       (if log
         (str "Log of the failed steps" (when log-truncated? (str ", last " log-bytes " bytes")) ":\n" log)
         (str "No log: " log-error))))

(defn prompt
  "The turn's prompt: the PR, then each check read (see read-log) with its
  link and its log excerpt or why it has none. check? says the project defines
  a check recipe (see
  clajent.cli.turn/check-recipe?)."
  [view checks check?]
  (str "Fix the failing CI checks of the pull request below on the current branch, which is its "
       "head branch. Read each check's log and the code it points to, find the cause, and make "
       "the smallest complete change that fixes it, adding or updating tests where it applies. "
       "When a failure is not caused by the branch's code, such as a flaky test, a service outage "
       "or a missing secret, leave the code as it is and say why. "
       (turn/checks-instruction check?)
       "Run the checks in the foreground and finish only after they complete; do not start them "
       "as background tasks. Do not commit, push, or rerun CI. End with a short summary of what "
       "you changed for each failing check and the result of the checks.\n\n"
       "Title: " (get view "title") "\n"
       "Branch: " (get view "headRefName") " -> " (get view "baseRefName") "\n\n"
       "Description:\n" (get view "body") "\n\n"
       "Failing checks:\n\n"
       (str/join "\n\n" (map-indexed check-section checks))))

(defn failing?
  "Whether a gh pr checks check is in gh's fail bucket."
  [check]
  (= "fail" (get check "bucket")))

(defn select-checks
  "The failing checks of checks, gh pr checks' JSON, in gh's order, only those
  with a name in names when names is not empty: {:selected [...] :warnings
  [...]}, with a warning for each name that no failing check has."
  [checks names]
  (let [failing (filterv failing? checks)
        failing-names (distinct (map #(get % "name") failing))
        wanted (set names)]
    {:selected (if (seq wanted) (filterv #(wanted (get % "name")) failing) failing)
     :warnings (vec (for [n (distinct names) :when (not-any? #{n} failing-names)]
                      (str "--check " (pr-str n) " names no failing check"
                           (when (seq failing-names) (str "; failing: " (str/join ", " failing-names)))
                           ".")))}))

(defn pending-warning
  "A warning when ci, a clajent.gh/pr-checks result, has pending checks."
  [ci]
  (let [n (get-in ci [:counts :pending] 0)]
    (when (pos? n)
      (str n (if (= 1 n) " check is" " checks are") " still pending and not read; "
           "run again once " (if (= 1 n) "it finishes" "they finish") "."))))

(defn nothing-reason
  "Why no turn runs for pr: gh reported no checks, none is failing, or none
  that names (--check) selects is."
  [pr ci names]
  (cond (= :none (:state ci)) (str "gh reported no checks for PR " pr ".")
        (and (seq names) (some failing? (:checks ci))) (str "No check --check names is failing on PR " pr ".")
        :else (str "No check of PR " pr " is failing.")))

(defn job-id
  "The GitHub Actions job ID in a check's link, or nil when it is not a job's."
  [link]
  (some->> link (re-find #"/actions/runs/\d+/job/(\d+)") second))

(defn- strip-color [text]
  (str/replace text #"\u001b\[[0-?]*[ -/]*[@-~]" ""))

(defn tail
  "The end of text within limit UTF-8 bytes: {:text :bytes :truncated?}, with
  :bytes the size of :text. Text that is cut starts at the first whole line
  in the part kept, or at the first whole character when that part has no
  line break."
  [text limit]
  (let [bytes (.getBytes ^String text "UTF-8")
        n (alength bytes)]
    (if (<= n limit)
      {:text text :bytes n :truncated? false}
      (let [start (loop [i (- n limit)]
                    ;; Skip UTF-8 continuation bytes, the rest of a character cut in two.
                    (if (and (< i n) (= 0x80 (bit-and (aget bytes i) 0xC0))) (recur (inc i)) i))
            kept (String. bytes (int start) (int (- n start)) "UTF-8")
            line (str/index-of kept "\n")
            kept (if (and line (< (inc line) (count kept))) (subs kept (inc line)) kept)]
        {:text kept :bytes (alength (.getBytes ^String kept "UTF-8")) :truncated? true}))))

(defn read-log
  "The :checks entry of check, a gh pr checks check, with :log, the end of
  its failed steps' log within limit bytes (see tail), read with gh run view
  from cwd; with :log-error instead when there is no log to read."
  [check limit {:keys [cwd repo]}]
  (let [entry {:name (get check "name") :workflow (get check "workflow")
               :conclusion (get check "state") :link (get check "link")}
        unread #(assoc entry :log-bytes 0 :log-error %)]
    (if-let [job (job-id (get check "link"))]
      (try
        (let [out (:out (gh/run (cond-> ["run" "view" "--job" job "--log-failed"] repo (into ["--repo" repo]))
                                {:cwd cwd}))
              {:keys [text bytes truncated?]} (tail (strip-color (str out)) limit)]
          (if (str/blank? text)
            (unread "gh run view --log-failed printed no log")
            (assoc entry :log text :log-bytes bytes :log-truncated? truncated?)))
        (catch clojure.lang.ExceptionInfo e
          (unread (ex-message e))))
      (unread "Not a GitHub Actions job, so it has no job log"))))

(defn read-logs
  "read-log of each check, the logs sharing max-logs-bytes equally, up to
  max-log-bytes each."
  [checks ghopts]
  (let [limit (min max-log-bytes (quot max-logs-bytes (max 1 (count checks))))]
    (mapv #(read-log % limit ghopts) checks)))

(defn check-checks-head!
  "Return view, a PR view, when its head commit is checks-head, the PR's head
  read before its checks were; throw :stale-checks otherwise, since gh pr
  checks reads the checks of whichever commit is the head at that moment."
  [view checks-head]
  (let [head-sha (get view "headRefOid")]
    (if (= checks-head head-sha)
      view
      (throw (ex-info (str "The PR's head was " checks-head " when its checks were read and is now " head-sha
                           "; run again once the checks of " head-sha " finish")
                      {:kind :stale-checks :checks-head checks-head :head-sha head-sha})))))

(defn fix!
  "Run the turn in cwd, a clean checkout of the PR's head branch, and return
  the result map. opts are clajent.cli.turn/run-turn!'s plus :pr and :checks
  (read-logs' entries)."
  [cwd view {:keys [pr checks] :as opts}]
  (let [base (str/trim (git/git cwd "rev-parse" "HEAD"))]
    (merge {:pr pr :title (get view "title") :branch (get view "headRefName") :base base
            :checks (mapv #(dissoc % :log) checks)}
           (dissoc (turn/run-turn! cwd {:prompt (prompt view checks (turn/check-recipe? cwd))}
                                   (assoc opts :base base))
                   :data))))

(defn -main [{:keys [pr check repo provider model tier no-gate user-settings ambient budget-usd]}]
  (let [cwd (System/getProperty "user.dir")
        ghopts (cond-> {:cwd cwd} repo (assoc :repo repo))
        view-opts (assoc ghopts :fields (conj gh/pr-view-fields "headRefOid" "headRepository"))
        ;; gh pr checks reports no commit; read the head first, so the checks
        ;; belong to this head or a later one (see check-checks-head!).
        checks-head (get (gh/pr-view pr view-opts) "headRefOid")
        ci (gh/pr-checks pr ghopts)
        summary (select-keys ci [:state :counts])
        {:keys [selected warnings]} (select-checks (:checks ci) check)
        warnings (into warnings (keep identity [(pending-warning ci)]))]
    (if (empty? selected)
      (cond-> {:pr pr :status :nothing-to-do :reason (nothing-reason pr ci check) :ci summary :checks []}
        (seq warnings) (assoc :warnings warnings))
      (let [fragment (config/tier tier {:provider provider :model model})
            fallback (config/fallback tier {:provider provider :model model})
            budget (turn/budget (config/budget-usd "fix-ci" tier budget-usd))]
        (turn/check-provider! (:provider fragment))
        (some-> fallback :fragment :provider turn/check-provider!)
        (let [first-view (check-checks-head! (gh/pr-view pr view-opts) checks-head)
              target (address-review/pr-worktree! cwd first-view)
              started (atom false)]
          (try
            (worktree/with-worktree cwd {:path (:path target) :what (str "fix-ci " pr)}
              (fn [{checkout :path}]
                (turn/check-clean! checkout)
                (let [;; check-branch! can settle on a newer head than the checks'.
                      view (check-checks-head! (address-review/check-branch! checkout first-view pr view-opts)
                                               checks-head)
                      checks (read-logs selected ghopts)
                      _ (reset! started true)
                      result (cond-> (assoc (fix! checkout view {:pr pr :checks checks
                                                                 :fragment fragment :tier tier :fallback fallback
                                                                 :no-gate no-gate
                                                                 :user-settings (config/user-settings? "fix-ci" user-settings)
                                                                 :ambient ambient
                                                                 :budget budget})
                                            :worktree checkout :ci summary)
                               (:created? target) (assoc :created? true)
                               (seq warnings) (update :warnings #(into warnings %))
                               (:warning fallback) (update :warnings (fnil conj []) (:warning fallback)))]
                  (turn/with-budget result budget (map :provider (:attempts result))))))
            (catch clojure.lang.ExceptionInfo e
              ;; Stopped before the turn: remove what pr-worktree! made for it.
              (throw (if-let [left (and (:created? target) (not @started) (address-review/discard! cwd target))]
                       (ex-info (ex-message e) (merge (ex-data e) left) e)
                       e)))))))))
