(ns clajent.work-issues-plan-test
  (:require [clajent.cli-support :refer [in-dir issue-of issues-repo!]]
            [clajent.cli.config :as config]
            [clajent.cli.recipes :as recipes]
            [clajent.cli.skills :as skills]
            [clajent.core]
            [clajent.gh]
            [clajent.git]
            [clajent.tools-test-support :refer [with-directory write! error-data]]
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
  (let [next-wave (var-of 'next-wave)]
    (is (= {:wave 0 :issues [1 2]} (next-wave [[1 2] [3]] #{})))
    (is (= {:wave 0 :issues [2]} (next-wave [[1 2] [3]] #{1})))
    (is (= {:wave 1 :issues [3]} (next-wave [[1 2] [3]] #{1 2})))
    (is (nil? (next-wave [[1 2] [3]] #{1 2 3})))))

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

(deftest main-runs-the-next-wave-of-a-plan
  (load!)
  (with-directory
    (fn [dir]
      (let [repo (issues-repo! dir)
            main (var-of '-main)
            plan-file (str dir "/plan.edn")
            closed (atom #{})
            ran (atom [])
            run (fn [opts]
                  (reset! ran [])
                  (with-redefs [config/user-file (constantly (io/file dir "missing.edn"))
                                clajent.gh/issue-view (fn [n _] {"number" n "title" (str "Fix " n) "body" "Body."
                                                                 "state" (if (@closed n) "CLOSED" "OPEN") "comments" []})
                                clajent.core/run! (fn [request & _]
                                                    (let [n (issue-of (:prompt request))]
                                                      (swap! ran conj n)
                                                      (write! (:cwd request) (str "src/" n ".clj") "changed")
                                                      {:status :completed :text "done"}))]
                    (in-dir repo #(main (merge {:provider :claude :concurrency 2} opts)))))]
        (spit plan-file (pr-str {:waves [[1 2] [3 4]]
                                 :plans {1 (plan-result 1 ["src/1.clj" "test/1_test.clj"])
                                         2 (plan-result 2 ["src/2.clj"])
                                         3 (plan-result 3 ["src/3.clj"])}}))
        (testing "the first wave"
          (let [result (run {:plan plan-file})]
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
        (testing "the next run starts the next wave, skipping closed issues"
          (swap! closed conj 4)
          (let [result (run {:plan plan-file})]
            (is (= [3] @ran))
            (is (= 1 (get-in result [:plan :wave])))
            (is (str/includes? (get-in result [:issues 0 :pr-body]) "Closes #3."))))
        (testing "nothing is left when every wave is done"
          (is (= {:plan {:file (.getCanonicalPath (io/file plan-file)) :wave nil :waves 2} :issues []}
                 (run {:plan plan-file})))
          (is (= [] @ran)))
        (testing "plan and issue numbers together, neither, or a bad file"
          (is (= :invalid-input (:kind (error-data #(run {:plan plan-file :issue [1]})))))
          (is (= :invalid-input (:kind (error-data #(run {})))))
          (is (= :invalid-input (:kind (error-data #(run {:plan (str dir "/missing.edn")})))))
          (spit (str dir "/bad.edn") "{:plans {}}")
          (is (= :invalid-input (:kind (error-data #(run {:plan (str dir "/bad.edn")}))))))))))
