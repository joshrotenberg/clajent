(ns clajent.cli-test-runner
  "The cj suite. Run from cj/, with ../test on the classpath for the helpers
  and doubles it shares with the library suite (clajent.test-runner)."
  (:require [clojure.test :as test]
            [clajent.cli.config :as config]
            [clajent.cli.receipts :as receipts]
            [clajent.python-fixtures :as python]
            clajent.capabilities-test
            clajent.cli-boundary-test
            clajent.plan-issue-test
            clajent.ask-test
            clajent.research-test
            clajent.triage-test
            clajent.recall-recipe-test
            clajent.extract-test
            clajent.summarize-test
            clajent.plan-issues-test
            clajent.work-issues-plan-test
            clajent.config-test
            clajent.hook-test
            clajent.turn-hooks-test
            clajent.cli-recipes-test
            clajent.cli-dispatch-test
            clajent.cli-eval-test
            clajent.cli-query-test
            clajent.cli-nrepl-test
            clajent.cli-init-test
            clajent.cli-config-test
            clajent.cli-src-test
            clajent.cli-project-test
            clajent.cli-promote-test
            clajent.cli-recall-test
            clajent.cli-runs-test
            clajent.cli-receipts-test
            clajent.cli-dash-test
            clajent.cli-watch-test
            clajent.cli-recall-index-test
            clajent.cli-work-issue-test
            clajent.cli-review-pr-test
            clajent.cli-agent-test
            clajent.cli-address-review-test
            clajent.cli-fix-ci-test
            clajent.cli-prepare-issue-test
            clajent.cli-ship-test
            clajent.cli-project-init-test
            clajent.cli-worktree-test
            clajent.cli-api-turns-test
            clajent.recall-compressed-test))

(defn -main [& _]
  (let [python (python/describe)]
    (prn {:test-runtime (if (System/getProperty "babashka.version") :bb :jvm)
          :runtime-version (or (System/getProperty "babashka.version") (clojure-version))
          :java-version (System/getProperty "java.version")
          :command-id (System/getProperty "clajent.test.command-id")
          :python python})
    (when (< 100 (:startup-ms python))
      (println (str "Python startup took " (:startup-ms python) " ms, which several fixture deadlines of"
                    " 300 ms cannot absorb; set CLAJENT_TEST_PYTHON to a faster interpreter."))))
  ;; Turns record their provider CLI's version (clajent.cli.receipts/envelope);
  ;; a fixed one keeps the suites from running claude or codex --version, a
  ;; temporary receipts root keeps their receipt files out of the user's state,
  ;; and the default receipt settings keep the developer's cj.edn :receipts
  ;; from turning receipts on, or failing, in every cj run a test makes.
  (let [receipts-root (str (java.nio.file.Files/createTempDirectory "clajent-receipts"
                                                                    (make-array java.nio.file.attribute.FileAttribute 0)))
        result (with-redefs [receipts/provider-version (fn [provider _] {:executable (name provider) :version "synthetic"})
                             receipts/default-root (constantly receipts-root)
                             receipts/settings (constantly config/default-receipts)]
                 (test/run-tests 'clajent.capabilities-test
                                 'clajent.cli-boundary-test
                                 'clajent.plan-issue-test
                                 'clajent.ask-test
                                 'clajent.research-test
                                 'clajent.triage-test
                                 'clajent.recall-recipe-test
                                 'clajent.extract-test
                                 'clajent.summarize-test
                                 'clajent.plan-issues-test
                                 'clajent.work-issues-plan-test
                                 'clajent.config-test
                                 'clajent.hook-test
                                 'clajent.turn-hooks-test
                                 'clajent.cli-recipes-test
                                 'clajent.cli-dispatch-test
                                 'clajent.cli-eval-test
                                 'clajent.cli-query-test
                                 'clajent.cli-nrepl-test
                                 'clajent.cli-init-test
                                 'clajent.cli-config-test
                                 'clajent.cli-src-test
                                 'clajent.cli-project-test
                                 'clajent.cli-promote-test
                                 'clajent.cli-recall-test
                                 'clajent.cli-runs-test
                                 'clajent.cli-receipts-test
                                 'clajent.cli-dash-test
                                 'clajent.cli-watch-test
                                 'clajent.cli-recall-index-test
                                 'clajent.cli-work-issue-test
                                 'clajent.cli-review-pr-test
                                 'clajent.cli-agent-test
                                 'clajent.cli-address-review-test
                                 'clajent.cli-fix-ci-test
                                 'clajent.cli-prepare-issue-test
                                 'clajent.cli-ship-test
                                 'clajent.cli-project-init-test
                                 'clajent.cli-worktree-test
                                 'clajent.cli-api-turns-test
                                 'clajent.recall-compressed-test))]
    (run! #(.delete ^java.io.File %) (reverse (file-seq (java.io.File. receipts-root))))
    (shutdown-agents)
    (when (pos? (+ (:fail result) (:error result))) (System/exit 1))))
