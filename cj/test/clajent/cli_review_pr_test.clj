(ns clajent.cli-review-pr-test
  (:require [clajent.cli-support :refer [in-dir]]
            [clajent.cli.config :as config]
            [clajent.cli.skills :as skills]
            [clajent.core]
            [clajent.gh]
            [clajent.tools-test-support :refer [with-directory error-data issues-repo!]]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(deftest review-pr-budget-options
  (load-file (str (skills/source-root) "/recipes/review-pr.clj"))
  (let [budget-options (ns-resolve 'cj.recipes.review-pr 'budget-options)
        budget-report (ns-resolve 'cj.recipes.review-pr 'budget-report)]
    (is (= {:max-budget-usd 1.5M} (budget-options :claude 1.5M)))
    (is (= {} (budget-options :codex 1.5M)))
    (is (= {} (budget-options :claude nil)))
    (is (= {:budget {:limit 1.5M :spent 0.25M}} (budget-report :claude 1.5M {:cost-usd 0.25M})))
    (is (= {:limit 1.5M :spent 0M} (:budget (budget-report :codex 1.5M {}))))
    (is (decimal? (get-in (budget-report :codex 1.5M {}) [:budget :spent])))
    (is (seq (:warnings (budget-report :codex 1.5M {}))))
    (is (nil? (budget-report :claude nil {})))))

(deftest review-pr-main-applies-the-budget
  (load-file (str (skills/source-root) "/recipes/review-pr.clj"))
  (with-directory
    (fn [dir]
      (let [repo (issues-repo! dir)
            main (ns-resolve 'cj.recipes.review-pr '-main)
            requests (atom [])
            fields (atom nil)
            sha "0123456789abcdef0123456789abcdef01234567"
            url (atom "https://github.com/o/r/pull/42")
            run (fn [opts]
                  (reset! requests [])
                  (with-redefs [config/user-file (constantly (io/file dir "missing.edn"))
                                clajent.gh/pr-view (fn [n gh-opts]
                                                     (reset! fields (:fields gh-opts))
                                                     (cond-> {"number" n "title" "Fix it" "body" "Body." "headRefOid" sha}
                                                       @url (assoc "url" @url)))
                                clajent.gh/run (fn [_ _] {:out "diff --git a/a.txt b/a.txt\n"})
                                clajent.gh/pr-checks (fn [_ _] {:state :pass :counts {}})
                                clajent.core/run! (fn [request & _]
                                                    (swap! requests conj request)
                                                    {:status :completed :data {"summary" "ok" "findings" []}
                                                     :cost-usd 0.3M})]
                    (in-dir repo #(main (merge {:pr 42 :tier :strong} opts)))))]
        (testing "Claude gets --max-budget-usd and the result reports the spend"
          (let [result (run {:provider :claude :budget-usd 1.0})]
            (is (= 1M (get-in (first @requests) [:provider-options :max-budget-usd])))
            (is (= {:limit 1M :spent 0.3M} (:budget result)))
            (is (not (contains? result :warnings)))))
        (testing "Codex gets no budget option and the result warns"
          (let [result (run {:provider :codex :budget-usd 1.0})]
            (is (not (contains? (:provider-options (first @requests)) :max-budget-usd)))
            (is (= 1M (get-in result [:budget :limit])))
            (is (= 1 (count (:warnings result))))))
        (testing "without a budget nothing is set or reported"
          (let [result (run {:provider :claude})]
            (is (not (contains? (:provider-options (first @requests)) :max-budget-usd)))
            (is (not (contains? result :budget)))))
        (testing "the result records the PR's repository and the head commit it reviewed, for address-review"
          (let [result (run {:provider :claude})]
            (is (= (conj clajent.gh/pr-view-fields "headRefOid") @fields))
            (is (= {:repo "o/r" :head sha} (select-keys result [:repo :head])))))
        (testing "a view without a URL gives no :repo"
          (reset! url nil)
          (let [result (run {:provider :claude})]
            (is (not (contains? result :repo)))
            (is (= sha (:head result)))))))))

(deftest review-pr-max-turns
  (load-file (str (skills/source-root) "/recipes/review-pr.clj"))
  (with-directory
    (fn [dir]
      (let [repo (issues-repo! dir)
            main (ns-resolve 'cj.recipes.review-pr '-main)
            requests (atom [])
            views (atom 0)
            outcome (atom {:status :completed :data {"verdict" "approve" "summary" "ok" "findings" []} :cost-usd 0.3M})
            run (fn [opts]
                  (reset! requests [])
                  (reset! views 0)
                  (with-redefs [skills/config-dir (constantly (io/file dir "no-user"))
                                config/user-file (constantly (io/file dir "missing.edn"))
                                clajent.gh/pr-view (fn [n _] (swap! views inc) {"number" n "title" "Fix it" "body" "Body."})
                                clajent.gh/run (fn [_ _] {:out "diff --git a/a.txt b/a.txt\n"})
                                clajent.gh/pr-checks (fn [_ _] {:state :pass :counts {}})
                                clajent.core/run! (fn [request & _] (swap! requests conj request) @outcome)]
                    (in-dir repo #(main (merge {:pr 42 :tier :strong :provider :claude} opts)))))
            turns #(get-in (first @requests) [:provider-options :max-turns])
            project-config (io/file repo ".cj" "cj.edn")]
        (testing "a Claude turn gets 80 turns"
          (run {})
          (is (= 80 (turns))))
        (testing "--max-turns sets another limit"
          (run {:max-turns 120})
          (is (= 120 (turns))))
        (testing ":recipes review-pr :max-turns in the project's cj.edn sets it, and --max-turns wins"
          (io/make-parents project-config)
          (spit project-config "{:recipes {review-pr {:max-turns 150}}}")
          (try
            (run {})
            (is (= 150 (turns)))
            (run {:max-turns 90})
            (is (= 90 (turns)))
            (spit project-config "{:recipes {review-pr {:max-turns 1000}}}")
            (is (= {:kind :invalid-config :recipe "review-pr"} (error-data #(run {}))))
            (finally (io/delete-file project-config))))
        (testing "a limit outside 3 to 200 fails before the PR is read"
          (is (= {:kind :invalid-input :argument :max-turns} (error-data #(run {:max-turns 2}))))
          (is (= :invalid-input (:kind (error-data #(run {:max-turns 201})))))
          (is (zero? @views))
          (is (empty? @requests)))
        (testing "Codex has no turn limit"
          (run {:provider :codex :max-turns 120})
          (is (not (contains? (:provider-options (first @requests)) :max-turns))))
        (testing "a turn that reaches the limit keeps its last text, and the result has a hint naming both settings"
          (reset! outcome {:status :failed :text "Reading turn.clj next." :cost-usd 2.42M
                           :error {:kind :max-turns :message "Reached maximum number of turns (80)"}})
          (let [result (run {})]
            (is (= :failed (:status result)))
            (is (= :max-turns (get-in result [:error :kind])))
            (is (= "Reading turn.clj next." (:text result)))
            (is (= 2.42M (:cost-usd result)))
            (is (not (contains? result :review)))
            (is (str/includes? (:hint result) "--max-turns N"))
            (is (str/includes? (:hint result) ":recipes review-pr {:max-turns N}"))))
        (testing "another failure has no hint"
          (reset! outcome {:status :failed :text "partial" :error {:kind :timeout}})
          (is (not (contains? (run {}) :hint))))))))

(deftest review-pr-diff-preparation
  (load-file (str (skills/source-root) "/recipes/review-pr.clj"))
  (let [check-diff! (ns-resolve 'cj.recipes.review-pr 'check-diff!)
        prepare-diff (ns-resolve 'cj.recipes.review-pr 'prepare-diff)
        prompt (ns-resolve 'cj.recipes.review-pr 'prompt)
        max-diff @(ns-resolve 'cj.recipes.review-pr 'max-diff)
        modified (str "diff --git a/src/a.clj b/src/a.clj\n"
                      "index 1111111..2222222 100644\n"
                      "--- a/src/a.clj\n"
                      "+++ b/src/a.clj\n"
                      "@@ -1,2 +1,2 @@\n"
                      " (ns a)\n"
                      "-(def x 1)\n"
                      "+(def x 2)\n")
        deleted (str "diff --git a/old/b.md b/old/b.md\n"
                     "deleted file mode 100644\n"
                     "index 3333333..0000000\n"
                     "--- a/old/b.md\n"
                     "+++ /dev/null\n"
                     "@@ -1,3 +0,0 @@\n"
                     "-# B\n"
                     "---- not a header\n"
                     "-last\n")]
    (testing "a blank diff stops before a provider turn"
      (doseq [diff ["" "  \n"]]
        (is (= {:kind :empty-diff :pr 33} (error-data #(check-diff! 33 diff)))))
      (is (nil? (check-diff! 33 modified))))
    (testing "deleted files become one line; other hunks are unchanged"
      (let [result (prepare-diff (str modified deleted modified))]
        (is (= (str modified "deleted: old/b.md (3 lines)\n" modified) (:text result)))
        (is (= {:chars (count (:text result)) :deleted-files 1 :truncated? false}
               (dissoc result :text)))))
    (testing "truncation applies after summarizing"
      (let [big (str deleted modified (apply str (repeat max-diff "+")))
            result (prepare-diff big)]
        (is (:truncated? result))
        (is (= 1 (:deleted-files result)))
        (is (= max-diff (count (:text result))))
        (is (str/starts-with? (:text result) "deleted: old/b.md (3 lines)\n"))
        (is (str/includes? (prompt {} result nil) "Diff (truncated):\n"))
        (is (str/includes? (prompt {} (prepare-diff modified) nil) "Diff:\n"))))
    (testing "binary, empty, spaced, and quoted deletions"
      (let [summary #(:text (prepare-diff %))]
        (is (= "deleted: img/logo.png (binary)\n"
               (summary (str "diff --git a/img/logo.png b/img/logo.png\n"
                             "deleted file mode 100644\n"
                             "index 1234567..0000000\n"
                             "Binary files a/img/logo.png and /dev/null differ\n"))))
        (is (= "deleted: empty.txt (0 lines)\n"
               (summary (str "diff --git a/empty.txt b/empty.txt\n"
                             "deleted file mode 100644\n"
                             "index e69de29..0000000\n"))))
        (is (= "deleted: docs/foo bar.md (1 lines)\n"
               (summary (str "diff --git a/docs/foo bar.md b/docs/foo bar.md\n"
                             "deleted file mode 100644\n"
                             "index 1234567..0000000\n"
                             "--- a/docs/foo bar.md\t\n"
                             "+++ /dev/null\n"
                             "@@ -1 +0,0 @@\n"
                             "-x\n"))))
        (is (= "deleted: caf\\303\\251.md (1 lines)\n"
               (summary (str "diff --git \"a/caf\\303\\251.md\" \"b/caf\\303\\251.md\"\n"
                             "deleted file mode 100644\n"
                             "index 1234567..0000000\n"
                             "--- \"a/caf\\303\\251.md\"\n"
                             "+++ /dev/null\n"
                             "@@ -1 +0,0 @@\n"
                             "-x\n"))))
        (is (= "deleted: caf\\303\\251.md (binary)\n"
               (summary (str "diff --git \"a/caf\\303\\251.md\" \"b/caf\\303\\251.md\"\n"
                             "deleted file mode 100644\n"
                             "Binary files \"a/caf\\303\\251.md\" and /dev/null differ\n")))
            "the quoted diff --git fallback")))))

(deftest review-pr-drops-null-lines
  (load-file (str (skills/source-root) "/recipes/review-pr.clj"))
  (let [normalize (ns-resolve 'cj.recipes.review-pr 'normalize-review)]
    (is (= {"verdict" "comment" "summary" "s"
            "findings" [{"severity" "low" "file" "a.clj" "summary" "x"}
                        {"severity" "high" "file" "b.clj" "line" 3 "summary" "y"}]}
           (normalize {"verdict" "comment" "summary" "s"
                       "findings" [{"severity" "low" "file" "a.clj" "line" nil "summary" "x"}
                                   {"severity" "high" "file" "b.clj" "line" 3 "summary" "y"}]})))
    (is (= {} (normalize {})))
    (is (nil? (normalize nil)))))
