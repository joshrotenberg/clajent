(ns clajent.test-runner
  (:require [clojure.test :as test]
            [clajent.cli.config :as config]
            [clajent.cli.receipts :as receipts]
            [clajent.python-fixtures :as python]
            clajent.git-test clajent.config-test clajent.hook-test clajent.turn-hooks-test
            clajent.gh-test
            clajent.cli-recipes-test
            clajent.capabilities-test
            clajent.cli-dispatch-test
            clajent.cli-eval-test
            clajent.cli-query-test
            clajent.cli-nrepl-test
            clajent.cli-init-test
            clajent.cli-config-test
            clajent.cli-src-test
            clajent.cli-project-test
            clajent.cli-project-init-test
            clajent.checks-test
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
            clajent.cli-worktree-test
            clajent.worktree-test
            clajent.run-test
            clajent.durable-test
            clajent.plan-issue-test
            clajent.plan-issues-test
            clajent.work-issues-plan-test
            clajent.ask-test
            clajent.research-test
            clajent.triage-test
            clajent.recall-recipe-test
            clajent.summarize-test
            clajent.extract-test
            clajent.context-test
            clajent.proc-test
            clajent.http-test
            clajent.rest-test
            clajent.cli-api-turns-test
            clajent.python-fixtures-test
            clajent.recall-test
            clajent.recall-followup-test
            clajent.recall-index-test
            clajent.recall-compressed-test
            clajent.history-test
            clajent.hermetic-test
            clajent.schedule-test
            clajent.schedule-recovery-test
            clajent.session-work-test
            clajent.common-control-live-harness-test
            clajent.public-session-test
            clajent.session-capabilities-test
            clajent.turn-snapshot-test
            clajent.session-observation-test
            clajent.session-root-observation-test
            clajent.session-callback-test
            clajent.common-live-harness-test
            clajent.session-control-test
            clajent.session-result-test
            clajent.session-turn-test
            clajent.session-queue-test
            clajent.turn-request-test
            clajent.session-data-test
            clajent.session-test
            clajent.codex-initialize-test
            clajent.session-request-test
            clajent.codex-structured-live-harness-test
            clajent.codex-queue-selection-test
            clajent.codex-queue-mutation-test
            clajent.codex-queue-control-test
            clajent.codex-queue-observe-test
            clajent.codex-queue-live-harness-test
            clajent.codex-interrupt-live-harness-test
            clajent.codex-steer-live-harness-test
            clajent.control-live-harness-test
            clajent.continuation-live-harness-test
            clajent.context-live-harness-test
            clajent.managed-live-harness-test
            clajent.live-harness-test
            clajent.request-test
            clajent.evidence-test
            clajent.jsonl-test
            clajent.artifact-test
            clajent.codex-rpc-test
            clajent.codex-connection-test
            clajent.codex-thread-test
            clajent.codex-turn-experimental-test
            clajent.codex-turn-program-test
            clajent.codex-turn-compatibility-test
            clajent.codex-turn-lineage-test
            clajent.codex-turn-environments-test
            clajent.codex-turn-collaboration-test
            clajent.codex-turn-responses-metadata-test
            clajent.codex-turn-context-test
            clajent.codex-turn-metadata-test
            clajent.codex-turn-roots-test
            clajent.codex-turn-plugins-test
            clajent.codex-turn-sandbox-test
            clajent.codex-turn-policy-test
            clajent.codex-turn-workspace-test
            clajent.codex-turn-schema-test
            clajent.codex-turn-options-test
            clajent.codex-turn-test
            clajent.codex-control-test
            clajent.codex-approval-test
            clajent.codex-queue-test
            clajent.codex-queue-list-test
            clajent.codex-queue-delete-test
            clajent.codex-queue-start-test
            clajent.codex-queue-update-test
            clajent.codex-queue-reorder-test
            clajent.claude-duplex-test
            clajent.claude-duplex-options-test
            clajent.claude-turn-test
            clajent.claude-control-test
            clajent.claude-permission-test
            clajent.work-test
            clajent.process-test
            clajent.runtime-test
            clajent.toolbox-test
            clajent.claude-options-test
            clajent.codex-options-test))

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
                 (test/run-tests 'clajent.capabilities-test 'clajent.checks-test 'clajent.durable-test 'clajent.plan-issue-test 'clajent.ask-test 'clajent.research-test 'clajent.triage-test 'clajent.recall-recipe-test 'clajent.extract-test 'clajent.summarize-test 'clajent.plan-issues-test 'clajent.work-issues-plan-test 'clajent.session-work-test 'clajent.common-control-live-harness-test 'clajent.public-session-test 'clajent.session-capabilities-test 'clajent.turn-snapshot-test 'clajent.session-observation-test 'clajent.session-root-observation-test 'clajent.session-callback-test 'clajent.common-live-harness-test 'clajent.session-control-test 'clajent.session-result-test 'clajent.session-turn-test 'clajent.session-queue-test 'clajent.turn-request-test 'clajent.session-data-test 'clajent.session-test 'clajent.codex-initialize-test 'clajent.session-request-test 'clajent.codex-structured-live-harness-test 'clajent.codex-queue-selection-test 'clajent.codex-queue-mutation-test 'clajent.codex-queue-control-test 'clajent.codex-queue-observe-test 'clajent.codex-queue-live-harness-test 'clajent.codex-interrupt-live-harness-test 'clajent.codex-steer-live-harness-test 'clajent.control-live-harness-test 'clajent.continuation-live-harness-test 'clajent.managed-live-harness-test 'clajent.live-harness-test 'clajent.request-test 'clajent.evidence-test
                                 'clajent.jsonl-test 'clajent.artifact-test 'clajent.codex-rpc-test
                                 'clajent.codex-connection-test
                                 'clajent.codex-thread-test
                                 'clajent.codex-turn-experimental-test
                                 'clajent.codex-turn-program-test
                                 'clajent.codex-turn-compatibility-test
                                 'clajent.codex-turn-lineage-test
                                 'clajent.codex-turn-environments-test
                                 'clajent.codex-turn-collaboration-test
                                 'clajent.codex-turn-responses-metadata-test
                                 'clajent.codex-turn-context-test
                                 'clajent.codex-turn-metadata-test
                                 'clajent.codex-turn-roots-test
                                 'clajent.codex-turn-plugins-test
                                 'clajent.codex-turn-sandbox-test
                                 'clajent.codex-turn-policy-test
                                 'clajent.codex-turn-workspace-test
                                 'clajent.codex-turn-schema-test
                                 'clajent.codex-turn-options-test
                                 'clajent.codex-turn-test
                                 'clajent.codex-control-test
                                 'clajent.codex-approval-test
                                 'clajent.codex-queue-test
                                 'clajent.codex-queue-list-test
                                 'clajent.codex-queue-delete-test
                                 'clajent.codex-queue-start-test
                                 'clajent.codex-queue-update-test
                                 'clajent.codex-queue-reorder-test
                                 'clajent.claude-duplex-test
                                 'clajent.claude-duplex-options-test
                                 'clajent.claude-turn-test
                                 'clajent.claude-control-test
                                 'clajent.claude-permission-test
                                 'clajent.work-test 'clajent.process-test
                                 'clajent.runtime-test 'clajent.toolbox-test
                                 'clajent.claude-options-test
                                 'clajent.codex-options-test
                                 'clajent.git-test 'clajent.gh-test 'clajent.config-test 'clajent.hook-test 'clajent.turn-hooks-test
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
                                 'clajent.cli-project-init-test 'clajent.cli-worktree-test
                                 'clajent.worktree-test
                                 'clajent.run-test 'clajent.context-test 'clajent.proc-test 'clajent.http-test 'clajent.rest-test 'clajent.cli-api-turns-test 'clajent.python-fixtures-test 'clajent.recall-test 'clajent.recall-followup-test 'clajent.recall-index-test 'clajent.recall-compressed-test 'clajent.history-test 'clajent.context-live-harness-test 'clajent.hermetic-test 'clajent.schedule-test 'clajent.schedule-recovery-test))]
    (run! #(.delete ^java.io.File %) (reverse (file-seq (java.io.File. receipts-root))))
    (shutdown-agents)
    (when (pos? (+ (:fail result) (:error result))) (System/exit 1))))
