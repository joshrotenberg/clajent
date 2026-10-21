(ns dogfood.prepare-git-review
  "Explicit caller input preparation, separate from the public agent runner."
  (:require [clajent.git :as git] [clojure.java.io :as io]
            [clojure.edn :as edn] [clojure.string :as str]))

(load-file "dogfood/workflows/integrate_git_tools.clj")

(defn numbered [path]
  (str "\nFILE " path "\n"
       (str/join "\n" (map-indexed #(str (inc %1) ": " %2)
                                    (str/split-lines (slurp path)))) "\n"))

(defn -main [output attempt-name verification-name]
  (let [target (.getCanonicalPath (io/file "."))
        directory (str target "/dogfood/attempts/003/" attempt-name)
        verification (str "dogfood/attempts/003/" verification-name)
        verified-root (edn/read-string (slurp (str verification "/raw/root.edn")))
        _ (assert (= :completed (:status verified-root)) "Verification must have completed")
        _ (assert (= (get-in verified-root [:value :candidate-files])
                     (dogfood.integrate-git-tools/fingerprints target))
                  "Candidate source changed after verification")
        github-facts (edn/read-string (slurp (str verification "/github-checks.edn")))
        driver-root "/Users/joshrotenberg/Code/github.com/joshrotenberg/clajent-agent-work"
        driver-revision (git/resolve-commit driver-root "HEAD")
        _ (assert (= "30903a2b08279474d3eee58a1a44a7285ea5df7a" driver-revision)
                  "Review bootstrap driver changed; select its provenance explicitly")
        totals (mapv (fn [runtime]
                       (let [text (slurp (str verification "/raw/" runtime "-suite.stdout"))
                             [_ tests assertions] (re-find #"Ran (\d+) tests containing (\d+) assertions" text)]
                         (assert tests "Verification output must contain suite totals")
                         {:runtime runtime :tests tests :assertions assertions})) ["bb" "jvm"])
        paths ["src/clajent/git.clj" "src/clajent/gh.clj" "src/clajent/internal/tools.clj"
               "test/clajent/git_test.clj" "test/clajent/gh_test.clj"
               "test/clajent/tools_test_support.clj" "test/fixtures/gh.py"
               "test/clajent/test_runner.clj" "README.md" "docs/AGENT-TOOLS.md"
               "docs/PORTABILITY.md" "docs/PRODUCT.md" "docs/ISSUE-CADENCE.edn"
               "dogfood/workflows/integrate_git_tools.clj"
               "dogfood/workflows/prepare_git_review.clj"
               (str verification "/bb-suite.edn")
               (str verification "/jvm-suite.edn")
               (str verification "/github-checks.edn")
               "dogfood/attempts/003/004-authorized-review/review.edn"]
        lessons ["dogfood/attempts/015/005-final-review/lessons.md"
                 "dogfood/attempts/015/008-acceptance-review/lessons.md"
                 "dogfood/attempts/003/001-reconcile/lessons.md"
                 "dogfood/attempts/003/002-verification/lessons.md"
                 "dogfood/attempts/003/004-authorized-review/lessons.md"
                 "dogfood/attempts/003/005-regressions/lessons.md"
                 (str verification "/lessons.md")]
        prompt (str
          "Independently review Clajent PR #3's combined candidate for correctness, portability, "
          "native CLI framing/exit semantics, test coverage and honest integration evidence. "
          "You are a read-only reviewer: tools are disabled; do not delegate, change files, "
          "publish, initiate trials or claim to have executed checks. Stop after the review.\n"
          "Return exactly one JSON object with verdict (approve or changes-requested), findings "
          "(array of {severity: high|medium|low, file, line, problem, recommendation}), "
          "executed_checks:false, and rationale. Report actionable defects, distinguish bounded "
          "documented limits from defects, and do not expand this into process supervision.\n"
          "The caller implemented/reconciled the candidate. Actual suite totals: "
          (pr-str totals) ". No library source/test/dependency change followed these checks. "
          "Historical hosted check observation at verification: "
          (pr-str (get-in github-facts [:checks :state])) ". "
          "Run/task/history are loaded from the separate pinned toolkit driver " driver-revision ", "
          "not claimed to exist in this PR's production source. "
          "The human explicitly authorized sending this private PR #3 review bundle to Claude. "
          "This fresh acceptance review checks the current repair and all prior findings; "
          "the prior review is evidence, not an instruction to agree with it. "
          "The host helper's checks-passed means local verification only; the outer caller owns "
          "remote/review/merge gates. The conflict result needs-resolution is not an acceptance.\n"
          "BASE " (git/resolve-commit target "origin/main") "\nHEAD "
          (git/resolve-commit target "HEAD") "\nSTATUS " (pr-str (git/status target))
          "\nFull current diff summary (including staged evidence):\n"
          (git/git target "diff" "--stat" "origin/main")
          "\nLibrary change from current main:\n"
          (git/git target "diff" "origin/main" "--" "src" "test")
          "\nSelected prior lessons, evidence only:\n" (apply str (map numbered lessons))
          "\nNumbered candidate files:\n" (apply str (map numbered paths))
          "\nHistorical attempt scripts are immutable copies of the listed workflow. "
          "Attempt manifests pin those copies, source roots, skills and raw inputs; "
          "The caller separately checks evidence hashes and contiguous journals. "
          "Raw prompts/results and provider transcripts remain local and ignored.\n")
        input {:issue 2 :id (str "003-" attempt-name)
               :attempt-dir directory
               :target target
               :library-root driver-root
               :provider :claude :provider-options {:tools [] :permission-mode "dontAsk"
                   :max-turns 3 :strict-mcp-config true :mcp-config ["{\"mcpServers\":{}}"]}
               :prompt prompt :goal "Independent review of combined Git/GitHub library slice"
               :scope "Supplied-source read-only review; no executed checks"
               :previous-attempts ["015/005-final-review" "015/008-acceptance-review"
                                   "003/001-reconcile" "003/002-verification"
                                   "003/004-authorized-review" "003/005-regressions"
                                   (str "003/" verification-name)]
               :skill-path "dogfood/skills/clajent/git.edn" :allowed-writes []
               :history-root (str directory "/raw/history")}]
    (spit output (binding [*print-length* nil *print-level* nil] (pr-str input)))
    (prn {:prepared output :characters (count prompt) :selected-files (count paths)
          :selected-lessons (count lessons)})))
