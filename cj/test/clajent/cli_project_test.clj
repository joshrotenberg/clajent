(ns clajent.cli-project-test
  (:require [clajent.checks :as checks]
            [clajent.cli-support :refer [in-dir]]
            [clajent.cli.recall :as recall]
            [clajent.cli.recipes :as recipes]
            [clajent.cli.skills :as skills]
            [clajent.cli.src :as src]
            [clajent.tools-test-support :refer [with-directory write!]]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- repo-root
  "This repository's root, which holds its own .cj project layer, above cj/."
  []
  (.getParentFile (skills/source-root)))

(deftest project-layer-recipes
  (let [root (repo-root)]
    (src/add-to-classpath! [[:project (io/file root ".cj" "src")]])
    (load-file (str root "/.cj/recipes/live.clj"))
    (let [groups ((ns-resolve 'cj.project.live 'groups) (slurp (io/file root "docs" "LIVE-TESTS.md")))
          by-name (into {} (map (juxt :group identity)) groups)]
      (is (= {:group "common" :task "test:live:common" :alias ":live-common"
              :provider "Both, or one named" :turns "1 per provider"}
             (by-name "common")))
      (is (= "test:live" (:task (by-name "smoke"))))
      (is (every? #(str/starts-with? (:task %) "test:live") groups)))
    (testing "a live run sets CLAJENT_LIVE_TESTS and names the failing tests"
      (with-directory
        (fn [dir]
          (let [task (write! dir "task.sh" (str "#!/bin/sh\n"
                                                "echo \"live=$CLAJENT_LIVE_TESTS\"\n"
                                                "echo 'FAIL in (a-test) (a_test.clj:3)'\n"
                                                "exit 1\n"))
                _ (.setExecutable (io/file task) true)
                r ((ns-resolve 'cj.project.live 'run-task) dir [task])]
            (is (false? (:ok? r)))
            (is (str/starts-with? (:out r) "live=1\n"))
            (is (= ["FAIL in (a-test) (a_test.clj:3)"] (:failures r)))))))
    (is (= {:skip-jvm true}
           (recipes/parse-args (:cj/args (skills/ns-attrs (skills/ns-form (io/file root ".cj" "recipes" "check.clj"))))
                               ["--skip-jvm"])))
    (is (= {:require-pod true}
           (recipes/parse-args (:cj/args (skills/ns-attrs (skills/ns-form (io/file root ".cj" "recipes" "check.clj"))))
                               ["--require-pod"])))
    (is (= {:verbose true}
           (recipes/parse-args (:cj/args (skills/ns-attrs (skills/ns-form (io/file root ".cj" "recipes" "check.clj"))))
                               ["--verbose"])))))

(deftest check-recipe-summarizes-unless-verbose
  (let [root (repo-root)]
    (src/add-to-classpath! [[:project (io/file root ".cj" "src")]])
    (load-file (str root "/.cj/recipes/check.clj"))
    (with-directory
      (fn [dir]
        (checks/command dir ["git" "init" "-q"])
        (let [suite (write! dir "suite.sh" (str "#!/bin/sh\n"
                                                "echo 'Testing a-test'\n"
                                                "echo 'Ran 3 tests containing 5 assertions.'\n"
                                                "echo '0 failures, 0 errors.'\n"))
              failing (write! dir "failing.sh" (str "#!/bin/sh\n"
                                                    "echo 'FAIL in (adds) (a_test.clj:7)'\n"
                                                    "echo 'Ran 1 tests containing 1 assertions.'\n"
                                                    "echo '1 failures, 0 errors.'\n"
                                                    "exit 1\n"))
              _ (doseq [f [suite failing]] (.setExecutable (io/file f) true))
              stub (fn [root _ _]
                     [[:bb-test #(checks/command root [suite] {:failures checks/clojure-test-failures})]
                      [:jvm-test #(checks/command root [failing] {:failures checks/clojure-test-failures})]
                      [:links #(checks/broken-links root)]])
              main (fn [opts]
                     (with-redefs-fn {(ns-resolve 'cj.project.check 'steps) stub}
                       #(in-dir dir (fn [] ((ns-resolve 'cj.project.check '-main) opts)))))
              summary (main {})
              verbose (main {:verbose true})]
          (testing "by default a passing suite reports counts, and a failing one its failures and output"
            (is (false? (:ok? summary)))
            (is (= [:jvm-test] (:failed summary)))
            (is (= {:ok? true :counts {:tests 3 :assertions 5 :fail 0 :error 0}} (get-in summary [:steps :bb-test])))
            (is (= ["FAIL in (adds) (a_test.clj:7)"] (get-in summary [:steps :jvm-test :failures])))
            (is (= {:tests 1 :assertions 1 :fail 1 :error 0} (get-in summary [:steps :jvm-test :counts])))
            (is (str/includes? (get-in summary [:steps :jvm-test :out]) "FAIL in (adds)"))
            (is (= {:ok? true :checked 0} (get-in summary [:steps :links]))))
          (testing "--verbose keeps every step's whole result"
            (is (= (:failed summary) (:failed verbose)))
            (is (str/includes? (get-in verbose [:steps :bb-test :out]) "Testing a-test"))
            (is (= [suite] (get-in verbose [:steps :bb-test :argv])))
            (is (= [] (get-in verbose [:steps :links :broken])))))))))

(deftest check-recipe-finds-pod-sqlite
  (let [root (repo-root)]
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
                  (is (str/includes? (:reason r) (pr-str env)) env))))
            (testing "cj recall finds the same binary"
              (doseq [[env path] [[named bin] [(str " " named "\n") bin] ["pod-sqlite" bin] [nil bin] [" " bin] [nil ""]]]
                (is (= (:pod (pod-sqlite env path false))
                       (:binary (recall/pod-sqlite {"CLAJENT_POD_SQLITE" env "PATH" path})))
                    (pr-str env path)))
              (doseq [env [plain "other/my-pod" (str dir "/missing")]]
                (is (= (:reason (pod-sqlite env bin false))
                       (ex-message (try (recall/pod-sqlite {"CLAJENT_POD_SQLITE" env "PATH" bin}) nil
                                        (catch clojure.lang.ExceptionInfo e e))))
                    env)))))))
    (let [steps (ns-resolve 'cj.project.check 'steps)
          report (ns-resolve 'cj.project.check 'report)
          run (fn [lookup step skip-jvm] (when-let [f (get (into {} (steps "/repo" lookup skip-jvm)) step)] (f)))
          ;; The recipe's steps with every one that runs a command or reads the
          ;; repository replaced by a passing stub.
          stubbed (fn [lookup skip-jvm]
                    (for [[k f] (steps "/repo" lookup skip-jvm)]
                      [k (if (#{:jvm-test :cj-jvm-test :recall-index-pod} k) f (constantly {:ok? true}))]))]
      (testing "the :recall-index-pod step is present only without a pod, after the suites"
        (is (nil? (run {:pod "/bin/pod-sqlite"} :recall-index-pod false)))
        (is (= {:ok? true :skipped? true :reason "none"} (run {:fail? false :reason "none"} :recall-index-pod false)))
        (is (= {:ok? false :reason "none"} (run {:fail? true :reason "none"} :recall-index-pod false)))
        (is (= [:bb-test :jvm-test :cj-bb-test :cj-jvm-test
                :protocol-bb-test :kernel-bb-test :client-bb-test :tui-bb-test :mcp-bb-test
                :recall-index-pod :links :stale-refs :em-dashes :commits :plugin]
               (mapv first (steps "/repo" {:fail? true :reason "none"} false))))
        (is (= [:bb-test :jvm-test :cj-bb-test :cj-jvm-test
                :protocol-bb-test :kernel-bb-test :client-bb-test :tui-bb-test :mcp-bb-test :links]
               (take 10 (map first (steps "/repo" {:pod "/bin/pod-sqlite"} false))))))
      (testing "--skip-jvm makes both JVM suites skipped steps"
        (doseq [step [:jvm-test :cj-jvm-test]]
          (is (= {:ok? true :skipped? true :reason "--skip-jvm"} (run {:pod "/bin/pod-sqlite"} step true)) step)))
      (testing "the report names the root and pod, skips the pod tests, or fails"
        (let [r (report "/repo" {:pod "/bin/pod-sqlite"} (stubbed {:pod "/bin/pod-sqlite"} true))]
          (is (= {:ok? true :root "/repo" :pod "/bin/pod-sqlite" :failed [] :skipped [:jvm-test :cj-jvm-test]}
                 (dissoc r :steps)))
          (is (= [:bb-test :jvm-test :cj-bb-test :cj-jvm-test
                  :protocol-bb-test :kernel-bb-test :client-bb-test :tui-bb-test :mcp-bb-test
                  :links :stale-refs :em-dashes :commits :plugin]
                 (keys (:steps r)))))
        (is (= {:ok? true :root "/repo" :pod nil :failed [] :skipped [:jvm-test :cj-jvm-test :recall-index-pod]}
               (dissoc (report "/repo" {:fail? false :reason "none"} (stubbed {:fail? false :reason "none"} true)) :steps)))
        (let [r (report "/repo" {:fail? true :reason "none"} (stubbed {:fail? true :reason "none"} true))]
          (is (= {:ok? false :root "/repo" :pod nil :failed [:recall-index-pod] :skipped [:jvm-test :cj-jvm-test]}
                 (dissoc r :steps)))
          (is (= {:ok? false :reason "none"} (get-in r [:steps :recall-index-pod]))))))))

(deftest check-recipe-runs-each-suite-in-its-directory
  (let [root (repo-root)]
    (src/add-to-classpath! [[:project (io/file root ".cj" "src")]])
    (load-file (str root "/.cj/recipes/check.clj"))
    (let [steps (ns-resolve 'cj.project.check 'steps)
          ;; Each suite step's call to clajent.checks/command, recorded
          ;; instead of run.
          calls (fn [lookup skip-jvm]
                  (let [by-name (into {} (steps "/repo" lookup skip-jvm))]
                    (into {}
                          (for [k [:bb-test :cj-bb-test :protocol-bb-test :kernel-bb-test
                                   :client-bb-test :tui-bb-test :mcp-bb-test]]
                            (let [seen (atom nil)]
                              (with-redefs [checks/command (fn [dir argv opts]
                                                             (reset! seen {:dir dir :argv argv :opts opts})
                                                             {:ok? true})]
                                ((by-name k)))
                              [k @seen])))))
          dirs {:bb-test "/repo" :cj-bb-test "/repo/cj"
                :protocol-bb-test "/repo/protocol" :kernel-bb-test "/repo/kernel"
                :client-bb-test "/repo/client" :tui-bb-test "/repo/tui" :mcp-bb-test "/repo/mcp"}]
      (doseq [[lookup pod skip-jvm] [[{:pod "/bin/pod-sqlite"} "/bin/pod-sqlite" false]
                                     [{:fail? false :reason "none"} "" false]
                                     [{:pod "/bin/pod-sqlite"} "/bin/pod-sqlite" true]]]
        (testing (str "each Babashka suite runs bb test in its own directory, " (pr-str lookup) " skip-jvm " skip-jvm)
          (doseq [[k call] (calls lookup skip-jvm)]
            (is (= (dirs k) (:dir call)) k)
            (is (= ["bb" "test"] (:argv call)) k)
            (is (= {"CLAJENT_POD_SQLITE" pod} (get-in call [:opts :env])) k)
            (is (= checks/clojure-test-failures (get-in call [:opts :failures])) k)))))))

(deftest project-checks-against-a-fixture-repository
  (src/add-to-classpath! [[:project (io/file (repo-root) ".cj" "src")]])
  (require 'project.checks)
  (let [stale (ns-resolve 'project.checks 'stale-references)
        validate (ns-resolve 'project.checks 'plugin-validate)]
    (with-directory
      (fn [dir]
        (checks/command dir ["git" "init" "-q"])
        ;; Split so this file does not match the retired-name check itself.
        (write! dir "a.md" (str "Uses guid" "ance/old and clajent.sk" "ills here.\n"
                                "Not myguid" "ance/ or clajent.sk" "illsx.\n"))
        (checks/command dir ["git" "add" "-A"])
        (testing "retired-name patterns match on this platform's git grep"
          (let [r (stale dir)]
            (is (false? (:ok? r)))
            (is (= 1 (count (:matches r))))
            (is (str/starts-with? (first (:matches r)) "a.md:1:"))))
        (testing "plugin validate passes, fails, or is skipped without claude"
          (let [fake (fn [file-name exit]
                       (let [f (write! dir file-name (str "#!/bin/sh\necho \"$*\"\nexit " exit "\n"))]
                         (.setExecutable (io/file f) true)
                         f))
                passed (validate dir (fake "claude-ok" 0))
                failed (validate dir (fake "claude-bad" 1))]
            (is (true? (:ok? passed)))
            (is (= "plugin validate cj/plugin/cj --strict\n" (:out passed)))
            (is (false? (:ok? failed)))
            (is (= 1 (:exit failed)))
            (is (= {:ok? true :skipped? true :reason "claude is not on PATH"} (validate dir nil)))))))))
