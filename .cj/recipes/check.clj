(ns cj.project.check
  "Run the pre-push checks for clajent and return a pass/fail report. Changes nothing.

  Steps, in order, from the repository root, the cj suites from cj/ and the
  kernel subprojects' suites from their own directories. The generic ones
  come from clajent.checks; :stale-refs and :plugin from project.checks.

  - :bb-test        bb test, the library suite
  - :jvm-test       clojure -Srepro -M:test, the library suite (skipped with
                    --skip-jvm)
  - :cj-bb-test     bb test in cj/, the cj suite
  - :cj-jvm-test    clojure -Srepro -M:test in cj/ (skipped with --skip-jvm)
  - :protocol-bb-test
                    bb test in protocol/, the protocol suite
  - :kernel-bb-test bb test in kernel/, the kernel suite
  - :client-bb-test bb test in client/, the client suite
  - :tui-bb-test    bb test in tui/, the TUI suite
  - :mcp-bb-test    bb test in mcp/, the MCP server suite
  - :recall-index-pod
                    present only when no pod-sqlite binary is used: skipped,
                    or failed when CLAJENT_POD_SQLITE names no executable or
                    --require-pod is given
  - :links          relative links in tracked Markdown files resolve
  - :stale-refs     no retired names (project.checks/retired) in tracked files
  - :em-dashes      no em dashes in tracked Markdown, Clojure, EDN and JSON
  - :commits        commits in origin/main..HEAD have conventional-commit
                    subjects and no attribution trailers or \"Generated with\"
                    lines (skipped when origin/main does not exist)
  - :plugin         claude plugin validate cj/plugin/cj --strict (skipped when
                    claude is not on PATH)

  Every step runs even when an earlier one fails. Returns
  clajent.checks/run-steps' report with :root and :pod added, summarized
  with clajent.checks/summary:

    {:ok? false
     :failed [:jvm-test]
     :skipped [:plugin]
     :steps {:bb-test {:ok? true :counts {:tests 900 :assertions 5000 :fail 0 :error 0}}
             :jvm-test {:ok? false :argv [...] :exit 1 :counts {...}
                        :failures [\"FAIL in (...) (a_test.clj:7)\"] :out \"...last part...\"}
             :links {:ok? true :checked 40} ...}
     :root \"/path/to/clajent\"
     :pod \"/path/to/pod-sqlite\"}

  A passing step reports :ok? and its counts. A failing suite keeps the last
  2000 characters of its output, and :failures lists its \"FAIL in (...)\"
  and \"ERROR in (...)\" lines, which name the tests. --verbose returns each
  step's whole result instead: the last 4000 characters of every suite's
  output, and the lists of passing steps.

  The clajent.recall-index tests need a pod-sqlite binary. The check uses
  CLAJENT_POD_SQLITE when it is set and not blank, otherwise pod-sqlite on
  PATH, and passes the path to every suite, the kernel subprojects' suites
  included; :pod names the binary used.
  Without one, the suites skip those tests and :skipped lists
  :recall-index-pod, or, with --require-pod, a failed :recall-index-pod step
  says where it looked. A CLAJENT_POD_SQLITE that names no executable always
  fails that step."
  {:cj/args [{:name :skip-jvm :type :boolean :doc "Skip the JVM Clojure suites"}
             {:name :require-pod :type :boolean :doc "Fail when no pod-sqlite binary is found"}
             {:name :verbose :type :boolean :doc "Return each step's whole result, with the output of passing suites"}]
   :cj/examples ["cj run check" "cj run check --skip-jvm" "cj run check --require-pod" "cj run check --verbose"]}
  (:require [clajent.checks :as checks]
            [clajent.cli.config :as config]
            [clajent.cli.init :as init]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [project.checks :as project]))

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
       :reason (str "No pod-sqlite binary: CLAJENT_POD_SQLITE is unset and pod-sqlite is not on PATH;"
                    " docs/RECALL.md#cj-recall gives the install command")})))


(defn steps
  "The steps for root as [name f] pairs in run order, for
  clajent.checks/run-steps. lookup is a pod-sqlite result; the suites get its
  :pod, or an empty CLAJENT_POD_SQLITE so they skip the pod tests, and
  :recall-index-pod is present only when there is no pod."
  [root {:keys [pod fail? reason]} skip-jvm]
  (let [suite (fn [dir argv] (checks/command dir argv {:env {"CLAJENT_POD_SQLITE" (or pod "")}
                                                    :failures checks/clojure-test-failures}))
        jvm (fn [dir] (if skip-jvm
                        #(checks/skipped "--skip-jvm")
                        #(suite dir ["clojure" "-Srepro" "-M:test"])))
        cj (str root "/cj")]
    (filterv some?
             [[:bb-test #(suite root ["bb" "test"])]
              [:jvm-test (jvm root)]
              [:cj-bb-test #(suite cj ["bb" "test"])]
              [:cj-jvm-test (jvm cj)]
              [:protocol-bb-test #(suite (str root "/protocol") ["bb" "test"])]
              [:kernel-bb-test #(suite (str root "/kernel") ["bb" "test"])]
              [:client-bb-test #(suite (str root "/client") ["bb" "test"])]
              [:tui-bb-test #(suite (str root "/tui") ["bb" "test"])]
              [:mcp-bb-test #(suite (str root "/mcp") ["bb" "test"])]
              (when-not pod
                [:recall-index-pod (constantly (if fail? {:ok? false :reason reason} (checks/skipped reason)))])
              [:links #(checks/broken-links root)]
              [:stale-refs #(project/stale-references root)]
              [:em-dashes #(checks/em-dashes root)]
              [:commits #(checks/commit-messages root)]
              [:plugin #(project/plugin-validate root (init/which "claude"))]])))

(defn report
  "Run steps with clajent.checks/run-steps and add :root and the :pod of the
  pod-sqlite lookup."
  [root lookup steps]
  (assoc (checks/run-steps steps) :root root :pod (:pod lookup)))

(defn -main [{:keys [skip-jvm require-pod verbose]}]
  (let [root (checks/repo-root (System/getProperty "user.dir"))
        lookup (pod-sqlite (System/getenv "CLAJENT_POD_SQLITE") (System/getenv "PATH") require-pod)]
    (cond-> (report root lookup (steps root lookup skip-jvm))
      (not verbose) checks/summary)))
