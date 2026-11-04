(ns agent.test-runner
  (:require
   [clojure.test :as t]))

(def namespaces
  '[agent.model-test
    agent.schema-test
    agent.events-test
    agent.registry-test
    agent.rpc-test
    agent.sessions-test
    agent.client-test
    agent.tasks-test
    agent.cli-test
    agent.mcp-test
    agent.plugin-test
    agent.tui-test
    agent.daemon-test])

(defn -main [& [pattern]]
  (let [selected (cond->> namespaces pattern (filter #(re-find (re-pattern pattern) (str %))))]
    (apply require selected)
    (let [{:keys [fail error]} (apply t/run-tests selected)]
      (shutdown-agents)
      (System/exit (if (zero? (+ fail error)) 0 1)))))
