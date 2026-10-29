(ns cj.project.check
  "Run the pre-push checks for clajent and return a pass/fail report. Changes nothing.

  Steps, in order, from the repository root:

  - :bb-test        bb test
  - :jvm-test       clojure -Srepro -M:test (skipped with --skip-jvm)
  - :links          relative links in tracked Markdown files resolve
  - :stale-refs     no retired names (project.checks/retired) in tracked files
  - :em-dashes      no em dashes in tracked Markdown, Clojure, EDN and JSON
  - :commits        commits in origin/main..HEAD have conventional-commit
                    subjects and no attribution trailers or \"Generated with\"
                    lines (skipped when origin/main does not exist)
  - :plugin         claude plugin validate plugin/cj --strict (skipped when
                    claude is not on PATH)

  Every step runs even when an earlier one fails. Returns

    {:ok? false
     :steps {:bb-test {:ok? true ...} :jvm-test {:ok? false :out \"...tail...\"} ...}
     :failed [:jvm-test]}

  Test steps keep the tail of their output, and :failures lists the
  \"FAIL in (...)\" and \"ERROR in (...)\" lines of a failing suite. Skipped steps are listed in
  :skipped. :recall-index-pod is listed there when CLAJENT_POD_SQLITE is unset,
  because the suites then skip the pod-backed clajent.recall-index tests."
  {:cj/args [{:name :skip-jvm :type :boolean :doc "Skip the JVM Clojure suite"}]
   :cj/examples ["cj run check" "cj run check --skip-jvm"]}
  (:require [clajent.cli.init :as init]
            [project.checks :as checks]))

(defn -main [{:keys [skip-jvm]}]
  (let [root (checks/repo-root (System/getProperty "user.dir"))
        steps (cond-> (array-map :bb-test #(checks/command root ["bb" "test"]))
                (not skip-jvm) (assoc :jvm-test #(checks/command root ["clojure" "-Srepro" "-M:test"]))
                true (assoc :links #(checks/broken-links root)
                            :stale-refs #(checks/stale-references root)
                            :em-dashes #(checks/em-dashes root)
                            :commits #(checks/commit-messages root)
                            :plugin #(checks/plugin-validate root (init/which "claude"))))
        results (into (array-map) (for [[k f] steps] [k (f)]))
        failed (vec (for [[k r] results :when (not (:ok? r))] k))
        skipped (cond-> [] skip-jvm (conj :jvm-test)
                  (get-in results [:commits :skipped?]) (conj :commits)
                  (get-in results [:plugin :skipped?]) (conj :plugin)
                  (empty? (System/getenv "CLAJENT_POD_SQLITE")) (conj :recall-index-pod))]
    (cond-> {:ok? (empty? failed) :root root :steps results :failed failed}
      (seq skipped) (assoc :skipped skipped))))
