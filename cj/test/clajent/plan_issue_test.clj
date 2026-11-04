(ns clajent.plan-issue-test
  (:require [clajent.cli.config :as config]
            [clajent.cli.recipes :as recipes]
            [clajent.cli.skills :as skills]
            [clajent.core]
            [clajent.gh]
            [clajent.tools-test-support :refer [with-directory error-data]]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- load! []
  (recipes/load-recipe! (str (skills/source-root) "/recipes/plan-issue.clj")))

(defn- var-of [sym] @(ns-resolve 'cj.recipes.plan-issue sym))

(defn- args [argv]
  (recipes/parse-args (:cj/args (skills/ns-attrs (skills/ns-form (io/file (skills/source-root) "recipes" "plan-issue.clj"))))
                      argv))

(defn- in-dir [dir f]
  (let [user-dir (System/getProperty "user.dir")]
    (try (System/setProperty "user.dir" dir) (f)
         (finally (System/setProperty "user.dir" user-dir)))))

(def ^:private issue
  {"number" 17 "title" "Add a thing" "body" "Body text."
   "comments" [{"author" {"login" "b"} "createdAt" "2026-01-02T00:00:00Z" "body" "Second."}
               {"author" {"login" "a"} "createdAt" "2026-01-01T00:00:00Z" "body" "First."}]})

(def ^:private plan
  {"summary" "Add the thing."
   "files" ["src/a.clj"]
   "steps" [{"title" "Change a" "files" ["src/a.clj"] "detail" "Do it.\nCarefully."}
            {"title" "Test a" "files" ["test/a_test.clj"] "detail" "Cover it."}]
   "tests" ["a-test covers the thing"]
   "risks" []
   "open_questions" ["Which name?"]})

(deftest arguments
  (load!)
  (is (= {:issue 17} (args ["17"])))
  (is (= {:issue 17 :markdown true :repo "o/r"} (args ["17" "--markdown" "--repo" "o/r"])))
  (is (= :invalid-input (:kind (error-data #(args ["x"]))))))

(deftest prompt-has-the-issue-and-comments
  (load!)
  (let [text ((var-of 'prompt) issue)]
    (is (str/includes? text "Issue #17: Add a thing\n\nBody text."))
    (is (str/includes? text "do not modify anything"))
    (is (str/includes? text "relative to the repository root"))
    (is (< (str/index-of text "First.") (str/index-of text "Second.")) "comments oldest first")
    (is (str/includes? text "the most recent instruction wins"))
    (is (not (str/includes? ((var-of 'prompt) (assoc issue "comments" [])) "Comments (")))))

(deftest schema-asks-for-the-plan
  (load!)
  (let [schema (var-of 'schema)]
    (is (= ["summary" "files" "steps" "tests" "risks" "open_questions"] (get schema "required")))
    (is (= (set (get schema "required")) (set (keys (get schema "properties")))))
    (is (= ["title" "files" "detail"] (get-in schema ["properties" "steps" "items" "required"])))
    (is (= {"type" "array" "items" {"type" "string"}} (get-in schema ["properties" "files"])))))

(deftest normalize-plan-makes-files-complete-and-relative
  (load!)
  (let [normalize (var-of 'normalize-plan)
        result (normalize "/repo/" {"files" ["./src/a.clj" "/repo/src/b.clj"]
                                    "steps" [{"title" "t" "files" ["/repo/src/a.clj" "test/c.clj"] "detail" ""}]})]
    (is (= ["src/a.clj" "src/b.clj" "test/c.clj"] (get result "files")))
    (is (= ["src/a.clj" "test/c.clj"] (get-in result ["steps" 0 "files"])))
    (is (= "/other/x.clj" ((var-of 'relative-path) "/repo" "/other/x.clj")))
    (is (= "src/a.clj" ((var-of 'relative-path) "/repo" "././src/a.clj")) "repeated ./")
    (is (= "" ((var-of 'relative-path) "/repo" "/repo")) "the checkout itself")
    (is (nil? (normalize "/repo" nil))))
  (testing "steps without files, non-map steps, string and non-string files, blanks"
    (let [result ((var-of 'normalize-plan) "/repo"
                  {"files" "src/x.clj"
                   "steps" [{"title" "no files" "detail" ""}
                            "not a step"
                            {"title" "string" "files" "src/a.clj" "detail" ""}
                            {"title" "mixed" "files" ["/repo" "./" nil 5 " src/b.clj "] "detail" ""}]})]
      (is (= ["src/b.clj"] (get result "files")))
      (is (= ["no files" "string" "mixed"] (mapv #(get % "title") (get result "steps"))))
      (is (not (contains? (get-in result ["steps" 0]) "files")))
      (is (= ["src/b.clj"] (get-in result ["steps" 2 "files"])))))
  (testing "the canonical checkout path is removed too"
    (with-directory
      (fn [dir]
        (let [canonical (.getCanonicalPath (io/file dir))
              link (io/file (System/getProperty "java.io.tmpdir") (str "plan-issue-link-" (System/nanoTime)))]
          (java.nio.file.Files/createSymbolicLink (.toPath link) (.toPath (io/file canonical))
                                                  (make-array java.nio.file.attribute.FileAttribute 0))
          (try
            (is (= "src/a.clj" ((var-of 'relative-path) (.getPath link) (str canonical "/src/a.clj"))))
            (finally (.delete link))))))))

(deftest markdown-renders-a-pull-request-body
  (load!)
  (let [text ((var-of 'markdown) 17 plan)]
    (is (str/starts-with? text "## Summary\n\nAdd the thing.\n\n## Plan\n\n1. **Change a**\n\n   Do it.\n   Carefully.\n\n   Files: `src/a.clj`\n\n2. **Test a**"))
    (is (str/includes? text "## Files\n\n- `src/a.clj`\n"))
    (is (str/includes? text "## Tests\n\n- a-test covers the thing"))
    (is (not (str/includes? text "## Risks")) "empty sections are left out")
    (is (str/includes? text "## Open questions\n\n- Which name?"))
    (is (str/ends-with? text "Closes #17.\n")))
  (testing "steps without a title, detail or files and multi-line items"
    (let [text ((var-of 'markdown) 17 {"summary" "S."
                                      "steps" [{"title" "" "files" [] "detail" "Only detail.\nMore."}
                                               {"title" "Only title" "files" [] "detail" ""}]
                                      "risks" ["One.\nTwo."]})]
      (is (str/includes? text "## Plan\n\n1. Only detail.\n   More.\n\n2. **Only title**\n\n## Risks"))
      (is (not (str/includes? text "****")))
      (is (str/includes? text "## Risks\n\n- One.\n  Two.\n"))))
  (testing "an empty plan is only the Closes line"
    (is (= "Closes #17.\n" ((var-of 'markdown) 17 {"summary" "" "files" [] "steps" [] "tests" [] "risks" [] "open_questions" []})))))

(deftest main-runs-one-read-only-turn
  (load!)
  (with-directory
    (fn [dir]
      (let [main (var-of '-main)
            requests (atom [])
            data (atom plan)
            run (fn [opts]
                  (reset! requests [])
                  (with-redefs [config/user-file (constantly (io/file dir "missing.edn"))
                                clajent.gh/issue-view (fn [n _] (assoc issue "number" n))
                                clajent.core/run! (fn [request & _]
                                                    (swap! requests conj request)
                                                    {:status :completed :data @data :cost-usd 0.3M})]
                    (in-dir dir #(main (merge {:issue 17 :tier :default} opts)))))]
        (testing "Claude gets read-only tools, the deny-writes hook and the schema"
          (let [result (run {:provider :claude :budget-usd 1.0})
                request (first @requests)
                options (:provider-options request)]
            (is (= 1 (count @requests)))
            (is (= (.getCanonicalPath (io/file dir)) (.getCanonicalPath (io/file (:cwd request)))))
            (is (= ["Read" "Grep" "Glob"] (:tools options)))
            (is (= "dontAsk" (:permission-mode options)))
            (is (not (contains? options :allowed-tools)))
            (is (str/includes? (pr-str (:settings options)) "deny-writes"))
            (is (= (var-of 'schema) (:output-schema request)))
            (is (= 1M (:max-budget-usd options)))
            (is (= :attached (:hooks result)))
            (is (= {:count 2 :truncated? false} (:comments result)))
            (is (= ["src/a.clj" "test/a_test.clj"] (get-in result [:plan "files"])))
            (is (= {:limit 1M :spent 0.3M} (:budget result)))))
        (testing "Codex gets the read-only sandbox"
          (let [result (run {:provider :codex})
                options (:provider-options (first @requests))]
            (is (= "read-only" (:sandbox options)))
            (is (= "never" (:approval-policy options)))
            (is (= :hermetic (get-in @requests [0 :context :mode])))
            (is (not (contains? options :ignore-user-config)) "the hermetic :context seals Codex")
            (is (empty? (select-keys options [:tools :permission-mode :max-turns :max-budget-usd])))
            (is (= :unsupported (:hooks result)))
            (is (not (contains? result :budget)))))
        (testing "--markdown prints the body and returns nil"
          (let [out (with-out-str (is (nil? (run {:provider :claude :markdown true}))))]
            (is (str/starts-with? out "## Summary"))))
        (testing "--markdown without a plan returns the result"
          (reset! data nil)
          (with-redefs [clajent.core/run! (fn [& _] {:status :failed :text "no"})]
            (let [result (with-redefs [config/user-file (constantly (io/file dir "missing.edn"))
                                       clajent.gh/issue-view (fn [n _] (assoc issue "number" n))]
                           (in-dir dir #(main {:issue 17 :tier :default :provider :claude :markdown true})))]
              (is (= :failed (:status result)))
              (is (= "no" (:text result))))))
        (testing "--markdown with a plan from a failed turn returns the result"
          (with-redefs [clajent.core/run! (fn [& _] {:status :failed :data plan :error {:kind :provider-failed}})]
            (let [out (with-out-str
                        (let [result (with-redefs [config/user-file (constantly (io/file dir "missing.edn"))
                                                   clajent.gh/issue-view (fn [n _] (assoc issue "number" n))]
                                       (in-dir dir #(main {:issue 17 :tier :default :provider :claude :markdown true})))]
                          (is (= :failed (:status result)))
                          (is (= {:kind :provider-failed} (:error result)))
                          (is (= ["src/a.clj" "test/a_test.clj"] (get-in result [:plan "files"])))))]
              (is (= "" out)))))))))

(deftest a-callers-disabled-features-stay-disabled
  (load!)
  (with-directory
    (fn [dir]
      (let [requests (atom [])]
        (with-redefs [config/user-file (constantly (io/file dir "missing.edn"))
                      clajent.core/run! (fn [request & _] (swap! requests conj request) {:status :completed :data {}})]
          ((var-of 'read-only-turn!) dir "Plan." nil {:fragment {:provider :codex
                                                                 :provider-options {:disabled-features ["memories"]}}}))
        (is (= ["memories" "apps" "multi_agent"] (get-in (first @requests) [:provider-options :disabled-features]))
            "the planning turn plan-issues and prepare-issue share keeps the fragment's features")))))

(deftest main-sets-the-turn-limit
  (load!)
  (with-directory
    (fn [dir]
      (let [main (var-of '-main)
            requests (atom [])
            run (fn [opts outcome]
                  (reset! requests [])
                  (with-redefs [skills/config-dir (constantly (io/file dir "no-user"))
                                config/user-file (constantly (io/file dir "missing.edn"))
                                clajent.gh/issue-view (fn [n _] (assoc issue "number" n))
                                clajent.core/run! (fn [request & _] (swap! requests conj request) outcome)]
                    (in-dir dir #(main (merge {:issue 17 :tier :default :provider :claude} opts)))))
            completed {:status :completed :data plan :cost-usd 0.3M}
            turns #(get-in (first @requests) [:provider-options :max-turns])]
        (testing "60 turns, else --max-turns"
          (run {} completed)
          (is (= 60 (turns)))
          (run {:max-turns 100} completed)
          (is (= 100 (turns)))
          (is (= :invalid-input (:kind (error-data #(run {:max-turns 2} completed)))))
          (is (empty? @requests)))
        (testing "a turn that reaches the limit keeps its last text and the result hints"
          (let [result (run {} {:status :failed :text "Still reading." :cost-usd 1M
                                :error {:kind :max-turns :message "Reached maximum number of turns (60)"}})]
            (is (= :failed (:status result)))
            (is (= "Still reading." (:text result)))
            (is (str/includes? (:hint result) ":recipes plan-issue {:max-turns N}"))))
        (testing "a completed plan has no hint"
          (is (not (contains? (run {} completed) :hint))))))))
