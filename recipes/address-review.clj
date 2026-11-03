(ns cj.recipes.address-review
  "Apply a review packet's findings, such as a saved review-pr result, to the PR's branch with one provider turn; print what was addressed as EDN. Does not commit, push or post anything.

  Run from any checkout of the repository. The turn runs in the worktree that
  has the PR's head branch checked out (the current checkout when it does), so
  the checkout the recipe runs from is not switched. The recipe:

  1. Reads --review FILE, a review packet (see Review packets below): the EDN
     that cj run review-pr printed for this PR, or another review's findings
     in the same shape. Nothing is re-run or reposted. A packet that is not
     well-formed, or whose :pr names another PR, is refused with :kind
     :invalid-input.
  2. Keeps the findings whose severity is in --findings (default high,medium;
     add low to include lows) and skips those that --skip-finding N names by
     their 1-based number in the review's findings, and those whose file
     contains a --skip TEXT. --skip does not match the summary. :findings
     :skipped lists each finding skipped this way, with :matched the --skip
     TEXT its file contains when no --skip-finding names it. :warnings names
     each high or medium finding a --skip TEXT skipped, and each --skip TEXT
     that no finding's file contains; a finding --skip-finding names does not
     warn. When no finding is left, no turn runs and :status is
     :nothing-to-do.
  3. Reads the PR (title, body, branches, head commit) with gh. A packet whose
     :repo is not the PR's repository is refused with :kind :invalid-input.
     Finds the worktree of the PR's head branch. When no worktree has it, it
     creates one at ../REPO.worktrees/BRANCH (see cj worktree): on the local branch
     when there is one, otherwise on a new branch tracking the PR's branch,
     fetched from the remote whose URL identifies the PR's head repository.
     With neither a local branch nor such a remote it stops with :kind
     :worktree-not-found. It claims the worktree for the turn
     (clajent.worktree/claim!) and releases it afterwards; a worktree that a
     live process has claimed stops it with :kind :worktree-claimed, naming
     the owner.
  4. Reads the PR's diff. Refuses to start when the worktree has uncommitted
     changes, its HEAD is not the PR's head commit, or the diff is empty. On a
     commit mismatch, fetches the configured upstream branch only when its
     remote identifies the PR's head repository; if it matches HEAD, retries
     the PR view once a second up to ten times to allow GitHub to catch up
     after a push. A packet whose :head is another commit than the PR's head
     stops it with :kind :stale-review, naming both, unless
     --allow-stale-review says to apply its findings to the PR's head anyway;
     then the prompt tells the turn which commit the findings were made at,
     and :warnings says so. A packet with no :head runs, and :warnings says
     its findings were not checked against the PR's head. When it stops
     before the turn, it removes a worktree it created in step 3, and the
     branch when it created that too.
  5. Runs one turn with the same isolation, instructions, Stop gate and
     capacity fallback as work-issue (see cj doc work-issue), and the same
     --budget-usd, or :budget-usd under :recipes address-review or on the tier
     in the user's cj.edn. The prompt lists the findings with their number
     in the review, file and line and asks the provider to fix each
     one or explain why not, then run the checks (cj run check when the
     project defines a check recipe, as in work-issue).
  6. Asks for structured output and returns:

     {:pr 42 :title \"...\" :branch \"issue-17-...\" :base \"<sha>\"
      :worktree \"/abs/repo.worktrees/issue-17-...\"  ; where the turn ran
      :created? true                  ; only when the recipe made the worktree
      :review-packet {:pr 42 :head \"<sha>\" :review-source :native-reviewers
                      :head-status :current}  ; the packet's metadata; see below
      :findings {:selected 3 :total 5 :severities [\"high\" \"medium\"]
                 :skipped [{:number 4 :severity \"medium\" :file \"docs/a.md\" :matched \"docs/\"}]}
      :addressed [{:number 1          ; the finding's number in the review
                   :file \"src/a.clj\" :line 10  ; :line only when the finding has one
                   :status :fixed       ; or :declined, :unclear, :not-attempted
                   :note \"...\"}]
      :status :completed              ; provider status, not acceptance; or :failed,
                                      ; or :interrupted at a usage limit
      :summary \"...\"                  ; the structured output's summary
      :changes {...} :diff-stat [...]  ; against the starting HEAD
      :gate {...} :attempts [...] :usage {...} :cost-usd 0.40
      :budget {:limit 2M :spent 0.40M} ...}  ; as work-issue

  :summary is the turn's own summary of its changes and checks. When the
  structured output is missing or has no summary, as when the turn failed or
  stopped, :summary is absent and :text holds the provider's final message
  as it came. --full adds the review's finding to each :addressed entry as
  :finding ({\"severity\" \"high\" \"file\" \"src/a.clj\" \"line\" 10
  \"summary\" \"...\"} and any other keys it has) and always keeps :text.

  Every selected finding appears once in :addressed, in review order, with
  the number --skip-finding takes; one the turn did not report on is
  :unclear. :warnings names any number the turn reported that no selected
  finding has. When the turn stops at a provider usage
  limit (error kind :usage-limit; see cj doc work-issue), :status is
  :interrupted, cj exits 1, every finding is :not-attempted, and :warnings
  says whether the worktree holds the turn's partial, unchecked edits. Once
  the limit resets, commit or discard them, since the recipe refuses a
  worktree with uncommitted changes, and run it again. Review the diff and
  run the checks yourself before committing. A recipe that calls
  address-pr! instead, as ship does, can pass that result as :resume to
  continue the turn's session on the edits it left.

  Review packets

  A review packet is an EDN map whose :review holds \"findings\", a vector
  of findings. Nothing else is required, so findings from reviewers other
  than review-pr can be applied without it:

     {:review {\"findings\" [{\"severity\" \"high\" \"file\" \"src/a.clj\" \"line\" 10
                             \"summary\" \"Off by one in the loop\"}]}}

  Each finding is a map with string keys: \"severity\" (\"high\", \"medium\"
  or \"low\"), \"file\" (a string) and \"summary\" (non-blank text) are
  required, and \"line\" (a positive integer) is optional. Other keys are kept
  in :addressed :finding with --full but not used, as are the :review map's
  other keys, such as review-pr's \"verdict\" and \"summary\", and the
  packet's other top-level keys. A finding is numbered by its 1-based place in \"findings\":
  the prompt shows that number, --skip-finding takes it and :addressed
  reports it. Adding, removing or reordering findings in a packet renumbers
  the findings after the change, so take numbers from the packet you pass,
  and use --skip-finding rather than deleting a finding to keep the others'
  numbers.

  Optional metadata, checked when present and kept as given in the result's
  :review-packet (also on a :nothing-to-do result):

     :version 1                   ; the packet format; no other version is read
     :repo \"OWNER/REPO\"           ; refused unless it is the PR's repository
     :pr 42                       ; refused unless it is the PR argument
     :head \"<sha>\"                ; the commit the findings were made at,
                                  ; 7 to 64 hex digits; the full SHA is best
     :review-source :native-reviewers  ; where the findings came from,
                                       ; a keyword or non-blank text
     :reviewers [\"...\"]           ; who made them, a vector of non-blank strings
     :provider :claude            ; the provider that made a review-pr result;
                                  ; not checked, and apart from the result's
                                  ; :provider, which made the fixes

  Once the PR's head commit is read, :review-packet adds :head-status:
  :current when :head is that commit (or abbreviates it), :stale when it is
  another commit and --allow-stale-review applied the findings anyway, and
  :unknown when the packet has no :head. review-pr records the :repo and
  :head it reviewed, so its result is :stale once a later push moves the PR's
  head; one saved before review-pr recorded them has no :head and is
  :unknown."
  {:cj/args [{:name :pr :type :int :positional true :required true :doc "PR number"}
             {:name :review :type :string :required true
              :doc "File holding the review packet EDN, such as a review-pr result"}
             {:name :findings :type :string :default "high,medium"
              :doc "Comma-separated severities to address: high, medium, low"}
             {:name :skip-finding :type :int :rest true
              :doc "Skip the finding with this 1-based number in the review; repeatable"}
             {:name :skip :type :string :rest true
              :doc "Skip findings whose file contains TEXT (the summary is not matched); repeatable"}
             {:name :allow-stale-review :type :boolean
              :doc "Apply a review whose :head is not the PR's head commit instead of refusing it"}
             {:name :provider :type :keyword :doc "claude or codex; overrides the tier's provider"}
             {:name :repo :type :string :doc "OWNER/REPO when not the current repository"}
             {:name :model :type :string :doc "Provider model name; overrides the tier's model"}
             {:name :no-gate :type :boolean :doc "Do not attach the project's :stop check as a Stop hook"}
             {:name :user-settings :type :boolean :doc "Load the user's personal Claude settings or Codex config in the turn"}
             {:name :ambient :type :boolean :doc "Run the turn with the machine's ambient context instead of hermetic"}
             {:name :budget-usd :type :number :doc "Spend cap in US dollars for the run's turns"}
             {:name :full :type :boolean
              :doc "Repeat each finding's text in :addressed and keep the provider's final message as :text"}]
   :cj/tier :default
   :cj/capabilities #{:edit}
   :cj/examples ["cj run review-pr 42 > review.edn && cj run address-review 42 --review review.edn"
                 "cj run address-review 42 --review review.edn --findings high,medium,low"
                 "cj run address-review 42 --review review.edn --skip-finding 3 --skip docs/ --provider codex"
                 "cj run address-review 42 --review native-review.edn --allow-stale-review"]}
  (:require [clajent.cli.config :as config]
            [clajent.cli.diff :as diff]
            [clajent.cli.turn :as turn]
            [clajent.gh :as gh]
            [clajent.git :as git]
            [clajent.worktree :as worktree]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]))

(def severities ["high" "medium" "low"])

(def statuses #{"fixed" "declined" "unclear"})

(def schema
  {"type" "object"
   "required" ["addressed" "summary"]
   "properties"
   {"addressed" {"type" "array"
                 "items" {"type" "object"
                          "required" ["finding" "status" "note"]
                          "properties" {"finding" {"type" "integer"}
                                        "status" {"type" "string" "enum" (vec (sort statuses))}
                                        "note" {"type" "string"}}
                          "additionalProperties" false}}
    "summary" {"type" "string"}}
   "additionalProperties" false})

(defn- invalid! [message data]
  (throw (ex-info message (assoc data :kind :invalid-input))))

(defn parse-severities
  "The severities named in a comma-separated string, in severities order."
  [s]
  (let [named (set (remove str/blank? (map str/trim (str/split (str s) #","))))
        unknown (remove (set severities) named)]
    (when (seq unknown)
      (invalid! (str "--findings takes high, medium and low, got " (str/join ", " (sort unknown)))
                {:argument :findings :value s}))
    (when (empty? named)
      (invalid! "--findings names no severity" {:argument :findings :value s}))
    (filterv named severities)))

(def packet-keys
  "The optional metadata of a review packet, kept as given in the result's
  :review-packet. :provider is the provider that made a review-pr result."
  [:version :repo :pr :head :review-source :reviewers :provider])

(defn- text? [x] (and (string? x) (not (str/blank? x))))

(defn- finding-problem
  "What is wrong with a review packet's finding f, or nil."
  [f]
  (cond
    (not (map? f)) "is not a map with string keys"
    (not (some #{(get f "severity")} severities)) "has no \"severity\" of \"high\", \"medium\" or \"low\""
    (not (string? (get f "file"))) "has no string \"file\""
    (not (text? (get f "summary"))) "has no \"summary\" text"
    (not (or (nil? (get f "line")) (pos-int? (get f "line")))) "has a \"line\" that is not a positive integer"))

(defn read-review
  "The review packet saved in path, a review-pr result or an external review in
  the same shape, checked to be for pr and to hold well-formed findings and
  metadata (see the recipe's doc)."
  [path pr]
  (let [file (io/file path)
        refuse (fn [message data] (invalid! (str path " " message) (merge {:argument :review :path path} data)))]
    (when-not (.isFile file)
      (invalid! (str "--review must be a file, got " (pr-str path)) {:argument :review :path path}))
    (let [result (try (edn/read-string (slurp file))
                      (catch Exception e (refuse (str "is not EDN: " (ex-message e)) {})))
          {:keys [version repo head review-source reviewers] review-pr :pr} (when (map? result) result)]
      (when-not (and (map? result) (map? (:review result)) (sequential? (get-in result [:review "findings"])))
        (refuse "does not hold a review packet with :review findings" {}))
      (when (and (contains? result :version) (not= 1 version))
        (refuse (str "is review packet version " (pr-str version) "; only version 1 is supported") {:version version}))
      (when (and (contains? result :pr) (not (pos-int? review-pr)))
        (refuse (str "has :pr " (pr-str review-pr) "; it takes the PR's number") {:review-pr review-pr}))
      (when (and (contains? result :pr) (not= pr review-pr))
        (refuse (str "is a review of PR " review-pr ", not PR " pr) {:review-pr review-pr :pr pr}))
      (when (and (contains? result :repo) (not (and (string? repo) (re-matches #"[^/\s]+/[^/\s]+" repo))))
        (refuse (str "has :repo " (pr-str repo) "; it takes \"OWNER/REPO\"") {:repo repo}))
      (when (and (contains? result :head) (not (and (string? head) (re-matches #"[0-9a-fA-F]{7,64}" head))))
        (refuse (str "has :head " (pr-str head) "; it takes the reviewed commit's SHA, 7 to 64 hex digits") {:head head}))
      (when (and (contains? result :review-source) (not (or (keyword? review-source) (text? review-source))))
        (refuse (str "has :review-source " (pr-str review-source) "; it takes a keyword or non-blank text")
                {:review-source review-source}))
      (when (and (contains? result :reviewers) (not (and (vector? reviewers) (every? text? reviewers))))
        (refuse (str "has :reviewers " (pr-str reviewers) "; it takes a vector of non-blank strings")
                {:reviewers reviewers}))
      (when-let [[n problem] (first (keep-indexed (fn [i f] (some->> (finding-problem f) (vector (inc i))))
                                                  (get-in result [:review "findings"])))]
        (refuse (str "finding " n " " problem) {:finding n}))
      result)))

(defn- pr-repository
  "OWNER/REPO, lower-cased, of the PR whose view has this URL, or nil."
  [view]
  (some->> (get view "url") (re-matches #"https://[^/]+/([^/]+/[^/]+)/pull/[0-9]+") second str/lower-case))

(defn check-repository!
  "Refuse a review packet whose :repo is not the repository of the PR that
  view (gh pr view with url) describes."
  [packet view]
  (when-let [repo (:repo packet)]
    (let [target (pr-repository view)]
      (when (not= (str/lower-case repo) target)
        (invalid! (str "The review is of " repo ", not " (or target "the PR's repository, which gh did not name"))
                  {:argument :review :review-repo repo :repo target})))))

(defn head-status
  "How a review packet's :head compares with sha, the PR's head commit:
  :current when it is sha or an abbreviation of it, :stale when it is another
  commit, :unknown when the packet names no :head."
  [packet sha]
  (if-let [head (:head packet)]
    (if (str/starts-with? (str/lower-case (str sha)) (str/lower-case head)) :current :stale)
    :unknown))

(defn check-head!
  "head-status of packet against sha. A :stale packet is refused with :kind
  :stale-review unless allow-stale? (--allow-stale-review) says to apply its
  findings to sha anyway."
  [packet sha allow-stale?]
  (let [status (head-status packet sha)]
    (when (and (= :stale status) (not allow-stale?))
      (throw (ex-info (str "The review was made at " (:head packet) " but the PR's head is " sha
                           "; review the current head, or pass --allow-stale-review to apply its findings anyway")
                      {:kind :stale-review :review-head (:head packet) :head-sha sha})))
    status))

(defn check-skip!
  "Refuse a blank --skip TEXT, which every file contains, and a --skip-finding
  number that is not one of a review's total findings."
  [skip skip-finding total]
  (when (some str/blank? skip)
    (invalid! "--skip takes non-empty text" {:argument :skip :value skip}))
  (when-let [bad (seq (remove #(<= 1 % total) skip-finding))]
    (invalid! (str "--skip-finding takes a finding number from 1 to " total ", got " (str/join ", " bad))
              {:argument :skip-finding :value skip-finding :total total})))

(defn select-findings
  "Split findings, in review order, into :selected, those to address, and
  :skipped, those with a severity in severities that skip-finding numbers or
  whose file contains a skip text. A selected entry is {:number N :finding F},
  N the finding's 1-based number in findings; a skipped one is {:number N
  :severity S :file F}, with :matched the first skip text the file contains
  when skip-finding does not number it."
  [findings severities skip skip-finding]
  (let [wanted (set severities)
        numbers (set skip-finding)
        numbered (keep-indexed (fn [i f] (when (wanted (get f "severity")) [(inc i) f])) findings)
        matched (fn [f] (first (filter #(str/includes? (str (get f "file")) %) skip)))
        skipped? (fn [[n f]] (or (contains? numbers n) (some? (matched f))))]
    {:selected (vec (for [[n f] (remove skipped? numbered)] {:number n :finding f}))
     :skipped (vec (for [[n f] (filter skipped? numbered)
                         :let [text (when-not (contains? numbers n) (matched f))]]
                     (cond-> {:number n :severity (get f "severity") :file (get f "file")}
                       text (assoc :matched text))))}))

(defn skip-warnings
  "A warning for each high or medium finding in skipped (see select-findings)
  that a skip text matched, and for each skip text that no file in findings
  contains. A finding skip-finding numbers is skipped on purpose and does not
  warn."
  [findings skip skipped]
  (into (vec (for [{:keys [number severity file matched]} skipped
                   :when (and matched (#{"high" "medium"} severity))]
               (str "Skipped " severity " finding " number " (" file "), whose file contains --skip "
                    (pr-str matched) ".")))
        (for [text (distinct skip)
              :when (not-any? #(str/includes? (str (get % "file")) text) findings)]
          (str "--skip " (pr-str text) " matched no finding's file; --skip does not match the "
               "summary, so use --skip-finding N for a finding its file does not identify."))))

(defn- check-entries!
  "Refuse findings that are not select-findings' :selected entries, such as
  the review's own finding maps."
  [findings]
  (when-let [bad (first (remove #(and (map? %) (integer? (:number %)) (map? (:finding %))) findings))]
    (invalid! "Findings must be select-findings' :selected entries, {:number N :finding F}"
              {:argument :findings :value bad})))

(defn- location [f]
  (str (get f "file") (when-let [line (get f "line")] (str ":" line))))

(defn prompt
  "The turn's prompt: the selected findings (see select-findings) by their
  number in the review, then the PR and its diff. check? says the project
  defines a check recipe (see clajent.cli.turn/check-recipe?). reviewed-head,
  when given, is the other commit a stale review was made at
  (--allow-stale-review)."
  ([view findings diff check?] (prompt view findings diff check? nil))
  ([view findings {:keys [text truncated?]} check? reviewed-head]
  (check-entries! findings)
  (str "Address these review findings on the current branch, which is the head branch of the "
       "pull request below. The findings are another reviewer's: read the code at each "
       "location and check the finding before acting on it. "
       (when reviewed-head
         (str "They were made at commit " reviewed-head ", not at the branch's current head, so a "
              "finding's file and line may have moved, or it may no longer apply. "))
       "Fix each finding with the smallest "
       "complete change, adding or updating tests where it applies, or leave the code as it is "
       "and explain why. " (turn/checks-instruction check?)
       "Run the checks in the foreground and "
       "finish only after they complete; do not start them as background tasks. "
       "Do not commit, push, or comment on the pull request.\n\n"
       "Report every finding in addressed by the number shown before it below (the numbers "
       "can have gaps; do not renumber them), with status fixed, declined (you "
       "decided not to change it, with the reason in note) or unclear (you could not tell what "
       "it asks or could not resolve it), and a note saying what you did. Put a short summary "
       "of the changes and the result of the checks in summary.\n\n"
       "Findings:\n"
       (str/join "\n" (map (fn [{:keys [number finding]}]
                             (str number ". [" (get finding "severity") "] " (location finding) ": "
                                  (get finding "summary")))
                           findings))
       "\n\n"
       "Title: " (get view "title") "\n"
       "Branch: " (get view "headRefName") " -> " (get view "baseRefName") "\n\n"
       "Description:\n" (get view "body") "\n\n"
       "Diff" (when truncated? " (truncated)") ":\n"
       text)))

(defn addressed
  "One entry per selected finding (see select-findings), in order, from the
  turn's structured output, which reports each by its number. A finding the
  output does not report, or reports with an unknown status, is :unclear."
  [findings data]
  (check-entries! findings)
  (let [reported (reduce (fn [m e]
                           (let [n (get e "finding")]
                             (if (and (integer? n) (not (contains? m n))) (assoc m n e) m)))
                         {} (get data "addressed"))]
    (mapv (fn [{:keys [number finding]}]
            (if-let [e (reported number)]
              {:number number :finding finding
               :status (if (statuses (get e "status")) (keyword (get e "status")) :unclear)
               :note (str (get e "note"))}
              {:number number :finding finding :status :unclear
               :note "The turn did not report on this finding."}))
          findings)))

(defn not-attempted
  "One :not-attempted entry per selected finding, for a turn that stopped at a
  provider usage limit before it could report on them."
  [findings]
  (check-entries! findings)
  (mapv (fn [{:keys [number finding]}]
          {:number number :finding finding :status :not-attempted
           :note "The turn stopped at a provider usage limit before it reported on this finding."})
        findings))

(defn brief
  "An :addressed entry (see addressed) without the finding's text: its
  :number, the finding's :file and :line (when it has one), :status and
  :note."
  [{:keys [number finding status note]}]
  (cond-> {:number number :file (get finding "file")}
    (get finding "line") (assoc :line (get finding "line"))
    true (assoc :status status :note note)))

(defn structured-summary
  "The \"summary\" text of the turn's structured output data, or nil when data
  has none."
  [data]
  (let [s (when (map? data) (get data "summary"))]
    (when (and (string? s) (not (str/blank? s))) s)))

(defn- unselected-numbers
  "The finding numbers the turn's structured output reports that no selected
  finding has."
  [findings data]
  (let [numbers (set (map :number findings))]
    (vec (distinct (remove numbers (keep #(when (map? %) (get % "finding")) (get data "addressed")))))))

(defn repository-id
  "The repository a git remote URL names, as host/owner/name in lower case,
  or nil when it is not an HTTPS or SSH URL of that form."
  [url]
  ;; Accept explicit HTTPS/SSH hosts, not local paths or SSH aliases whose
  ;; relationship to the GitHub host cannot be established here.
  (when (string? url)
    (when-let [[_ host path]
               (or (re-matches #"https://([^/:]+)/(\S+)" url)
                   (re-matches #"ssh://git@([^/:]+)/(\S+)" url)
                   (re-matches #"git@([^/:]+):(\S+)" url))]
      (let [path (str/replace path #"\.git$" "")]
        (when (re-matches #"[^/]+/[^/]+" path)
          (str/lower-case (str host "/" path)))))))

(defn head-repository-id
  "The head repository of a PR view with \"url\" and \"headRepository\", in
  repository-id's form, or nil."
  [view]
  (when-let [[_ host] (some->> (get view "url")
                              (re-matches #"https://([^/:]+)/[^/]+/[^/]+/pull/[0-9]+"))]
    (when-let [name (get-in view ["headRepository" "nameWithOwner"])]
      (repository-id (str "https://" host "/" name)))))

(defn- pushed-head? [cwd branch sha view]
  (let [[remote remote-ref tracking-ref]
        (str/split (str/trim (git/git cwd "for-each-ref"
                                     "--format=%(upstream:remotename) %(upstream:remoteref) %(upstream)"
                                     (str "refs/heads/" branch))) #" ")]
    (when (and (not (str/blank? remote)) (not= "." remote)
               (= (str "refs/heads/" branch) remote-ref)
               (not (str/blank? tracking-ref))
               (when-let [head-repo (head-repository-id view)]
                 (= head-repo
                    (try
                      (repository-id (str/trim (git/git cwd "remote" "get-url" remote)))
                      (catch Exception _ nil)))))
      ;; An explicit refspec refreshes even a stale cached tracking ref.
      ;; Fetch failures must propagate: the cache is not evidence of a push.
      (git/git cwd "fetch" "--no-tags" "--" remote (str "+" remote-ref ":" tracking-ref))
      (= sha (git/resolve-commit cwd tracking-ref)))))

(defn- head-remote
  "The remote whose URL identifies the PR's head repository, or nil."
  [cwd view]
  (when-let [head-repo (head-repository-id view)]
    (first (filter #(= head-repo (try (repository-id (str/trim (git/git cwd "remote" "get-url" %)))
                                      (catch Exception _ nil)))
                   (remove str/blank? (map str/trim (str/split-lines (git/git cwd "remote"))))))))

(defn pr-worktree!
  "The list entry (clajent.worktree/list) of the worktree with the PR's head
  branch checked out. Without one, create it (:created? true): on the local
  branch when it exists, otherwise on a new branch (:branch-created? true)
  tracking the PR's branch fetched from the remote of the PR's head
  repository. Throws :worktree-not-found when there is neither."
  [cwd view]
  (let [branch (get view "headRefName")]
    (or (worktree/find cwd {:branch branch})
        (if (worktree/branch-exists? cwd branch)
          (worktree/create! cwd {:branch branch})
          (if-let [remote (head-remote cwd view)]
            (let [tracking (str "refs/remotes/" remote "/" branch)]
              (git/git cwd "fetch" "--no-tags" "--" remote (str "+refs/heads/" branch ":" tracking))
              (assoc (worktree/create! cwd {:branch branch :base tracking :track? true}) :branch-created? true))
            (throw (ex-info (str "No worktree or local branch has the PR's head branch " (pr-str branch)
                                 ", and no remote identifies its head repository")
                            {:kind :worktree-not-found :branch branch
                             :hint (str "cj worktree new " branch " --base REMOTE/" branch)})))))))

(defn- discard!
  "Remove the worktree pr-worktree! created, with its branch when it created
  that too. Returns nil, or what was left behind when that fails."
  [cwd {:keys [path branch branch-created?]}]
  (try (worktree/remove! cwd path {:delete-branch (when branch-created? :force)})
       nil
       (catch Exception e
         {:created {:worktree path :branch branch :error (ex-message e)}})))

(defn- sleep! [ms] (Thread/sleep ms))

(defn check-branch!
  "Return the validated PR view. Allow up to ten one-second retries only when
  a freshly fetched upstream branch in the PR's head repository matches HEAD."
  [cwd view pr ghopts]
  (let [branch (str/trim (git/git cwd "branch" "--show-current"))
        sha (git/resolve-commit cwd "HEAD")]
    (loop [view view remaining nil]
      (let [head (get view "headRefName")
            head-sha (get view "headRefOid")]
        (when (not= branch head)
          (throw (ex-info (str "Current branch is " (pr-str branch) ", not the PR's head branch " (pr-str head))
                          {:kind :wrong-branch :branch branch :head head})))
        (if (= sha head-sha)
          view
          (let [remaining (or remaining (if (pushed-head? cwd branch sha view) 10 0))]
            (if (pos? remaining)
              (do (sleep! 1000)
                  (recur (gh/pr-view pr ghopts) (dec remaining)))
              (throw (ex-info (str "HEAD is " sha " but the PR's head is " head-sha "; pull or push so they match")
                              {:kind :stale-branch :branch branch :sha sha :head-sha head-sha})))))))))

(defn address!
  "Run the findings' turn in cwd, a clean checkout of the PR's head branch, and
  return the result map. opts are clajent.cli.turn/run-turn!'s plus :pr,
  :findings (select-findings' :selected), :selection, :diff (prepared with
  clajent.cli.diff/prepare-diff), :reviewed-head (see prompt) and :full: with
  it, :addressed entries keep the finding and :text the provider's final
  message; without it they are brief, and :text is there only when the
  structured output has no summary."
  [cwd view {:keys [pr findings selection diff reviewed-head full] :as opts}]
  (let [base (str/trim (git/git cwd "rev-parse" "HEAD"))
        report (turn/run-turn! cwd {:prompt (prompt view findings diff (turn/check-recipe? cwd) reviewed-head)
                                    :output-schema schema}
                                     (assoc opts :base base))
        interrupted? (= :interrupted (:status report))
        stray (when-not interrupted? (unselected-numbers findings (:data report)))
        summary (structured-summary (:data report))
        text (:summary report)
        entries (if interrupted?
                  (not-attempted findings)
                  (addressed findings (:data report)))]
    (cond-> (merge {:pr pr :title (get view "title") :branch (get view "headRefName") :base base
                    :findings selection
                    :addressed (if full entries (mapv brief entries))
                    :diff (dissoc diff :text)}
                   (dissoc report :data :summary))
      summary (assoc :summary summary)
      (and (or full (nil? summary)) (not (str/blank? text))) (assoc :text text)
      (and (= :completed (:status report)) (nil? (:data report)))
      (assoc :warnings ["The turn returned no structured output; every finding is :unclear."])
      (seq stray)
      (update :warnings (fnil conj [])
              (str "The turn reported on finding numbers " (str/join ", " stray)
                   ", which no selected finding has (selected: " (str/join ", " (map :number findings))
                   "). Those reports are left out of :addressed; if the turn renumbered the findings, "
                   "its other notes may be paired with the wrong findings.")))))

(defn address-pr!
  "-main's work, run from cwd, a checkout of the repository. args are -main's,
  with :tier resolved, and :resume, nil or the :interrupted result of an
  earlier call for the same PR. With :resume, the turn continues that turn's
  :session on its :tier in the worktree as it left it, so the worktree's
  uncommitted changes, that turn's partial edits, are not refused."
  [cwd {:keys [pr review findings skip skip-finding allow-stale-review repo provider model tier no-gate user-settings ambient
               budget-usd full resume]}]
  (when (and resume (not (and (= :interrupted (:status resume)) (= pr (:pr resume)))))
    (invalid! (str ":resume must be an :interrupted result for PR " pr) {:argument :resume}))
  (let [wanted (parse-severities findings)
        saved (read-review review pr)
        packet (select-keys saved packet-keys)
        all (get-in saved [:review "findings"])
        _ (check-skip! skip skip-finding (count all))
        {:keys [selected skipped]} (select-findings all wanted skip skip-finding)
        selection {:selected (count selected) :total (count all) :severities wanted :skipped skipped}
        warnings (skip-warnings all skip skipped)]
    (if (empty? selected)
      (cond-> {:pr pr :status :nothing-to-do :review-packet packet :findings selection :addressed []}
        (seq warnings) (assoc :warnings warnings))
      (let [ghopts (cond-> {:cwd cwd} repo (assoc :repo repo))
            fragment (config/tier tier {:provider provider :model model})
            fallback (config/fallback tier {:provider provider :model model})
            budget (turn/budget (config/budget-usd "address-review" tier budget-usd))]
        (turn/check-provider! (:provider fragment))
        (some-> fallback :fragment :provider turn/check-provider!)
        (let [view-opts (assoc ghopts :fields (conj gh/pr-view-fields "headRefOid" "headRepository"))
              first-view (gh/pr-view pr view-opts)
              _ (check-repository! saved first-view)
              target (pr-worktree! cwd first-view)
              started (atom false)]
          (try
            (worktree/with-worktree cwd {:path (:path target) :what (str "address-review " pr)}
              (fn [{checkout :path}]
                (when-not resume (turn/check-clean! checkout))
                (let [view (check-branch! checkout first-view pr view-opts)
                      head-sha (get view "headRefOid")
                      status (check-head! saved head-sha allow-stale-review)
                      stale? (= :stale status)
                      warnings (cond-> warnings
                                 (= :unknown status)
                                 (conj (str "The review does not record the commit it was made at (:head), so its "
                                            "findings were not checked against the PR's head commit."))
                                 stale? (conj (str "The review was made at " (:head saved) ", not at the PR's head "
                                                   head-sha "; --allow-stale-review applied its findings there, "
                                                   "where their files and lines may have moved.")))
                      diff (str (:out (gh/run (cond-> ["pr" "diff" (str pr)] repo (into ["--repo" repo])) {:cwd cwd})))
                      _ (diff/check-diff! pr diff)
                      _ (reset! started true)
                      result (cond-> (assoc (address! checkout view {:pr pr :findings selected :selection selection
                                                                     :diff (diff/prepare-diff diff)
                                                                     :reviewed-head (when stale? (:head saved))
                                                                     :full full
                                                                     :fragment fragment :tier tier :fallback fallback
                                                                     :no-gate no-gate
                                                                     :user-settings (config/user-settings? "address-review" user-settings)
                                                                     :ambient ambient
                                                                     :budget budget
                                                                     :resume resume})
                                            :worktree checkout
                                            :review-packet (assoc packet :head-status status))
                               (:created? target) (assoc :created? true)
                               (seq warnings) (update :warnings #(into warnings %))
                               (:warning fallback) (update :warnings (fnil conj []) (:warning fallback)))]
                  (turn/with-budget result budget (map :provider (:attempts result))))))
            (catch clojure.lang.ExceptionInfo e
              ;; Stopped before the turn: remove what pr-worktree! made for it.
              (throw (if-let [left (and (:created? target) (not @started) (discard! cwd target))]
                       (ex-info (ex-message e) (merge (ex-data e) left) e)
                       e)))))))))

(defn -main [args]
  (address-pr! (System/getProperty "user.dir") args))
