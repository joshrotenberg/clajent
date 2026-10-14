(ns lab.test-runner
  (:require [clojure.test :as t]
            lab.attention-test lab.turn-context-test lab.context-snapshot-test
            lab.context-preview-test lab.project-context-test lab.project-lead-test
            lab.clajent-project-test lab.dashboard-test lab.code-candidate-test lab.code-checks-test lab.code-work-test lab.code-runtime-test
            lab.code-format-test lab.code-history-test))

(defn -main [& _]
  (let [result (t/run-tests 'lab.attention-test 'lab.turn-context-test
                            'lab.context-snapshot-test 'lab.context-preview-test
                            'lab.project-context-test 'lab.project-lead-test
                            'lab.clajent-project-test 'lab.dashboard-test 'lab.code-candidate-test 'lab.code-checks-test 'lab.code-work-test 'lab.code-runtime-test
                            'lab.code-format-test 'lab.code-history-test)]
    (shutdown-agents)
    (System/exit (if (zero? (+ (:fail result) (:error result))) 0 1))))
