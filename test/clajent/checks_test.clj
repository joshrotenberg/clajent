(ns clajent.checks-test
  (:require [clajent.checks :as checks]
            [clajent.git]
            [clajent.tools-test-support :refer [error-data with-directory write!]]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- git-in
  "Run git in dir with a fixed identity and no signing or hooks."
  [dir]
  #(apply clajent.git/git dir "-c" "user.email=t@example.invalid" "-c" "user.name=T"
          "-c" "commit.gpgSign=false" "-c" "core.hooksPath=/dev/null" %&))

(defn- script! [dir file-name text]
  (let [f (write! dir file-name (str "#!/bin/sh\n" text))]
    (.setExecutable (io/file f) true)
    f))

(def clojure-test-output
  (str "Testing clajent.a-test\n\n"
       "FAIL in (adds) (a_test.clj:7)\n"
       "expected: 3\n  actual: 4\n\n"
       "ERROR in (parses) (a_test.clj:12)\n"
       "expected: (= 1 (parse \"1\"))\n"
       "  not FAIL in (quoted)\n\n"
       "Ran 2 tests containing 2 assertions.\n"
       "1 failures, 1 errors.\n"))

(def cargo-output
  (str "running 3 tests\n"
       "test tests::passes ... ok\n"
       "test tests::fails ... FAILED\n"
       "test src/lib.rs - add (line 5) ... FAILED\n"
       "test tests::ignored ... ignored\n\n"
       "failures:\n\n"
       "---- tests::fails stdout ----\n\n"
       "thread 'tests::fails' panicked at src/lib.rs:12:9:\n"
       "assertion `left == right` failed\n"
       "  left: 1\n right: 2\n\n"
       "failures:\n    tests::fails\n\n"
       "test result: FAILED. 1 passed; 1 failed; 1 ignored; 0 measured; 0 filtered out; finished in 0.00s\n\n"
       "error: test failed, to rerun pass `--lib`\n"
       "warning: unused variable: `x`\n"
       " --> src/lib.rs:2:9\n"
       "  = note: `#[warn(unused_variables)]` on by default\n"
       "error[E0308]: mismatched types\n"
       "Diff in /repo/src/lib.rs:1:\n"))

(deftest failure-patterns-against-sample-output
  (testing "clojure.test: the FAIL and ERROR lines only"
    (is (= ["FAIL in (adds) (a_test.clj:7)" "ERROR in (parses) (a_test.clj:12)"]
           (re-seq checks/clojure-test-failures clojure-test-output))))
  (testing "cargo: failing tests and doc tests, panics, errors and rustfmt diffs, not warnings"
    (is (= ["test tests::fails ... FAILED"
            "test src/lib.rs - add (line 5) ... FAILED"
            "thread 'tests::fails' panicked at src/lib.rs:12:9:"
            "error: test failed, to rerun pass `--lib`"
            "error[E0308]: mismatched types"
            "Diff in /repo/src/lib.rs:1:"]
           (re-seq checks/cargo-failures cargo-output)))
    (is (nil? (re-seq checks/cargo-failures "test tests::passes ... ok\ntest result: ok. 1 passed\n")))))

