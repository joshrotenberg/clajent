(ns clajent.work-issues-plan-test
  (:require [clajent.cli-support :refer [cj! cut-journal! in-dir issue-of run-id]]
            [clajent.cli.config :as config]
            [clajent.cli.recipes :as recipes]
            [clajent.cli.runs :as runs]
            [clajent.cli.skills :as skills]
            [clajent.core]
            [clajent.gh]
            [clajent.git]
            [clajent.tools-test-support :refer [with-directory write! error-data issues-repo!]]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- load! []
  (recipes/load-recipe! (str (skills/source-root) "/recipes/work-issues.clj")))

(defn- var-of [sym] @(ns-resolve 'cj.recipes.work-issues sym))

(defn- plan-result [n files]
  {:issue n :title (str "Fix " n) :status :completed
   :plan {"summary" (str "Plan " n) "files" files
          "steps" [{"title" "Change" "files" files "detail" "Do it."}]
          "tests" [] "risks" [] "open_questions" []}})

(deftest arguments
  (load!)
  (let [args #(recipes/parse-args (:cj/args (skills/ns-attrs (skills/ns-form (io/file (skills/source-root) "recipes" "work-issues.clj")))) %)]
    (is (= {:plan "plan.edn" :concurrency 2} (args ["--plan" "plan.edn"])))
    (is (= {:issue [1 2] :concurrency 2} (args ["1" "2"])))))

(deftest next-wave-skips-done-issues
  (load!)
  (let [next-wave (var-of 'next-wave)
        status (fn [m] #(get m % :todo))]
    (is (= {:wave 0 :issues [1 2] :waiting []} (next-wave [[1 2] [3]] (status {}))))
    (is (= {:wave 0 :issues [2] :waiting []} (next-wave [[1 2] [3]] (status {1 :done}))))
    (is (= {:wave 0 :issues [] :waiting [1]} (next-wave [[1 2] [3]] (status {1 :started 2 :done})))
        "a started issue keeps its wave from being done")
    (is (= {:wave 1 :issues [3] :waiting []} (next-wave [[1 2] [3]] (status {1 :done 2 :done}))))
    (is (nil? (next-wave [[1 2] [3]] (status {1 :done 2 :done 3 :done}))))
    (testing "waves after the first not done are not checked"
      (let [seen (atom [])
            waves (mapv vector (range 40))]
        (is (= {:wave 1 :issues [1] :waiting []}
               (next-wave waves #(do (swap! seen conj %) (if (zero? %) :done :todo)))))
        (is (= [0 1] @seen))))))

(deftest calibration-compares-predicted-and-changed-files
  (load!)
  (let [plans {1 (plan-result 1 ["src/a.clj" "test/a_test.clj"])
               2 (plan-result 2 ["src/b.clj"])
               3 (plan-result 3 ["src/c.clj"])}
        result ((var-of 'calibration) plans
                                      [{:issue 1 :status :completed :changed-paths ["src/a.clj" "README.md"]}
                                       {:issue 2 :status :completed :changed-paths ["src/b.clj"]}
                                       {:issue 3 :status :failed :changed-paths ["src/c.clj"]}
                                       {:issue 4 :status :completed :changed-paths ["x"]}])]
    (is (= [1 2] (mapv :issue (:issues result))) "completed issues with a plan")
    (is (= {:issue 1 :predicted ["src/a.clj" "test/a_test.clj"] :changed ["src/a.clj" "README.md"]
            :hits ["src/a.clj"] :missed ["README.md"] :unused ["test/a_test.clj"]}
           (first (:issues result))))
    (is (= (double 2/3) (:hit-rate result)))
    (is (= (double 2/3) (:precision result)))
    (is (= {:issues [] :hit-rate nil :precision nil} ((var-of 'calibration) plans [])))))

(defn- git! [cwd & args]
  (apply clajent.git/git cwd "-c" "user.email=t@example.invalid" "-c" "user.name=T"
         "-c" "commit.gpgSign=false" "-c" "core.hooksPath=/dev/null" args))

(deftest main-runs-the-next-wave-of-a-plan
  (load!)
  (with-directory
    (fn [dir]
      (let [repo (issues-repo! dir)
            main (var-of '-main)
            plan-file (str dir "/plan.edn")
            closed (atom #{})
            failing (atom #{})
            ran (atom [])
            run (fn [opts]
                  (reset! ran [])
                  (with-redefs [config/user-file (constantly (io/file dir "missing.edn"))
                                ;; No branch here holds only kickoff commits, so gh is not asked.
                                clajent.gh/pr-list (fn [o] (throw (ex-info "unexpected gh pr list" o)))
                                clajent.gh/issue-view (fn [n _] {"number" n "title" (str "Fix " n) "body" "Body."
                                                                 "state" (if (@closed n) "CLOSED" "OPEN") "comments" []})
                                clajent.core/run! (fn [request & _]
                                                    (let [n (issue-of (:prompt request))]
                                                      (swap! ran conj n)
                                                      (when (@failing n) (throw (ex-info "provider broke" {:kind :provider})))
                                                      (write! (:cwd request) (str "src/" n ".clj") "changed")
                                                      {:status :completed :text "done"}))]
                    (in-dir repo #(main (merge {:provider :claude :concurrency 2} opts)))))
            branch-of (fn [n] (str/trim (git! repo "branch" "--list" "--format=%(refname:short)" (str "issue-" n "-*"))))]
        (spit plan-file (pr-str {:waves [[1 2] [3 4]]
                                 :plans {1 (plan-result 1 ["src/1.clj" "test/1_test.clj"])
                                         2 (plan-result 2 ["src/2.clj"])
                                         3 (plan-result 3 ["src/3.clj"])}}))
        (testing "the first wave"
          (let [result (run {:plan plan-file})]
            (is (= {:file (.getCanonicalPath (io/file plan-file)) :wave 0 :waves 2} (:plan result)))
            (is (= [] (:warnings result)))
            (is (= [1 2] (sort @ran)))
            (is (= [1 2] (mapv :issue (:issues result))))
            (is (= {:file (.getCanonicalPath (io/file plan-file)) :wave 0 :waves 2} (:plan result)))
            (testing "each issue's plan is its pull request body"
              (is (str/starts-with? (get-in result [:issues 0 :pr-body]) "## Summary\n\nPlan 1"))
              (is (str/ends-with? (get-in result [:issues 1 :pr-body]) "Closes #2.\n")))
            (testing "calibration against the files each worktree changed"
              (is (= [["src/1.clj"] ["src/2.clj"]] (mapv :hits (get-in result [:calibration :issues]))))
              (is (= ["test/1_test.clj"] (get-in result [:calibration :issues 0 :unused])))
              (is (= 1.0 (get-in result [:calibration :hit-rate])))
              (is (= (double 2/3) (get-in result [:calibration :precision]))))))
        (testing "unmerged branches keep the wave from being done"
          (let [result (run {:plan plan-file})]
            (is (= [] @ran))
            (is (= [] (:issues result)))
            (is (= {:file (.getCanonicalPath (io/file plan-file)) :wave 0 :waves 2 :waiting [1 2]} (:plan result)))
            (is (= 2 (count (:warnings result))))
            (is (str/includes? (first (:warnings result)) "#1 has a local issue-1-... branch not merged into HEAD"))))
        (testing "a removed branch runs again; a failed turn's branch is not done"
          (let [branch (branch-of 1)]
            (git! repo "worktree" "remove" "--force" (str dir "/repo.worktrees/" branch))
            (git! repo "branch" "-D" branch))
          (reset! failing #{1})
          (let [result (run {:plan plan-file})]
            (is (= [1] @ran))
            (is (= :failed (get-in result [:issues 0 :status])))
            (is (= [2] (get-in result [:plan :waiting])))
            (is (= [] (get-in result [:calibration :issues]))))
          (reset! failing #{})
          (let [result (run {:plan plan-file})]
            (is (= [] @ran))
            (is (= {:wave 0 :waiting [1 2]} (select-keys (:plan result) [:wave :waiting])))))
        (testing "a merged branch is done; a branch with no commits is not, even behind HEAD"
          (let [branch (branch-of 1)
                worktree (str dir "/repo.worktrees/" branch)]
            (write! worktree "src/1.clj" "changed")
            (git! worktree "add" "-A")
            (git! worktree "commit" "-q" "-m" "fix 1")
            (git! repo "merge" "-q" "--ff-only" branch))
          (let [result (run {:plan plan-file})]
            (is (= [] @ran))
            (is (= {:wave 0 :waiting [2]} (select-keys (:plan result) [:wave :waiting])))))
        (testing "the next run starts the next wave, skipping closed issues"
          (swap! closed conj 2 4)
          (let [result (run {:plan plan-file})]
            (is (= [3] @ran))
            (is (= 1 (get-in result [:plan :wave])))
            (is (= (str/trim (git! repo "rev-parse" "HEAD")) (:base result)) "the wave starts from the merged HEAD")
            (is (str/includes? (get-in result [:issues 0 :pr-body]) "Closes #3."))))
        (testing "nothing is left when every wave is done"
          (swap! closed conj 3)
          (is (= {:plan {:file (.getCanonicalPath (io/file plan-file)) :wave nil :waves 2} :issues [] :warnings []}
                 (run {:plan plan-file})))
          (is (= [] @ran)))
        (testing "plan and issue numbers together, neither, or a bad file"
          (is (= :invalid-input (:kind (error-data #(run {:plan plan-file :issue [1]})))))
          (is (= :invalid-input (:kind (error-data #(run {})))))
          (is (= :invalid-input (:kind (error-data #(run {:plan (str dir "/missing.edn")})))))
          (spit (str dir "/bad.edn") "{:plans {}}")
          (is (= :invalid-input (:kind (error-data #(run {:plan (str dir "/bad.edn")})))))
          (spit (str dir "/truncated.edn") "{:waves [[1 2]")
          (is (= :invalid-input (:kind (error-data #(run {:plan (str dir "/truncated.edn")}))))))))))

(deftest main-runs-prepared-issues-on-their-branches
  (load!)
  (with-directory
    (fn [dir]
      (let [repo (issues-repo! dir)
            main (var-of '-main)
            plan-file (str dir "/plan.edn")
            ran (atom [])
            asked (atom [])
            prs (atom {})
            run (fn []
                  (reset! ran [])
                  (with-redefs [config/user-file (constantly (io/file dir "missing.edn"))
                                clajent.gh/pr-list (fn [{:keys [head state fields]}]
                                                     (swap! asked conj [head state])
                                                     (is (some #{"headRefOid"} fields))
                                                     (get @prs head []))
                                clajent.gh/issue-view (fn [n _] {"number" n "title" (str "Fix " n) "body" "Body."
                                                                 "state" "OPEN" "comments" []})
                                clajent.core/run! (fn [request & _]
                                                    (swap! ran conj [(issue-of (:prompt request)) (:cwd request)])
                                                    (write! (:cwd request) "src/x.clj" "changed")
                                                    {:status :completed :text "done"})]
                    (in-dir repo #(main {:provider :claude :concurrency 2 :plan plan-file}))))
            wt #(str dir "/repo.worktrees/" %)
            kickoff! (fn [branch n]
                       (let [sha (str/trim (git! repo "commit-tree" "HEAD^{tree}" "-p" "HEAD" "-m" (str "chore: start work on #" n)))]
                         (git! repo "branch" branch sha)
                         sha))]
        (spit plan-file (pr-str {:waves [[1 2 3 4 5]] :plans {1 (plan-result 1 ["src/x.clj"])}}))
        (let [k1 (kickoff! "issue-1-fix-1" 1)
              k3 (kickoff! "issue-3-fix-3" 3)
              k4 (kickoff! "issue-4-fix-4" 4)]
          (kickoff! "issue-5-fix-5" 5)
          (reset! prs {"issue-1-fix-1" [{"number" 5 "isDraft" true "headRefOid" k1}]
                       "issue-3-fix-3" [{"number" 6 "isDraft" true "headRefOid" k3}]
                       "issue-4-fix-4" [{"number" 7 "isDraft" false "headRefOid" k4}]
                       ;; A draft with this name whose head is not the local tip: a reused name or a fork.
                       "issue-5-fix-5" [{"number" 8 "isDraft" true "headRefOid" k1}]})
          (git! repo "worktree" "add" "-q" (wt "issue-1-fix-1") "issue-1-fix-1")
          (testing "prepared issues run on their branches; a branch whose open PR is not a draft, or not at its tip, waits"
            (let [result (run)
                  by-issue (into {} (map (juxt :issue identity) (:issues result)))]
              (is (= #{1 2 3} (set (map first @ran))))
              (is (= [1 2 3] (mapv :issue (:issues result))))
              (is (= {:wave 0 :prepared [1 3] :waiting [4 5]} (select-keys (:plan result) [:wave :prepared :waiting])))
              (is (= {:branch "issue-1-fix-1" :worktree (wt "issue-1-fix-1") :prepared? true :base k1 :status :completed}
                     (select-keys (by-issue 1) [:branch :worktree :prepared? :base :status])))
              (is (= {:branch "issue-3-fix-3" :worktree (wt "issue-3-fix-3") :prepared? true :base k3}
                     (select-keys (by-issue 3) [:branch :worktree :prepared? :base]))
                  "a prepared branch without a worktree gets one")
              (is (not (:prepared? (by-issue 2))))
              (is (= k1 (clajent.git/resolve-commit (wt "issue-1-fix-1") "HEAD")) "the kickoff commit is kept")
              (is (str/includes? (get-in by-issue [1 :pr-body]) "Closes #1."))
              (is (= #{["issue-1-fix-1" "open"] ["issue-3-fix-3" "open"] ["issue-4-fix-4" "open"] ["issue-5-fix-5" "open"]}
                     (set @asked)))))
          (testing "a prepared branch that has been worked is waiting, not run again"
            (let [result (run)]
              (is (= [] @ran))
              (is (= {:wave 0 :waiting [1 2 3 4 5]} (select-keys (:plan result) [:wave :prepared :waiting]))))))))))

(deftest a-resumed-plan-run-keeps-its-wave
  (with-directory
    (fn [dir]
      (let [repo (issues-repo! dir)
            root (str dir "/runs")
            plan-file (str dir "/plan.edn")
            ran (atom [])
            cj (fn [& args]
                 (with-redefs [runs/root (constantly root)
                               skills/config-dir (constantly (io/file dir "no-user"))
                               clajent.gh/pr-list (fn [o] (throw (ex-info "unexpected gh pr list" o)))
                               clajent.gh/issue-view (fn [n _] {"number" n "title" (str "Fix " n) "body" "Body."
                                                                "state" "OPEN" "comments" []})
                               clajent.core/run! (fn [request & _]
                                                   (let [n (issue-of (:prompt request))]
                                                     (swap! ran conj n)
                                                     (write! (:cwd request) (str "src/" n ".clj") "changed")
                                                     {:status :completed :text "done"}))]
                   (apply cj! repo args)))
            ;; The tag is one the journal cannot keep.
            _ (spit plan-file (str "{:made #unknown/tag 3 " (subs (pr-str {:waves [[1 2] [3]] :plans {1 (plan-result 1 ["src/1.clj"])}}) 1)))
            id (run-id (:err (cj "run" "work-issues" "--plan" plan-file "--provider" "claude" "--concurrency" "1" "--no-gate")))]
        (is (= [1 2] @ran))
        ;; A host killed during issue 2's turn, after both branches were made.
        (cut-journal! (io/file root id "journal.edn")
                      #(= {:type :step/started :path [[:issue 2]]} (select-keys % [:type :path])))
        (reset! ran [])
        (.renameTo (io/file plan-file) (io/file (str plan-file ".moved")))
        (testing "the resumed run keeps wave 0 and its issues, though their branches now read as started, and the plan, though its file moved"
          (let [result (edn/read-string (:out (cj "resume" id)))]
            (is (= [2] @ran))
            (is (= {:file (.getCanonicalPath (io/file plan-file)) :wave 0 :waves 2} (:plan result)))
            (is (= [1 2] (mapv :issue (:issues result))))
            (is (= [:completed :completed] (mapv :status (:issues result))))
            (is (= [] (:warnings result)))
            (is (str/starts-with? (get-in result [:issues 0 :pr-body]) "## Summary\n\nPlan 1"))
            (is (not (contains? (get-in result [:issues 1]) :pr-body)))
            (is (= [["src/1.clj"]] (mapv :hits (get-in result [:calibration :issues]))))))))))

(deftest read-plan-reads-tagged-literals
  (load!)
  (with-directory
    (fn [dir]
      (spit (str dir "/plan.edn") "{:waves [[1]] :plans {1 {:at #inst \"2026-01-01\" :x #unknown/tag 3}}}")
      (is (= [[1]] (get-in ((var-of 'read-plan) dir "plan.edn") [:data :waves]))))))

(deftest read-plan-refuses-a-run-a-usage-limit-stopped
  (load!)
  (with-directory
    (fn [dir]
      (spit (str dir "/stopped.edn") "{:status :interrupted :stopped {:kind :usage-limit} :issues [1 2] :plans {}}")
      (let [e (try ((var-of 'read-plan) dir "stopped.edn") nil (catch clojure.lang.ExceptionInfo e e))]
        (is (= {:kind :invalid-input :argument :plan :file "stopped.edn"} (ex-data e)))
        (is (str/includes? (ex-message e) "a usage limit stopped"))))))
