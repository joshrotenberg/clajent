(ns clajent.cli-address-review-test
  (:require [clajent.cli-support :refer [double-files in-dir issues-repo!]]
            [clajent.cli.config]
            [clajent.cli.recipes :as recipes]
            [clajent.cli.skills :as skills]
            [clajent.cli.turn]
            [clajent.core]
            [clajent.gh]
            [clajent.git]
            [clajent.internal.hermetic :as hermetic]
            [clajent.python-fixtures :as python]
            [clajent.worktree :as worktree]
            [clajent.tools-test-support :refer [with-directory write! error-data]]
            [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(def ^:private saved-review
  {:pr 42 :status :completed
   :review {"verdict" "request-changes" "summary" "Two bugs."
            "findings" [{"severity" "high" "file" "src/a.clj" "line" 10 "summary" "Off by one in the loop"}
                        {"severity" "low" "file" "src/b.clj" "summary" "Rename x"}
                        {"severity" "medium" "file" "src/c.clj" "line" 3 "summary" "Missing nil check"}
                        {"severity" "medium" "file" "docs/naming.md" "summary" "Naming is unclear"}]}})

(deftest address-review-selects-findings-and-builds-the-prompt
  (load-file (str (skills/source-root) "/recipes/address-review.clj"))
  (let [parse (ns-resolve 'cj.recipes.address-review 'parse-severities)
        select (ns-resolve 'cj.recipes.address-review 'select-findings)
        check-skip (ns-resolve 'cj.recipes.address-review 'check-skip!)
        skip-warnings (ns-resolve 'cj.recipes.address-review 'skip-warnings)
        read-review (ns-resolve 'cj.recipes.address-review 'read-review)
        prompt (ns-resolve 'cj.recipes.address-review 'prompt)
        addressed (ns-resolve 'cj.recipes.address-review 'addressed)
        not-attempted (ns-resolve 'cj.recipes.address-review 'not-attempted)
        args #(recipes/parse-args (:cj/args (skills/ns-attrs (skills/ns-form (io/file (skills/source-root) "recipes" "address-review.clj")))) %)
        findings (get-in saved-review [:review "findings"])
        files (fn [selection] (mapv #(get-in % [:finding "file"]) (:selected selection)))]
    (testing "severities"
      (is (= "high,medium" (:findings (args ["42" "--review" "r.edn"]))))
      (is (= ["high" "medium"] (parse "medium, high")))
      (is (= ["high" "medium" "low"] (parse "low,high,medium")))
      (is (= :invalid-input (:kind (error-data #(parse "high,critical")))))
      (is (= :invalid-input (:kind (error-data #(parse ",")))))
      (is (= :invalid-input (:kind (error-data #(args ["42"])))) "--review is required"))
    (testing "filtering keeps review order and numbers findings by their place in the review"
      (is (= {:selected [{:number 1 :finding (findings 0)} {:number 3 :finding (findings 2)} {:number 4 :finding (findings 3)}]
              :skipped []}
             (select findings ["high" "medium"] nil nil)))
      (is (= 4 (count (:selected (select findings ["high" "medium" "low"] nil nil))))))
    (testing "--skip matches the file, not the summary, and the result says which text matched"
      (is (= {:selected [{:number 1 :finding (findings 0)} {:number 3 :finding (findings 2)}]
              :skipped [{:number 4 :severity "medium" :file "docs/naming.md" :matched "naming"}]}
             (select findings ["high" "medium"] ["naming"] nil)))
      (is (= ["src/a.clj" "src/c.clj" "docs/naming.md"] (files (select findings ["high" "medium"] ["nil check" "Off by one"] nil))))
      (let [skip (:skip (args ["42" "--review" "r" "--skip" "src/c" "--skip" "naming"]))]
        (is (= ["src/c" "naming"] skip))
        (is (= ["src/a.clj"] (files (select findings ["high" "medium"] skip nil))))))
    (testing "--skip-finding skips by number; a finding --findings already leaves out is not listed as skipped"
      (let [numbers (:skip-finding (args ["42" "--review" "r" "--skip-finding" "1" "--skip-finding" "2"]))]
        (is (= [1 2] numbers))
        (is (= {:selected [{:number 3 :finding (findings 2)} {:number 4 :finding (findings 3)}]
                :skipped [{:number 1 :severity "high" :file "src/a.clj"}]}
               (select findings ["high" "medium"] nil numbers))))
      (is (= [{:number 1 :severity "high" :file "src/a.clj"}]
             (:skipped (select findings ["high"] ["a.clj"] [1])))
          "a finding both options skip is listed once, as named by its number")
      (is (= :invalid-input (:kind (error-data #(args ["42" "--review" "r" "--skip-finding" "two"])))))
      (is (= :invalid-input (:kind (error-data #(check-skip nil [0] 4)))))
      (is (= :invalid-input (:kind (error-data #(check-skip nil [1 5] 4)))))
      (is (nil? (check-skip ["x"] [1 4] 4))))
    (testing "high and medium findings a --skip text skipped warn, and so does a --skip text no file contains"
      (is (= ["Skipped medium finding 4 (docs/naming.md), whose file contains --skip \"naming\"."
              (str "--skip \"Off by one\" matched no finding's file; --skip does not match the summary, "
                   "so use --skip-finding N for a finding its file does not identify.")]
             (skip-warnings findings ["naming" "src/" "Off by one" "Off by one"]
                            [{:number 1 :severity "high" :file "src/a.clj"}
                             {:number 2 :severity "low" :file "src/b.clj" :matched "src/"}
                             {:number 4 :severity "medium" :file "docs/naming.md" :matched "naming"}])))
      (is (= [] (skip-warnings findings nil (:skipped (select findings ["high" "medium"] nil [1 3]))))
          "findings --skip-finding names are skipped on purpose and do not warn"))
    (testing "prompt, addressed and not-attempted refuse findings that are not select-findings' :selected entries"
      (is (= :invalid-input (:kind (error-data #(prompt {} findings {:text ""} false)))))
      (is (= :invalid-input (:kind (error-data #(addressed findings {"addressed" []})))))
      (is (= :invalid-input (:kind (error-data #(not-attempted [{:number 1}]))))))
    (with-directory
      (fn [dir]
        (let [path (write! dir "review.edn" (pr-str saved-review))]
          (testing "a saved review is read and checked against the PR"
            (is (= saved-review (read-review (str path) 42)))
            (is (= :invalid-input (:kind (error-data #(read-review (str path) 7)))))
            (is (= :invalid-input (:kind (error-data #(read-review (str dir "/missing.edn") 42)))))
            (write! dir "bad.edn" "{:pr 42 :text \"no structured output\"}")
            (is (= :invalid-input (:kind (error-data #(read-review (str dir "/bad.edn") 42))))))
          (testing "the prompt lists the selected findings by their number in the review, with file and line"
            (let [p (prompt {"title" "Fix it" "headRefName" "issue-1" "baseRefName" "main" "body" "Closes #1."}
                            (:selected (select (get-in (read-review (str path) 42) [:review "findings"]) ["high" "medium"] ["naming"] nil))
                            {:text "diff --git a/x b/x\n" :truncated? false} false)]
              (is (str/includes? p "1. [high] src/a.clj:10: Off by one in the loop\n3. [medium] src/c.clj:3: Missing nil check\n\n"))
              (is (str/includes? p "by the number shown before it below (the numbers can have gaps; do not renumber them)"))
              (is (not (str/includes? p "Rename x")))
              (is (not (str/includes? p "Naming is unclear")))
              (is (str/includes? p "Run the project's checks"))
              (is (str/includes? p "Do not commit, push"))
              (is (str/includes? p "Branch: issue-1 -> main"))
              (is (str/includes? p "Description:\nCloses #1."))
              (is (str/ends-with? p "Diff:\ndiff --git a/x b/x\n")))))))))

(deftest address-review-returns-structured-results-through-the-double
  (load-file (str (skills/source-root) "/recipes/address-review.clj"))
  (with-directory
    (fn [dir]
      (let [repo (issues-repo! dir)
            g #(apply clajent.git/git repo "-c" "user.email=t@example.invalid" "-c" "user.name=T"
                      "-c" "commit.gpgSign=false" "-c" "core.hooksPath=/dev/null" %&)
            binary (python/fixture "provider.py")
            review (str (write! dir "review.edn" (pr-str saved-review)))
            main (ns-resolve 'cj.recipes.address-review '-main)
            real clajent.core/run!
            seen (atom [])
            fixture (atom nil)
            head-oid (atom nil)
            diff-out (atom "diff --git a/a.txt b/a.txt\n")
            view {"number" 42 "title" "Fix it" "headRefName" "issue-1-fix" "baseRefName" "main" "body" "Body."}
            run (fn [opts]
                  (with-redefs [skills/config-dir (constantly (io/file dir "no-user"))
                                clajent.gh/pr-view (fn [n {:keys [fields]}]
                                                     (swap! seen conj [:view fields])
                                                     (assoc view "number" n
                                                            "headRefOid" (or @head-oid (clojure.string/trim (g "rev-parse" "HEAD")))))
                                clajent.gh/run (fn [args _] (swap! seen conj [:gh args]) {:out @diff-out})
                                clajent.core/run! (fn [request & [execution-options]]
                                                    (swap! seen conj [:request (select-keys request [:provider :output-schema :prompt :provider-options])])
                                                    (spit (str repo "/fixture.json") (json/write-str @fixture))
                                                    (real request (assoc execution-options :binary binary)))]
                    (in-dir repo #(main (merge {:pr 42 :review review :findings "high,medium" :provider :codex :no-gate true} opts)))))]
        (.setExecutable (io/file binary) true)
        (write! repo ".gitignore" double-files)
        (g "add" ".gitignore")
        (g "commit" "-q" "-m" "ignore")
        (testing "a head branch that no worktree, local branch or remote has is refused before any turn"
          (is (= :worktree-not-found (:kind (error-data #(run {})))))
          (is (not-any? #(= :request (first %)) @seen))
          (is (= "main" (str/trim (g "branch" "--show-current")))))
        (g "switch" "-q" "-c" "issue-1-fix")
        (testing "a HEAD that is not the PR's head commit is refused before any turn"
          (reset! seen [])
          (reset! head-oid "0000000000000000000000000000000000000000")
          (is (= :stale-branch (:kind (error-data #(run {})))))
          (is (some #(= :view (first %)) @seen))
          (is (some #(= "headRefOid" %) (some #(when (= :view (first %)) (second %)) @seen)))
          (is (not-any? #(= :request (first %)) @seen))
          (reset! head-oid nil))
        (testing "an empty PR diff is refused before any turn"
          (reset! seen [])
          (reset! diff-out "  \n")
          (is (= :empty-diff (:kind (error-data #(run {})))))
          (is (not-any? #(= :request (first %)) @seen))
          (reset! diff-out "diff --git a/a.txt b/a.txt\n"))
        (testing "a dirty worktree is refused before the diff or any turn"
          (reset! seen [])
          (write! repo "dirty.txt" "x")
          (is (= :dirty-worktree (:kind (error-data #(run {})))))
          (is (= [:view] (mapv first @seen)))
          (io/delete-file (io/file repo "dirty.txt")))
        (testing "a blank --skip is refused rather than skipping every finding"
          (is (= :invalid-input (:kind (error-data #(run {:skip [""]})))))
          (is (= :invalid-input (:kind (error-data #(run {:skip ["naming" " "]}))))))
        (testing "a --skip-finding number the review does not have is refused before any turn"
          (reset! seen [])
          (is (= {:kind :invalid-input :argument :skip-finding :value [2 5] :total 4}
                 (error-data #(run {:skip-finding [2 5]}))))
          (is (empty? @seen)))
        (testing "nothing selected runs no turn, and says what was skipped"
          (reset! seen [])
          (let [result (run {:findings "low" :skip-finding [2]})]
            (is (= {:pr 42 :status :nothing-to-do
                    :findings {:selected 0 :total 4 :severities ["low"]
                               :skipped [{:number 2 :severity "low" :file "src/b.clj"}]}
                    :addressed []}
                   result))
            (is (empty? @seen)))
          (let [result (run {:findings "high" :skip-finding [1]})]
            (is (= [{:number 1 :severity "high" :file "src/a.clj"}] (get-in result [:findings :skipped])))
            (is (not (contains? result :warnings)) "a finding named by number is skipped on purpose"))
          (let [result (run {:findings "high" :skip ["src/a" "Off by one"]})]
            (is (= [{:number 1 :severity "high" :file "src/a.clj" :matched "src/a"}] (get-in result [:findings :skipped])))
            (is (= ["Skipped high finding 1 (src/a.clj), whose file contains --skip \"src/a\"."
                    (str "--skip \"Off by one\" matched no finding's file; --skip does not match the summary, "
                         "so use --skip-finding N for a finding its file does not identify.")]
                   (:warnings result)))
            (is (empty? @seen))))
        (testing "the structured output maps back to the selected findings by their number in the review"
          (reset! seen [])
          (reset! fixture {"write_file" "a.txt"
                           "data" {"summary" "Fixed one; checks pass."
                                   "addressed" [{"finding" 3 "status" "declined" "note" "Already checked by the caller."}
                                                {"finding" 1 "status" "fixed" "note" "Loop bound corrected."}
                                                {"finding" 2 "status" "fixed" "note" "Not a selected finding."}
                                                {"finding" 9 "status" "fixed" "note" "Not a finding."}]}})
          (let [result (run {:skip ["naming"]})]
            (is (= :completed (:status result)))
            (is (= [:codex] (keep #(when (= :request (first %)) (:provider (second %))) @seen)))
            (is (= @(ns-resolve 'cj.recipes.address-review 'schema)
                   (some #(when (= :request (first %)) (:output-schema (second %))) @seen)))
            (is (str/includes? (some #(when (= :request (first %)) (:prompt (second %))) @seen)
                               "1. [high] src/a.clj:10: Off by one in the loop\n3. [medium] src/c.clj:3: Missing nil check\n\n"))
            (is (some #(= [:gh ["pr" "diff" "42"]] %) @seen))
            (is (= {:selected 2 :total 4 :severities ["high" "medium"]
                    :skipped [{:number 4 :severity "medium" :file "docs/naming.md" :matched "naming"}]}
                   (:findings result)))
            (is (= [{:number 1 :finding (get-in saved-review [:review "findings" 0]) :status :fixed :note "Loop bound corrected."}
                    {:number 3 :finding (get-in saved-review [:review "findings" 2]) :status :declined :note "Already checked by the caller."}]
                   (:addressed result)))
            (is (= "issue-1-fix" (:branch result)))
            (is (= #{"a.txt"} (set (map :path (:diff-stat result)))))
            (is (not (contains? result :data)))
            (is (= ["Skipped medium finding 4 (docs/naming.md), whose file contains --skip \"naming\"."
                    (str "The turn reported on finding numbers 2, 9, which no selected finding has (selected: 1, 3). "
                         "Those reports are left out of :addressed; if the turn renumbered the findings, "
                         "its other notes may be paired with the wrong findings.")]
                   (:warnings result)))))
        (testing "findings the turn does not report are unclear"
          (g "checkout" "--" "a.txt")
          (reset! fixture {"data" {"summary" "Ran out of time."
                                   "addressed" [{"finding" 1 "status" "maybe" "note" "?"}]}})
          (is (= [:unclear :unclear :unclear] (mapv :status (:addressed (run {}))))))
        (testing "no structured output warns, alongside skip and fallback warnings, and --repo reaches gh pr diff"
          (reset! seen [])
          ;; A Claude turn without structured_output fails; a null one completes with nil :data.
          (reset! fixture {"text" "Done." "data" nil})
          (let [result (with-redefs [clajent.cli.config/fallback (constantly {:warning "Fallback tier unusable."})]
                         (run {:provider :claude :repo "o/r" :skip-finding [3] :skip ["naming"]}))]
            (is (= :completed (:status result)))
            (is (= [[1 :unclear]] (mapv (juxt :number :status) (:addressed result))))
            (is (= ["Skipped medium finding 4 (docs/naming.md), whose file contains --skip \"naming\"."
                    "The turn returned no structured output; every finding is :unclear."
                    "Fallback tier unusable."]
                   (:warnings result)))
            (is (some #(= [:gh ["pr" "diff" "42" "--repo" "o/r"]] %) @seen))))
        (testing "--budget-usd caps the Claude turn and the result reports its cost"
          (reset! seen [])
          (reset! fixture {"data" {"summary" "Nothing to change." "addressed" []} "cost" 0.4})
          (let [result (run {:provider :claude :budget-usd 1.0})]
            (is (= [1M] (keep #(when (= :request (first %)) (get-in (second %) [:provider-options :max-budget-usd])) @seen)))
            (is (= {:limit 1M :spent 0.4M} (:budget result)))
            (is (= 0.4M (:cost-usd result)))
            (is (decimal? (:cost-usd result)))))
        (testing "a Codex turn under a budget warns"
          (reset! fixture {"data" {"summary" "Nothing to change." "addressed" []}})
          (let [result (run {:budget-usd 1.0})]
            (is (= {:limit 1M :spent 0M} (:budget result)))
            (is (some #(clojure.string/includes? % "Codex reports no cost") (:warnings result)))))
        (testing "a turn stopped at a usage limit is :interrupted and attempted no finding"
          ;; Codex records the limit's typed cause in the session rollout, under this home.
          (let [codex-home (str dir "/codex-home")]
            (doseq [[provider error] [[:codex {:kind :usage-limit}]
                                      [:claude {:kind :usage-limit :resets-at "2026-10-29T20:00:00Z"}]]]
              (g "checkout" "--" "a.txt")
              (reset! fixture {"mode" "usage-limit" "resets_at" 1793304000 "write_file" "a.txt" "codex_home" codex-home})
              (let [result (with-redefs [hermetic/codex-source-home (constantly codex-home)]
                             (run {:provider provider}))]
                (is (= :interrupted (:status result)) provider)
                (is (= error (select-keys (:error result) [:kind :resets-at])) provider)
                (is (= [:not-attempted :not-attempted :not-attempted] (mapv :status (:addressed result))))
                (is (= [1 3 4] (mapv :number (:addressed result))))
                (is (= (get-in saved-review [:review "findings" 0]) (get-in result [:addressed 0 :finding])))
                (is (some #(str/includes? % "partial, unchecked edits") (:warnings result)))
                (is (not-any? #(str/includes? % ":unclear") (:warnings result)))
                (is (= #{"a.txt"} (set (map :path (:diff-stat result)))) "the partial edit is left in place")))))))))

(deftest address-review-waits-only-for-a-freshly-confirmed-push
  (load-file (str (skills/source-root) "/recipes/address-review.clj"))
  (with-directory
    (fn [dir]
      (let [repo (issues-repo! dir)
            g #(apply clajent.git/git repo %&)
            remote (str (io/file dir "remote.git"))
            review (str (write! dir "review.edn" (pr-str saved-review)))
            main (ns-resolve 'cj.recipes.address-review '-main)
            sleep-var (ns-resolve 'cj.recipes.address-review 'sleep!)
            events (atom [])
            fetches (atom [])
            fetch-url (atom "git@github.com:o/r.git")
            real-git clajent.git/git
            views (atom [])
            run (fn [responses]
                  (reset! events [])
                  (reset! fetches [])
                  (reset! views responses)
                  (with-redefs-fn
                    {#'clajent.git/git
                     (fn [cwd & args]
                       (if (= ["remote" "get-url" "upstream"] (vec args))
                         @fetch-url
                         (do (when (= "fetch" (first args))
                               (swap! fetches conj args))
                             (apply real-git cwd args))))
                     sleep-var #(swap! events conj [:sleep %])
                     #'skills/config-dir (constantly (io/file dir "no-user"))
                     #'clajent.cli.turn/check-provider! (constantly nil)
                     #'clajent.cli.config/fallback (constantly nil)
                     #'clajent.gh/pr-view
                     (fn [pr opts]
                       (swap! events conj [:view pr opts])
                       (let [view (first @views)]
                         (swap! views #(if (next %) (next %) %))
                         view))
                     #'clajent.gh/run
                     (fn [args opts]
                       (swap! events conj [:diff args opts])
                       {:out "diff --git a/a.txt b/a.txt\n"})
                     #'clajent.cli.turn/run-turn!
                     (fn [_ request _]
                       (swap! events conj [:turn (:prompt request)])
                       {:status :completed :data {"addressed" []}})}
                    #(in-dir repo (fn [] (main {:pr 42 :review review :findings "high"
                                               :provider :codex :repo "o/r" :no-gate true})))))]
        (g "switch" "-q" "-c" "issue-1-fix")
        (g "-c" "user.email=t@example.invalid" "-c" "user.name=T"
           "-c" "commit.gpgSign=false" "-c" "core.hooksPath=/dev/null"
           "commit" "--allow-empty" "-m" "second")
        (let [sha (clajent.git/resolve-commit repo "HEAD")
              view {"title" "Old title" "headRefName" "issue-1-fix" "headRefOid" "old"
                    "url" "https://github.com/o/r/pull/42"
                    "headRepository" {"nameWithOwner" "o/r"}}
              current (assoc view "headRefOid" sha "title" "Fresh title")]
          (testing "missing upstream rejects immediately"
            (is (= :stale-branch (:kind (error-data #(run [view])))))
            (is (= [:view] (mapv first @events))))
          (g "init" "--bare" remote)
          (g "remote" "add" "upstream" remote)
          (g "push" "-u" "upstream" "HEAD")
          (testing "a matching PR needs no fetch, even with an unavailable remote"
            (g "remote" "set-url" "upstream" (str remote "-missing"))
            (is (= :completed (:status (run [current]))))
            (is (= [:view :diff :turn] (mapv first @events)))
            (testing "fetch failure propagates without polling"
              (is (some? (error-data #(run [view]))))
              (is (= [:view] (mapv first @events))))
            (testing "a head branch with no worktree is fetched to make one; a failed fetch stops before any turn"
              (is (= :command-failed (:kind (error-data #(run [(assoc view "headRefName" "other")])))))
              (is (= [:view] (mapv first @events)))
              (is (= [["fetch" "--no-tags" "--" "upstream" "+refs/heads/other:refs/remotes/upstream/other"]] @fetches))
              (is (= "issue-1-fix" (str/trim (g "branch" "--show-current"))))
              (is (not (.exists (io/file dir "repo.worktrees" "other")))))
            (g "remote" "set-url" "upstream" remote))
          (testing "unrelated --repo, unknown identity and a different host reject before fetching"
            (doseq [unrelated [(assoc view "headRepository" {"nameWithOwner" "other/repo"})
                               (dissoc view "headRepository")
                               (assoc view "url" "https://elsewhere.example/o/r/pull/42")]]
              (is (= :stale-branch (:kind (error-data #(run [unrelated current])))))
              (is (= [:view] (mapv first @events)))
              (is (empty? @fetches))))
          (testing "local paths and unrecognized SSH hosts are not repository proof"
            (doseq [url [remote "git@github-alias:o/r.git"]]
              (reset! fetch-url url)
              (is (= :stale-branch (:kind (error-data #(run [view current])))))
              (is (empty? @fetches))
              (is (= [:view] (mapv first @events))))
            (reset! fetch-url "git@github.com:o/r.git"))
          (testing "a fork with a different push remote cannot use the base upstream as proof"
            (g "remote" "add" "fork" remote)
            (g "config" "branch.issue-1-fix.pushRemote" "fork")
            (let [fork-view (assoc view "headRepository" {"nameWithOwner" "fork/r"})
                  fork-current (assoc fork-view "headRefOid" sha)]
              (g "remote" "set-url" "upstream" (str remote "-missing"))
              (is (= :stale-branch (:kind (error-data #(run [fork-view fork-current])))))
              (is (empty? @fetches))
              (is (= [:view] (mapv first @events)))
              (g "remote" "set-url" "upstream" remote)
              (reset! fetch-url "ssh://git@github.com/fork/r.git")
              (is (= :completed (:status (run [fork-view fork-current]))))
              (is (= 1 (count @fetches)))
              (reset! fetch-url "https://github.com/o/r.git")))
          (testing "the second PR read catches up and supplies the prompt"
            ;; The cached ref differs, but a fresh fetch repairs it.
            (g "update-ref" "refs/remotes/upstream/issue-1-fix" (clajent.git/resolve-commit repo "HEAD~1"))
            (is (= :completed (:status (run [view current]))))
            (is (= [:view :sleep :view :diff :turn] (mapv first @events)))
            (is (= [:sleep 1000] (second @events)))
            (is (= (first @events) (nth @events 2)) "PR number and every gh option survive retry")
            (is (= {:cwd repo :repo "o/r" :fields (conj clajent.gh/pr-view-fields "headRefOid" "headRepository")}
                   (nth (first @events) 2)))
            (is (str/includes? (second (last @events)) "Title: Fresh title")))
          (testing "exhaustion reports the latest SHA without a diff or turn"
            (is (= {:kind :stale-branch :branch "issue-1-fix" :sha sha :head-sha "latest"}
                   (error-data #(run [view (assoc view "headRefOid" "latest")]))))
            (is (= (vec (concat [:view] (mapcat identity (repeat 10 [:sleep :view]))))
                   (mapv first @events))))
          (testing "refreshed views must still name the checked-out branch"
            (is (= :wrong-branch (:kind (error-data #(run [view (assoc current "headRefName" "other")])))))
            (is (= [:view :sleep :view] (mapv first @events))))
          (testing "a stale cached match cannot hide a different remote commit"
            (clajent.git/git remote "update-ref" "refs/heads/issue-1-fix"
                             (clajent.git/resolve-commit repo "HEAD~1"))
            (is (= sha (clajent.git/resolve-commit repo "refs/remotes/upstream/issue-1-fix")))
            (is (= :stale-branch (:kind (error-data #(run [view current])))))
            (is (= [:view] (mapv first @events)))))))))

(deftest address-review-runs-in-the-worktree-of-the-pr-branch
  (load-file (str (skills/source-root) "/recipes/address-review.clj"))
  (with-directory
    (fn [dir]
      (let [repo (issues-repo! dir)
            g #(apply clajent.git/git %1 "-c" "user.email=t@example.invalid" "-c" "user.name=T"
                      "-c" "commit.gpgSign=false" "-c" "core.hooksPath=/dev/null" %&)
            review (str (write! dir "review.edn" (pr-str saved-review)))
            main (ns-resolve 'cj.recipes.address-review '-main)
            real-git clajent.git/git
            turns (atom [])
            fetches (atom [])
            diff-out (atom "diff --git a/a.txt b/a.txt\n")
            wt #(str dir "/repo.worktrees/" %)
            view-of (fn [branch sha] {"number" 42 "title" "Fix it" "headRefName" branch "headRefOid" sha
                                      "baseRefName" "main" "body" "Body." "url" "https://github.com/o/r/pull/42"
                                      "headRepository" {"nameWithOwner" "o/r"}})
            run (fn [view]
                  (with-redefs-fn
                    {#'clajent.git/git (fn [cwd & args]
                                         (cond (= ["remote" "get-url" "origin"] (vec args)) "https://github.com/o/r.git"
                                               :else (do (when (= "fetch" (first args)) (swap! fetches conj (vec args)))
                                                         (apply real-git cwd args))))
                     #'skills/config-dir (constantly (io/file dir "no-user"))
                     #'clajent.cli.turn/check-provider! (constantly nil)
                     #'clajent.cli.config/fallback (constantly nil)
                     #'clajent.gh/pr-view (fn [_ _] view)
                     #'clajent.gh/run (fn [_ _] {:out @diff-out})
                     #'clajent.cli.turn/run-turn!
                     (fn [cwd _ _]
                       (swap! turns conj {:cwd cwd :claim (:owner (worktree/find repo {:path cwd}))})
                       {:status :completed :data {"addressed" []}})}
                    #(in-dir repo (fn [] (main {:pr 42 :review review :findings "high" :provider :codex :no-gate true})))))]
        (testing "the turn runs in the worktree that has the PR's branch, claimed, and the main checkout stays put"
          (worktree/create! repo {:branch "issue-1-fix"})
          (let [sha (clajent.git/resolve-commit (wt "issue-1-fix") "HEAD")
                result (run (view-of "issue-1-fix" sha))]
            (is (= :completed (:status result)))
            (is (= (wt "issue-1-fix") (:worktree result) (:cwd (peek @turns))))
            (is (= "address-review 42" (:what (:claim (peek @turns)))))
            (is (false? (:claimed? (worktree/find repo {:path (wt "issue-1-fix")}))))
            (is (= "main" (str/trim (clajent.git/git repo "branch" "--show-current"))))
            (is (not (contains? result :created?)))
            (is (empty? @fetches))))
        (testing "a worktree a live process claimed stops the recipe before any turn"
          (reset! turns [])
          (let [parent (.get (.parent (java.lang.ProcessHandle/current)))
                started (some-> (.orElse (.startInstant (.info parent)) nil) str)]
            (clajent.git/git repo "worktree" "lock" "--reason"
                             (str "cj pid=" (.pid parent) (when started (str " started=" started)) " what=work-issue 1")
                             (wt "issue-1-fix")))
          (let [data (error-data #(run (view-of "issue-1-fix" (clajent.git/resolve-commit (wt "issue-1-fix") "HEAD"))))]
            (is (= :worktree-claimed (:kind data)))
            (is (= "work-issue 1" (get-in data [:owner :what]))))
          (is (empty? @turns))
          (clajent.git/git repo "worktree" "unlock" (wt "issue-1-fix")))
        (testing "a local branch no worktree has gets a worktree"
          (clajent.git/git repo "branch" "issue-3-fix")
          (let [result (run (view-of "issue-3-fix" (clajent.git/resolve-commit repo "refs/heads/issue-3-fix")))]
            (is (= (wt "issue-3-fix") (:worktree result)))
            (is (true? (:created? result)))
            (is (empty? @fetches))))
        (testing "a worktree made for a PR the recipe then refuses is removed again, and the local branch kept"
          (reset! turns [])
          (clajent.git/git repo "branch" "issue-4-fix")
          (is (= :stale-branch (:kind (error-data #(run (view-of "issue-4-fix" (apply str (repeat 40 "0"))))))))
          (is (empty? @turns))
          (is (not (.exists (io/file (wt "issue-4-fix")))))
          (is (nil? (worktree/find repo {:branch "issue-4-fix"})))
          (is (worktree/branch-exists? repo "issue-4-fix")))
        (testing "a branch only the head repository's remote has is fetched into a new tracking worktree"
          (let [remote (str dir "/remote.git")]
            (clajent.git/git dir "init" "-q" "--bare" remote)
            (clajent.git/git repo "remote" "add" "origin" remote)
            (g repo "switch" "-q" "-c" "issue-2-fix")
            (g repo "commit" "-q" "--allow-empty" "-m" "fix 2")
            (clajent.git/git repo "push" "-q" "origin" "issue-2-fix")
            (let [sha (clajent.git/resolve-commit repo "HEAD")]
              (clajent.git/git repo "switch" "-q" "main")
              (clajent.git/git repo "branch" "-q" "-D" "issue-2-fix")
              (clajent.git/git repo "update-ref" "-d" "refs/remotes/origin/issue-2-fix")
              (let [result (run (view-of "issue-2-fix" sha))]
                (is (= :completed (:status result)))
                (is (= (wt "issue-2-fix") (:worktree result)))
                (is (= [["fetch" "--no-tags" "--" "origin" "+refs/heads/issue-2-fix:refs/remotes/origin/issue-2-fix"]] @fetches))
                (is (= sha (clajent.git/resolve-commit (wt "issue-2-fix") "HEAD")))
                (is (= "origin/issue-2-fix"
                       (str/trim (clajent.git/git repo "rev-parse" "--abbrev-ref" "issue-2-fix@{upstream}"))))
                (is (= "main" (str/trim (clajent.git/git repo "branch" "--show-current"))))))
            (testing "and when the recipe then refuses, the worktree and the branch it made for it are removed"
              (reset! fetches [])
              (g repo "switch" "-q" "-c" "issue-5-fix")
              (g repo "commit" "-q" "--allow-empty" "-m" "fix 5")
              (clajent.git/git repo "push" "-q" "origin" "issue-5-fix")
              (let [sha (clajent.git/resolve-commit repo "HEAD")]
                (clajent.git/git repo "switch" "-q" "main")
                (clajent.git/git repo "branch" "-q" "-D" "issue-5-fix")
                (reset! diff-out "")
                (is (= :empty-diff (:kind (error-data #(run (view-of "issue-5-fix" sha))))))
                (reset! diff-out "diff --git a/a.txt b/a.txt\n")
                (is (= 1 (count @fetches)))
                (is (not (.exists (io/file (wt "issue-5-fix")))))
                (is (not (worktree/branch-exists? repo "issue-5-fix")))))))))))