(deftest command-keeps-the-tail-and-names-failures
  (with-directory
    (fn [dir]
      (let [suite (script! dir "suite.sh" (str "echo 'FAIL in (a-test) (a_test.clj:3)'\n"
                                               "echo 'FAIL in (a-test) (a_test.clj:3)'\n"
                                               "echo 'ERROR in (b-test) (b_test.clj:9)' >&2\n"
                                               "echo 'not FAIL in (x)'\n"
                                               "echo 'the last line'\n"
                                               "exit 1\n"))
            r (checks/command dir [suite] {:tail 10 :failures checks/clojure-test-failures})]
        (testing "a nonzero exit is a failed result with its exit code"
          (is (false? (:ok? r)))
          (is (= 1 (:exit r)))
          (is (= [suite] (:argv r)))
          (is (false? (:truncated? r))))
        (testing ":out and :err keep the tail"
          (is (= "last line\n" (:out r)))
          (is (= "st.clj:9)\n" (:err r))))
        (testing ":failures holds distinct matches from both whole streams"
          (is (= ["FAIL in (a-test) (a_test.clj:3)" "ERROR in (b-test) (b_test.clj:9)"] (:failures r))))
        (testing "no :failures without the option or without a match"
          (is (not (contains? (checks/command dir [suite]) :failures)))
          (is (not (contains? (checks/command dir [suite] {:failures checks/cargo-failures}) :failures))))
        (testing "a pattern with groups yields the whole match"
          (is (= ["FAIL in (a-test)"] (:failures (checks/command dir [suite] {:failures #"(?m)^(FAIL) in \([^)]*\)"})))))
        (testing "a passing run has no :failures, even when its output matches"
          (write! dir "cargo.txt" cargo-output)
          (let [cargo (fn [exit] (script! dir (str "cargo-" exit ".sh") (str "cat cargo.txt\nexit " exit "\n")))
                passed (checks/command dir [(cargo 0)] {:failures checks/cargo-failures})]
            (is (true? (:ok? passed)))
            (is (not (contains? passed :failures)))
            (is (= (re-seq checks/cargo-failures cargo-output)
                   (:failures (checks/command dir [(cargo 101)] {:failures checks/cargo-failures}))))))
        (testing ":env overlays the environment; exit 0 is ok"
          (let [env (script! dir "env.sh" "echo \"$CHECKS_TEST_VALUE\"\n")
                r (checks/command dir [env] {:env {"CHECKS_TEST_VALUE" "seen"}})]
            (is (true? (:ok? r)))
            (is (= 0 (:exit r)))
            (is (= "seen\n" (:out r)))))))))

(deftest repo-root-from-a-subdirectory
  (with-directory
    (fn [dir]
      (testing "outside a work tree it throws :not-a-repo"
        (is (= {:kind :not-a-repo :cwd dir} (error-data #(checks/repo-root dir)))))
      ((git-in dir) "init" "-q")
      (.mkdirs (io/file dir "a" "b"))
      (is (= (.getCanonicalPath (io/file dir))
             (.getCanonicalPath (io/file (checks/repo-root (str dir "/a/b")))))))))

(deftest broken-links-in-tracked-markdown
  (with-directory
    (fn [dir]
      (let [g (git-in dir)]
        (g "init" "-q")
        (write! dir "a.md" "# A\n")
        (write! dir "docs/café notes.md" "x")
        (write! dir "docs/c.md" "[up](../a.md) [rooted](/a.md) [gone](/nope.md)\n")
        (write! dir "b.md" (str "[ok](a.md) [encoded](docs/caf%C3%A9%20notes.md) [web](https://x.y) [anchor](#top)\n"
                                "[section](a.md#a) [titled](a.md \"A\") [angle](<a.md>)\n"
                                "[missing](nope.md)\n"
                                "`[in code](nope1.md)` ``[double](nope2.md)``\n"
                                "~~~\n[fenced](nope3.md)\n~~~\n"
                                "```\n[fenced](nope4.md)\n```\n"))
        (write! dir "deleted.md" "[x](nope5.md)\n")
        (write! dir "untracked.md" "[x](nope6.md)\n")
        (g "add" "a.md" "b.md" "docs" "deleted.md")
        (.delete (io/file dir "deleted.md"))
        (testing "encoded and rooted paths resolve; code, fences, URLs and anchors are skipped"
          (is (= {:ok? false :checked 4
                  :broken [{:file "b.md" :link "nope.md"} {:file "docs/c.md" :link "/nope.md"}]}
                 (update (checks/broken-links dir) :broken #(sort-by :file %)))))))))

(deftest em-dashes-in-tracked-files
  (with-directory
    (fn [dir]
      (let [g (git-in dir)
            dash (str (char 0x2014))]
        (g "init" "-q")
        (write! dir "a.md" (str "fine\nnot " dash " fine\n"))
        (write! dir "src/x.clj" (str ";; " dash "\n"))
        (write! dir "c.edn" "{}\n")
        (write! dir "d.json" (str "{\"a\": \"" dash "\"}\n"))
        (write! dir "e.txt" (str dash "\n"))
        (write! dir "gone.md" (str dash "\n"))
        (write! dir "untracked.md" (str dash "\n"))
        (g "add" "a.md" "src/x.clj" "c.edn" "d.json" "e.txt" "gone.md")
        (.delete (io/file dir "gone.md"))
        (testing "the default pathspecs: Markdown, Clojure, EDN and JSON, by file and line"
          (let [r (checks/em-dashes dir)]
            (is (false? (:ok? r)))
            (is (= 4 (:checked r)))
            (is (= #{{:file "a.md" :line 2} {:file "src/x.clj" :line 1} {:file "d.json" :line 1}}
                   (set (:matches r))))))
        (testing ":pathspecs chooses the files"
          (is (= {:ok? false :checked 1 :matches [{:file "e.txt" :line 1}]}
                 (checks/em-dashes dir {:pathspecs ["*.txt"]})))
          (is (= {:ok? true :checked 1 :matches []} (checks/em-dashes dir {:pathspecs ["*.edn"]}))))))))

(deftest commit-messages-in-a-range
  (with-directory
    (fn [dir]
      (let [g (git-in dir)
            commit! (fn [file message] (write! dir file message) (g "add" file) (g "commit" "-q" "-m" message))
            sha #(str/trim (g "rev-parse" %))]
        (g "init" "-q" "--initial-branch=main")
        (commit! "f0" "chore: init")
        (testing "a missing base is skipped; origin/main is the default"
          (is (= {:ok? true :skipped? true :reason "origin/main does not name a commit"}
                 (checks/commit-messages dir))))
        (g "branch" "base")
        (testing "no commits after base"
          (is (= {:ok? true :base "base" :checked 0 :problems []} (checks/commit-messages dir {:base "base"}))))
        (commit! "f1" "feat(cli): add a thing")
        (commit! "f2" "fix!: break a thing")
        (testing "conventional subjects pass"
          (is (= {:ok? true :base "base" :checked 2 :problems []} (checks/commit-messages dir {:base "base"}))))
        (commit! "f3" "Add a thing")
        (commit! "f4" "docs: explain\n\nBody.\n\nCo-Authored-By: Someone <a@b.c>")
        (commit! "f5" "test: cover\n\nGenerated with a tool")
        (testing "bad subjects and attribution lines name the commit"
          (let [r (checks/commit-messages dir {:base "base"})]
            (is (false? (:ok? r)))
            (is (= 5 (:checked r)))
            (is (= [{:commit (sha "HEAD~2") :subject "Add a thing" :problem :subject}
                    {:commit (sha "HEAD~1") :subject "docs: explain" :problem :attribution
                     :line "Co-Authored-By: Someone <a@b.c>"}
                    {:commit (sha "HEAD") :subject "test: cover" :problem :attribution
                     :line "Generated with a tool"}]
                   (:problems r)))))
        (g "branch" "-f" "base2")
        (commit! "f6" "docs: note files generated with bb\n\nThe fixtures are generated with protoc.")
        (commit! "f7" "Revert \"feat(cli): add a thing\"\n\nThis reverts commit abc.")
        (commit! "f8" (str "chore: release\n\n" (String. (Character/toChars 0x1F916)) " Generated with [Claude Code](https://example.invalid)"))
        (testing "prose saying generated with passes; git's default revert subject passes; a footer still fails"
          (let [r (checks/commit-messages dir {:base "base2"})]
            (is (= 3 (:checked r)))
            (is (= [:attribution] (mapv :problem (:problems r))))
            (is (str/starts-with? (:subject (first (:problems r))) "chore: release"))))
        (g "branch" "-f" "base3")
        (g "checkout" "-q" "-b" "side")
        (commit! "s1" "feat: side work")
        (g "checkout" "-q" "main")
        (g "merge" "-q" "--no-ff" "-m" "Merge branch 'side'" "side")
        (testing "merge commits are not checked"
          (is (= {:ok? true :base "base3" :checked 1 :problems []} (checks/commit-messages dir {:base "base3"}))))))))

(deftest run-steps-reports-in-order
  (let [ran (atom [])
        step (fn [k result] [k #(do (swap! ran conj k) result)])
        names (mapv #(keyword (str "s" %)) (range 10))
        r (checks/run-steps (-> (mapv #(step % {:ok? true}) names)
                                (assoc 2 (step :s2 {:ok? false :why "no"}))
                                (assoc 5 (step :s5 (checks/skipped "not here")))
                                (assoc 6 [:s6 #(throw (AssertionError. "Assert failed: pre"))])
                                (assoc 7 [:s7 #(throw (ex-info "boom" {:kind :command-failed :result (Object.)}))])
                                (assoc 8 (step :s8 nil))))]
    (testing "every step runs, in order, even after failures and errors"
      (is (= (remove #{:s6 :s7} names) @ran))
      (is (= names (keys (:steps r)))))
    (testing ":failed, :skipped and the results"
      (is (false? (:ok? r)))
      (is (= [:s2 :s6 :s7 :s8] (:failed r)))
      (is (= [:s5] (:skipped r)))
      (is (= {:ok? true :skipped? true :reason "not here"} (get-in r [:steps :s5])))
      (is (= {:ok? false :error "Assert failed: pre"} (get-in r [:steps :s6])))
      (is (= {:ok? false :error "boom" :kind :command-failed} (get-in r [:steps :s7])))
      (is (= [:ok? :failed :skipped :steps] (keys r))))
    (testing "a thrown step keeps the report readable as EDN"
      (is (= r (edn/read-string (pr-str r))))))
  (testing "an ordered map works, and all passing is ok"
    (is (= {:ok? true :failed [] :skipped [] :steps {:a {:ok? true} :b {:ok? true}}}
           (checks/run-steps (array-map :a (constantly {:ok? true}) :b (constantly {:ok? true})))))))

(deftest test-counts-from-runner-summaries
  (testing "clojure.test's summary, summed over every run"
    (is (= {:tests 2 :assertions 2 :fail 1 :error 1} (checks/test-counts clojure-test-output)))
    (is (= {:tests 5 :assertions 9 :fail 1 :error 1}
           (checks/test-counts (str clojure-test-output "Ran 3 tests containing 7 assertions.\n0 failures, 0 errors.\n")))))
  (testing "cargo test's result lines"
    (is (= {:passed 1 :failed 1 :ignored 1} (checks/test-counts cargo-output)))
    (is (= {:passed 4 :failed 1 :ignored 1}
           (checks/test-counts (str cargo-output "test result: ok. 3 passed; 0 failed; 0 ignored; 0 measured\n")))))
  (is (nil? (checks/test-counts "all good\n")))
  (is (nil? (checks/test-counts nil))))

(deftest command-counts-tests-from-the-whole-capture
  (with-directory
    (fn [dir]
      (let [suite (script! dir "suite.sh" (str "echo 'Ran 4 tests containing 9 assertions.'\n"
                                               "echo '0 failures, 0 errors.'\n"
                                               "echo 'a long tail that pushes the summary out of the kept tail'\n"))
            r (checks/command dir [suite] {:tail 10})]
        (is (true? (:ok? r)))
        (is (= {:tests 4 :assertions 9 :fail 0 :error 0} (:counts r)))
        (is (not (str/includes? (:out r) "Ran")) "the counts come from the whole output, not the tail")
        (is (not (contains? (checks/command dir ["true"]) :counts)) "no summary line, no :counts")))))

(deftest summary-keeps-counts-and-the-output-of-failed-steps
  (let [suite-out (str (apply str (repeat 3000 "x")) "\nRan 2 tests containing 2 assertions.\n1 failures, 1 errors.\n")
        passed {:argv ["bb" "test"] :exit 0 :ok? true :out "Testing a\nRan 9 tests...\n" :err "" :truncated? false
                :counts {:tests 9 :assertions 30 :fail 0 :error 0}}
        failed {:argv ["bb" "test"] :exit 1 :ok? false :out suite-out :err "" :truncated? false
                :counts {:tests 2 :assertions 2 :fail 1 :error 1}
                :failures ["FAIL in (adds) (a_test.clj:7)" "ERROR in (parses) (a_test.clj:12)"]}
        report {:ok? false :failed [:jvm :links :thrown] :skipped [:plugin]
                :steps (array-map :bb passed
                                  :jvm failed
                                  :links {:ok? false :checked 3 :broken [{:file "a.md" :link "b.md"}]}
                                  :em-dashes {:ok? true :checked 40 :matches []}
                                  :commits {:ok? true :base "origin/main" :checked 2 :problems []}
                                  :stale-refs {:ok? true :patterns ["x"] :matches []}
                                  :plugin (checks/skipped "claude is not on PATH")
                                  :thrown {:ok? false :error "boom" :kind :command-failed})
                :root "/repo"}
        s (checks/summary report)]
    (testing "the report's own keys are kept, and the steps stay in order"
      (is (= (dissoc report :steps) (dissoc s :steps)))
      (is (= (keys (:steps report)) (keys (:steps s)))))
    (testing "a passing step says :ok? and its counts, without output, argv or lists"
      (is (= {:ok? true :counts {:tests 9 :assertions 30 :fail 0 :error 0}} (get-in s [:steps :bb])))
      (is (= {:ok? true :checked 40} (get-in s [:steps :em-dashes])))
      (is (= {:ok? true :base "origin/main" :checked 2} (get-in s [:steps :commits])))
      (is (= {:ok? true} (get-in s [:steps :stale-refs])))
      (is (= {:ok? true :skipped? true :reason "claude is not on PATH"} (get-in s [:steps :plugin]))))
    (testing "a failing suite keeps its failures, counts and the last part of its output, :ok? first"
      (let [step (get-in s [:steps :jvm])]
        (is (= :ok? (first (keys step))))
        (is (= (dissoc failed :out :err) (dissoc step :out)))
        (is (= 2000 (count (:out step))))
        (is (str/ends-with? (:out step) "1 failures, 1 errors.\n"))
        (is (not (contains? step :err)) "blank output is dropped")))
    (testing "a failing data step keeps what failed"
      (is (= {:ok? false :checked 3 :broken [{:file "a.md" :link "b.md"}]} (get-in s [:steps :links])))
      (is (= {:ok? false :error "boom" :kind :command-failed} (get-in s [:steps :thrown]))))
    (testing ":tail sets how much output a failed step keeps"
      (is (= 10 (count (get-in (checks/summary report {:tail 10}) [:steps :jvm :out])))))
    (is (= "x" (checks/summarize-step "x")) "a step result that is not a map is left alone")))
