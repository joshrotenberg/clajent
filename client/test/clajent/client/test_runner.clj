(ns clajent.client.test-runner
  "Runs the client suite: bb test [ns-regex]."
  (:require
   [clojure.test :as t]))

(def namespaces
  '[clajent.client-test
    clajent.client.load-test])

(defn -main [& [pattern]]
  (let [selected (cond->> namespaces pattern (filter #(re-find (re-pattern pattern) (str %))))]
    (apply require selected)
    (let [{:keys [fail error]} (apply t/run-tests selected)]
      (shutdown-agents)
      (System/exit (if (zero? (+ fail error)) 0 1)))))
