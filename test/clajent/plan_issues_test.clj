(ns clajent.plan-issues-test
  (:require [clajent.cli-support :refer [cj! in-dir issue-of]]
            [clajent.cli.config :as config]
            [clajent.cli.recipes :as recipes]
            [clajent.cli.runs :as runs]
            [clajent.cli.skills :as skills]
            [clajent.cli.turn :as turn]
            [clajent.core]
            [clajent.gh]
            [clajent.tools-test-support :refer [with-directory write! error-data]]
            [clojure.edn :as edn]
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
  (is (= {:issue [1 2]} (args ["1" "2"])))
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
    (testing "shared files retain their classification"
      (is (= [{:issues [1 2] :kind :files
               :files ["src/a.clj" "CHANGELOG.md" "docs/x/CHANGELOG.md"]
               :merge-friendly ["CHANGELOG.md" "docs/x/CHANGELOG.md"] :conflicting ["src/a.clj"]}
              {:issues [1 3] :kind :files :files ["CHANGELOG.md"]
               :merge-friendly ["CHANGELOG.md"] :conflicting []}
              {:issues [2 3] :kind :files :files ["CHANGELOG.md"]
               :merge-friendly ["CHANGELOG.md"] :conflicting []}]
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
            (is (= [{:issues [1 2] :kind :files :files ["src/a.clj"] :merge-friendly [] :conflicting ["src/a.clj"]}
                    {:issues [1 3] :kind :depends :reason "#3 depends on #1"}
                    {:issues [4] :pr 40 :kind :open-pr :files ["src/d.clj"]}
                    {:issues [3 4] :kind :semantic :reason "both change the result format"}]
                   (:edges result))))
          (testing "waves"
            (is (= [[1] [2] [3] [4]] (:waves result))))
          (is (= ["CHANGELOG.md"] (:merge-friendly result)))
          (is (= 0.1M (get-in result [:plans 1 :cost-usd])))
          (is (= 0.6M (:cost-usd result)))
          (is (= {:limit 5M :spent 0.6M} (:budget result)))
          (is (= [] (:warnings result))))
        (testing "two plans that start together each hold half the budget, and the semantic turn gets what is left"
          (let [caps (atom {})
                both (java.util.concurrent.CountDownLatch. 2)]
            (reset! provider (fn [request]
                               (let [cap (get-in request [:provider-options :max-budget-usd])]
                                 (if (str/includes? (:prompt request) "Computed edges:")
                                   (do (swap! caps assoc :semantic cap)
                                       {:status :completed :data {"edges" []} :cost-usd 0.2M})
                                   (let [n (issue-of (:prompt request))]
                                     (swap! caps assoc n cap)
                                     ;; Both plan turns are running before either ends.
                                     (.countDown both)
                                     (.await both 10 java.util.concurrent.TimeUnit/SECONDS)
                                     {:status :completed :data (plan-for n) :cost-usd 0.1M})))))
            (let [result (run {:issue [1 2] :budget-usd 1})]
              (is (= [:completed :completed] (mapv #(get-in result [:plans % :status]) [1 2])))
              (is (== 0.5M (@caps 1)) "not the whole budget")
              (is (== 0.5M (@caps 2)))
              (is (== 0.8M (@caps :semantic)) "what the plans did not spend")
              (is (= {:limit 1M :spent 0.4M} (:budget result))))))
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


(defn- view-of [n _]
  {"number" n "title" (str "Fix " n) "state" "OPEN" "body" "Body." "comments" []})

(defn- limited-provider
  "A clajent.core/run! for plan-issues that appends each turn's item, its
  issue or :semantic, to requests, and stops the first turn of each item in
  the atom limited at a usage limit."
  [requests limited]
  (fn [request & _]
    (let [item (if (str/includes? (:prompt request) "Computed edges:") :semantic (issue-of (:prompt request)))]
      (swap! requests conj item)
      (cond (contains? @limited item)
            (do (swap! limited disj item)
                {:status :failed :cost-usd 0.05M
                 :error {:kind :usage-limit :resets-at "2026-10-29T20:00:00Z" :message "limit"}})
            (= :semantic item) {:status :completed :data {"edges" []} :cost-usd 0.2M}
            :else {:status :completed :data (plan-for item) :cost-usd 0.1M}))))

(deftest plan-issues-stops-at-a-usage-limit
  (load!)
  (with-directory
    (fn [dir]
      (let [main (var-of '-main)
            requests (atom [])
            limited (atom #{})
            run (fn [opts]
                  (reset! requests [])
                  (with-redefs [config/user-file (constantly (io/file dir "missing.edn"))
                                clajent.gh/issue-view view-of
                                clajent.gh/pr-list (fn [_] [])
                                clajent.core/run! (limited-provider requests limited)]
                    (in-dir dir #(main (merge {:tier :default :provider :claude :concurrency 1} opts)))))]
        (testing "the plan that hits the limit is :interrupted, and no further turn starts"
          (reset! limited #{2})
          (let [result (run {:issue [1 2 3] :budget-usd 5})]
            (is (= [1 2] @requests))
            (is (= :interrupted (:status result)) "so cj exits nonzero")
            (is (= [:completed :interrupted :not-started] (mapv #(get-in result [:plans % :status]) [1 2 3])))
            (is (= {:status :skipped} (:semantic result)) "fewer than two plans")
            (is (= {:kind :usage-limit :resets-at "2026-10-29T20:00:00Z" :finished [1] :interrupted [2] :not-started [3]}
                   (dissoc (:stopped result) :hint)))
            (is (str/includes? (get-in result [:stopped :hint]) "--durable"))
            (is (= {:limit 5M :spent 0.15M} (:budget result)) "the budget spent so far")
            (is (not (contains? result :waves)) "the issues not planned have unknown conflicts")
            (testing "and --from refuses the saved result"
              (spit (io/file dir "stopped.edn") (pr-str result))
              (let [e (try (in-dir dir #((var-of '-main) {:from "stopped.edn"})) nil
                           (catch clojure.lang.ExceptionInfo e e))]
                (is (= {:kind :invalid-input :argument :from :file "stopped.edn"} (ex-data e)))
                (is (str/includes? (ex-message e) "a run a usage limit stopped"))))))
        (testing "a semantic turn the limit stops is the item :semantic"
          (reset! limited #{:semantic})
          (let [result (run {:issue [1 2]})]
            (is (= [1 2 :semantic] @requests))
            (is (= :interrupted (get-in result [:semantic :status])))
            (is (= {:finished [1 2] :interrupted [:semantic] :not-started []}
                   (select-keys (:stopped result) [:finished :interrupted :not-started])))))
        (testing "--wait-for-reset waits for the reset and plans the issue again"
          (reset! limited #{2})
          (let [clock (atom (- 1793304000000 60000))
                sleeps (atom [])
                result (with-redefs [turn/now-ms (fn [] @clock)
                                     turn/sleep! (fn [ms] (swap! sleeps conj ms) (swap! clock + ms))]
                         (run {:issue [1 2 3] :wait-for-reset true}))]
            (is (= [(+ 60000 turn/reset-margin-ms)] @sleeps))
            (is (= [1 2 2 3 :semantic] @requests))
            (is (= [:completed :completed :completed] (mapv #(get-in result [:plans % :status]) [1 2 3])))
            (is (= 0.15M (get-in result [:plans 2 :cost-usd])) "both of its turns' cost")
            (is (not (contains? result :status)))
            (is (not (contains? result :stopped)))
            (is (seq (:waves result)))))
        (testing "a budget spent while the run waits stops it after the wait, and the plan stays :interrupted"
          (reset! limited #{2})
          (let [clock (atom (- 1793304000000 60000))
                budget (atom nil)
                make-budget turn/budget
                result (with-redefs [turn/budget (fn [limit] (reset! budget (make-budget limit)))
                                     turn/now-ms (fn [] @clock)
                                     ;; Other turns of the run spend the rest of it meanwhile.
                                     turn/sleep! (fn [ms] (swap! clock + ms) (turn/spend! @budget {:cost-usd 1M}))]
                         (run {:issue [1 2 3] :wait-for-reset true :budget-usd 1}))]
            (is (= [1 2] @requests))
            (is (= [:completed :interrupted :not-started] (mapv #(get-in result [:plans % :status]) [1 2 3])))
            (is (= 0.05M (get-in result [:plans 2 :cost-usd])) "the interrupted plan's cost")
            (is (= {:finished [1] :interrupted [2] :not-started [3]}
                   (select-keys (:stopped result) [:finished :interrupted :not-started])))
            (is (= {:limit 1M :spent 1.15M} (:budget result)))))
        (testing "with the budget spent, --wait-for-reset stops without waiting, and no further turn starts"
          (reset! limited #{2})
          (let [clock (atom (- 1793304000000 60000))
                sleeps (atom [])
                result (with-redefs [turn/now-ms (fn [] @clock)
                                     turn/sleep! (fn [ms] (swap! sleeps conj ms) (swap! clock + ms))]
                         (run {:issue [1 2 3] :wait-for-reset true :budget-usd 0.15}))]
            (is (= [] @sleeps))
            (is (= [1 2] @requests))
            (is (= [:completed :interrupted :not-started] (mapv #(get-in result [:plans % :status]) [1 2 3])))
            (is (= {:limit 0.15M :spent 0.15M} (:budget result)))))))))

(deftest plan-issues-durable-run-resumes-after-a-usage-limit
  (with-directory
    (fn [dir]
      (let [root (str dir "/runs")
            requests (atom [])
            provider (limited-provider requests (atom #{2}))
            cj (fn [& args]
                 (with-redefs [runs/root (constantly root)
                               skills/config-dir (constantly (io/file dir "no-user"))
                               clajent.gh/issue-view view-of
                               clajent.gh/pr-list (fn [_] [])
                               clajent.core/run! provider]
                   (apply cj! dir args)))
            data (error-data #(cj "run" "plan-issues" "--durable" "1" "2" "3" "--provider" "claude" "--concurrency" "1"
                                  "--budget-usd" "5"))
            id (:run-id data)]
        (testing "with --durable the stopped run fails with its result and cj resume ID to continue"
          (is (= :usage-limit (:kind data)))
          (is (= [1 2] @requests))
          (is (= (str "cj resume " id) (get-in data [:stopped :continue]) (:hint data)))
          (is (= {:limit 5M :spent 0.15M} (:budget data))))
        (reset! requests [])
        (let [result (edn/read-string (:out (cj "resume" id)))]
          (testing "cj resume plans only what did not finish"
            (is (= [2 3 :semantic] @requests))
            (is (= [:completed :completed :completed] (mapv #(get-in result [:plans % :status]) [1 2 3])))
            (is (= :completed (get-in result [:semantic :status])))
            (is (not (contains? result :stopped))))
          (testing "what the interrupted plan spent counts against the budget again"
            (is (= 0.15M (get-in result [:plans 2 :cost-usd])) "both of its turns")
            (is (= {:limit 5M :spent 0.55M} (:budget result)))))))))

(deftest merge-friendly-globs-and-config
  (load!)
  (let [matcher (var-of 'merge-friendly-fn)
        friendly? (matcher ["CHANGELOG.md" "docs/*.md" "src/**/test?.clj"])]
    (doseq [path ["CHANGELOG.md" "a/CHANGELOG.md" "docs/a.md" "src/a/b/test1.clj"]]
      (is (friendly? path)))
    (doseq [path ["docs/a/b.md" "other/docs/a.md" "src/a/test12.clj"]]
      (is (not (friendly? path))))
    (doseq [entries [["["] [""] [nil] "README.md"]]
      (is (= :invalid-input (:kind (error-data #(matcher entries)))))))
  (with-directory
    (fn [dir]
      (with-redefs [skills/config-dir (constantly dir)]
        (let [entries #((var-of 'merge-friendly-entries) dir)]
          (is (= ["CHANGELOG.md"] (entries)))
          (write! dir "cj.edn" (pr-str {:recipes {'plan-issues {:merge-friendly ["user.md"]}}}))
          (is (= ["user.md"] (entries)))
          (write! dir ".cj/cj.edn" (pr-str {:recipes {'plan-issues {:merge-friendly ["project.md"]}}}))
          (is (= ["project.md"] (entries)))
          (write! dir ".cj/cj.edn" "{:recipes {plan-issues {:merge-friendly []}}}")
          (is (= [] (entries))))))))

(deftest informational-edges-do-not-hide-semantic-conflicts
  (load!)
  (let [edge {:issues [1 2] :kind :files :files ["README.md"]
              :merge-friendly ["README.md"] :conflicting []}
        semantic ((var-of 'semantic-edges) [1 2] [edge]
                  {"edges" [{"issues" [1 2] "reason" "same behavior"}]})]
    (is (= [[1 2]] ((var-of 'waves) [1 2] [edge] 2)))
    (is (= 1 (count semantic)))
    (is (= [[1] [2]] ((var-of 'waves) [1 2] (into [edge] semantic) 2)))))

(deftest replay-saved-plans-without-external-work
  (load!)
  (with-directory
    (fn [dir]
      (let [common ["README.md" "test/clajent/test_runner.clj" "docs/DEVELOPMENT.md"]
            saved {:issues [139 131 111 137] :concurrency 3
                   :plans (into {} (for [[n files] [[139 ["work-issue.clj" "work-issues.clj" "address-review.clj"]]
                                                   [131 ["work-issue.clj" "work-issues.clj" "address-review.clj" "cli.clj"]]
                                                   [111 ["work-issues.clj" "cli.clj"]]
                                                   [137 ["other.clj"]]]]
                                     [n {:plan {"files" (into common files)} :cost-usd 2.7M}]))
                   :edges [] :open-prs [] :semantic {:status :completed :cost-usd 0.22M}
                   :cost-usd 11.02M :warnings []}
            run #(in-dir dir (fn [] ((var-of '-main) (merge {:from "plan.edn"} %))))
            forbidden (fn [& _] (throw (Exception. "Unexpected external work")))]
        (write! dir ".cj/cj.edn" (pr-str {:recipes {'plan-issues {:merge-friendly common}}}))
        (write! dir "plan.edn" (pr-str saved))
        (with-redefs [config/user-file (constantly (io/file dir "missing"))
                      config/tier forbidden
                      clajent.core/run! forbidden
                      clajent.gh/issue-view forbidden
                      clajent.gh/issue-list forbidden
                      clajent.gh/pr-list forbidden
                      clajent.gh/run forbidden]
          (let [result (run {})]
            (is (= [[139 137] [131] [111]] (:waves result)))
            (is (= (:plans saved) (:plans result)))
            (is (= (:cost-usd saved) (:cost-usd result)))
            (is (= (:semantic saved) (:semantic result)))
            (write! dir "plan.edn" (pr-str result))
            (is (= result (run {}))))
          (is (= [[139] [131] [111] [137]] (:waves (run {:concurrency 1}))))
          (doseq [opts [{:issue [1]} {:label "x"} {:concurrency 0} {:from "missing"}]]
            (is (= :invalid-input (:kind (error-data #(run opts))))))
        (doseq [value ["{" "{}" (str (pr-str saved) " {}")]]
          (write! dir "plan.edn" value)
          (is (= :invalid-input (:kind (error-data #(run {}))))))
        (let [legacy (-> saved (dissoc :open-prs)
                         (assoc :edges [{:issues [139] :kind :open-pr :pr 9 :files ["README.md"]}]))]
          (write! dir "plan.edn" (pr-str legacy))
          (is (= [[139 137] [131] [111]] (:waves (run {}))))
          (is (seq (:warnings (run {})))))
        (write! dir "plan.edn"
                (pr-str (assoc saved :edges [{:issues [139 131] :kind :depends}
                                            {:issues [131 139] :kind :depends}])))
        (is (= :invalid-input (:kind (error-data #(run {})))))
        (write! dir "plan.edn" (pr-str (assoc saved :open-prs [{:pr 9 :head "other" :files ["other.clj"]}])))
        (is (= [[139] [131] [111] [137]] (:waves (run {})))))))))

(deftest replay-warns-about-relaxed-semantic-coverage
  (load!)
  (with-directory
    (fn [dir]
      (let [edge {:issues [1 2] :kind :files :files ["README.md"]
                  :merge-friendly [] :conflicting ["README.md"]}
            saved {:issues [1 2] :concurrency 2
                   :plans {1 {:plan {"files" ["README.md"]}}
                           2 {:plan {"files" ["README.md"]}}}
                   :edges [edge] :open-prs []
                   :semantic {:status :completed} :warnings []}
            replay #((var-of 'replay) dir {:from "plan.edn" :entries %
                                          :friendly? ((var-of 'merge-friendly-fn) %)})]
        (write! dir "plan.edn" (pr-str saved))
        (testing "unchanged blocking edges need no new warning"
          (is (= [] (:warnings (replay [])))))
        (let [result (replay ["README.md"])]
          (is (= [[1 2]] (:waves result)))
          (is (= (:semantic saved) (:semantic result)))
          (is (= 1 (count (:warnings result))))
          (is (str/includes? (first (:warnings result)) "excluded from semantic analysis"))
          (testing "repeated replay preserves the coverage warning"
            (write! dir "plan.edn" (pr-str result))
            (is (= result (replay ["README.md"]))))
          (testing "previously friendly edges do not introduce a warning"
            (write! dir "plan.edn" (pr-str (assoc result :warnings [])))
            (is (= [] (:warnings (replay ["README.md"]))))))))))

(deftest batch-tier-dispatch
  (load!)
  (let [entry {:name "plan-issues" :path (str (skills/source-root) "/recipes/plan-issues.clj")}
        cfg (atom {})]
    (with-redefs-fn {#'recipes/load-recipe! (constantly nil)
                    #'config/load-config (fn [_] @cfg)
                    (ns-resolve 'cj.recipes.plan-issues '-main) identity}
      (fn []
        (is (= :fast (:tier (recipes/run-recipe entry ["1"]))))
        (reset! cfg {:recipes {'plan-issues {:tier :strong}}})
        (is (= :strong (:tier (recipes/run-recipe entry ["1"]))))
        (is (= :default (:tier (recipes/run-recipe entry ["1" "--tier" "default"])))))))
  (is (= :default (:cj/tier (skills/ns-attrs
                            (skills/ns-form (io/file (skills/source-root) "recipes/plan-issue.clj")))))))
