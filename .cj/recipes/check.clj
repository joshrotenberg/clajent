(ns cj.project.check
  "Run the pre-push checks for clajent and return a pass/fail report. Changes nothing.

  First resolve python3 through a bounded interpreter probe, outside the short
  fixture deadlines. CLAJENT_TEST_PYTHON selects an absolute executable or a
  command on PATH; otherwise use python3 on PATH. The resolved directory is
  prepended to PATH only for the suites, preserving virtualenv selection. The
  report's :python names the launcher and interpreter. A failed probe adds a
  failed :python step and skips both suites; independent checks still run.

  Steps, in order, from the repository root:

  - :bb-test        bb test
  - :jvm-test       clojure -Srepro -M:test (skipped with --skip-jvm)
  - :recall-index-pod
                    present only to fail: CLAJENT_POD_SQLITE names no
                    executable, or --require-pod is given and no pod-sqlite
                    binary is found
  - :links          relative links in tracked Markdown files resolve
  - :stale-refs     no retired names (project.checks/retired) in tracked files
  - :em-dashes      no em dashes in tracked Markdown, Clojure, EDN and JSON
  - :commits        commits in origin/main..HEAD have conventional-commit
                    subjects and no attribution trailers or \"Generated with\"
                    lines (skipped when origin/main does not exist)
  - :plugin         claude plugin validate plugin/cj --strict (skipped when
                    claude is not on PATH)

  Apart from suites skipped after a failed Python probe, every step runs even
  when an earlier one fails. Returns

    {:ok? false
     :steps {:bb-test {:ok? true ...} :jvm-test {:ok? false :out \"...tail...\"} ...}
     :failed [:jvm-test]}

  Test steps keep the tail of their output, and :failures lists the
  \"FAIL in (...)\" and \"ERROR in (...)\" lines of a failing suite. Skipped steps are listed in
  :skipped.

  The clajent.recall-index tests need a pod-sqlite binary. The check uses
  CLAJENT_POD_SQLITE when it is set and not blank, otherwise pod-sqlite on
  PATH, and passes the path to both suites; :pod names the binary used.
  Without one, the suites skip those tests and :skipped lists
  :recall-index-pod, or, with --require-pod, a failed :recall-index-pod step
  says where it looked. A CLAJENT_POD_SQLITE that names no executable always
  fails that step."
  {:cj/args [{:name :skip-jvm :type :boolean :doc "Skip the JVM Clojure suite"}
             {:name :require-pod :type :boolean :doc "Fail when no pod-sqlite binary is found"}]
   :cj/examples ["cj run check" "cj run check --skip-jvm" "cj run check --require-pod"]}
  (:require [clajent.cli.config :as config]
            [clajent.cli.init :as init]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [project.checks :as checks]
            [project.test-runtime :as test-runtime]))

(defn pod-sqlite
  "The pod-sqlite binary for the recall-index tests, from env (the
  CLAJENT_POD_SQLITE value) and path (the PATH string). A non-blank env must be
  an absolute path or a name on path; otherwise pod-sqlite on path is used.
  Returns {:pod absolute-path}, or {:fail? :reason} when there is none. :fail?
  is true when env names no executable, or when require? is true."
  [env path require?]
  (if-let [env (some-> env str/trim not-empty)]
    (if-let [pod (let [f (io/file env)]
                   (if (.isAbsolute f)
                     (when (and (.isFile f) (.canExecute f)) (.getCanonicalPath f))
                     (config/which env path)))]
      {:pod pod}
      {:fail? true
       :reason (str "CLAJENT_POD_SQLITE is " (pr-str env)
                    ", which is not an executable given as an absolute path or found on PATH")})
    (if-let [pod (config/which "pod-sqlite" path)]
      {:pod pod}
      {:fail? (boolean require?)
       :reason "No pod-sqlite binary: CLAJENT_POD_SQLITE is unset and pod-sqlite is not on PATH"})))

(defn steps
  "The steps for root, in order, as a map of step name to a function that runs
  it. lookup is a pod-sqlite result; the suites get its :pod, or an empty
  CLAJENT_POD_SQLITE so they skip the pod tests. python is a test-runtime/python
  result; its environment applies to both suites, which need a successful probe."
  [root {:keys [pod fail? reason]} python skip-jvm]
  (let [env {:env (assoc (:env python) "CLAJENT_POD_SQLITE" (or pod ""))}]
    (cond-> (if (:ok? python)
              (array-map :bb-test #(checks/command root ["bb" "test"] env))
              (array-map :python (constantly (dissoc python :env))))
      (and (:ok? python) (not skip-jvm))
      (assoc :jvm-test #(checks/command root ["clojure" "-Srepro" "-M:test"] env))
      fail? (assoc :recall-index-pod (constantly {:ok? false :reason reason}))
      true (assoc :links #(checks/broken-links root)
                  :stale-refs #(checks/stale-references root)
                  :em-dashes #(checks/em-dashes root)
                  :commits #(checks/commit-messages root)
                  :plugin #(checks/plugin-validate root (init/which "claude"))))))

(defn report
  "The check report for root from a pod-sqlite lookup and the step results."
  [root {:keys [pod fail?]} python results skip-jvm]
  (let [failed (vec (for [[k r] results :when (not (:ok? r))] k))
        skipped (cond-> []
                  (not (:ok? python)) (conj :bb-test)
                  (or skip-jvm (not (:ok? python))) (conj :jvm-test)
                  (get-in results [:commits :skipped?]) (conj :commits)
                  (get-in results [:plugin :skipped?]) (conj :plugin)
                  (not (or pod fail?)) (conj :recall-index-pod))]
    (cond-> {:ok? (empty? failed) :root root :pod pod :python (dissoc python :env)
             :steps results :failed failed}
      (seq skipped) (assoc :skipped skipped))))

(defn -main [{:keys [skip-jvm require-pod]}]
  (let [root (checks/repo-root (System/getProperty "user.dir"))
        lookup (pod-sqlite (System/getenv "CLAJENT_POD_SQLITE") (System/getenv "PATH") require-pod)
        python (test-runtime/python root (System/getenv "CLAJENT_TEST_PYTHON") (System/getenv "PATH"))
        results (into (array-map) (for [[k f] (steps root lookup python skip-jvm)] [k (f)]))]
    (report root lookup python results skip-jvm)))
