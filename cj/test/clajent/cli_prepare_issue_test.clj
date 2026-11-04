(ns clajent.cli-prepare-issue-test
  (:require [clajent.cli-support :refer [fake-gh fake-issue-view in-dir]]
            [clajent.cli.config :as config]
            [clajent.cli.recipes :as recipes]
            [clajent.cli.skills :as skills]
            [clajent.core]
            [clajent.gh]
            [clajent.git :as git]
            [clajent.tools-test-support :refer [with-directory write! error-data issues-repo!]]
            [clajent.worktree :as worktree]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- load! []
  (recipes/load-recipe! (str (skills/source-root) "/recipes/prepare-issue.clj")))

(defn- var-of [sym] @(ns-resolve 'cj.recipes.prepare-issue sym))

(def ^:private plan
  {"summary" "Fix 7." "files" ["src/a.clj"] "steps" [{"title" "Change" "files" ["src/a.clj"] "detail" "Do it."}]
   "tests" [] "risks" [] "open_questions" []})

(deftest arguments-and-saved-plans
  (load!)
  (let [args #(recipes/parse-args (:cj/args (skills/ns-attrs (skills/ns-form (io/file (skills/source-root) "recipes" "prepare-issue.clj")))) %)
        saved-plan (var-of 'saved-plan)]
    (is (= {:issue 7 :remote "origin" :plan "p.edn"} (args ["7" "--plan" "p.edn"])))
    (is (= "chore: start work on #7" ((var-of 'kickoff-message) 7)))
    (with-directory
      (fn [dir]
        (spit (str dir "/plans.edn") (pr-str {:waves [[7]] :plans {7 {:issue 7 :plan plan}}}))
        (spit (str dir "/plan.edn") (pr-str {:issue 7 :status :completed :plan plan}))
        (spit (str dir "/bad.edn") "{:waves [")
        (is (= plan (saved-plan dir "plans.edn" 7)) "a plan-issues result")
        (is (= plan (saved-plan dir (str dir "/plan.edn") 7)) "a plan-issue result")
        (doseq [[file issue] [["plans.edn" 8] ["plan.edn" 8] ["missing.edn" 7] ["bad.edn" 7]]]
          (is (= :invalid-input (:kind (error-data #(saved-plan dir file issue)))) file))))))

(deftest main-prepares-a-worktree-branch-and-draft-pr
  (load!)
  (with-directory
    (fn [dir]
      (let [repo (issues-repo! dir)
            remote (str dir "/remote.git")
            main (var-of '-main)
            gh-calls (atom [])
            turns (atom [])
            turn-result (atom nil)
            run (fn [opts]
                  (with-redefs [config/user-file (constantly (io/file dir "no-user" "cj.edn"))
                                skills/config-dir (constantly (io/file dir "no-user"))
                                clajent.gh/issue-view fake-issue-view
                                clajent.gh/run (fn [args _]
                                                 (swap! gh-calls conj args)
                                                 {:exit 0 :out "https://github.com/o/r/pull/12\n"})
                                clajent.core/run! (fn [request & _] (swap! turns conj request) @turn-result)]
                    (in-dir repo #(main (merge {:issue 7 :remote "origin" :provider :claude} opts)))))
            wt (str dir "/repo.worktrees/issue-7-fix-7")]
        (git/git dir "init" "-q" "--bare" remote)
        (git/git repo "remote" "add" "origin" remote)
        (doseq [[k v] {"user.email" "t@example.invalid" "user.name" "T" "commit.gpgSign" "false" "core.hooksPath" "/dev/null"}]
          (git/git repo "config" k v))
        (spit (str dir "/plan.edn") (pr-str {:waves [[7]] :plans {7 {:issue 7 :plan plan}}}))
        (testing "with --plan: a worktree, an empty kickoff commit, a push and a draft PR with the plan as its body"
          (let [result (run {:plan (str dir "/plan.edn")})
                body (str/join "\n" ["## Summary" "" "Fix 7." "" "## Plan" "" "1. **Change**" "" "   Do it." ""
                                     "   Files: `src/a.clj`" "" "## Files" "" "- `src/a.clj`" "" "Closes #7." ""])]
            (is (= {:issue 7 :title "Fix 7" :branch "issue-7-fix-7" :worktree wt
                    :base (git/resolve-commit repo "HEAD") :remote "origin"
                    :pr {:number 12 :url "https://github.com/o/r/pull/12"}
                    :plan-source :file :pr-body body}
                   (dissoc result :kickoff)))
            (is (= (:kickoff result) (git/resolve-commit remote "refs/heads/issue-7-fix-7")))
            (is (= "chore: start work on #7" (:subject (first (git/log wt {:n 1})))))
            (is (= [["pr" "create" "--draft" "--head" "issue-7-fix-7" "--title" "Fix 7" "--body" body]] @gh-calls))
            (is (empty? @turns) "a saved plan needs no turn")
            (is (= "main" (str/trim (git/git repo "branch" "--show-current"))))
            (is (false? (:claimed? (worktree/find repo {:path wt}))))))
        (testing "an existing branch is refused before anything is made"
          (reset! gh-calls [])
          (is (= :already-exists (:kind (error-data #(run {:plan (str dir "/plan.edn")})))))
          (is (empty? @gh-calls)))
        (testing "a branch already on the remote is refused before the planning turn, after a local cleanup too"
          (git/git repo "worktree" "remove" wt)
          (git/git repo "branch" "-q" "-D" "issue-7-fix-7")
          (let [data (error-data #(run {}))]
            (is (= {:kind :already-exists :branch "issue-7-fix-7" :remote "origin"} (select-keys data [:kind :branch :remote]))))
          (is (empty? @turns))
          (is (empty? @gh-calls))
          (is (not (worktree/branch-exists? repo "issue-7-fix-7")))
          (is (not (.exists (io/file wt)))))
        (testing "without --plan the planning turn writes the body"
          (reset! turn-result {:status :completed :data plan :cost-usd 0.1})
          (let [result (run {:branch "issue-7-turn"})]
            (is (= 1 (count @turns)))
            (is (= :turn (:plan-source result)))
            (is (= {:status :completed :provider :claude :cost-usd 0.1} (select-keys (:plan-turn result) [:status :provider :cost-usd])))
            (is (str/starts-with? (:pr-body result) "## Summary\n\nFix 7."))
            (is (worktree/branch-exists? repo "issue-7-turn"))))
        (testing "a planning turn with no plan creates nothing"
          (reset! gh-calls [])
          (reset! turn-result {:status :completed :text "no structured output"})
          (let [result (run {:branch "issue-7-none"})]
            (is (= :failed (:status result)))
            (is (= :no-plan (get-in result [:error :kind])))
            (is (not (worktree/branch-exists? repo "issue-7-none")))
            (is (not (.exists (io/file dir "repo.worktrees" "issue-7-none"))))
            (is (empty? @gh-calls))))
        (testing "a planning turn stopped at a usage limit is :interrupted and creates nothing"
          (reset! turn-result {:status :failed :error {:kind :usage-limit :resets-at "2026-10-29T20:00:00Z" :message "limit"}})
          (let [result (run {:branch "issue-7-limited"})]
            (is (= :interrupted (:status result)))
            (is (= :usage-limit (get-in result [:error :kind])))
            (is (not (worktree/branch-exists? repo "issue-7-limited")))
            (is (empty? @gh-calls))))))))

(deftest work-issue-existing-reads-the-plan-prepare-issue-wrote
  (load!)
  (load-file (str (skills/source-root) "/recipes/work-issue.clj"))
  (with-directory
    (fn [dir]
      (let [repo (issues-repo! dir)
            remote (str dir "/remote.git")
            state (atom {})
            prompts (atom [])
            run (fn [f]
                  (with-redefs [config/user-file (constantly (io/file dir "no-user" "cj.edn"))
                                skills/config-dir (constantly (io/file dir "no-user"))
                                clajent.gh/issue-view fake-issue-view
                                clajent.gh/run (fake-gh remote state (atom []))
                                clajent.core/run! (fn [request & _]
                                                    (if (:output-schema request)
                                                      {:status :completed :data plan}
                                                      (do (swap! prompts conj (:prompt request))
                                                          {:status :completed :text "done"})))]
                    (in-dir repo f)))]
        (git/git dir "init" "-q" "--bare" remote)
        (git/git repo "remote" "add" "origin" remote)
        (doseq [[k v] {"user.email" "t@example.invalid" "user.name" "T" "commit.gpgSign" "false" "core.hooksPath" "/dev/null"}]
          (git/git repo "config" k v))
        (let [prepared (run #((var-of '-main) {:issue 7 :remote "origin" :provider :claude}))
              _ (swap! state assoc-in [:prs 12 :comments]
                       [{"author" {"login" "ann"} "createdAt" "2026-01-01T00:00:00Z" "body" "Answer: keep the flag."}])
              result (run #((ns-resolve 'cj.recipes.work-issue '-main)
                            {:issue 7 :branch "issue-7-fix-7" :existing true :provider :claude :no-gate true}))
              prompt (first @prompts)
              parts ["Issue #7: Fix 7\n\nBody." "Plan (the body of pull request #12" (str/trim (:pr-body prepared))
                     "--- ann at 2026-01-01T00:00:00Z\nAnswer: keep the flag."]
              at (mapv #(some-> prompt (str/index-of %)) parts)]
          (is (= {:number 12 :url "https://github.com/o/r/pull/12"} (:pr prepared)))
          (is (= :turn (:plan-source prepared)) "the planning turn wrote the body")
          (is (= 1 (count @prompts)) "one working turn")
          (is (= :completed (:status result)))
          (is (every? some? at) (pr-str (zipmap parts at)))
          (is (and (every? some? at) (apply < at)) "the issue, then the plan, then the pull request's comment")
          (is (some #(= ["pr" "list" "--head" "issue-7-fix-7"] (take 4 %)) (:calls @state)))
          (is (= {:pr 12 :url "https://github.com/o/r/pull/12" :truncated? false :comments {:count 1 :truncated? false}}
                 (get-in result [:context :plan])))
          (is (not (contains? result :warnings))))))))
