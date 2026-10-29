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
  :skipped.

  The clajent.recall-index tests need a pod-sqlite binary. The check uses
  CLAJENT_POD_SQLITE when set, otherwise pod-sqlite on PATH, and passes the
  path to both suites; :pod names the binary used. Without one, the suites
  skip those tests and :skipped lists :recall-index-pod, or, with
  --require-pod, a failed :recall-index-pod step says where it looked."
  {:cj/args [{:name :skip-jvm :type :boolean :doc "Skip the JVM Clojure suite"}
             {:name :require-pod :type :boolean :doc "Fail when no pod-sqlite binary is found"}]
   :cj/examples ["cj run check" "cj run check --skip-jvm" "cj run check --require-pod"]}
  (:require [clajent.cli.init :as init]
            [project.checks :as checks]))

(defn pod-sqlite
  "The pod-sqlite binary for the recall-index tests: CLAJENT_POD_SQLITE, then
  pod-sqlite on PATH, or nil."
  []
  (or (not-empty (System/getenv "CLAJENT_POD_SQLITE")) (init/which "pod-sqlite")))

(defn -main [{:keys [skip-jvm require-pod]}]
  (let [root (checks/repo-root (System/getProperty "user.dir"))
        pod (pod-sqlite)
        env {:env (if pod {"CLAJENT_POD_SQLITE" pod} {})}
        steps (cond-> (array-map :bb-test #(checks/command root ["bb" "test"] env))
                (not skip-jvm) (assoc :jvm-test #(checks/command root ["clojure" "-Srepro" "-M:test"] env))
                (and require-pod (not pod))
                (assoc :recall-index-pod
                       (constantly {:ok? false
                                    :reason "No pod-sqlite binary: CLAJENT_POD_SQLITE is unset and pod-sqlite is not on PATH"}))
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
                  (and (not pod) (not require-pod)) (conj :recall-index-pod))]
    (cond-> {:ok? (empty? failed) :root root :pod pod :steps results :failed failed}
      (seq skipped) (assoc :skipped skipped))))
