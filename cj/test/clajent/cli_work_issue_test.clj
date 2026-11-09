(ns clajent.cli-work-issue-test
  (:require [clajent.cli-support :refer [cj! cut-journal! double-files fake-issue-view in-dir issue-of run-id]]
            [clajent.cli.config :as config]
            [clajent.cli.receipts :as receipts]
            [clajent.cli.recipes :as recipes]
            [clajent.cli.runs :as runs]
            [clajent.cli.skills :as skills]
            [clajent.cli.turn :as turn]
            [clajent.core]
            [clajent.durable :as durable]
            [clajent.gh]
            [clajent.git]
            [clajent.internal.hermetic :as hermetic]
            [clajent.internal.liveness :as liveness]
            [clajent.python-fixtures :as python]
            [clajent.worktree :as worktree]
            [clajent.tools-test-support :refer [with-directory write! error-data issues-repo!]]
            [clojure.data.json :as json]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(deftest built-in-recipe-helpers
  (load-file (str (skills/source-root) "/recipes/review-pr.clj"))
  (load-file (str (skills/source-root) "/recipes/work-issue.clj"))
  (let [args-of #(:cj/args (skills/ns-attrs (skills/ns-form (io/file (skills/source-root) "recipes" (str % ".clj")))))
        review-args #(recipes/parse-args (args-of "review-pr") %)
        work-args #(recipes/parse-args (args-of "work-issue") %)
        slug (ns-resolve 'cj.recipes.work-issue 'slug)]
    (is (= {:provider :codex :pr 42 :focus "tests"} (review-args ["42" "--provider" "codex" "--focus" "tests"])))
    (is (= {:pr 42} (review-args ["42"])) "the provider comes from the tier unless given")
    (is (= {:pr 42 :add-dir ["/a" "/b"]} (review-args ["42" "--add-dir" "/a" "--add-dir=/b"])) "--add-dir repeats")
    (is (= :invalid-input (:kind (error-data #(review-args ["42" "--provider"])))))
    (is (= {:issue 7 :branch "b"} (work-args ["7" "--branch" "b"])))
    (is (= "fix-the-thing" (slug "Fix: the thing!")))
    (is (= "work" (slug "???")))
    (is (= "feat-add-a-cj-project-skill-that-lists" (slug "feat: add a cj project skill that lists bb tasks as EDN")))
    (is (= (apply str (repeat 40 "a")) (slug (apply str (repeat 50 "a")))))
    (is (not (str/ends-with? (slug (apply str (repeat 10 "abcd "))) "-")))))

(deftest work-issue-prompt-comments
  (load-file (str (skills/source-root) "/recipes/work-issue.clj"))
  (let [prompt (ns-resolve 'cj.recipes.work-issue 'prompt)
        section (ns-resolve 'cj.recipes.work-issue 'comments-section)
        issue {"number" 7 "title" "Fix it" "body" "Do the thing."}
        comment (fn [login at body] {"author" {"login" login} "createdAt" at "body" body})]
    (testing "no comments leaves the body last"
      (doseq [cs [nil []]]
        (let [p (prompt (assoc issue "comments" cs))]
          (is (str/ends-with? p "Issue #7: Fix it\n\nDo the thing."))
          (is (not (str/includes? p "Comments")))
          (is (= {:count 0 :truncated? false :text nil} (section cs))))))
    (testing "several comments appear oldest first with author and date"
      (let [cs [(comment "bob" "2026-02-02T00:00:00Z" "Also update docs.")
                (comment "ann" "2026-01-01T00:00:00Z" "Only the CLI part.")]
            p (prompt (assoc issue "comments" cs))
            ann (str/index-of p "--- ann at 2026-01-01T00:00:00Z\nOnly the CLI part.")
            bob (str/index-of p "--- bob at 2026-02-02T00:00:00Z\nAlso update docs.")]
        (is (str/includes? p "Do the thing.\n\nComments ("))
        (is (str/includes? p "later comments can change or narrow the issue body"))
        (is (and ann bob (< ann bob)))
        (is (= {:count 2 :truncated? false} (select-keys (section cs) [:count :truncated?])))))
    (testing "the cap keeps the newest comments"
      (let [cs (mapv #(comment "u" (format "2026-01-%02dT00:00:00Z" %) (str "body-" % (apply str (repeat 40 "x"))))
                     (range 1 11))
            {:keys [text count truncated?]} (section cs 250)]
        (is (= 10 count))
        (is truncated?)
        (is (= ["8" "9" "10"] (mapv second (re-seq #"body-(\d+)" text))))
        (is (str/includes? text "[7 older comments omitted]"))
        (is (= 50000 @(ns-resolve 'cj.recipes.work-issue 'max-comments)))))
    (testing "a single comment over the cap keeps its end and says so"
      (let [{:keys [text count truncated?]}
            (section [(comment "u" "2026-01-01T00:00:00Z" (str "START" (apply str (repeat 500 "y")) "END"))] 100)]
        (is (= 1 count))
        (is truncated?)
        (is (str/includes? text "--- u at"))
        (is (str/includes? text "[beginning of this comment omitted]"))
        (is (str/ends-with? text "END"))
        (is (not (str/includes? text "START")))
        (is (< (clojure.core/count text) 300))))))

(deftest work-issue-prompt-plan
  (load-file (str (skills/source-root) "/recipes/work-issue.clj"))
  (let [prompt (ns-resolve 'cj.recipes.work-issue 'prompt)
        section (ns-resolve 'cj.recipes.work-issue 'plan-section)
        comment (fn [login at body] {"author" {"login" login} "createdAt" at "body" body})
        issue {"number" 7 "title" "Fix it" "body" "Do the thing."
               "comments" [(comment "ann" "2026-01-01T00:00:00Z" "Only the CLI part.")]}
        pr {"number" 12 "url" "https://github.com/o/r/pull/12" "body" "## Summary\n\nChange the CLI.\n"
            "comments" [(comment "bob" "2026-01-03T00:00:00Z" "Answer: keep the flag.")]}]
    (testing "no pull request leaves the prompt as it was"
      (is (= (prompt issue false) (prompt issue false nil))))
    (testing "the plan and its comments follow the issue and its comments, in that order"
      (let [p (prompt issue false pr)
            parts ["Do the thing." "--- ann at 2026-01-01T00:00:00Z\nOnly the CLI part."
                   "Plan (the body of pull request #12" "## Summary\n\nChange the CLI."
                   "Pull request comments (oldest first; later comments can change or narrow the plan"
                   "--- bob at 2026-01-03T00:00:00Z\nAnswer: keep the flag."]
            at (mapv #(str/index-of p %) parts)]
        (is (every? some? at) (pr-str (zipmap parts at)))
        (is (and (every? some? at) (apply < at)))
        (is (str/starts-with? p (prompt issue false)))
        (is (str/ends-with? p "Answer: keep the flag."))
        (is (= {:truncated? false :comments {:count 1 :truncated? false}} (dissoc (section pr) :text)))))
    (testing "a body over the limit keeps its start and says so"
      (let [{:keys [text truncated? comments]}
            (section (assoc pr "body" (str "START" (apply str (repeat 500 "y")) "END") "comments" []) 100)]
        (is (true? truncated?))
        (is (= {:count 0 :truncated? false} comments))
        (is (str/includes? text "START"))
        (is (not (str/includes? text "END")))
        (is (str/ends-with? text "\n[rest of the plan omitted]"))
        (is (< (count text) 300))))
    (testing "pull request comments over the limit keep the newest"
      (let [cs (mapv #(comment "u" (format "2026-01-%02dT00:00:00Z" %) (str "body-" % (apply str (repeat 40 "x"))))
                     (range 1 11))
            {:keys [text truncated? comments]} (section (assoc pr "comments" cs) 250)]
        (is (false? truncated?))
        (is (= {:count 10 :truncated? true} comments))
        (is (= ["8" "9" "10"] (mapv second (re-seq #"body-(\d+)" text))))
        (is (str/includes? text "[7 older comments omitted]"))))
    (testing "a blank body with comments says the body is empty"
      (let [{:keys [text]} (section (assoc pr "body" nil))]
        (is (str/includes? text "#12, written for this issue before work started; check it against the code):\n\n[The pull request has no body.]\n\nPull request comments"))
        (is (str/ends-with? text "Answer: keep the flag."))))
    (testing "no pull request, or one with a blank body and no comments, adds nothing"
      (doseq [p [nil (assoc pr "body" "  \n" "comments" []) {"number" 12}]]
        (is (nil? (section p)) (pr-str p))
        (is (= (prompt issue false) (prompt issue false p)))))))

(deftest work-issue-finds-the-branch-pr
  (load-file (str (skills/source-root) "/recipes/work-issue.clj"))
  (with-directory
    (fn [dir]
      (let [repo (issues-repo! dir)
            _ (clajent.git/git repo "-c" "user.email=t@example.invalid" "-c" "user.name=T" "-c" "commit.gpgSign=false"
                               "-c" "core.hooksPath=/dev/null" "commit" "-q" "--allow-empty" "-m" "second")
            head (clajent.git/resolve-commit repo "HEAD")
            parent (clajent.git/resolve-commit repo "HEAD~1")
            elsewhere (apply str (repeat 40 "e"))
            branch-pr (ns-resolve 'cj.recipes.work-issue 'branch-pr)
            calls (atom [])
            lookup (fn lookup
                     ([rows] (lookup rows nil))
                     ([rows repo-name]
                      (reset! calls [])
                      (with-redefs [clajent.gh/pr-list (fn [opts] (swap! calls conj [:list opts]) rows)
                                    clajent.gh/pr-view (fn [n opts]
                                                         (swap! calls conj [:view n opts])
                                                         {"number" n "url" (str "u/" n) "body" "Plan." "comments" []})]
                        (branch-pr repo "main" repo-name))))
            row (fn row ([n sha] (row n sha "main"))
                  ([n sha branch] {"number" n "url" (str "u/" n) "headRefName" branch "headRefOid" sha}))
            view (fn [n] {:pr {"number" n "url" (str "u/" n) "body" "Plan." "comments" []}})]
        (testing "a pull request whose head is HEAD is read with its body and comments"
          (is (= (view 12) (lookup [(row 12 head)])))
          (let [[[_ list-opts] [_ n view-opts]] @calls]
            (is (= {:cwd repo :head "main" :state "open"} (dissoc list-opts :fields)))
            (is (some #{"headRefOid"} (:fields list-opts)))
            (is (= 12 n))
            (is (= repo (:cwd view-opts)))
            (is (every? (set (:fields view-opts)) ["number" "url" "body" "comments"]))
            (is (not (contains? view-opts :repo)))))
        (testing "a head that is an ancestor of HEAD counts"
          (is (= (view 12) (lookup [(row 12 parent)]))))
        (testing "a head that is not on the local branch, such as a fork's, is not used and the result says so"
          (doseq [sha [elsewhere "--output=x" nil]]
            (let [{:keys [pr warning]} (lookup [(row 12 sha)])]
              (is (nil? pr))
              (is (str/includes? warning "#12"))
              (is (str/includes? warning "not on the local branch"))))
          (is (not-any? #(= :view (first %)) @calls))
          (is (str/includes? (:warning (lookup [(row 12 elsewhere) (row 13 elsewhere)])) "#12, #13")))
        (testing "more than one pull request on the branch's commits gives no plan and names them"
          (let [{:keys [pr warning]} (lookup [(row 12 head) (row 13 parent) (row 14 elsewhere)])]
            (is (nil? pr))
            (is (= "main has more than one open pull request on its commits (#12, #13); no plan was added" warning))))
        (testing "a row on another branch name is left out"
          (is (nil? (lookup [(row 12 head "other")])))
          (is (= (view 13) (lookup [(row 12 head "other") (row 13 head)]))))
        (testing "no open pull request gives nil and no warning"
          (is (nil? (lookup [])))
          (is (= 1 (count @calls))))
        (testing ":repo is passed to both reads"
          (lookup [(row 12 head)] "o/r")
          (is (= ["o/r" "o/r"] (map #(:repo (peek %)) @calls))))))))

(deftest turn-prompts-name-the-check-recipe-only-when-the-project-has-one
  (load-file (str (skills/source-root) "/recipes/address-review.clj"))
  (load-file (str (skills/source-root) "/recipes/work-issue.clj"))
  (let [check-recipe? turn/check-recipe?
        issue-prompt (ns-resolve 'cj.recipes.work-issue 'prompt)
        review-prompt (ns-resolve 'cj.recipes.address-review 'prompt)
        issue {"number" 7 "title" "Fix it" "body" "Do the thing."}
        view {"title" "Fix it" "headRefName" "issue-1" "baseRefName" "main" "body" "Body."}
        finding [{:number 1 :finding {"severity" "high" "file" "src/a.clj" "line" 1 "summary" "Bug"}}]
        diff {:text "" :truncated? false}
        check-src "(ns cj.project.check \"Run the checks.\")\n(defn -main [_] {:ok? true})\n"
        run-checks-once? #(= 1 (clojure.core/count (re-seq #"(?i)run the project's checks" %)))]
    (with-directory
      (fn [dir]
        (with-redefs [skills/config-dir (constantly (io/file dir "user"))]
          (testing "no project check recipe"
            (is (false? (check-recipe? dir)))
            (doseq [p [(issue-prompt issue (check-recipe? dir)) (review-prompt view finding diff (check-recipe? dir))]]
              (is (run-checks-once? p))
              (is (not (str/includes? p "cj run check")))
              (is (str/includes? p "test commands the project documents"))))
          (testing "a user check recipe is not the project's"
            (write! dir "user/recipes/check.clj" check-src)
            (is (false? (check-recipe? dir))))
          (testing "a project check recipe"
            (write! dir ".cj/recipes/check.clj" check-src)
            (is (true? (check-recipe? dir)))
            (doseq [p [(issue-prompt issue (check-recipe? dir)) (review-prompt view finding diff (check-recipe? dir))]]
              (is (run-checks-once? p))
              (is (str/includes? p "`cj run check`"))
              (is (str/includes? p ":ok? true"))
              (is (not (str/includes? p "test commands the project documents"))))))))))

(deftest work-issue-disables-claude-background-tasks
  (load-file (str (skills/source-root) "/recipes/work-issue.clj"))
  (let [turn-options turn/turn-options
        env {"CLAUDE_CODE_DISABLE_BACKGROUND_TASKS" "1"}]
    (is (= {"env" env} (:settings (turn-options :claude {:effort "high"} {}))))
    (is (= "high" (:effort (turn-options :claude {:effort "high"} {}))))
    (is (not (contains? (turn-options :codex {} {}) :settings)))))

(deftest work-issue-main-reads-comments
  (load-file (str (skills/source-root) "/recipes/work-issue.clj"))
  (with-directory
    (fn [dir]
      (let [repo (str dir "/repo")
            g #(apply clajent.git/git repo "-c" "user.email=t@example.invalid" "-c" "user.name=T"
                      "-c" "commit.gpgSign=false" "-c" "core.hooksPath=/dev/null" %&)
            seen (atom {})
            main (ns-resolve 'cj.recipes.work-issue '-main)
            user-dir (System/getProperty "user.dir")]
        (write! repo "a.txt" "a")
        (write! repo "AGENTS.md" "# Rules\n")
        (g "init" "-q" "--initial-branch=main")
        (g "add" "a.txt" "AGENTS.md")
        (g "commit" "-q" "-m" "init")
        (try
          (System/setProperty "user.dir" repo)
          (let [work! (fn [opts]
                        (with-redefs [config/user-file (constantly (io/file dir "no-user" "cj.edn"))
                                      clajent.gh/issue-view
                                      (fn [n opts]
                                        (swap! seen assoc :fields (:fields opts))
                                        {"number" n "title" "Fix it" "body" "Body."
                                         "comments" [{"author" {"login" "ann"} "createdAt" "2026-01-01T00:00:00Z"
                                                      "body" "Only the CLI part."}]})
                                      clajent.core/run!
                                      (fn [request & _] (swap! seen assoc :prompt (:prompt request)
                                                           :context (:context request)
                                                           :provider-options (:provider-options request))
                                        {:status :completed :text "done"})]
                          (main (merge {:issue 7 :provider :claude} opts))))
                result (work! {})]
            (is (some #{"comments"} (:fields @seen)))
            (is (str/includes? (:prompt @seen) "Run the checks in the foreground"))
            (is (= "1" (get-in @seen [:provider-options :settings "env" "CLAUDE_CODE_DISABLE_BACKGROUND_TASKS"])))
            (is (str/includes? (:prompt @seen) "--- ann at 2026-01-01T00:00:00Z\nOnly the CLI part."))
            (is (= {:count 1 :truncated? false} (:comments result)))
            (is (= "issue-7-fix-it" (:branch result)))
            (is (= (str dir "/repo.worktrees/issue-7-fix-it") (:worktree result)))
            (is (= "main" (str/trim (g "branch" "--show-current"))) "the main checkout stays on its branch")
            (testing "the hermetic turn is given the worktree's AGENTS.md through :context"
              (let [agents (.getAbsolutePath (io/file (:worktree result) "AGENTS.md"))]
                (is (= {:mode :hermetic :instructions [agents] :env-passthrough config/cj-env} (:context @seen)))
                (is (not (contains? (:provider-options @seen) :append-system-prompt-file)))
                (is (= [agents] (:instructions result)))))
            (testing "--ambient appends an AGENTS.md that no CLAUDE.md imports for Claude"
              (let [result (work! {:ambient true :branch "b2"})
                    agents (.getAbsolutePath (io/file (:worktree result) "AGENTS.md"))]
                (is (= (str dir "/repo.worktrees/b2") (:worktree result)))
                (is (= {:mode :ambient} (:context @seen)))
                (is (= agents (get-in @seen [:provider-options :append-system-prompt-file])))
                (is (= [agents] (:instructions result))))))
          (finally (System/setProperty "user.dir" user-dir)))))))

(defn- parent-lock
  "A cj claim reason naming this test process's parent, live with its real
  start instant, stale with started."
  ([] (parent-lock nil))
  ([started]
   (let [parent (.get (.parent (java.lang.ProcessHandle/current)))
         started (or started (some-> (.orElse (.startInstant (.info parent)) nil) str))]
     (str "cj pid=" (.pid parent) (when started (str " started=" started)) " what=other session"))))

(deftest work-issue-runs-in-a-claimed-checkout
  (load-file (str (skills/source-root) "/recipes/work-issue.clj"))
  (with-directory
    (fn [dir]
      (let [repo (issues-repo! dir)
            g #(apply clajent.git/git %1 "-c" "user.email=t@example.invalid" "-c" "user.name=T"
                      "-c" "commit.gpgSign=false" "-c" "core.hooksPath=/dev/null" %&)
            main (ns-resolve 'cj.recipes.work-issue '-main)
            turns (atom [])
            pr-lists (atom [])
            run (fn [opts]
                  (with-redefs [config/user-file (constantly (io/file dir "no-user" "cj.edn"))
                                clajent.gh/issue-view fake-issue-view
                                clajent.gh/pr-list (fn [opts] (swap! pr-lists conj (select-keys opts [:cwd :head])) [])
                                clajent.core/run!
                                (fn [request & _]
                                  (let [cwd (:cwd request)]
                                    (swap! turns conj {:cwd cwd :claim (:owner (worktree/find repo {:path cwd}))})
                                    (spit (str cwd "/a.txt") "changed")
                                    {:status :completed :text "done"}))]
                    (in-dir repo #(main (merge {:issue 7 :provider :claude :no-gate true} opts)))))
            wt (fn [b] (str dir "/repo.worktrees/" b))]
        (testing "by default the turn runs in a new claimed worktree, leaving the main checkout as it is"
          (write! repo "local.txt" "uncommitted")
          (let [result (run {})
                {:keys [cwd claim]} (peek @turns)]
            (is (= :completed (:status result)))
            (is (= (wt "issue-7-fix-7") cwd (:worktree result)))
            (is (= {:pid (.pid (java.lang.ProcessHandle/current)) :what "work-issue 7" :live? true}
                   (select-keys claim [:pid :what :live?])))
            (is (false? (:claimed? (worktree/find repo {:path cwd}))) "the claim is released after the turn")
            (is (= "main" (str/trim (clajent.git/git repo "branch" "--show-current"))))
            (is (= "a" (slurp (str repo "/a.txt"))))
            (is (.exists (io/file repo "local.txt")))
            (is (not (.exists (io/file cwd "local.txt"))) "uncommitted changes are not carried over")
            (is (= [(str repo " has uncommitted changes; the new worktree starts from HEAD without them")]
                   (:warnings result)) "and the result says so")
            (is (= [{:path "a.txt" :added 1 :deleted 1}] (:diff-stat result)))
            (is (empty? @pr-lists) "a new branch has no pull request to read")))
        (testing "an existing branch is refused without --existing"
          (reset! turns [])
          (is (= :already-exists (:kind (error-data #(run {})))))
          (is (empty? @turns)))
        (io/delete-file (io/file repo "local.txt"))
        (testing "--worktree runs in a prepared worktree and keeps its kickoff commit"
          (worktree/create! repo {:branch "issue-7-prepared"})
          (g (wt "issue-7-prepared") "commit" "-q" "--allow-empty" "-m" "chore: start work on #7")
          (let [kickoff (clajent.git/resolve-commit repo "refs/heads/issue-7-prepared")
                result (run {:worktree "../repo.worktrees/issue-7-prepared"})]
            (is (= (wt "issue-7-prepared") (:cwd (peek @turns)) (:worktree result)))
            (is (= [{:cwd (wt "issue-7-prepared") :head "issue-7-prepared"}] @pr-lists)
                "the branch's open pull request is looked for")
            (is (not (contains? (:context result) :plan)))
            (is (= {:branch "issue-7-prepared" :base kickoff} (select-keys result [:branch :base])))
            (is (not (contains? result :warnings)))
            (is (= kickoff (clajent.git/resolve-commit (wt "issue-7-prepared") "HEAD")))
            (is (= "chore: start work on #7" (:subject (first (clajent.git/log (wt "issue-7-prepared") {:n 1})))))))
        (testing "--worktree refuses a dirty worktree, another branch, or a path that is no worktree"
          (reset! turns [])
          (is (= :dirty-worktree (:kind (error-data #(run {:worktree (wt "issue-7-prepared")})))))
          (g (wt "issue-7-prepared") "checkout" "--" "a.txt")
          (is (= :wrong-branch (:kind (error-data #(run {:worktree (wt "issue-7-prepared") :branch "other"})))))
          (is (= :worktree-not-found (:kind (error-data #(run {:worktree dir})))))
          (is (empty? @turns))
          (is (false? (:claimed? (worktree/find repo {:path (wt "issue-7-prepared")})))))
        (testing "--branch NAME --existing creates a worktree for a branch that has none"
          (clajent.git/git repo "branch" "issue-7-loose")
          (reset! pr-lists [])
          (let [result (run {:branch "issue-7-loose" :existing true})]
            (is (= (wt "issue-7-loose") (:worktree result)))
            (is (= [{:cwd (wt "issue-7-loose") :head "issue-7-loose"}] @pr-lists))
            (is (= "issue-7-loose" (str/trim (clajent.git/git (wt "issue-7-loose") "branch" "--show-current")))))
          (is (= :not-found (:kind (error-data #(run {:branch "issue-7-missing" :existing true}))))))
        (testing "a worktree a live process claimed stops the recipe before any turn, naming the owner"
          (reset! turns [])
          (g (wt "issue-7-prepared") "checkout" "--" "a.txt")
          (clajent.git/git repo "worktree" "lock" "--reason" (parent-lock) (wt "issue-7-prepared"))
          (let [data (error-data #(run {:worktree (wt "issue-7-prepared")}))]
            (is (= :worktree-claimed (:kind data)))
            (is (= "other session" (get-in data [:owner :what])))
            (is (true? (get-in data [:owner :live?]))))
          (is (empty? @turns)))
        (testing "a stale claim from a dead owner is taken over"
          (clajent.git/git repo "worktree" "unlock" (wt "issue-7-prepared"))
          (clajent.git/git repo "worktree" "lock" "--reason" (parent-lock "2000-01-01T00:00:00Z") (wt "issue-7-prepared"))
          (is (= :completed (:status (run {:worktree (wt "issue-7-prepared")}))))
          (is (= "work-issue 7" (:what (:claim (peek @turns)))))
          (is (nil? (:owner (worktree/find repo {:path (wt "issue-7-prepared")})))))
        (testing "--here switches the current checkout, which must be clean, and claims it"
          (write! repo "dirty.txt" "x")
          (is (= :dirty-worktree (:kind (error-data #(run {:here true :branch "here-7"})))))
          (io/delete-file (io/file repo "dirty.txt"))
          (reset! pr-lists [])
          (let [result (run {:here true :branch "here-7"})]
            (is (empty? @pr-lists) "--here makes a new branch")
            (is (= repo (:worktree result) (:cwd (peek @turns))))
            (is (= "work-issue 7" (:what (:claim (peek @turns)))))
            (is (= "here-7" (str/trim (clajent.git/git repo "branch" "--show-current"))))
            (is (false? (:claimed? (worktree/find repo {:path repo}))))))
        (testing "flags that name no single checkout"
          (doseq [opts [{:here true :worktree "x"} {:here true :existing true :branch "b"}
                        {:worktree "x" :existing true :branch "b"} {:existing true}]]
            (is (= :invalid-input (:kind (error-data #(run opts)))) (pr-str opts))))))))

(deftest work-issues-runs-concurrently-in-worktrees
  (recipes/load-recipe! (str (skills/source-root) "/recipes/work-issues.clj"))
  (with-directory
    (fn [dir]
      (let [repo (issues-repo! dir)
            main (ns-resolve 'cj.recipes.work-issues '-main)
            active (atom 0) peak (atom 0) cwds (atom {})
            both (java.util.concurrent.CountDownLatch. 2)
            overlapped (atom [])
            result (with-redefs [clajent.gh/issue-view fake-issue-view
                                 clajent.core/run!
                                 (fn [request & _]
                                   (let [n (issue-of (:prompt request))]
                                     (swap! cwds assoc n (:cwd request))
                                     (when (= 2 n) (throw (ex-info "provider broke" {:kind :provider})))
                                     (swap! peak max (swap! active inc))
                                     (try
                                       (.countDown both)
                                       (swap! overlapped conj (.await both 10 java.util.concurrent.TimeUnit/SECONDS))
                                       (spit (str (:cwd request) "/a.txt") (str "changed by " n))
                                       (spit (str (:cwd request) "/new-" n ".txt") "new")
                                       {:status :completed :text (str "done " n) :cost-usd 0.25}
                                       (finally (swap! active dec)))))]
                     (in-dir repo #(main {:issue [1 2 3] :provider :claude :concurrency 2})))
            worktrees (str dir "/repo.worktrees")]
        (testing "turns overlap and results keep input order"
          (is (= [true true] @overlapped))
          (is (= 2 @peak))
          (is (= [1 2 3] (mapv :issue (:issues result)))))
        (testing "each issue runs in its own worktree on a new branch"
          (is (= worktrees (:dir result)))
          (doseq [n [1 2 3]]
            (let [branch (str "issue-" n "-fix-" n)
                  path (str worktrees "/" branch)
                  r (nth (:issues result) (dec n))]
              (is (= path (:worktree r) (get @cwds n)))
              (is (= branch (:branch r)))
              (is (= branch (str/trim (clajent.git/git path "branch" "--show-current"))))))
          (is (= "main" (str/trim (clajent.git/git repo "branch" "--show-current"))))
          (is (= "a" (slurp (str repo "/a.txt"))) "the main checkout is untouched"))
        (testing "a failure is reported without stopping the others"
          (is (= [:completed :failed :completed] (mapv :status (:issues result))))
          (is (= "provider broke" (get-in result [:issues 1 :error :message])))
          (is (= #{"a.txt" "new-1.txt"} (set (map :path (get-in result [:issues 0 :diff-stat]))))))
        (is (= 0.5 (:cost-usd result)))
        (is (= {"a.txt" [1 3]} (:overlap result)))
        (is (some #{(str "git worktree remove '" worktrees "/issue-1-fix-1'")} (:cleanup result)))
        (is (some #{"git branch -D 'issue-3-fix-3'"} (:cleanup result)))))))

(deftest work-issues-claims-each-worktree-for-its-turn
  (recipes/load-recipe! (str (skills/source-root) "/recipes/work-issues.clj"))
  (with-directory
    (fn [dir]
      (let [repo (issues-repo! dir)
            main (ns-resolve 'cj.recipes.work-issues '-main)
            add-worktrees (ns-resolve 'cj.recipes.work-issues 'add-worktrees!)
            add! @add-worktrees
            wt #(str dir "/repo.worktrees/issue-" % "-fix-" %)
            claims (atom {})
            result (with-redefs-fn
                     {#'clajent.gh/issue-view fake-issue-view
                      #'config/user-file (constantly (io/file dir "missing.edn"))
                      add-worktrees (fn [cwd base items]
                                      (add! cwd base items)
                                      ;; Another session claims issue 3's worktree before its turn starts.
                                      (clajent.git/git cwd "worktree" "lock" "--reason" (parent-lock) (wt 3)))
                      #'clajent.core/run! (fn [request & _]
                                            (let [n (issue-of (:prompt request))]
                                              (swap! claims assoc n (:owner (worktree/find repo {:path (:cwd request)})))
                                              (when (= 2 n) (throw (ex-info "provider broke" {:kind :provider})))
                                              {:status :completed :text "done"}))}
                     #(in-dir repo (fn [] (main {:issue [1 2 3] :provider :claude :concurrency 1}))))]
        (testing "each turn sees its worktree claimed by this process"
          (is (= {1 {:pid (.pid (java.lang.ProcessHandle/current)) :what "work-issues 1" :live? true}
                  2 {:pid (.pid (java.lang.ProcessHandle/current)) :what "work-issues 2" :live? true}}
                 (update-vals @claims #(select-keys % [:pid :what :live?])))))
        (testing "a worktree a live process claimed fails that issue with :worktree-claimed, naming the owner, and runs no turn"
          (is (= [:completed :failed :failed] (mapv :status (:issues result))))
          (is (= :worktree-claimed (get-in result [:issues 2 :error :data :kind])))
          (is (= "other session" (get-in result [:issues 2 :error :data :owner :what]))))
        (testing "every claim is released afterwards, the failed issue's included, and the other session's is left"
          (is (nil? (:owner (worktree/find repo {:path (wt 1)}))))
          (is (nil? (:owner (worktree/find repo {:path (wt 2)}))))
          (is (= "other session" (get-in (worktree/find repo {:path (wt 3)}) [:owner :what]))))))))

(def ^:private version-double
  (fn [provider _] {:executable (str "/opt/" (name provider)) :version "9.9.9 (double)"}))

(defn- work-with-double
  "Run work-issue's work! in a fresh repository under dir/name with the provider
  double, one fixture map per provider invocation, after (prepare repo) when
  given. Returns [result providers]."
  [dir name fixtures opts & [prepare]]
  (let [repo (issues-repo! (str dir "/" name))
        binary (python/fixture "provider.py")
        work! (ns-resolve 'cj.recipes.work-issue 'work!)
        ;; core/run! starts its turn with start!, as a turn with receipts on does.
        real clajent.core/start!
        calls (atom [])]
    (.setExecutable (io/file binary) true)
    (write! repo ".gitignore" double-files)
    (when prepare (prepare repo))
    (let [result (with-redefs [clajent.core/start!
                               (fn [request & [execution-options]]
                                 (spit (str repo "/fixture.json") (json/write-str (nth fixtures (count @calls))))
                                 (swap! calls conj (:provider request))
                                 (real request (assoc execution-options :binary binary)))]
                   (work! repo (fake-issue-view 9 nil)
                          (merge {:issue 9 :branch "main" :base (str/trim (clajent.git/git repo "rev-parse" "HEAD"))
                                  :fragment {:provider :codex :model "m"} :tier :default
                                  :fallback {:tier :claude-default :fragment {:provider :claude}}
                                  :no-gate true :user-settings false}
                                 opts)))]
      [result @calls])))

(deftest work-issue-falls-back-on-capacity
  (load-file (str (skills/source-root) "/recipes/work-issue.clj"))
  (with-directory
    (fn [dir]
      (testing "a capacity failure that changed nothing runs once more on the fallback tier"
        (let [[result calls] (work-with-double dir "fallback" [{"mode" "capacity"} {"text" "fixed"}] {})]
          (is (= [:codex :claude] calls))
          (is (= :completed (:status result)))
          (is (= "fixed" (:summary result)))
          (is (= [:claude :claude-default] [(:provider result) (:tier result)]))
          (is (= [{:tier :default :provider :codex :model "m" :status :failed
                   :session {:provider :codex :id "c5bcce9c-3562-4d6f-b665-447d9b410333"}}
                  {:tier :claude-default :provider :claude :model nil :status :completed
                   :session {:provider :claude :id "synthetic-session"}}]
                 (mapv #(dissoc % :error :turn-id) (:attempts result)))
              "each attempt, the failed one too, keeps its model and native session")
          (is (every? string? (map :turn-id (:attempts result))))
          (is (apply distinct? (map :turn-id (:attempts result))) "each turn's own id")
          (is (= {:provider :claude :id "synthetic-session"} (:session result)) "the session of the turn that finally ran")
          (is (= :capacity (get-in result [:attempts 0 :error :kind])))
          (is (not (contains? result :error)))))
      (testing "a turn that changed the checkout is not retried"
        (let [[result calls] (work-with-double dir "changed" [{"mode" "capacity" "write_file" "half.txt"}] {})]
          (is (= [:codex] calls))
          (is (= :failed (:status result)))
          (is (= :capacity (get-in result [:error :kind])))
          (is (= [:codex :default] [(:provider result) (:tier result)]))
          (is (= [:default] (mapv :tier (:attempts result))))
          (is (str/includes? (pr-str (:changes result)) "half.txt"))))
      (testing "other failures and tiers without a fallback are not retried"
        (doseq [[name fixture opts] [["other" {"mode" "native-failure"} {}]
                                     ["none" {"mode" "capacity"} {:fallback nil}]]]
          (let [[result calls] (work-with-double dir name [fixture] opts)]
            (is (= [:codex] calls) name)
            (is (= :failed (:status result)) name)
            (is (= 1 (count (:attempts result))) name)
            (is (= {:provider :codex :id "c5bcce9c-3562-4d6f-b665-447d9b410333"}
                   (:session result) (get-in result [:attempts 0 :session]))
                (str name ": a failed turn keeps its session")))))
      (testing "a turn whose provider reports no session says so with :session nil"
        (let [[result] (work-with-double dir "no-session" [{"omit_session_start" true "text" "fixed"}] {})]
          (is (= :completed (:status result)))
          (is (contains? result :session))
          (is (nil? (:session result)))
          (is (= [{:tier :default :provider :codex :model "m" :status :completed :session nil}]
                 (mapv #(dissoc % :turn-id) (:attempts result)))))))))

(defn- work-with-receipts
  "work-with-double with receipts on for the work-issue recipe and a provider
  version double. Returns [result calls receipts]."
  [dir name fixtures opts & [prepare]]
  (let [out (java.io.StringWriter.)
        [result calls] (with-redefs [receipts/provider-version version-double]
                         (receipts/with-receipts out
                           #(receipts/with-recipe "work-issue"
                              (fn [] (work-with-double dir name fixtures opts prepare)))))]
    [result calls (receipts/parse (str out))]))

(deftest work-issue-writes-receipts-when-asked
  (load-file (str (skills/source-root) "/recipes/work-issue.clj"))
  (with-directory
    (fn [dir]
      (let [codex-session {:provider :codex :id "c5bcce9c-3562-4d6f-b665-447d9b410333"}
            claude-session {:provider :claude :id "synthetic-session"}
            envelope (fn [& providers] {:cj (receipts/cj-source)
                                        :providers (into {} (map (juxt identity #(version-double % nil))) providers)})]
        (testing "without receipts the turn writes none, and its result has its envelope"
          (is (nil? (receipts/context)))
          (let [err (java.io.StringWriter.)
                [result] (with-redefs [receipts/provider-version version-double]
                           (binding [*err* err] (work-with-double dir "off" [{"text" "fixed"}] {})))]
            (is (= "" (str err)))
            (is (= (envelope :codex) (:envelope result)))))
        (testing "a turn writes :start, :session and :finish, which share its :turn-id"
          (let [[result _ rs] (work-with-receipts dir "success" [{"text" "fixed"}] {})
                [start session finish] rs
                repo (str dir "/success/repo")]
            (is (= [:start :session :finish] (mapv :cj/receipt rs)))
            (is (= [(get-in result [:attempts 0 :turn-id])] (distinct (map :turn-id rs))) "the attempt's :turn-id")
            (is (every? #(= {:recipe "work-issue" :run nil :owner (liveness/current)} (select-keys % [:recipe :run :owner])) rs))
            (is (every? #(java.time.Instant/parse (:at %)) rs))
            (is (= {:cwd repo :tier :default :provider :codex :model "m" :envelope (envelope :codex)}
                   (select-keys start [:cwd :tier :provider :model :envelope])))
            (is (= (:envelope start) (:envelope result)) "the result's envelope, with receipts on too")
            (is (or (string? (get-in start [:envelope :cj :revision]))
                    (#{:non-git :unknown} (get-in start [:envelope :cj :revision])))
                "the cj source revision, or why there is none")
            (is (= codex-session (:session session)))
            (is (= {:status :completed :session codex-session} (select-keys finish [:status :session :error])))
            (is (nat-int? (:duration-ms finish)))
            (is (= codex-session (:session result)))
            (testing "and holds no prompt or model output"
              (doseq [text ["Resolve this GitHub issue" "Narration" "fixed"]]
                (is (not (str/includes? (pr-str rs) text)) text)))))
        (testing "a fallback writes each turn's receipts, the failed one's error kind in its :finish"
          (let [[result calls rs] (work-with-receipts dir "fallback" [{"mode" "capacity"} {"text" "fixed"}] {})
                starts (filter #(= :start (:cj/receipt %)) rs)
                finishes (filter #(= :finish (:cj/receipt %)) rs)]
            (is (= [:codex :claude] calls))
            (is (= [:start :session :finish :start :session :finish] (mapv :cj/receipt rs)))
            (is (= (map :turn-id (:attempts result)) (map :turn-id starts) (map :turn-id finishes))
                "each attempt's receipts carry its :turn-id")
            (is (= [[:default :codex "m"] [:claude-default :claude nil]] (map (juxt :tier :provider :model) starts))
                "the fallback tier's provider and model, nil for the provider's default")
            (is (= (map (juxt :tier :provider :model) (:attempts result)) (map (juxt :tier :provider :model) starts)))
            (is (= [{:status :failed :session codex-session :error {:kind :capacity}}
                    {:status :completed :session claude-session}]
                   (map #(select-keys % [:status :session :error]) finishes)))
            (is (= (envelope :codex :claude) (:envelope result)) "every provider that ran")))
        (testing "a provider that reports no session writes no :session receipt and finishes with :session nil"
          (let [[_ _ rs] (work-with-receipts dir "no-session" [{"omit_session_start" true}] {})]
            (is (= [:start :finish] (mapv :cj/receipt rs)))
            (is (= {:status :completed :session nil} (select-keys (peek rs) [:status :session])))))
        (testing "a turn stopped at a usage limit finishes :failed with the limit's kind and reset"
          (let [[result _ rs] (work-with-receipts dir "limited" [{"mode" "usage-limit" "resets_at" 1793304000}]
                                                  {:fragment {:provider :claude}})]
            (is (= :interrupted (:status result)))
            (is (= {:status :failed :session claude-session
                    :error {:kind :usage-limit :resets-at "2026-10-29T20:00:00Z"}}
                   (select-keys (peek rs) [:status :session :error])))))
        (testing "a turn that continues an interrupted one reports the session it continues"
          (let [earlier {:provider :claude :id "earlier-session"}
                [result _ rs] (work-with-receipts dir "resumed" [{"session" "earlier-session" "text" "fixed"}]
                                                  {:resume {:tier :default :session earlier}
                                                   :fragment {:provider :claude}})]
            (is (= [:start :session :finish] (mapv :cj/receipt rs)))
            (is (= [earlier earlier] (keep :session rs)))
            (is (= earlier (:session result) (get-in result [:attempts 0 :session])))))))))

(def ^:private reset-ms
  "1793304000000, 2026-10-29T20:00:00Z: the reset the usage-limit fixtures report."
  1793304000000)

(def ^:private resets-at "2026-10-29T20:00:00Z")

(defn- with-clock
  "Call f with clajent.cli.turn's clock at ms and its sleep! advancing the
  clock instead of sleeping. Returns [f's value, the sleeps in ms]."
  [ms f]
  (let [clock (atom ms) sleeps (atom [])]
    [(with-redefs [turn/now-ms (fn [] @clock)
                   turn/sleep! (fn [ms] (swap! sleeps conj ms) (swap! clock + ms))]
       (f))
     @sleeps]))

(deftest usage-limit-state-and-report
  (let [error {:kind :usage-limit :resets-at resets-at :message "limit"}
        margin turn/reset-margin-ms]
    (testing "without waiting, the first limit stops the run"
      (let [limit (turn/usage-limit false)]
        (is (nil? (turn/stop-error limit)))
        (is (false? (turn/pause! limit error)))
        (is (= error (turn/stop-error limit)))))
    (is (false? (turn/pause! nil error)) "a run without a shared limit stops")
    (testing "waiting sleeps until the reset and a margin, after which turns start"
      (let [limit (turn/usage-limit true)
            [[paused started] sleeps] (with-clock (- reset-ms 600000)
                                        #(vector (turn/pause! limit error) (turn/stop-error limit)))]
        (is (true? paused))
        (is (nil? started))
        (is (= [(+ 600000 margin)] sleeps))))
    (testing "a reset a few seconds past is still waited out to the margin"
      (let [[paused sleeps] (with-clock (+ reset-ms 10000) #(turn/pause! (turn/usage-limit true) error))]
        (is (true? paused))
        (is (= [(- margin 10000)] sleeps))))
    (testing "a reset past the margin, too far away or unknown stops the run although it waits"
      (doseq [[ms error] [[(+ reset-ms margin 1000) error]
                          [(- reset-ms turn/max-reset-wait-ms 1) error]
                          [reset-ms (dissoc error :resets-at)]]]
        (let [limit (turn/usage-limit true)
              [paused sleeps] (with-clock ms #(turn/pause! limit error))]
          (is (false? paused))
          (is (= [] sleeps))
          (is (= error (turn/stop-error limit))))))
    (testing "a usage limit with the budget spent stops the run without waiting"
      (let [limit (turn/usage-limit true)
            budget (turn/budget 1)
            _ (swap! (:ledger budget) assoc :spent 1M)
            [again sleeps] (with-clock (- reset-ms 600000)
                             #(turn/run-again? limit budget {:status :failed :error error}))]
        (is (false? again))
        (is (= [] sleeps))
        (is (= error (turn/stop-error limit)))))
    (testing "a budget other turns of the run spend during the wait stops the run after it"
      (let [limit (turn/usage-limit true)
            budget (turn/budget 1)
            clock (atom (- reset-ms 600000))
            again (with-redefs [turn/now-ms (fn [] @clock)
                                turn/sleep! (fn [ms] (swap! clock + ms) (swap! (:ledger budget) assoc :spent 1M))]
                    (turn/run-again? limit budget {:status :failed :error error}))]
        (is (false? again))
        (is (= error (turn/stop-error limit)))))
    (is (false? (turn/run-again? (turn/usage-limit true) nil {:status :failed :error {:kind :capacity}})))
    (testing "the report lists every item once and the latest reset"
      (is (nil? (turn/stop-report [{:issue 1 :status :completed} {:issue 2 :status :failed}] :issue nil "hint")))
      (is (= {:kind :usage-limit :resets-at "2026-10-29T21:00:00Z"
              :finished [1 4] :interrupted [2] :not-started [3] :continue "cj resume ID"}
             (turn/stop-report [{:issue 1 :status :completed}
                                {:issue 2 :status :interrupted :error error}
                                {:issue 3 :status :not-started :error (assoc error :resets-at "2026-10-29T21:00:00Z")}
                                {:issue 4 :status :failed}]
                               :issue "ID" "hint")))
      (is (= "hint" (:hint (turn/stop-report [{:issue 2 :status :interrupted}] :issue nil "hint")))
          "outside a durable run, the recipe's hint"))))

(defn- with-gated-clock
  "Call (f sleeps gate) with clajent.cli.turn's clock at ms and a sleep! that
  appends its ms to the atom sleeps and moves the clock to when it began plus
  ms, as a real sleep would end. The first n sleeps each wait for their gate
  first: (gate i) is {:begun p :release p}, promises sleep i delivers when it
  starts and waits on."
  [ms n f]
  (let [clock (atom ms) sleeps (atom [])
        gates (vec (repeatedly n (fn [] {:begun (promise) :release (promise)})))]
    (with-redefs [turn/now-ms (fn [] @clock)
                  turn/sleep! (fn [ms]
                                (let [start @clock
                                      i (dec (count (swap! sleeps conj ms)))]
                                  (when-let [{:keys [begun release]} (get gates i)]
                                    (deliver begun true)
                                    (deref release 10000 nil))
                                  (swap! clock max (+ start ms))))]
      (f sleeps gates))))

(deftest usage-limit-is-shared-by-the-turns-of-a-run
  (let [error {:kind :usage-limit :resets-at resets-at :message "limit"}
        later (assoc error :resets-at "2026-10-29T21:00:00Z")
        margin turn/reset-margin-ms
        started? #(deref (:begun %) 10000 false)]
    (testing "a turn waiting for a reset stops when another turn of the run stops the run"
      (let [limit (turn/usage-limit true)]
        (with-gated-clock (- reset-ms 600000) 1
          (fn [sleeps [gate]]
            (let [waiting (future (turn/pause! limit error))]
              (is (started? gate))
              (is (false? (turn/pause! limit (dissoc error :resets-at))) "a limit without a reset time")
              (deliver (:release gate) true)
              (is (false? (deref waiting 10000 :timeout)) "the waiting turn does not run again")
              (is (= [(+ 600000 margin)] @sleeps))
              (is (= (dissoc error :resets-at) (turn/stop-error limit))))))))
    (testing "a later reset another turn reports extends the wait of a turn already waiting"
      (let [limit (turn/usage-limit true)]
        (with-gated-clock (- reset-ms 600000) 2
          (fn [sleeps [first-gate second-gate]]
            (let [first-turn (future (turn/pause! limit error))
                  _ (is (started? first-gate))
                  second-turn (future (turn/pause! limit later))]
              (is (started? second-gate))
              (deliver (:release first-gate) true)
              (is (true? (deref first-turn 10000 :timeout)))
              (deliver (:release second-gate) true)
              (is (true? (deref second-turn 10000 :timeout)))
              (is (= [(+ 600000 margin) (+ 4200000 margin) 3600000] @sleeps)
                  "the first turn waits again, from the first reset to the later one")
              (is (nil? (turn/stop-error limit))))))))))

(deftest work-issue-is-interrupted-at-a-usage-limit
  (load-file (str (skills/source-root) "/recipes/work-issue.clj"))
  (with-directory
    (fn [dir]
      (let [work (fn [name fixtures opts & [prepare]]
                   ;; Codex records the limit's typed cause in its session rollout, under this home.
                   (let [codex-home (str dir "/codex-home-" name)]
                     (with-redefs [hermetic/codex-source-home (constantly codex-home)]
                       (work-with-double dir name (mapv #(assoc % "codex_home" codex-home) fixtures) opts prepare))))
            partial "the checkout holds its partial, unchecked edits."
            unchanged "it left the checkout as it found it."
            ;; The double's session ids, and its record of the last invocation.
            codex-session "c5bcce9c-3562-4d6f-b665-447d9b410333"
            seen (fn [name] (json/read-str (slurp (str dir "/" name "/repo/seen.json"))))]
        (doseq [[provider error warning session]
                [[:codex {:kind :usage-limit}
                  (str "The turn stopped at a provider usage limit before it finished; " partial)
                  codex-session]
                 [:claude {:kind :usage-limit :resets-at resets-at :limit-type "five_hour"}
                  (str "The turn stopped at a provider usage limit that resets at " resets-at " before it finished; " partial)
                  "synthetic-session"]]]
          (testing (str "a " (name provider) " usage limit makes the turn :interrupted, without a fallback turn")
            (let [[result calls] (work (name provider) [{"mode" "usage-limit" "resets_at" 1793304000 "write_file" "half.txt"}]
                                       {:fragment {:provider provider}})]
              (is (= [provider] calls))
              (is (= :interrupted (:status result)))
              (is (= {:provider provider :id session} (:session result)) "the native session, to continue it")
              (is (= error (select-keys (:error result) [:kind :resets-at :limit-type])))
              (is (= [{:tier :default :provider provider :model nil :status :failed :session {:provider provider :id session}}]
                     (mapv #(dissoc % :error :turn-id) (:attempts result)))
                  "an attempt keeps the provider's own status")
              (is (= (:resets-at error) (get-in result [:attempts 0 :error :resets-at])))
              (is (str/includes? (pr-str (:changes result)) "half.txt") "the partial edit is left in place")
              (is (some #(= "half.txt" (:path %)) (:diff-stat result)) "a new file shows in :diff-stat")
              (is (= [warning] (:warnings result))))))
        (testing "a turn stopped before it changed anything says so"
          (let [[result] (work "unchanged" [{"mode" "usage-limit"}] {:fragment {:provider :claude}})]
            (is (= :interrupted (:status result)))
            (is (= ["The turn stopped at a provider usage limit before it finished; it left the checkout as it found it."]
                   (:warnings result)))))
        (testing "when the run waits for resets, the turn continues its session on its tier once the limit resets"
          (let [[[result calls] sleeps]
                (with-clock (- reset-ms 3600000)
                  #(work "waits" [{"mode" "usage-limit" "resets_at" 1793304000 "write_file" "half.txt"} {"text" "fixed"}]
                         {:fragment {:provider :claude} :limit (turn/usage-limit true)}))
                {:strs [argv stdin]} (seen "waits")]
            (is (= [(+ 3600000 turn/reset-margin-ms)] sleeps))
            (is (= [:claude :claude] calls))
            (is (some #{["--resume" "synthetic-session"]} (partition 2 1 argv)) "the interrupted turn's session")
            (is (= durable/resume-note stdin) "told that its previous turn was interrupted")
            (is (= :completed (:status result)))
            (is (= "fixed" (:summary result)))
            (is (= [[:default :failed] [:default :completed]] (mapv (juxt :tier :status) (:attempts result))))
            (is (= [{:provider :claude :id "synthetic-session"}] (distinct (map :session (:attempts result))))
                "the continued turn keeps the interrupted one's session")
            (is (= {:provider :claude :id "synthetic-session"} (:session result)))
            (is (not (contains? result :warnings)))))
        (testing "a budget other turns spend while the run waits stops it after the wait, and the turn stays :interrupted"
          (let [budget (turn/budget 1)
                limit (turn/usage-limit true)
                clock (atom (- reset-ms 3600000))
                [result calls] (with-redefs [turn/now-ms (fn [] @clock)
                                             turn/sleep! (fn [ms] (swap! clock + ms) (turn/spend! budget {:cost-usd 1M}))]
                                 (work "spent-while-waiting"
                                       [{"mode" "usage-limit" "resets_at" 1793304000 "write_file" "half.txt" "cost" 0.25}
                                        {"text" "fixed"}]
                                       {:fragment {:provider :claude} :limit limit :budget budget}))]
            (is (= [:claude] calls) "no turn starts with nothing left to cap it at")
            (is (= :interrupted (:status result)))
            (is (= {:provider :claude :id "synthetic-session"} (:session result)))
            (is (== 0.25 (:cost-usd result)))
            (is (= [(str "The turn stopped at a provider usage limit that resets at " resets-at " before it finished; " partial)]
                   (:warnings result)))
            (is (= :usage-limit (:kind (turn/stop-error limit))) "the run is stopped")))
        (testing "a resumed turn that stops again without editing still reports what the earlier turn left"
          (let [opts {:fragment {:provider :claude} :resume {:tier :default :session {:provider :claude :id "earlier-session"}}}
                g (fn [repo & args]
                    (apply clajent.git/git repo "-c" "user.email=t@example.invalid" "-c" "user.name=T"
                           "-c" "commit.gpgSign=false" "-c" "core.hooksPath=/dev/null" args))
                ;; Commit the double's .gitignore, so the checkout is clean.
                clean! (fn [repo] (g repo "add" ".gitignore") (g repo "commit" "-q" "-m" "ignore the double's files"))
                [result calls] (work "resumes-limited" [{"mode" "usage-limit"}] opts
                                     #(do (clean! %) (write! % "half.txt" "written by the earlier turn")))
                [clean] (work "resumes-limited-clean" [{"mode" "usage-limit"}] opts clean!)]
            (is (= [:claude] calls))
            (is (= :interrupted (:status result)))
            (is (= [(str "The turn stopped at a provider usage limit before it finished; " partial)] (:warnings result)))
            (is (= [(str "The turn stopped at a provider usage limit before it finished; " unchanged)] (:warnings clean))
                "a clean checkout held nothing")))
        (testing "a turn that resumes an earlier interrupted one continues its session on the tier that ran it"
          (let [[result calls] (work "resumes" [{"text" "fixed"}]
                                     {:resume {:tier :claude-default :session {:provider :claude :id "earlier-session"}}})
                {:strs [argv stdin]} (seen "resumes")]
            (is (= [:claude] calls) "the fallback tier, which ran the earlier turn")
            (is (some #{["--resume" "earlier-session"]} (partition 2 1 argv)))
            (is (= durable/resume-note stdin))
            (is (= [[:claude-default :completed]] (mapv (juxt :tier :status) (:attempts result))))))
        (testing "a resumed turn that fails on capacity does not fall back to a fresh turn"
          (let [[result calls] (work "resumes-capacity" [{"mode" "capacity"} {"text" "fixed"}]
                                     {:resume {:tier :default :session {:provider :codex :id codex-session}}})
                {:strs [argv stdin]} (seen "resumes-capacity")]
            (is (= [:codex] calls))
            (is (= ["resume" codex-session] (filterv #{"resume" codex-session} argv)))
            (is (= durable/resume-note stdin))
            (is (= :failed (:status result)))
            (is (= :capacity (get-in result [:error :kind])))))
        (testing "Codex gives its reset time only in the message, so a run that waits stops at a Codex limit"
          (let [limit (turn/usage-limit true)
                [[result calls] sleeps] (with-clock (- reset-ms 3600000)
                                          #(work "codex-waits" [{"mode" "usage-limit"} {"text" "fixed"}] {:limit limit}))]
            (is (= [] sleeps))
            (is (= [:codex] calls))
            (is (= :interrupted (:status result)))
            (is (= :usage-limit (:kind (turn/stop-error limit))))))))))

(defn- work-with-stub
  "Run work-issue's work! in a fresh repository under dir/name with
  clajent.core/run! returning results in order; a result that is a function
  is called with the request instead. Returns [result requests]."
  [dir name results opts]
  (let [repo (issues-repo! (str dir "/" name))
        work! (ns-resolve 'cj.recipes.work-issue 'work!)
        requests (atom [])
        result (with-redefs [clajent.core/run!
                             (fn [request & _]
                               (swap! requests conj request)
                               (let [result (nth results (dec (count @requests)))]
                                 (if (fn? result) (result request) result)))]
                 (work! repo (fake-issue-view 9 nil)
                        (merge {:issue 9 :branch "main" :base (str/trim (clajent.git/git repo "rev-parse" "HEAD"))
                                :fragment {:provider :claude} :tier :default
                                :fallback {:tier :fast :fragment {:provider :claude}}
                                :no-gate true :user-settings false}
                               opts)))]
    [result @requests]))

(deftest work-issue-budgets
  (load-file (str (skills/source-root) "/recipes/work-issue.clj"))
  (let [budget turn/budget
        budget-options turn/budget-options
        with-budget turn/with-budget
        spend! turn/spend!
        exhausted? turn/exhausted?
        capacity {:status :failed :error {:kind :capacity} :cost-usd 0.75M}]
    (testing "Claude gets what is left as :max-budget-usd; Codex gets no native option"
      (is (= {:max-budget-usd 2M} (budget-options :claude (budget 2M))))
      (is (= {} (budget-options :codex (budget 2M))))
      (is (= {} (budget-options :claude nil))))
    (testing "results report the budget, and warn when Codex ran under one"
      (let [b (budget 2M)]
        (spend! b {:cost-usd 0.5M})
        (is (= {:status :completed :budget {:limit 2M :spent 0.5M}}
               (with-budget {:status :completed} b [:claude])))
        (is (= 1 (count (:warnings (with-budget {:status :completed} b [:codex])))))
        (is (= {:status :completed} (with-budget {:status :completed} nil [:codex])))))
    (testing "costs add up exactly, so a spent budget leaves nothing to start a turn with"
      (let [b (budget 1M)]
        (doseq [cost [0.7M 0.2M 0.1M]] (spend! b {:cost-usd cost}))
        (is (exhausted? b))
        (is (= {:limit 1M :spent 1M} (:budget (with-budget {} b [:claude])))))
      (let [b (budget 1M)]
        (doseq [cost [0.7 0.2 0.1]] (spend! b {:cost-usd cost}))
        (is (exhausted? b) "double costs are summed as BigDecimal too")
        (is (decimal? (turn/spent b)))))
    (with-directory
      (fn [dir]
        (testing "each Claude turn is capped at what is left and its cost is counted"
          (let [b (budget 2M)
                [result requests] (work-with-stub dir "left" [capacity {:status :completed :text "ok" :cost-usd 0.5M}]
                                                  {:budget b})]
            (is (= [2M 1.25M] (mapv #(get-in % [:provider-options :max-budget-usd]) requests)))
            (is (= :completed (:status result)))
            (is (= 1.25M (turn/spent b) (:cost-usd result)))))
        (testing "a fallback turn the spent budget cannot cover is not started"
          (let [b (budget 0.5M)
                [result requests] (work-with-stub dir "spent" [capacity] {:budget b})]
            (is (= 1 (count requests)))
            (is (= :failed (:status result)))
            (is (= {:kind :budget :limit 0.5M :spent 0.75M} (dissoc (:error result) :message)))
            (is (= [:capacity] (mapv (comp :kind :error) (:attempts result))))))
        ;; In the held cases two items share 2.00 at --concurrency 2, and the
        ;; other item's turn holds its 1.00 throughout.
        (testing "a fallback turn gets only what its item's hold has left, and completing releases the hold once"
          (let [b (budget 2M)
                _ (turn/expect! b 2 2)
                _ (turn/reserve! b)
                hold (atom nil)
                [result requests] (turn/with-item
                                   b #(turn/with-hold
                                       b identity
                                       (fn [h]
                                         (reset! hold h)
                                         (work-with-stub dir "held-fallback"
                                                         [capacity {:status :completed :text "ok" :cost-usd 0.1M}]
                                                         {:budget h}))))]
            (is (= [1M 0.25M] (mapv #(get-in % [:provider-options :max-budget-usd]) requests))
                "the 0.25 its hold has left, not the 1.25 the run has not spent")
            (is (= :completed (:status result)))
            (is (= {:spent 0.85M :held 1M :pending 1 :holding 1 :concurrency 2} @(:ledger b))
                "the other item's hold is all that is held")
            (turn/release! @hold)
            (is (= {:spent 0.85M :held 1M :pending 1 :holding 1 :concurrency 2} @(:ledger b))
                "a second release changes nothing")))
        (testing "a turn continued after a usage limit gets only what its item's hold has left, and a throw releases the hold once"
          (let [b (budget 2M)
                _ (turn/expect! b 2 2)
                _ (turn/reserve! b)
                hold (atom nil)
                limited {:status :failed :error {:kind :usage-limit :resets-at resets-at :message "limit"} :cost-usd 0.25M
                         :session {:provider :claude :id "limited"}}
                [[thrown requests] sleeps]
                (with-clock (- reset-ms 60000)
                  #(let [requests (atom [])]
                     [(try (turn/with-item
                            b (fn []
                                (turn/with-hold
                                 b identity
                                 (fn [h]
                                   (reset! hold h)
                                   (work-with-stub dir "held-continued"
                                                   [(fn [request] (swap! requests conj request) limited)
                                                    (fn [request]
                                                      (swap! requests conj request)
                                                      (throw (ex-info "boom" {})))]
                                                   {:budget h :limit (turn/usage-limit true)})))))
                           (catch clojure.lang.ExceptionInfo e (ex-message e)))
                      @requests]))]
            (is (= [(+ 60000 turn/reset-margin-ms)] sleeps) "the run waited for the reset")
            (is (= "boom" thrown))
            (is (= [1M 0.75M] (mapv #(get-in % [:provider-options :max-budget-usd]) requests))
                "the 0.75 its hold has left, not the 1.75 the run has not spent")
            (is (= {:provider :claude :id "limited"} (:session (second requests))) "it continues the session")
            (is (= {:spent 0.25M :held 1M :pending 1 :holding 1 :concurrency 2} @(:ledger b))
                "the other item's hold is all that is held")
            (turn/release! @hold)
            (is (= {:spent 0.25M :held 1M :pending 1 :holding 1 :concurrency 2} @(:ledger b))
                "a second release changes nothing")))
        (testing "a Codex turn gets no :max-budget-usd"
          (let [[_ requests] (work-with-stub dir "codex" [{:status :completed :text "ok"}]
                                             {:budget (budget 1M) :fragment {:provider :codex}})]
            (is (not (contains? (:provider-options (first requests)) :max-budget-usd)))))))))

(deftest work-issues-stops-when-the-budget-is-spent
  (recipes/load-recipe! (str (skills/source-root) "/recipes/work-issues.clj"))
  (with-directory
    (fn [dir]
      (let [repo (issues-repo! dir)
            main (ns-resolve 'cj.recipes.work-issues '-main)
            ran (atom [])
            result (with-redefs [clajent.gh/issue-view fake-issue-view
                                 config/user-file (constantly (io/file dir "missing.edn"))
                                 clajent.core/run!
                                 (fn [request & _]
                                   (swap! ran conj [(issue-of (:prompt request))
                                                    (get-in request [:provider-options :max-budget-usd])])
                                   {:status :completed :text "done" :cost-usd 0.6M})]
                     (in-dir repo #(main {:issue [1 2 3] :provider :claude :concurrency 1 :budget-usd 1.0})))]
        (is (= [[1 1M] [2 0.4M]] @ran) "one turn at a time, each holds all that is left; the third is not started")
        (is (= [:completed :completed :failed] (mapv :status (:issues result))))
        (is (= :budget (get-in result [:issues 2 :error :kind])))
        (is (= {:limit 1M :spent 1.2M} (:budget result)))
        (is (= 1.2M (:cost-usd result)))))))

(deftest work-issues-concurrent-turns-share-the-budget
  (recipes/load-recipe! (str (skills/source-root) "/recipes/work-issues.clj"))
  (with-directory
    (fn [dir]
      (let [repo (issues-repo! dir)
            main (ns-resolve 'cj.recipes.work-issues '-main)
            caps (atom [])
            all (java.util.concurrent.CountDownLatch. 3)
            result (with-redefs [clajent.gh/issue-view fake-issue-view
                                 config/user-file (constantly (io/file dir "missing.edn"))
                                 clajent.core/run!
                                 (fn [request & _]
                                   (let [cap (get-in request [:provider-options :max-budget-usd])]
                                     (swap! caps conj cap)
                                     ;; All three turns are running before any ends.
                                     (.countDown all)
                                     (.await all 10 java.util.concurrent.TimeUnit/SECONDS)
                                     ;; Each would spend 0.75; Claude stops a turn at its cap.
                                     {:status :completed :text "done" :cost-usd (min 0.75M cap)}))]
                     (in-dir repo #(main {:issue [1 2 3] :provider :claude :concurrency 3 :budget-usd 1.0})))]
        (is (= [0.333333M 0.333333M 0.333334M] (sort @caps)) "turns that start together each hold a share")
        (is (= [:completed :completed :completed] (mapv :status (:issues result))))
        (is (= {:limit 1M :spent 1M} (:budget result)) "and together spend no more than the budget")))))

(deftest work-issues-divides-what-is-left-among-the-turns-that-can-run-together
  (recipes/load-recipe! (str (skills/source-root) "/recipes/work-issues.clj"))
  (with-directory
    (fn [dir]
      (let [repo (issues-repo! dir)
            main (ns-resolve 'cj.recipes.work-issues '-main)
            caps (atom {})
            both (java.util.concurrent.CountDownLatch. 2)
            started {3 (promise) 4 (promise)}
            wait #(.await both 10 java.util.concurrent.TimeUnit/SECONDS)
            ;; Issues 1 and 2 start together. 1 ends first, so 3 starts while
            ;; 2 runs; 2 ends once 3 has started, so 4 starts while 3 runs.
            result (with-redefs [clajent.gh/issue-view fake-issue-view
                                 config/user-file (constantly (io/file dir "missing.edn"))
                                 clajent.core/run!
                                 (fn [request & _]
                                   (let [n (issue-of (:prompt request))
                                         cap (get-in request [:provider-options :max-budget-usd])]
                                     (swap! caps assoc n cap)
                                     (case n
                                       1 (do (.countDown both) (wait))
                                       2 (do (.countDown both) (wait) (deref (started 3) 10000 nil))
                                       3 (do (deliver (started 3) true) (deref (started 4) 10000 nil))
                                       4 (deliver (started 4) true))
                                     ;; 3 and 4 would spend 0.75 each, and Claude stops a turn at its cap.
                                     {:status :completed :text "done" :cost-usd (case n 1 0.2M 2 0.1M (min 0.75M cap))}))]
                     (in-dir repo #(main {:issue [1 2 3 4] :provider :claude :concurrency 2 :budget-usd 1.0})))]
        (is (= {1 0.5M 2 0.5M} (select-keys @caps [1 2])) "the two that start together each hold half")
        (is (= 0.3M (@caps 3)) "3 holds what is left while 2 holds its half")
        (is (= 0.4M (@caps 4)) "4 holds what is left while 3 holds its share")
        (is (= [:completed :completed :completed :completed] (mapv :status (:issues result))))
        (is (= {:limit 1M :spent 1M} (:budget result)) "and the four spend no more than the budget")))))

(deftest turns-that-start-together-hold-shares-of-the-budget
  (testing "two turns starting together at a 1.00 budget each get at most 0.50"
    (let [b (turn/budget 1)
          _ (turn/expect! b 2 2)
          one (turn/reserve! b)
          two (turn/reserve! b)]
      (is (= {:max-budget-usd 0.5M} (turn/budget-options :claude one)))
      (is (= {:max-budget-usd 0.5M} (turn/budget-options :claude two)))
      (is (turn/exhausted? b) "the running turns hold all of it")
      (is (nil? (turn/reserve! b)) "so no other turn can start")
      (is (= {:kind :budget :limit 1M :spent 0M :held 1M} (dissoc (turn/budget-error b) :message)))))
  (testing "one turn at a time, each holds all that is left"
    (let [b (turn/budget 1)
          _ (turn/expect! b 3 1)
          one (turn/reserve! b)]
      (is (= 1M (turn/remaining one)))
      (turn/spend! one {:cost-usd 0.4M})
      (turn/release! one)
      (turn/done! b)
      (is (= 0.6M (turn/remaining (turn/reserve! b))))))
  (testing "a share divides what is left among the free slots, no more than the items still to start"
    (let [b (turn/budget 1)
          _ (turn/expect! b 4 2)
          end! (fn [hold cost] (turn/spend! hold {:cost-usd cost}) (turn/release! hold) (turn/done! b))
          one (turn/reserve! b)
          two (turn/reserve! b)]
      (is (= [0.5M 0.5M] (mapv turn/remaining [one two])))
      (end! one 0.2M)
      (let [three (turn/reserve! b)]
        (is (= 0.3M (turn/remaining three)) "one free slot: what one left, while two holds its half")
        (end! two 0.1M)
        (let [four (turn/reserve! b)]
          (is (= 0.4M (turn/remaining four)) "the last item, with one free slot")
          (end! three 0.3M)
          (end! four 0.4M)))
      (is (= {:limit 1M :spent 1M} (turn/budget-report b))))
    (let [b (turn/budget 1)]
      (turn/expect! b 2 4)
      (is (= 0.5M (turn/remaining (turn/reserve! b))) "--concurrency 4 over two items")))
  (testing "a turn that spends past its share takes it from the others, and is released once"
    (let [b (turn/budget 1)
          _ (turn/expect! b 2 2)
          one (turn/reserve! b)
          two (turn/reserve! b)]
      (turn/spend! one {:cost-usd 0.6M})
      (is (turn/exhausted? one))
      (is (= 0.4M (turn/remaining two)))
      (turn/release! one)
      (turn/release! one)
      (is (= {:spent 0.6M :held 0.5M :pending 2 :holding 1 :concurrency 2} @(:ledger b)))
      (is (= "The turn's share of the budget of 1 USD is spent (0.6 USD reported, 0.5 USD held by running turns); no further turn was started"
             (:message (turn/budget-error one))))))
  (testing "with-hold releases the hold however its turn ends, and does not start one with nothing to hold"
    (let [b (turn/budget 1)]
      (is (thrown? clojure.lang.ExceptionInfo (turn/with-hold b identity (fn [_] (throw (ex-info "boom" {}))))))
      (is (= {:spent 0M :held 0M :pending 0 :holding 0 :concurrency 1} @(:ledger b)))
      (is (= :ran (turn/with-hold nil identity (fn [hold] (when (nil? hold) :ran)))) "without a budget there is no hold")
      (turn/spend! b {:cost-usd 1M})
      (is (= :budget (:kind (turn/with-hold b identity (fn [_] :ran)))))))
  ;; Two items at --concurrency 2 and 1.00: the first holds 0.50, spends 0.20
  ;; and ends; the second starts before the first item's result is stored.
  (testing "releasing an item's hold ends the item in the same step"
    (let [b (turn/budget 1)
          _ (turn/expect! b 2 2)
          second-share (atom nil)]
      (turn/with-item b (fn []
                          (turn/with-hold b identity (fn [hold] (turn/spend! hold {:cost-usd 0.2M})))
                          (reset! second-share (turn/remaining (turn/reserve! b)))))
      (is (= 0.8M @second-share) "all that is left, not half of it")
      (is (= {:spent 0.2M :held 0.8M :pending 1 :holding 1 :concurrency 2} @(:ledger b)) "the first item ended once")))
  (testing "item! ends an item that held a share before storing its result, and one that held none after"
    (let [b (turn/budget 1)
          _ (turn/expect! b 3 2)
          second-share (atom nil)]
      (with-redefs [clajent.task/run! (fn [ctx _ f]
                                        (let [value (f ctx)]
                                          ;; Another item starts while this result is stored.
                                          (when-not @second-share
                                            (reset! second-share (turn/remaining (turn/reserve! b))))
                                          value))]
        (is (= {:status :completed}
               (turn/item! nil [:a] {} b
                           (fn [_] (turn/with-hold b identity
                                                   (fn [hold] (turn/spend! hold {:cost-usd 0.2M}) {:status :completed}))))))
        (is (= 0.4M @second-share) "what is left, 0.8, over the two items still to start")
        (is (= {:spent 0.2M :held 0.4M :pending 2 :holding 1 :concurrency 2} @(:ledger b)))
        (is (= {:status :failed}
               (turn/item! nil [:b] {} b (fn [_] (throw (turn/skip {:status :failed}))))))
        (is (= {:spent 0.2M :held 0.4M :pending 1 :holding 1 :concurrency 2} @(:ledger b)))))))

(defn- usage-limited
  "A usage-limited result of issue n's turn, in the session session-N."
  [n]
  {:status :failed :error {:kind :usage-limit :resets-at "2026-10-29T20:00:00Z" :message "limit"} :cost-usd 0.25M
   :session {:provider :claude :id (str "session-" n)}})

(defn- issue-in
  "The issue a stub provider's request is for: from the prompt, or from the
  session-N id of a turn that continues an interrupted one (see
  usage-limited)."
  [request]
  (if-let [id (get-in request [:session :id])]
    (parse-long (str/replace id "session-" ""))
    (issue-of (:prompt request))))

(defn- durable-cj
  "A cj! in repo with durable runs under root, the user layer in user-dir,
  fake gh issues, and a provider that appends [issue max-budget-usd] to ran,
  and [issue session prompt] to resumed, when given, for a turn that
  continues a session, writes a.txt in its worktree and costs cost.
  (result-of issue completed), when given, returns the provider's result
  instead of the completed one."
  [{:keys [repo root user-dir ran resumed cost result-of] :or {result-of (fn [_ completed] completed)}}]
  (fn [& args]
    (with-redefs [runs/root (constantly root)
                  skills/config-dir (constantly user-dir)
                  clajent.gh/issue-view fake-issue-view
                  clajent.core/run! (fn [request & _]
                                      (let [n (issue-in request)]
                                        (swap! ran conj [n (get-in request [:provider-options :max-budget-usd])])
                                        (when (and resumed (:session request))
                                          (swap! resumed conj [n (:session request) (:prompt request)]))
                                        (spit (str (:cwd request) "/a.txt") (str "changed by " n))
                                        (result-of n {:status :completed :text (str "done " n) :cost-usd cost})))]
      (apply cj! repo args))))

(defn- limited-once
  "A result-of for durable-cj, or a provider for work-issues' -main, that
  returns usage-limited for the first turn of each issue in the atom limited."
  [limited]
  (fn [n completed]
    (if (contains? @limited n)
      (do (swap! limited disj n) (usage-limited n))
      completed)))

(deftest work-issues-stops-at-a-usage-limit
  (recipes/load-recipe! (str (skills/source-root) "/recipes/work-issues.clj"))
  (with-directory
    (fn [dir]
      (let [main (ns-resolve 'cj.recipes.work-issues '-main)
            ran (atom [])
            resumed (atom [])
            ;; result-of and resumed are as in durable-cj.
            run (fn [repo result-of args]
                  (reset! ran [])
                  (reset! resumed [])
                  (with-redefs [clajent.gh/issue-view fake-issue-view
                                config/user-file (constantly (io/file dir "missing.edn"))
                                clajent.core/run! (fn [request & _]
                                                    (let [n (issue-in request)]
                                                      (swap! ran conj n)
                                                      (when (:session request)
                                                        (swap! resumed conj [n (:session request) (:prompt request)]))
                                                      (spit (str (:cwd request) "/a.txt") (str "changed by " n))
                                                      (result-of n {:status :completed :text (str "done " n) :cost-usd 0.5M})))]
                    (in-dir repo #(main (merge {:issue [1 2 3] :provider :claude :concurrency 1 :no-gate true} args)))))
            stopped #(select-keys (:stopped %) [:finished :interrupted :not-started])]
        (testing "the first usage limit stops the batch: no further turn starts and the worktrees stay as they are"
          (let [repo (issues-repo! (str dir "/stops"))
                result (run repo (limited-once (atom #{2})) {:budget-usd 5})
                wt #(str dir "/stops/repo.worktrees/issue-" % "-fix-" %)]
            (is (= [1 2] @ran))
            (is (= :interrupted (:status result)) "so cj exits nonzero")
            (is (= [:completed :interrupted :not-started] (mapv :status (:issues result))))
            (is (= {:kind :usage-limit :resets-at "2026-10-29T20:00:00Z" :finished [1] :interrupted [2] :not-started [3]}
                   (dissoc (:stopped result) :hint)))
            (is (str/includes? (get-in result [:stopped :hint]) "work-issue NUMBER --branch BRANCH --existing")
                "outside a durable run there is no id to resume, and the branches exist")
            (is (= {:kind :usage-limit :resets-at "2026-10-29T20:00:00Z"
                    :message "Not started: the run stopped at a provider usage limit"}
                   (get-in result [:issues 2 :error])))
            (is (some #(str/includes? % "partial, unchecked edits") (get-in result [:issues 1 :warnings])))
            (is (= {:provider :claude :id "session-2"} (get-in result [:issues 1 :session])))
            (is (= "changed by 2" (slurp (str (wt 2) "/a.txt"))))
            (is (= "a" (slurp (str (wt 3) "/a.txt"))))
            (is (= {:limit 5M :spent 0.75M} (:budget result)) "the budget spent so far")
            (is (= 0.75M (:cost-usd result)))))
        (testing "--wait-for-reset waits for the reset, continues the interrupted turn's session and starts the rest"
          (let [repo (issues-repo! (str dir "/waits"))
                [result sleeps] (with-clock (- reset-ms 60000) #(run repo (limited-once (atom #{2})) {:wait-for-reset true}))]
            (is (= [(+ 60000 turn/reset-margin-ms)] sleeps))
            (is (= [1 2 2 3] @ran))
            (is (= [[2 {:provider :claude :id "session-2"} durable/resume-note]] @resumed))
            (is (= [:completed :completed :completed] (mapv :status (:issues result))))
            (is (= [:failed :completed] (mapv :status (get-in result [:issues 1 :attempts]))))
            (is (= 0.75M (get-in result [:issues 1 :cost-usd])) "the interrupted turn's cost counts")
            (is (not (contains? result :status)))
            (is (not (contains? result :stopped)))))
        (testing "turns running together that hit the limit are all interrupted, and no further turn starts"
          (let [repo (issues-repo! (str dir "/together"))
                latch (java.util.concurrent.CountDownLatch. 2)
                result (run repo
                            (fn [n completed]
                              (if (#{1 2} n)
                                ;; Both turns are running before either reports the limit.
                                (do (.countDown latch)
                                    (.await latch 10 java.util.concurrent.TimeUnit/SECONDS)
                                    (usage-limited n))
                                completed))
                            {:concurrency 2})]
            (is (= #{1 2} (set @ran)))
            (is (= [:interrupted :interrupted :not-started] (mapv :status (:issues result))))
            (is (= {:finished [] :interrupted [1 2] :not-started [3]} (stopped result)))))
        (testing "with the budget spent, --wait-for-reset stops without waiting, and no further turn starts"
          (let [repo (issues-repo! (str dir "/spent"))
                [result sleeps] (with-clock (- reset-ms 60000)
                                  #(run repo (limited-once (atom #{2})) {:budget-usd 0.75 :wait-for-reset true}))]
            (is (= [] sleeps))
            (is (= [1 2] @ran))
            (is (= [:completed :interrupted :not-started] (mapv :status (:issues result))))
            (is (= {:finished [1] :interrupted [2] :not-started [3]} (stopped result)))
            (is (= {:limit 0.75M :spent 0.75M} (:budget result)))))))))

(deftest work-issues-resumes-after-a-usage-limit
  (with-directory
    (fn [dir]
      (let [repo (issues-repo! dir)
            root (str dir "/runs")
            ran (atom [])
            resumed (atom [])
            cj (durable-cj {:repo repo :root root :user-dir (io/file dir "no-user") :ran ran :resumed resumed :cost 0.5M
                            :result-of (limited-once (atom #{2}))})
            data (error-data #(cj "run" "work-issues" "1" "2" "3" "--provider" "claude" "--concurrency" "1"
                                  "--no-gate" "--budget-usd" "5"))
            id (:run-id data)]
        (testing "the durable run stops with its result as the error and the command to continue"
          (is (= [[1 5M] [2 4.5M]] @ran))
          (is (= :usage-limit (:kind data)))
          (is (= :interrupted (:status data)))
          (is (= [:completed :interrupted :not-started] (mapv :status (:issues data))))
          (is (= {:provider :claude :id "session-2"} (get-in data [:issues 1 :session])))
          (is (= {:kind :usage-limit :resets-at "2026-10-29T20:00:00Z" :finished [1] :interrupted [2] :not-started [3]
                  :continue (str "cj resume " id)}
                 (:stopped data)))
          (is (= (str "cj resume " id) (:hint data)))
          (is (= {:limit 5M :spent 0.75M} (:budget data)) "the budget spent so far")
          (is (= :failed (:status (durable/status {:root root :id id})))))
        (reset! ran [])
        (let [result (edn/read-string (:out (cj "resume" id)))]
          (testing "cj resume runs the interrupted issue in its worktree as it was left, and the one not started"
            (is (= [[2 {:provider :claude :id "session-2"} durable/resume-note]] @resumed)
                "the interrupted turn continues its session, told that it was interrupted")
            (is (= [:completed :completed :completed] (mapv :status (:issues result))))
            (is (= ["done 1" "done 2" "done 3"] (mapv :summary (:issues result))))
            (is (not (contains? result :stopped))))
          (testing "what the interrupted turn spent counts against the budget again"
            (is (= [[2 4.25M] [3 3.75M]] @ran) "each turn is capped at what is really left")
            (is (= 0.75M (get-in result [:issues 1 :cost-usd])) "both of the issue's turns")
            (is (= [:failed :completed] (mapv :status (get-in result [:issues 1 :attempts]))))
            (is (= {:limit 5M :spent 1.75M} (:budget result)))
            (is (= 1.75M (:cost-usd result)))))
        (is (= :completed (:status (durable/status {:root root :id id}))))))))

(deftest work-issues-resume-keeps-what-an-interrupted-issue-left-when-the-budget-is-spent
  (with-directory
    (fn [dir]
      ;; Issue 1 spends 0.5 of 0.75, and issue 2's turn edits its worktree,
      ;; spends the rest and stops at the usage limit.
      (let [repo (issues-repo! dir)
            root (str dir "/runs")
            ran (atom [])
            cj (durable-cj {:repo repo :root root :user-dir (io/file dir "no-user") :ran ran :cost 0.5M
                            :result-of (limited-once (atom #{2}))})
            data (error-data #(cj "run" "work-issues" "1" "2" "3" "--provider" "claude" "--concurrency" "1"
                                  "--no-gate" "--budget-usd" "0.75"))
            id (:run-id data)]
        (is (= :usage-limit (:kind data)))
        (is (= [:completed :interrupted :not-started] (mapv :status (:issues data))))
        (reset! ran [])
        (let [result (edn/read-string (:out (cj "resume" id)))
              issue (get-in result [:issues 1])]
          (testing "cj resume starts no turn: the interrupted issue fails for the budget instead of stopping again"
            (is (= [] @ran))
            (is (= [:completed :failed :failed] (mapv :status (:issues result))))
            (is (= :budget (get-in issue [:error :kind])))
            (is (not (contains? result :stopped)))
            (is (= :completed (:status (durable/status {:root root :id id})))))
          (testing "the issue keeps its interrupted turn's session, warning, changes and costs"
            (is (= {:provider :claude :id "session-2"} (:session issue)))
            (is (some #(str/includes? % "partial, unchecked edits") (:warnings issue)))
            (is (= ["a.txt"] (map :path (get-in issue [:changes :changes]))))
            (is (= ["a.txt"] (map :path (:diff-stat issue))))
            (is (= [:failed] (mapv :status (:attempts issue))))
            (is (= 0.25M (:cost-usd issue))))
          (is (= "changed by 2" (slurp (str dir "/repo.worktrees/issue-2-fix-2/a.txt")))
              "the worktree holds those edits"))))))

(deftest work-issues-resume-keeps-what-an-interrupted-issue-left-when-its-worktree-is-claimed
  (with-directory
    (fn [dir]
      (let [repo (issues-repo! dir)
            root (str dir "/runs")
            ran (atom [])
            cj (durable-cj {:repo repo :root root :user-dir (io/file dir "no-user") :ran ran :cost 0.5M
                            :result-of (limited-once (atom #{2}))})
            data (error-data #(cj "run" "work-issues" "1" "2" "3" "--provider" "claude" "--concurrency" "1"
                                  "--no-gate" "--budget-usd" "5"))
            id (:run-id data)]
        (is (= :usage-limit (:kind data)))
        ;; Another session claims issue 2's worktree before the resume.
        (clajent.git/git repo "worktree" "lock" "--reason" (parent-lock) (str dir "/repo.worktrees/issue-2-fix-2"))
        (reset! ran [])
        (let [result (edn/read-string (:out (cj "resume" id)))
              issue (get-in result [:issues 1])]
          (testing "cj resume starts no turn for the claimed issue, which fails, and runs the rest"
            (is (= [3] (map first @ran)))
            (is (= [:completed :failed :completed] (mapv :status (:issues result))))
            (is (= :worktree-claimed (get-in issue [:error :data :kind])))
            (is (not (contains? result :stopped)))
            (is (= :completed (:status (durable/status {:root root :id id})))))
          (testing "the issue keeps its interrupted turn's session, warning, changes and costs"
            (is (= {:provider :claude :id "session-2"} (:session issue)))
            (is (some #(str/includes? % "partial, unchecked edits") (:warnings issue)))
            (is (= ["a.txt"] (map :path (get-in issue [:changes :changes]))))
            (is (= ["a.txt"] (map :path (:diff-stat issue))))
            (is (= [:failed] (mapv :status (:attempts issue))))
            (is (= 0.25M (:cost-usd issue)))))))))

(deftest item-reports-a-turn-it-did-not-start-again-with-what-the-interrupted-one-left
  (with-directory
    (fn [root]
      (let [interrupted {:status :interrupted :summary "partial" :warnings ["Partial, unchecked edits"]
                         :session {:provider :claude :id "s-1"} :changes {:changes [{:path "a.txt"}]}
                         :diff-stat [{:path "a.txt"}] :attempts [{:status :failed}] :cost-usd 0.25M}
            ;; The first attempt of the durable run id stores interrupted and
            ;; fails, so the second runs the item again with retry.
            item (fn [id retry]
                   (let [given (atom ::none)
                         out (atom nil)
                         budget (turn/budget 5)
                         options {:name "item" :id id :root root}
                         body (fn [f] (fn [ctx]
                                        (let [result (reset! out (turn/item! ctx [:item] {:n 1} budget f))]
                                          (when (= :interrupted (:status result))
                                            (throw (ex-info "stopped" {:kind :test})))
                                          result)))]
                     (durable/run! options (body (fn [_] interrupted)))
                     (durable/run! options (body (fn [i] (reset! given i) (retry))))
                     {:given @given :result @out :spent (turn/spent budget)}))]
        (testing "a skip such as a spent budget keeps the interrupted turn's session, warnings, changes and costs"
          (let [{:keys [given result spent]}
                (item "budget" #(throw (turn/skip {:status :failed :error {:kind :budget} :warnings ["Budget spent"]})))]
            (is (= interrupted given) "the retry gets the interrupted result")
            (is (= {:status :failed :error {:kind :budget}
                    :warnings ["Partial, unchecked edits" "Budget spent"]
                    :session {:provider :claude :id "s-1"} :changes {:changes [{:path "a.txt"}]}
                    :diff-stat [{:path "a.txt"}] :attempts [{:status :failed}] :cost-usd 0.25M}
                   result)
                "without the interrupted result's other keys")
            (is (= 0.25M spent) "the stored cost is spent on the budget again")))
        (testing "a :not-started skip reports the interrupted result, so the item stays to continue"
          (is (= interrupted (:result (item "not-started" #(throw (turn/skip {:status :not-started :error {:kind :usage-limit}})))))))
        (testing "a turn that runs again reports its own result after the earlier attempts"
          (is (= {:status :completed :summary "done" :attempts [{:status :failed} {:status :completed}] :cost-usd 0.75M}
                 (:result (item "completed" (constantly {:status :completed :summary "done"
                                                         :attempts [{:status :completed}] :cost-usd 0.5M}))))))))))

(defn- record-at? [type path] #(= {:type type :path path} (select-keys % [:type :path])))

(deftest work-issues-resumes-after-a-crash
  (with-directory
    (fn [dir]
      (let [repo (issues-repo! dir)
            root (str dir "/runs")
            ran (atom [])
            cj (durable-cj {:repo repo :root root :user-dir (io/file dir "no-user") :ran ran :cost 0.5M})
            status #(:status (first (edn/read-string (:out (cj "runs")))))
            started (cj "run" "work-issues" "1" "2" "3" "--provider" "claude" "--concurrency" "1" "--no-gate" "--budget-usd" "5")
            id (run-id (:err started))
            journal (io/file root id "journal.edn")]
        (testing "every cj run of work-issues is durable"
          (is (string? id))
          (is (= [[1 5M] [2 4.5M] [3 4M]] @ran))
          (is (= :completed (status))))
        ;; What a host killed during issue 3's turn leaves: the journal up to that step's start.
        (cut-journal! journal (record-at? :step/started [[:issue 3]]))
        (is (= :interrupted (status)))
        (reset! ran [])
        (let [result (edn/read-string (:out (cj "resume" id)))]
          (testing "resume makes no worktrees and runs only the interrupted issue, with what the finished ones left of the budget"
            (is (= [[3 4M]] @ran))
            (is (= [:completed :completed :completed] (mapv :status (:issues result))))
            (is (= ["done 1" "done 2" "done 3"] (mapv :summary (:issues result))))
            (is (= "changed by 3" (slurp (str dir "/repo.worktrees/issue-3-fix-3/a.txt")))))
          (testing "the finished issues' costs count against the budget"
            (is (= {:limit 5M :spent 1.5M} (:budget result)))
            (is (= 1.5M (:cost-usd result)))))
        (is (= :completed (status)))))))

(defn- resume-after-killed-add
  "Run work-issues 1 2 3 durably in dir, then do what a host killed during
  issue 2's worktree step leaves: the journal up to that step's start, no
  worktree or branch for issue 3, and for issue 2 what (leave! repo worktree)
  makes of the worktree git had made. Resume, and check that every issue
  completes in its worktree. Returns {:repo :wt}."
  [dir leave!]
  (let [repo (issues-repo! dir)
        root (str dir "/runs")
        ran (atom [])
        cj (durable-cj {:repo repo :root root :user-dir (io/file dir "no-user") :ran ran :cost 0.5M})
        id (run-id (:err (cj "run" "work-issues" "1" "2" "3" "--provider" "claude" "--concurrency" "2" "--no-gate")))
        wt #(str dir "/repo.worktrees/issue-" % "-fix-" %)]
    (cut-journal! (io/file root id "journal.edn") (record-at? :step/started [[:worktree 2]]))
    (clajent.git/git repo "worktree" "remove" "--force" (wt 3))
    (clajent.git/git repo "branch" "-D" "issue-3-fix-3")
    (leave! repo (wt 2))
    (reset! ran [])
    (let [result (edn/read-string (:out (cj "resume" id)))]
      (is (= [:completed :completed :completed] (mapv :status (:issues result))))
      (is (= #{1 2 3} (set (map first @ran))))
      (is (= (mapv wt [1 2 3]) (mapv :worktree (:issues result))))
      (doseq [n [2 3]]
        (is (= (str "issue-" n "-fix-" n) (:branch (worktree/find repo {:path (wt n)})))))
      (is (= 6 (count (:cleanup result)))))
    {:repo repo :wt wt}))

(deftest work-issues-resumes-after-a-crash-while-making-worktrees
  (testing "a worktree git made before the host died is kept"
    (with-directory #(resume-after-killed-add % (fn [_ _]))))
  (testing "a branch an interrupted git worktree add kept, without its worktree, is checked out"
    (with-directory #(resume-after-killed-add % (fn [repo path] (clajent.git/git repo "worktree" "remove" "--force" path)))))
  (testing "a worktree a killed git worktree add left locked and half checked out is made again"
    (with-directory
      (fn [dir]
        (let [{:keys [repo wt]} (resume-after-killed-add
                                 dir
                                 (fn [repo path]
                                   (write! path "partial.txt" "left by the killed checkout")
                                   (clajent.git/git repo "worktree" "lock" "--reason" "initializing" path)))]
          (is (not (.exists (io/file (wt 2) "partial.txt"))))
          (is (nil? (:owner (worktree/find repo {:path (wt 2)}))) "and not left locked"))))))

(deftest work-issues-durable-worktree-failure-names-both-ways-on
  (with-directory
    (fn [dir]
      (let [repo (issues-repo! dir)
            not-a-dir (str (write! dir "not-a-dir" ""))
            cj (durable-cj {:repo repo :root (str dir "/runs") :user-dir (io/file dir "no-user") :ran (atom []) :cost 0.5M})
            data (error-data #(cj "run" "work-issues" "1" "--provider" "claude" "--no-gate" "--dir" not-a-dir))]
        (is (= :worktree-failed (:kind data)))
        (is (string? (:run-id data)))
        (is (str/includes? (:hint data) "a resume after :cleanup cannot make those worktrees again")
            "resuming and :cleanup are alternatives")))))

(deftest work-issues-resumes-with-the-budget-already-spent
  (with-directory
    (fn [dir]
      (let [repo (issues-repo! dir)
            root (str dir "/runs")
            user (io/file dir "user")
            ran (atom [])
            cj (durable-cj {:repo repo :root root :user-dir user :ran ran :cost 0.75M})
            budget! #(write! (str user) "cj.edn" (pr-str {:recipes {'work-issues {:budget-usd %}}}))
            _ (budget! 1)
            id (run-id (:err (cj "run" "work-issues" "1" "2" "3" "--provider" "claude" "--concurrency" "1" "--no-gate")))
            journal (io/file root id "journal.edn")
            issue-3 #(get-in (durable/status {:root root :id id}) [:steps [[:issue 3]]])]
        (is (= [[1 1M] [2 0.25M]] @ran) "the first two turns spend more than the budget; the third does not start")
        ;; A host killed after issue 3 stopped on the budget, before the run finished.
        (cut-journal! journal (record-at? :step/failed [[:issue 3]]))
        (reset! ran [])
        (testing "stored results come back although their costs exceed the budget, and the issue the budget stopped tries again"
          (let [result (edn/read-string (:out (cj "resume" id)))]
            (is (= [] @ran))
            (is (= [:completed :completed :failed] (mapv :status (:issues result))))
            (is (= ["done 1" "done 2"] (mapv :summary (take 2 (:issues result)))))
            (is (= :budget (get-in result [:issues 2 :error :kind])))
            (is (= {:limit 1M :spent 1.5M} (:budget result)))
            (is (= {:status :failed :starts 2} (select-keys (issue-3) [:status :starts])))))
        (testing "with a larger budget, a resume runs it with what is left"
          (cut-journal! journal (record-at? :step/failed [[:issue 3]]))
          (budget! 5)
          (let [result (edn/read-string (:out (cj "resume" id)))]
            (is (= [[3 3.5M]] @ran))
            (is (= [:completed :completed :completed] (mapv :status (:issues result))))
            (is (= {:limit 5M :spent 2.25M} (:budget result)))))))))

(deftest work-issues-refuses-before-creating-anything
  (recipes/load-recipe! (str (skills/source-root) "/recipes/work-issues.clj"))
  (with-directory
    (fn [dir]
      (let [repo (issues-repo! dir)
            main (ns-resolve 'cj.recipes.work-issues '-main)
            ran (atom 0)
            attempt #(with-redefs [clajent.gh/issue-view fake-issue-view
                                   clajent.core/run! (fn [& _] (swap! ran inc) {:status :completed})]
                       (in-dir repo (fn [] (error-data (fn [] (main (merge {:provider :claude :concurrency 2} %)))))))
            worktrees (io/file dir "repo.worktrees")]
        (testing "an existing branch"
          (clajent.git/git repo "branch" "issue-2-fix-2")
          (let [data (attempt {:issue [1 2]})]
            (is (= :already-exists (:kind data)))
            (is (= [{:branch "issue-2-fix-2"}] (:existing data))))
          (clajent.git/git repo "branch" "-D" "issue-2-fix-2"))
        (testing "an existing worktree path"
          (.mkdirs (io/file worktrees "issue-1-fix-1"))
          (is (= [{:worktree (str worktrees "/issue-1-fix-1")}] (:existing (attempt {:issue [1 2]}))))
          (.delete (io/file worktrees "issue-1-fix-1")))
        (testing "a repeated issue"
          (is (= :invalid-input (:kind (attempt {:issue [1 1]})))))
        (testing "a concurrency outside 1 to 256"
          (doseq [c [0 -1 257]]
            (is (= :invalid-input (:kind (with-redefs [clajent.gh/issue-view fake-issue-view]
                                           (in-dir repo (fn [] (error-data (fn [] (main {:provider :claude :concurrency c :issue [1]})))))))) c)))
        (testing "a dirty checkout"
          (write! repo "a.txt" "dirty")
          (is (= :dirty-worktree (:kind (attempt {:issue [1]}))))
          (clajent.git/git repo "checkout" "--" "a.txt"))
        (is (zero? @ran))
        (is (str/blank? (clajent.git/git repo "branch" "--list" "issue-*")))
        (is (not (.exists (io/file worktrees "issue-2-fix-2"))))))))

(deftest work-issues-reports-cleanup-when-creation-fails
  (recipes/load-recipe! (str (skills/source-root) "/recipes/work-issues.clj"))
  (let [add! (ns-resolve 'cj.recipes.work-issues 'add-worktrees!)
        cleanup (ns-resolve 'cj.recipes.work-issues 'cleanup-commands)]
    (with-directory
      (fn [dir]
        (let [repo (issues-repo! dir)
              base (str/trim (clajent.git/git repo "rev-parse" "HEAD"))
              wt #(str dir "/wt dir/" %)
              items [{:issue 1 :branch "issue-1-a" :worktree (wt "issue-1-a")}
                     {:issue 2 :branch "issue-1-a" :worktree (wt "issue-2-b")}]
              ;; Outside a retried durable step, no worktree is listed (each listing
              ;; runs git status in every worktree) and none is adopted.
              data (with-redefs [worktree/list (fn [& _] (throw (ex-info "listed" {})))]
                     (error-data #(add! repo base items)))]
          (is (= :worktree-failed (:kind data)))
          (is (= [1] (:created data)))
          (is (= [(str "git worktree remove '" (wt "issue-1-a") "'") "git branch -D 'issue-1-a'"] (:cleanup data))
              "quoted, and only for what was created")
          (is (= (:cleanup data) (cleanup [(first items)])))
          (is (not (contains? data :hint)) "outside a durable run there is no resume to offer")
          (testing "a worktree another run made on the branch is not taken as made"
            (is (= {:kind :worktree-failed :created []}
                   (select-keys (error-data #(add! repo base [(first items)])) [:kind :created])))))))))

(deftest work-issues-falls-back-on-capacity-through-main
  (recipes/load-recipe! (str (skills/source-root) "/recipes/work-issues.clj"))
  (with-directory
    (fn [dir]
      (let [repo (issues-repo! dir)
            g #(apply clajent.git/git repo "-c" "user.email=t@example.invalid" "-c" "user.name=T"
                      "-c" "commit.gpgSign=false" "-c" "core.hooksPath=/dev/null" %&)
            _ (doseq [b ["claude" "codex"]] (doto (io/file (write! dir (str "bin/" b) "#!/bin/sh\n")) (.setExecutable true)))
            _ (write! repo ".cj/cj.edn" "{:tiers {:default {:provider :codex :fallback :claude-default} :claude-default {:provider :claude}}}")
            _ (g "add" ".cj")
            _ (g "commit" "-q" "-m" "cfg")
            main (ns-resolve 'cj.recipes.work-issues '-main)
            calls (atom [])
            result (with-redefs [skills/config-dir (constantly (io/file dir "no-user"))
                                 clajent.cli.config/path-env (constantly (str dir "/bin"))
                                 clajent.gh/issue-view fake-issue-view
                                 clajent.core/run! (fn [request & _]
                                                     (swap! calls conj (:provider request))
                                                     (if (= :codex (:provider request))
                                                       {:status :failed :error {:kind :capacity :message "overloaded" :native {:big "x"}} :cost-usd 0.01}
                                                       {:status :completed :text "done" :cost-usd 0.5}))]
                     (in-dir repo #(main {:issue [1] :concurrency 1 :no-gate true})))
            issue (first (:issues result))]
        (is (= [:codex :claude] @calls))
        (is (= :completed (:status issue)))
        (is (= :claude-default (:tier issue)))
        (is (= [{:tier nil :provider :codex :model nil :status :failed :session nil
                 :error {:kind :capacity :message "overloaded"} :cost-usd 0.01}
                {:tier :claude-default :provider :claude :model nil :status :completed :session nil :cost-usd 0.5}]
               (:attempts issue))
            "attempts keep only the error's kind and message, and say when no session was reported")
        (is (== 0.51 (:cost-usd issue)))
        (is (= [] (:warnings result)))
        (doseq [c (:cleanup result)]
          (apply clajent.git/git repo (drop 1 (re-seq #"'[^']*'|\S+" (clojure.string/replace c "'" "")))))))))
