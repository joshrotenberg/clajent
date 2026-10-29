(ns clajent.cli-project-test
  (:require [clajent.cli.recipes :as recipes]
            [clajent.cli.skills :as skills]
            [clajent.cli.src :as src]
            [clajent.git]
            [clajent.tools-test-support :refer [with-directory write!]]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(deftest project-layer-recipes
  (let [root (skills/source-root)]
    (src/add-to-classpath! [[:project (io/file root ".cj" "src")]])
    (load-file (str root "/.cj/recipes/live.clj"))
    (let [groups ((ns-resolve 'cj.project.live 'groups) (slurp (io/file root "docs" "LIVE-TESTS.md")))
          by-name (into {} (map (juxt :group identity)) groups)]
      (is (= {:group "common" :task "test:live:common" :alias ":live-common"
              :provider "Both, or one named" :turns "1 per provider"}
             (by-name "common")))
      (is (= "test:live" (:task (by-name "smoke"))))
      (is (every? #(str/starts-with? (:task %) "test:live") groups)))
    (is (= {:skip-jvm true}
           (recipes/parse-args (:cj/args (skills/ns-attrs (skills/ns-form (io/file root ".cj" "recipes" "check.clj"))))
                               ["--skip-jvm"])))
    (is (= {:require-pod true}
           (recipes/parse-args (:cj/args (skills/ns-attrs (skills/ns-form (io/file root ".cj" "recipes" "check.clj"))))
                               ["--require-pod"])))))

(deftest check-recipe-finds-pod-sqlite
  (let [root (skills/source-root)]
    (src/add-to-classpath! [[:project (io/file root ".cj" "src")]])
    (load-file (str root "/.cj/recipes/check.clj"))
    (let [pod-sqlite (ns-resolve 'cj.project.check 'pod-sqlite)]
      (with-directory
        (fn [dir]
          (let [bin (str dir "/bin")
                on-path (write! dir "bin/pod-sqlite" "#!/bin/sh\n")
                named (write! dir "other/my-pod" "#!/bin/sh\n")
                plain (write! dir "other/not-executable" "")]
            (doseq [f [on-path named]] (.setExecutable (io/file f) true))
            (testing "CLAJENT_POD_SQLITE first, then pod-sqlite on PATH"
              (is (= {:pod named} (pod-sqlite named bin false)))
              (is (= {:pod named} (pod-sqlite (str " " named "\n") bin false)))
              (is (= {:pod on-path} (pod-sqlite "pod-sqlite" bin false)))
              (is (= {:pod on-path} (pod-sqlite nil bin false)))
              (is (= {:pod on-path} (pod-sqlite " " bin true))))
            (testing "no pod: skipped, or a failure with require?"
              (is (false? (:fail? (pod-sqlite nil "" false))))
              (is (true? (:fail? (pod-sqlite " " "" true))))
              (is (str/includes? (:reason (pod-sqlite nil "" true)) "not on PATH")))
            (testing "a CLAJENT_POD_SQLITE that names no executable fails without require?"
              (doseq [env [plain "other/my-pod" (str dir "/missing")]]
                (let [r (pod-sqlite env bin false)]
                  (is (true? (:fail? r)) env)
                  (is (str/includes? (:reason r) (pr-str env)) env))))))))
    (let [steps (ns-resolve 'cj.project.check 'steps)
          report (ns-resolve 'cj.project.check 'report)
          run (fn [lookup step] (when-let [f (get (steps "/repo" lookup false) step)] (f)))]
      (testing "the :recall-index-pod step is present only to fail, after the suites"
        (is (nil? (run {:pod "/bin/pod-sqlite"} :recall-index-pod)))
        (is (nil? (run {:fail? false :reason "none"} :recall-index-pod)))
        (is (= {:ok? false :reason "none"} (run {:fail? true :reason "none"} :recall-index-pod)))
        (is (= [:bb-test :jvm-test :recall-index-pod :links]
               (take 4 (keys (steps "/repo" {:fail? true :reason "none"} false))))))
      (testing "the report names the pod, skips the pod tests, or fails"
        (is (= {:ok? true :root "/repo" :pod "/bin/pod-sqlite" :steps {:bb-test {:ok? true}} :failed []}
               (report "/repo" {:pod "/bin/pod-sqlite"} {:bb-test {:ok? true}} false)))
        (is (= {:ok? true :root "/repo" :pod nil :steps {:bb-test {:ok? true}} :failed []
                :skipped [:jvm-test :recall-index-pod]}
               (report "/repo" {:fail? false :reason "none"} {:bb-test {:ok? true}} true)))
        (let [failing {:bb-test {:ok? true} :recall-index-pod (run {:fail? true :reason "none"} :recall-index-pod)}]
          (is (= {:ok? false :root "/repo" :pod nil :steps failing :failed [:recall-index-pod]}
                 (report "/repo" {:fail? true :reason "none"} failing false))))))))

(deftest project-checks-against-a-fixture-repository
  (src/add-to-classpath! [[:project (io/file (skills/source-root) ".cj" "src")]])
  (require 'project.checks)
  (let [stale (ns-resolve 'project.checks 'stale-references)
        links (ns-resolve 'project.checks 'broken-links)
        command (ns-resolve 'project.checks 'command)]
    (with-directory
      (fn [dir]
        (command dir ["git" "init" "-q"])
        ;; Split so this file does not match the retired-name check itself.
        (write! dir "a.md" (str "Uses guid" "ance/old and clajent.sk" "ills here.\n"
                                "Not myguid" "ance/ or clajent.sk" "illsx.\n"))
        (write! dir "docs/café notes.md" "x")
        (write! dir "b.md" (str "[ok](a.md) [encoded](docs/caf%C3%A9%20notes.md) [web](https://x.y) [anchor](#top)\n"
                                "[missing](nope.md)\n"
                                "`[in code](nope1.md)` ``[double](nope2.md)``\n"
                                "~~~\n[fenced](nope3.md)\n~~~\n"
                                "```\n[fenced](nope4.md)\n```\n"))
        (command dir ["git" "add" "-A"])
        (testing "retired-name patterns match on this platform's git grep"
          (let [r (stale dir)]
            (is (false? (:ok? r)))
            (is (= 1 (count (:matches r))))
            (is (str/starts-with? (first (:matches r)) "a.md:1:"))))
        (testing "links: encoded paths resolve; code, fences, URLs and anchors are skipped"
          (is (= {:ok? false :checked 3 :broken [{:file "b.md" :link "nope.md"}]} (links dir))))
        (testing "command reports truncation"
          (is (false? (:truncated? (command dir ["git" "status"])))))
        (testing "command names failing tests from the whole output, not just the tail"
          (let [script (write! dir "suite.sh" (str "#!/bin/sh\n"
                                                    "echo 'FAIL in (a-test) (a_test.clj:3)'\n"
                                                    "echo 'ERROR in (b-test) (b_test.clj:9)' >&2\n"
                                                    "echo 'not FAIL in (x)'\n"
                                                    "exit 1\n"))]
            (.setExecutable (io/file script) true)
            (is (= ["FAIL in (a-test) (a_test.clj:3)" "ERROR in (b-test) (b_test.clj:9)"]
                   (:failures (command dir [script] {:tail 10}))))
            (is (not (contains? (command dir ["git" "status"]) :failures)))))
        (testing "plugin validate passes, fails, or is skipped without claude"
          (let [validate (ns-resolve 'project.checks 'plugin-validate)
                fake (fn [file-name exit]
                       (let [f (write! dir file-name (str "#!/bin/sh\necho \"$*\"\nexit " exit "\n"))]
                         (.setExecutable (io/file f) true)
                         f))
                passed (validate dir (fake "claude-ok" 0))
                failed (validate dir (fake "claude-bad" 1))]
            (is (true? (:ok? passed)))
            (is (= "plugin validate plugin/cj --strict\n" (:out passed)))
            (is (false? (:ok? failed)))
            (is (= 1 (:exit failed)))
            (is (= {:ok? true :skipped? true :reason "claude is not on PATH"} (validate dir nil)))))))))

(deftest project-writing-checks-against-a-fixture-repository
  (src/add-to-classpath! [[:project (io/file (skills/source-root) ".cj" "src")]])
  (require 'project.checks)
  (let [em-dashes (ns-resolve 'project.checks 'em-dashes)
        commit-messages (ns-resolve 'project.checks 'commit-messages)
        dash (str (char 0x2014))]
    (with-directory
      (fn [dir]
        (let [g #(apply clajent.git/git dir "-c" "user.email=t@example.invalid" "-c" "user.name=T"
                        "-c" "commit.gpgSign=false" "-c" "core.hooksPath=/dev/null" %&)
              commit! (fn [file message] (write! dir file message) (g "add" file) (g "commit" "-q" "-m" message))]
          (g "init" "-q" "--initial-branch=main")
          (write! dir "a.md" (str "fine\nnot " dash " fine\n"))
          (write! dir "src/x.clj" (str ";; " dash "\n"))
          (write! dir "c.edn" "{}\n")
          (write! dir "d.json" (str "{\"a\": \"" dash "\"}\n"))
          (write! dir "e.txt" (str dash "\n"))
          (write! dir "untracked.md" (str dash "\n"))
          (g "add" "a.md" "src/x.clj" "c.edn" "d.json" "e.txt")
          (g "commit" "-q" "-m" "chore: init")
          (testing "em dashes in tracked Markdown, Clojure, EDN and JSON, by file and line"
            (let [r (em-dashes dir)]
              (is (false? (:ok? r)))
              (is (= 4 (:checked r)))
              (is (= #{{:file "a.md" :line 2} {:file "src/x.clj" :line 1} {:file "d.json" :line 1}}
                     (set (:matches r))))))
          (testing "a missing base is skipped"
            (is (true? (:skipped? (commit-messages dir "origin/main")))))
          (g "branch" "base")
          (testing "no commits after base"
            (is (= {:ok? true :base "base" :checked 0 :problems []} (commit-messages dir "base"))))
          (commit! "f1" "feat(cli): add a thing")
          (commit! "f2" "fix!: break a thing")
          (testing "conventional subjects pass"
            (is (= {:ok? true :base "base" :checked 2 :problems []} (commit-messages dir "base"))))
          (commit! "f3" "Add a thing")
          (commit! "f4" "docs: explain\n\nBody.\n\nCo-Authored-By: Someone <a@b.c>")
          (commit! "f5" "test: cover\n\nGenerated with a tool")
          (let [sha #(str/trim (g "rev-parse" %))
                r (commit-messages dir "base")]
            (testing "bad subjects and attribution lines name the commit"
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
            (let [r (commit-messages dir "base2")]
              (is (= 3 (:checked r)))
              (is (= [:attribution] (mapv :problem (:problems r))))
              (is (str/starts-with? (:subject (first (:problems r))) "chore: release")))))))))
