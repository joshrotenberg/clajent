(ns clajent.kernel.test-runner
  "Runs the kernel suite: bb test [ns-regex]."
  (:require
   [clojure.test :as t]))

(def namespaces
  '[clajent.kernel.events-test
    clajent.kernel.registry-test
    clajent.kernel.rpc-test
    clajent.kernel.sessions-test
    clajent.kernel.tasks-test
    clajent.kernel.daemon-test])

(defn -main [& [pattern]]
  (let [selected (cond->> namespaces pattern (filter #(re-find (re-pattern pattern) (str %))))]
    (apply require selected)
    (let [{:keys [fail error]} (apply t/run-tests selected)]
      (shutdown-agents)
      (System/exit (if (zero? (+ fail error)) 0 1)))))
