(ns clajent.plan-issues-test
  (:require [clajent.cli-support :refer [in-dir issue-of]]
            [clajent.cli.config :as config]
            [clajent.cli.recipes :as recipes]
            [clajent.cli.skills :as skills]
            [clajent.core]
            [clajent.gh]
            [clajent.tools-test-support :refer [with-directory write! error-data]]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- load! []
  (recipes/load-recipe! (str (skills/source-root) "/recipes/plan-issues.clj")))

(defn- var-of [sym] @(ns-resolve 'cj.recipes.plan-issues sym))

(defn- args [argv]
  (recipes/parse-args (:cj/args (skills/ns-attrs (skills/ns-form (io/file (skills/source-root) "recipes" "plan-issues.clj"))))
                      argv))

(deftest arguments
  (load!)
  (is (= {:issue [1 2] :concurrency 2} (args ["1" "2"])))
  (is (= {:label "ready" :concurrency 3 :repo "o/r"} (args ["--label" "ready" "--concurrency" "3" "--repo" "o/r"])))
  (is (= :invalid-input (:kind (error-data #(args ["x"]))))))

(deftest dependencies-come-from-the-body-and-comments
  (load!)
  (let [depends-on (var-of 'depends-on)]
    (is (= #{101} (depends-on {"body" "Depends on #101. Conventions: #100."})))
    (is (= #{5 6 7 8} (depends-on {"body" "Do this after #5 and #6."
                                   "comments" [{"body" "Blocked by #7, #8"} {"body" nil}]})))
    (is (= #{} (depends-on {"body" "See #3 and #4." "comments" []})))
    (is (= #{} (depends-on {"body" nil})))
    (testing "only references right after the phrase, and not \"and\" inside a word"
      (is (= #{5} (depends-on {"body" "After #5 band #6 landed."})))
      (is (= #{} (depends-on {"body" "This came up after the fix in #12."})))
      (is (= #{} (depends-on {"body" "Hereafter #4 is the reference."}))))))

(deftest computed-edges-by-kind
  (load!)
  (let [edges ((var-of 'computed-edges)
               [1 2 3]
               {:files {1 ["src/a.clj" "CHANGELOG.md" "docs/x/CHANGELOG.md"]
                        2 ["src/a.clj" "src/b.clj" "CHANGELOG.md" "docs/x/CHANGELOG.md"]
                        3 ["src/c.clj" "CHANGELOG.md"]}
                :depends {2 #{1 99} 3 #{3}}
                :prs [{:pr 50 :head "feature" :files ["src/c.clj" "CHANGELOG.md"]}
                      {:pr 51 :head "issue-1-fix" :files ["src/a.clj"]}]
                :friendly? ((var-of 'merge-friendly-fn) ["CHANGELOG.md"])})]
    (testing "shared files without merge-friendly paths"
      (is (= [{:issues [1 2] :kind :files :files ["src/a.clj"]}]
             (filter #(= :files (:kind %)) edges))))
    (testing "only dependencies between planned issues"
      (is (= [{:issues [1 2] :kind :depends :reason "#2 depends on #1"}]
             (filter #(= :depends (:kind %)) edges))))
    (testing "open PRs, not compared with their own issue"
      (is (= [{:issues [2] :pr 51 :kind :open-pr :files ["src/a.clj"]}
              {:issues [3] :pr 50 :kind :open-pr :files ["src/c.clj"]}]
             (filter #(= :open-pr (:kind %)) edges))))))

(deftest semantic-edges-are-checked
  (load!)
  (is (= [{:issues [1 2] :kind :semantic :reason "same format"}]
         ((var-of 'semantic-edges) [1 2 3]
                                   [{:issues [3 1] :kind :files :files ["a"]}
                                    {:issues [2 3] :kind :depends :reason "r"}
                                    {:issues [1] :pr 9 :kind :open-pr :files ["a"]}]
                                   {"edges" [{"issues" [2 1] "reason" "same format"}
                                             {"issues" [1 3] "reason" "already a files edge"}
                                             {"issues" [3 2] "reason" "already a depends edge"}
                                             {"issues" [1 2] "reason" "again"}
                                             {"issues" [1 1] "reason" "self"}
                                             {"issues" [1 9] "reason" "unplanned"}
                                             {"issues" [1 2 3] "reason" "three"}
                                             "not an edge"]}))))

(deftest waves-order-and-split
  (load!)
  (let [waves (var-of 'waves)]
    (testing "without edges, groups of at most concurrency"
      (is (= [[1 2] [3 4] [5]] (waves [1 2 3 4 5] [] 2)))
      (is (= [[1 2 3]] (waves [1 2 3] [] 3))))
    (testing "conflicting issues go in different waves"
      (is (= [[1 3] [2]] (waves [1 2 3] [{:issues [1 2] :kind :files :files ["a"]}] 2)))
      (is (= [[1 3] [2]] (waves [1 2 3] [{:issues [1 2] :kind :semantic :reason "r"}] 3))))
    (testing "dependencies order the levels"
      (is (= [[2] [1 3]] (waves [1 2 3] [{:issues [2 1] :kind :depends}
                                         {:issues [2 3] :kind :depends}] 2)))
      (is (= [[1] [2] [3]] (waves [3 2 1] [{:issues [1 2] :kind :depends}
                                           {:issues [2 3] :kind :depends}] 3))))
    (testing "an issue that collides with an open PR is not in the first wave"
      (is (= [[2 3] [1]] (waves [1 2 3] [{:issues [1] :pr 9 :kind :open-pr :files ["a"]}] 3)))
      (is (= [[1]] (waves [1] [{:issues [1] :pr 9 :kind :open-pr :files ["a"]}] 3))))
    (testing "a cycle is an error"
      (let [data (error-data #(waves [1 2 3] [{:issues [1 2] :kind :depends} {:issues [2 1] :kind :depends}] 2))]
        (is (= :invalid-input (:kind data)))
        (is (= [1 2] (:cycle data)))))))

(deftest gh-calls-pass-the-repo
  (load!)
  (let [seen (atom [])]
    (with-redefs [clajent.gh/issue-list (fn [opts] (swap! seen conj [:issue-list (:repo opts)]) [{"number" 2} {"number" 1}])
                  clajent.gh/pr-list (fn [opts] (swap! seen conj [:pr-list (:repo opts)]) [{"number" 7 "headRefName" "b"}])
                  clajent.gh/run (fn [argv _] (swap! seen conj [:run argv]) {:exit 0 :out "a\n" :err ""})]
      (is (= [1 2] ((var-of 'label-issues) "/tmp" "o/r" "ready")))
      (is (= [[{:pr 7 :head "b" :files ["a"]}] []] ((var-of 'open-prs) "/tmp" "o/r")))
      (is (= [[:issue-list "o/r"] [:pr-list "o/r"] [:run ["pr" "diff" "7" "--name-only" "--repo" "o/r"]]] @seen)))))

(defn- plan-for [n]
  {"summary" (str "Plan " n) "files" (get {1 ["src/a.clj"] 2 ["src/a.clj" "CHANGELOG.md"] 3 ["src/c.clj"] 4 ["src/d.clj"]} n)
   "steps" [{"title" (str "Step " n) "files" [] "detail" "Do it."}]
   "tests" [] "risks" [] "open_questions" []})

(deftest main-plans-and-orders-the-issues
  (load!)
  (with-directory
    (fn [dir]
      (let [main (var-of '-main)
            requests (atom [])
            semantic-data {"edges" [{"issues" [3 4] "reason" "both change the result format"}]}
            provider (atom nil)
            run (fn [opts & {:keys [pr-diff] :or {pr-diff (fn [_] "src/d.clj\n")}}]
                  (reset! requests [])
                  (with-redefs [config/user-file (constantly (io/file dir "missing.edn"))
                                clajent.gh/issue-view (fn [n _]
                                                        {"number" n "title" (str "Fix " n) "state" "OPEN"
                                                         "body" (if (= 3 n) "Depends on #1." "Body.")
                                                         "comments" []})
                                clajent.gh/issue-list (fn [opts] (is (= ["ready"] (:labels opts))) [{"number" 4}])
                                clajent.gh/pr-list (fn [_] [{"number" 40 "headRefName" "other"}])
                                clajent.gh/run (fn [argv _] (is (= ["pr" "diff" "40" "--name-only"] argv))
                                                 {:exit 0 :out (pr-diff argv) :err ""})
                                clajent.core/run! (fn [request & _]
                                                    (swap! requests conj request)
                                                    (@provider request))]
                    (in-dir dir #(main (merge {:tier :default :provider :claude :concurrency 2} opts)))))]
        (write! dir ".cj/cj.edn" "{:recipes {plan-issues {:merge-friendly [\"CHANGELOG.md\"]}}}")
        (reset! provider (fn [request]
                           (if (str/includes? (:prompt request) "Computed edges:")
                             {:status :completed :data semantic-data :cost-usd 0.2M}
                             {:status :completed :data (plan-for (issue-of (:prompt request))) :cost-usd 0.1M})))
        (let [result (run {:issue [1 2 3] :label "ready" :budget-usd 5})]
          (testing "plans every issue, then one semantic turn"
            (is (= [1 2 3 4] (:issues result)))
            (is (= 5 (count @requests)))
            (is (= #{1 2 3 4} (set (keys (:plans result)))))
            (is (= ["src/a.clj" "CHANGELOG.md"] (get-in result [:plans 2 :plan "files"])))
            (is (not (contains? (get (:plans result) 1) :budget)))
            (is (= {:status :completed :provider :claude :cost-usd 0.2M} (:semantic result))))
          (testing "the semantic turn is read-only and sees the plans and edges"
            (let [request (last @requests)]
              (is (= ["Read" "Grep" "Glob"] (get-in request [:provider-options :tools])))
              (is (str/includes? (pr-str (get-in request [:provider-options :settings])) "deny-writes"))
              (is (= (var-of 'semantic-schema) (:output-schema request)))
              (is (str/includes? (:prompt request) "Issue #2: Fix 2\nSummary: Plan 2\nFiles: src/a.clj, CHANGELOG.md"))
              (is (str/includes? (:prompt request) "- #1 #2 files: src/a.clj"))
              (is (str/includes? (:prompt request) "- #4 and open PR #40 open-pr: src/d.clj"))))
          (testing "edges of every kind"
            (is (= [{:issues [1 2] :kind :files :files ["src/a.clj"]}
                    {:issues [1 3] :kind :depends :reason "#3 depends on #1"}
                    {:issues [4] :pr 40 :kind :open-pr :files ["src/d.clj"]}
                    {:issues [3 4] :kind :semantic :reason "both change the result format"}]
                   (:edges result))))
          (testing "waves"
            (is (= [[1] [2] [3] [4]] (:waves result))))
          (is (= ["CHANGELOG.md"] (:merge-friendly result)))
          (is (= 0.6M (:cost-usd result)))
          (is (= {:limit 5M :spent 0.6M} (:budget result)))
          (is (= [] (:warnings result))))
        (testing "a failed plan and an unreadable PR diff are warnings"
          (reset! provider (fn [request]
                             (if (= 2 (issue-of (:prompt request)))
                               (throw (ex-info "provider broke" {:kind :provider}))
                               {:status :completed :data (plan-for 1)})))
          (let [result (run {:issue [1 2]} :pr-diff (fn [_] (throw (ex-info "gh failed" {:kind :command-failed}))))]
            (is (= :failed (get-in result [:plans 2 :status])))
            (is (= {:status :skipped} (:semantic result)))
            (is (= [[1 2]] (:waves result)) "no plan, no file conflicts")
            (is (some #(str/includes? % "No plan for #2") (:warnings result)))
            (is (some #(str/includes? % "open PR #40") (:warnings result)))))
        (testing "a failed semantic turn keeps the computed edges"
          (reset! provider (fn [request]
                             (if (str/includes? (:prompt request) "Computed edges:")
                               {:status :failed :error {:kind :provider-failed}}
                               {:status :completed :data (plan-for (issue-of (:prompt request)))})))
          (let [result (run {:issue [1 2]})]
            (is (= [[1] [2]] (:waves result)))
            (is (= :failed (get-in result [:semantic :status])))
            (is (some #(str/includes? % "semantic check did not complete") (:warnings result)))))
        (testing "no issues is an error"
          (is (= :invalid-input (:kind (error-data #(run {})))))))))
  (testing "a dependency cycle fails before any turn runs"
    (with-directory
      (fn [dir]
        (let [turns (atom 0)]
          (with-redefs [config/user-file (constantly (io/file dir "missing.edn"))
                        clajent.gh/issue-view (fn [n _] {"number" n "title" (str "Fix " n) "state" "OPEN"
                                                         "body" (str "Depends on #" (- 3 n) ".") "comments" []})
                        clajent.core/run! (fn [& _] (swap! turns inc) {:status :completed :data {}})]
            (let [data (error-data #(in-dir dir (fn [] ((var-of '-main) {:tier :default :provider :claude :concurrency 2 :issue [1 2]}))))]
              (is (= :invalid-input (:kind data)))
              (is (= [1 2] (:cycle data)))
              (is (= 0 @turns)))))))))
