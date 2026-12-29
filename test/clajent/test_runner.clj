(ns clajent.test-runner
  (:require [clojure.test :as test]
            [clajent.python-fixtures :as python]
            clajent.layout-test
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
            clajent.process-test
            clajent.runtime-test
            clajent.claude-options-test
            clajent.codex-options-test
            clajent.python-fixtures-test
            clajent.context-live-harness-test
            clajent.hermetic-test))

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
  (let [result (test/run-tests 'clajent.layout-test
                               'clajent.common-control-live-harness-test
                               'clajent.public-session-test
                               'clajent.session-capabilities-test
                               'clajent.turn-snapshot-test
                               'clajent.session-observation-test
                               'clajent.session-root-observation-test
                               'clajent.session-callback-test
                               'clajent.common-live-harness-test
                               'clajent.session-control-test
                               'clajent.session-result-test
                               'clajent.session-turn-test
                               'clajent.session-queue-test
                               'clajent.turn-request-test
                               'clajent.session-data-test
                               'clajent.session-test
                               'clajent.codex-initialize-test
                               'clajent.session-request-test
                               'clajent.codex-structured-live-harness-test
                               'clajent.codex-queue-selection-test
                               'clajent.codex-queue-mutation-test
                               'clajent.codex-queue-control-test
                               'clajent.codex-queue-observe-test
                               'clajent.codex-queue-live-harness-test
                               'clajent.codex-interrupt-live-harness-test
                               'clajent.codex-steer-live-harness-test
                               'clajent.control-live-harness-test
                               'clajent.continuation-live-harness-test
                               'clajent.managed-live-harness-test
                               'clajent.live-harness-test
                               'clajent.request-test
                               'clajent.evidence-test
                               'clajent.jsonl-test
                               'clajent.artifact-test
                               'clajent.codex-rpc-test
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
                               'clajent.process-test
                               'clajent.runtime-test
                               'clajent.claude-options-test
                               'clajent.codex-options-test
                               'clajent.python-fixtures-test
                               'clajent.context-live-harness-test
                               'clajent.hermetic-test)]
    (shutdown-agents)
    (when (pos? (+ (:fail result) (:error result))) (System/exit 1))))
