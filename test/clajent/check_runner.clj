(ns clajent.check-runner
  "bb check: the library's checks, without cj. Runs, from the repository root,
  the library suites (bb test, and clojure -Srepro -M:test unless --skip-jvm),
  the relative-link check over tracked Markdown, the em dash check and the
  commit message check, prints clajent.checks/summary's report as EDN, and
  exits 1 when a step failed. CLAJENT_POD_SQLITE reaches the suites as it is
  set. cj run check runs these and the cj suites."
  (:require [clajent.checks :as checks]
            [clojure.pprint :as pprint]))

(defn steps
  "The steps for root as [name f] pairs in run order."
  [root skip-jvm]
  (let [suite #(checks/command root % {:failures checks/clojure-test-failures})]
    [[:bb-test #(suite ["bb" "test"])]
     [:jvm-test (if skip-jvm #(checks/skipped "--skip-jvm") #(suite ["clojure" "-Srepro" "-M:test"]))]
     [:links #(checks/broken-links root)]
     [:em-dashes #(checks/em-dashes root)]
     [:commits #(checks/commit-messages root)]]))

(defn -main [& args]
  (let [root (checks/repo-root (System/getProperty "user.dir"))
        report (checks/summary (assoc (checks/run-steps (steps root (some #{"--skip-jvm"} args))) :root root))]
    (pprint/pprint report)
    (shutdown-agents)
    (System/exit (if (:ok? report) 0 1))))
