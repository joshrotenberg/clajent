(ns clajent.protocol.test-runner
  "Runs the protocol suite: bb test [ns-regex]."
  (:require
   [clojure.test :as t]))

(def namespaces
  '[clajent.protocol.model-test
    clajent.protocol.schema-test])

(defn -main [& [pattern]]
  (let [selected (cond->> namespaces pattern (filter #(re-find (re-pattern pattern) (str %))))]
    (apply require selected)
    (let [{:keys [fail error]} (apply t/run-tests selected)]
      (shutdown-agents)
      (System/exit (if (zero? (+ fail error)) 0 1)))))
