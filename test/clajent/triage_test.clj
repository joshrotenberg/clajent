(ns clajent.triage-test
  (:require [clajent.cli.config :as config]
            [clajent.cli.recipes :as recipes]
            [clajent.cli.skills :as skills]
            [clajent.core]
            [clajent.gh]
            [clajent.tools-test-support :refer [with-directory error-data]]
            [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- load! []
  (recipes/load-recipe! (str (skills/source-root) "/recipes/triage.clj")))

(defn- var-of [sym] @(ns-resolve 'cj.recipes.triage sym))

(defn- attrs [] (skills/ns-attrs (skills/ns-form (io/file (skills/source-root) "recipes" "triage.clj"))))

(defn- args [argv] (recipes/parse-args (:cj/args (attrs)) argv))

(defn- in-dir [dir f]
  (let [user-dir (System/getProperty "user.dir")]
    (try (System/setProperty "user.dir" dir) (f)
         (finally (System/setProperty "user.dir" user-dir)))))

(defn- issue
  ([n] (issue n "Body."))
  ([n body] {"number" n "title" (str "Issue " n) "body" body "labels" []}))

(def ^:private labels
  [{"name" "bug" "description" "Something is broken"}
   {"name" "Good First Issue" "description" ""}
   {"name" "docs" "description" "Documentation"}])

(deftest arguments
  (load!)
  (is (= {:limit 50} (args [])))
  (is (= {:limit 10 :unlabeled true :repo "o/r"} (args ["--limit" "10" "--unlabeled" "--repo" "o/r"])))
  (is (= {:limit 50 :label "needs-triage"} (args ["--label" "needs-triage"])))
  (is (= :invalid-input (:kind (error-data #(args ["--limit" "x"])))))
  (is (= :fast (:cj/tier (attrs))) "batch work uses the fast tier, as plan-issues does"))

(deftest schema-asks-for-each-issue
  (load!)
  (let [item (get-in (var-of 'schema) ["properties" "issues" "items"])]
    (is (= ["number" "kind" "area" "priority" "size" "labels" "duplicate_of" "reason"] (get item "required")))
    (is (= (set (get item "required")) (set (keys (get item "properties")))))
    (is (= ["integer" "null"] (get-in item ["properties" "duplicate_of" "type"])))))

(deftest prompt-has-the-issues-labels-and-index
  (load!)
  (let [prompt (var-of 'prompt)
        long-body (apply str (repeat 5000 "x"))
        text (prompt [(assoc (issue 3) "labels" [{"name" "bug"}]) (issue 4 long-body)] labels nil)]
    (is (str/includes? text "do not modify anything"))
    (is (str/includes? text "- bug: Something is broken\n- Good First Issue\n- docs: Documentation"))
    (is (str/includes? text "Issue #3: Issue 3\nLabels: bug\n\nBody."))
    (is (str/includes? text "Issue #4: Issue 4\nLabels: none\n\n"))
    (is (str/includes? text (str (subs long-body 0 (var-of 'body-chars)) "\n[truncated]")))
    (is (not (str/includes? text long-body)) "bodies are cut to body-chars")
    (is (not (str/includes? text "for duplicates:")) "no index for a single batch")
    (is (str/includes? (prompt [(issue 3)] [] nil) "Repository labels:\nnone"))
    (is (str/includes? (prompt [(issue 3)] labels [(issue 3) (issue 9)])
                       "for duplicates:\n- #3: Issue 3\n- #9: Issue 9"))))

(deftest batches-are-bounded-by-count-and-size
  (load!)
  (let [batches (var-of 'batches)
        batch-issues (var-of 'batch-issues)
        batch-chars (var-of 'batch-chars)
        issue-text (var-of 'issue-text)]
    (is (= [] (batches [])))
    (testing "by count"
      (let [result (batches (mapv issue (range 1 (+ 6 batch-issues))))]
        (is (= [batch-issues 5] (mapv count result)))
        (is (= (range 1 (+ 6 batch-issues)) (map #(get % "number") (apply concat result))) "order kept")))
    (testing "by size"
      (let [issues (mapv #(issue % (apply str (repeat 5000 "y"))) (range 1 13))
            result (batches issues)]
        (is (< 1 (count result)))
        (is (every? #(<= (reduce + (map (comp count issue-text) %)) batch-chars) result))
        (is (= (range 1 13) (map #(get % "number") (apply concat result))))))
    (testing "an issue longer than batch-chars is a batch of its own"
      (let [huge (assoc (issue 2) "title" (apply str (repeat (inc batch-chars) "t")))]
        (is (= [[1] [2] [3]] (mapv #(mapv (fn [i] (get i "number")) %) (batches [(issue 1) huge (issue 3)]))))))))

(deftest proposals-keep-only-existing-labels-and-known-duplicates
  (load!)
  (let [proposals (var-of 'proposals)
        batch [(issue 1) (issue 2) (issue 3)]
        data {"issues" [{"number" 2 "kind" "bug" "labels" ["BUG" "missing" " good first issue " "bug" 7]
                         "duplicate_of" 9 "reason" "r"}
                        {"number" 1 "kind" "docs" "labels" ["docs"] "duplicate_of" 1 "reason" "self"}
                        {"number" 2 "kind" "feature" "labels" [] "duplicate_of" nil "reason" "second entry"}
                        {"number" 40 "kind" "bug" "labels" ["bug"] "duplicate_of" nil "reason" "not in batch"}
                        {"number" 3 "kind" "chore" "labels" [] "duplicate_of" 99 "reason" "unknown dup"}
                        "not a map"]}
        {result :proposals dropped :dropped} (proposals batch data ["bug" "Good First Issue" "docs"] #{1 2 3 9})]
    (is (= [1 2 3] (mapv #(get % "number") result)) "batch order, issues not in the batch dropped")
    (is (= [{:issue 2 :labels ["missing"]}] dropped) "labels the repository lacks are reported")
    (is (= ["docs"] (get-in result [0 "labels"])))
    (is (= ["bug" "Good First Issue"] (get-in result [1 "labels"])) "matched without case, as the repository writes them")
    (is (= "bug" (get-in result [1 "kind"])) "the first entry for a number wins")
    (is (= 9 (get-in result [1 "duplicate_of"])))
    (is (nil? (get-in result [0 "duplicate_of"])) "not a duplicate of itself")
    (is (nil? (get-in result [2 "duplicate_of"])) "not an issue that was read")
    (is (= "Issue 2" (get-in result [1 "title"])))
    (is (= {:proposals [] :dropped []} (proposals batch nil ["bug"] #{1})))
    (is (= [{:issue 1 :labels ["bug"]}]
           (:dropped (proposals batch {"issues" [{"number" 1 "labels" ["bug"]}]} [] #{1})))
        "a repository without labels drops every proposed label")))

(deftest commands-add-only-missing-labels
  (load!)
  (let [commands (var-of 'commands)
        issues [(assoc (issue 1) "labels" [{"name" "Bug"}]) (issue 2) (issue 3)]
        triage [{"number" 1 "labels" ["bug" "docs"]}
                {"number" 2 "labels" ["Good First Issue" "it's"]}
                {"number" 3 "labels" []}]]
    (is (= {:commands ["gh issue edit 1 --add-label docs"
                       "gh issue edit 2 --add-label 'Good First Issue' --add-label 'it'\\''s'"]
            :warnings []}
           (commands triage issues nil)))
    (is (= ["gh issue edit 1 --repo owner/name --add-label docs"]
           (:commands (commands [(first triage)] issues "owner/name"))))
    (is (= {:commands [] :warnings []} (commands [{"number" 1 "labels" ["bug"]}] issues nil)) "nothing to add")
    (testing "gh splits --add-label values at commas, so such labels are left out with a warning"
      (let [{built :commands warnings :warnings} (commands [{"number" 2 "labels" ["a,b" "say \"hi\"" "docs"]}
                                                            {"number" 3 "labels" ["x,y"]}]
                                                           issues nil)]
        (is (= ["gh issue edit 2 --add-label docs"] built))
        (is (= ["Label \"a,b\" for #2 is not in :commands: gh reads --add-label values as comma-separated"
                "Label \"say \\\"hi\\\"\" for #2 is not in :commands: gh reads --add-label values as comma-separated"
                "Label \"x,y\" for #3 is not in :commands: gh reads --add-label values as comma-separated"]
               warnings))))))

(defn- prompt-numbers [prompt]
  (let [issues (subs prompt (str/index-of prompt "\n\nIssues:\n\n"))]
    (mapv #(parse-long (second %)) (re-seq #"(?m)^Issue #(\d+):" issues))))

(defn- gh-stub
  ([calls issues] (gh-stub calls issues labels))
  ([calls issues repo-labels]
   (fn [argv opts]
     (swap! calls conj argv)
     (is (string? (:cwd opts)))
     {:exit 0 :err ""
      :out (json/write-str (case (first argv) "label" repo-labels "issue" issues))})))

(deftest main-batches-turns-and-prints-commands
  (load!)
  (with-directory
    (fn [dir]
      (let [main (var-of '-main)
            gh-calls (atom [])
            requests (atom [])
            ;; Newest first, as gh lists them.
            issues (vec (reverse (map issue (range 1 26))))
            reply (fn [request]
                    {"issues" (vec (for [n (prompt-numbers (:prompt request))
                                         :when (not= n 7)]
                                     {"number" n "kind" "bug" "area" "cli" "priority" "low" "size" "small"
                                      "labels" (if (= n 1) ["BUG" "unknown"] [])
                                      "duplicate_of" (when (= n 25) 1)
                                      "reason" "r"}))})
            run (fn [opts & {:keys [turn repo-labels]
                             :or {turn (fn [request] {:status :completed :data (reply request) :cost-usd 0.25M})
                                  repo-labels labels}}]
                  (reset! gh-calls [])
                  (reset! requests [])
                  (with-redefs [config/user-file (constantly (io/file dir "missing.edn"))
                                clajent.gh/run (gh-stub gh-calls issues repo-labels)
                                clajent.core/run! (fn [request & _]
                                                    (swap! requests conj request)
                                                    (turn request))]
                    (in-dir dir #(main (merge {:limit 50 :tier :default} opts)))))]
        (testing "one turn per batch, labels filtered and commands printed"
          (let [result (run {:provider :claude :repo "o/r" :label "needs triage"})
                options (:provider-options (first @requests))]
            (is (= [["label" "list" "--limit" "1000" "--json" "name,description" "--repo" "o/r"]
                    ["issue" "list" "--state" "open" "--limit" "50" "--json" "number,title,body,labels"
                     "--repo" "o/r" "--label" "needs triage"]]
                   @gh-calls))
            (is (= 2 (count @requests)))
            (is (= [(vec (range 1 21)) (vec (range 21 26))] (mapv (comp prompt-numbers :prompt) @requests)) "oldest first")
            (is (every? #(str/includes? (:prompt %) "- #25: Issue 25") @requests) "every batch lists all issues")
            (is (= (vec (range 1 26)) (:issues result)))
            (is (= ["bug" "Good First Issue" "docs"] (:labels result)))
            (is (= ["Read" "Grep" "Glob"] (:tools options)))
            (is (= "dontAsk" (:permission-mode options)))
            (is (= 60 (:max-turns options)))
            (is (str/includes? (pr-str (:settings options)) "deny-writes"))
            (is (= (var-of 'schema) (:output-schema (first @requests))))
            (is (= 24 (count (:triage result))))
            (is (= ["bug"] (get-in result [:triage 0 "labels"])))
            (is (= 1 (get (last (:triage result)) "duplicate_of")))
            (is (= ["gh issue edit 1 --repo o/r --add-label bug"] (:commands result)))
            (is (= [{:issue 1 :labels ["unknown"]}] (:dropped result)))
            (is (= [:completed :completed] (mapv :status (:batches result))))
            (is (= :attached (get-in result [:batches 0 :hooks])))
            (is (= 0.5M (:cost-usd result)))
            (is (= ["No proposal for #7: the turn left it out"] (:warnings result)))))
        (testing "--unlabeled searches for issues without labels; Codex gets the read-only sandbox"
          (let [result (run {:provider :codex :unlabeled true :limit 5})
                options (:provider-options (first @requests))]
            (is (= ["issue" "list" "--state" "open" "--limit" "5" "--json" "number,title,body,labels"
                    "--search" "no:label sort:created-desc"]
                   (second @gh-calls)))
            (is (= "read-only" (:sandbox options)))
            (is (= "never" (:approval-policy options)))
            (is (true? (:skip-git-repo-check options)))
            (is (empty? (select-keys options [:tools :permission-mode :max-turns])))
            (is (= :unsupported (get-in result [:batches 0 :hooks])))))
        (testing "a failed batch warns and the others still run"
          (let [result (run {:provider :claude}
                            :turn (fn [request]
                                    (if (= 1 (first (prompt-numbers (:prompt request))))
                                      {:status :failed :text "no" :error {:kind :timeout}}
                                      {:status :completed :data (reply request) :cost-usd 0.1M})))]
            (is (= 2 (count @requests)))
            (is (= [21 22 23 24 25] (mapv #(get % "number") (:triage result))))
            (is (= {:kind :timeout} (get-in result [:batches 0 :error])))
            (is (= "no" (get-in result [:batches 0 :text])))
            (is (= [] (:commands result)))
            (is (str/starts-with? (first (:warnings result)) "No proposals for #1, #2,"))
            (is (str/ends-with? (first (:warnings result)) "#20: the turn ended failed (timeout)"))
            (is (not (contains? result :hint)))))
        (testing "--max-turns sets each turn's limit; a batch whose turn reaches it keeps its text and the result hints"
          (let [result (run {:provider :claude :max-turns 90}
                            :turn (fn [request]
                                    (if (= 1 (first (prompt-numbers (:prompt request))))
                                      {:status :failed :text "Still reading." :cost-usd 0.5M
                                       :error {:kind :max-turns :message "Reached maximum number of turns (90)"}}
                                      {:status :completed :data (reply request) :cost-usd 0.1M})))]
            (is (= [90 90] (mapv #(get-in % [:provider-options :max-turns]) @requests)))
            (is (= :max-turns (get-in result [:batches 0 :error :kind])))
            (is (= "Still reading." (get-in result [:batches 0 :text])))
            (is (str/includes? (:hint result) ":recipes triage {:max-turns N}"))
            (is (= :invalid-input (:kind (error-data #(run {:provider :claude :max-turns 0})))))
            (is (empty? @requests) "a bad limit fails before any turn")))
        (testing "a turn that throws fails its batch, and the others still run and are reported"
          (let [result (run {:provider :claude :budget-usd 5}
                            :turn (fn [request]
                                    (if (= 21 (first (prompt-numbers (:prompt request))))
                                      (throw (ex-info "boom" {:kind :invalid-request}))
                                      {:status :completed :data (reply request) :cost-usd 0.1M})))]
            (is (= 2 (count @requests)))
            (is (= (remove #{7} (range 1 21)) (map #(get % "number") (:triage result))))
            (is (= :completed (get-in result [:batches 0 :status])))
            (is (= {:issues [21 22 23 24 25] :status :failed :provider :claude
                    :error {:class "clojure.lang.ExceptionInfo" :message "boom" :data {:kind :invalid-request}}}
                   (get-in result [:batches 1])))
            (is (= 0.1M (:cost-usd result)))
            (is (= {:limit 5M :spent 0.1M} (:budget result)))
            (is (= "No proposals for #21, #22, #23, #24, #25: the turn threw clojure.lang.ExceptionInfo: boom"
                   (first (:warnings result))))))
        (testing "a spent budget starts no further batch"
          (let [result (run {:provider :claude :budget-usd 0.25})]
            (is (= 1 (count @requests)))
            (is (= 0.25M (:max-budget-usd (:provider-options (first @requests)))))
            (is (= :budget (get-in result [:batches 1 :error :kind])))
            (is (= "No proposals for #21, #22, #23, #24, #25: the budget was spent before its turn started"
                   (first (:warnings result))))
            (is (= {:limit 0.25M :spent 0.25M} (:budget result)))))
        (testing "a repository without labels proposes none and warns"
          (let [result (run {:provider :claude} :repo-labels [])]
            (is (= [] (:labels result) (:commands result)))
            (is (every? #(= [] (get % "labels")) (:triage result)))
            (is (= [{:issue 1 :labels ["BUG" "unknown"]}] (:dropped result)))
            (is (= "The repository has no labels, so no labels are proposed and :commands is empty"
                   (first (:warnings result))))))
        (testing "no matching issues runs no turn"
          (let [result (with-redefs [config/user-file (constantly (io/file dir "missing.edn"))
                                     clajent.gh/run (gh-stub gh-calls [])
                                     clajent.core/run! (fn [& _] (throw (ex-info "no turn expected" {})))]
                         (in-dir dir #(main {:limit 50 :tier :default :provider :claude})))]
            (is (= [] (:issues result) (:triage result) (:commands result) (:batches result)))))
        (testing "bad arguments fail before gh"
          ;; run resets gh-calls, so check after each one.
          (doseq [opts [{:label "x" :unlabeled true} {:limit 0} {:limit 501}]]
            (is (= :invalid-input (:kind (error-data #(run (assoc opts :provider :claude))))) (pr-str opts))
            (is (empty? @gh-calls) (pr-str opts))))))))
