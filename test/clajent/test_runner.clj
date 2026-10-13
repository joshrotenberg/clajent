(ns clajent.test-runner
  (:require [clojure.test :as test]
            clajent.codex-queue-selection-test
            clajent.codex-queue-mutation-test
            clajent.codex-queue-control-test
            clajent.codex-queue-observe-test
            clajent.codex-queue-live-harness-test
            clajent.codex-interrupt-live-harness-test
            clajent.codex-steer-live-harness-test
            clajent.control-live-harness-test
            clajent.continuation-live-harness-test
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
  (let [result (test/run-tests 'clajent.codex-queue-selection-test 'clajent.codex-queue-mutation-test 'clajent.codex-queue-control-test 'clajent.codex-queue-observe-test 'clajent.codex-queue-live-harness-test 'clajent.codex-interrupt-live-harness-test 'clajent.codex-steer-live-harness-test 'clajent.control-live-harness-test 'clajent.continuation-live-harness-test 'clajent.managed-live-harness-test 'clajent.live-harness-test 'clajent.request-test 'clajent.evidence-test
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
                               'clajent.codex-options-test)]
    (shutdown-agents)
    (when (pos? (+ (:fail result) (:error result))) (System/exit 1))))
