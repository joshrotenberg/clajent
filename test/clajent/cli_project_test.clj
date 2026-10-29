(ns clajent.cli-project-test
  (:require [clajent.checks :as checks]
            [clajent.cli.recipes :as recipes]
            [clajent.cli.skills :as skills]
            [clajent.cli.src :as src]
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
          run (fn [lookup step skip-jvm] (when-let [f (get (into {} (steps "/repo" lookup skip-jvm)) step)] (f)))]
      (testing "the :recall-index-pod step is present only without a pod, after the suites"
        (is (nil? (run {:pod "/bin/pod-sqlite"} :recall-index-pod false)))
        (is (= {:ok? true :skipped? true :reason "none"} (run {:fail? false :reason "none"} :recall-index-pod false)))
        (is (= {:ok? false :reason "none"} (run {:fail? true :reason "none"} :recall-index-pod false)))
        (is (= [:bb-test :jvm-test :recall-index-pod :links :stale-refs :em-dashes :commits :plugin]
               (mapv first (steps "/repo" {:fail? true :reason "none"} false))))
        (is (= [:bb-test :jvm-test :links] (take 3 (map first (steps "/repo" {:pod "/bin/pod-sqlite"} false))))))
      (testing "--skip-jvm makes :jvm-test a skipped step"
        (is (= {:ok? true :skipped? true :reason "--skip-jvm"} (run {:pod "/bin/pod-sqlite"} :jvm-test true)))))))

(deftest project-checks-against-a-fixture-repository
  (src/add-to-classpath! [[:project (io/file (skills/source-root) ".cj" "src")]])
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
            (is (= "plugin validate plugin/cj --strict\n" (:out passed)))
            (is (false? (:ok? failed)))
            (is (= 1 (:exit failed)))
            (is (= {:ok? true :skipped? true :reason "claude is not on PATH"} (validate dir nil)))))))))
