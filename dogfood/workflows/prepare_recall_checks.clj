(ns dogfood.prepare-recall-checks
  "Prepare explicit issue8 process-owned check inputs; passive on load."
  (:require [clojure.java.io :as io] [clojure.string :as str] [clajent.git :as git]))
(load-file "dogfood/workflows/integrate_pr.clj")
(defn -main [attempt output kind]
  (let [target (.getCanonicalPath (io/file ".")) id (str/replace attempt "/" "-")
        expr "(require 'clajent.recall-test 'clajent.recall-followup-test) (let [r (clojure.test/run-tests 'clajent.recall-test 'clajent.recall-followup-test)] (shutdown-agents) (System/exit (if (zero? (+ (:fail r) (:error r))) 0 1)))"
        focused [{:key :bb-focused :argv ["bb" "-e" expr]}
                 {:key :jvm-focused :argv ["clojure" "-Srepro" "-Sdeps" "{:paths [\"src\" \"test\" \"examples\"]}" "-M" "-e" expr]}]
        full [{:key :bb-suite :argv ["bb" (str "-Dclajent.test.command-id=" id "-bb") "test"]
               :expect-runtime :bb :command-id (str id "-bb")}
              {:key :jvm-suite :argv ["clojure" "-Srepro" (str "-J-Dclajent.test.command-id=" id "-jvm") "-M:test"]
               :expect-runtime :jvm :command-id (str id "-jvm")}
              {:key :bb-example :argv ["bb" "-m" "clajent.recall-example" target]}
              {:key :jvm-example :argv ["clojure" "-Srepro" "-M:repl" "-m" "clajent.recall-example" target]}]
        input {:issue 8 :id id :attempt-dir (str target "/dogfood/attempts/" attempt)
               :goal "Finish issue8 compressed recall and retained review findings through Clajent"
               :base (git/resolve-commit target "origin/main")
               :previous-attempts ["008/020-review" "008/024-memory-focused" "008/025-compressed-bb" "008/026-compressed-jvm"]
               :skill-paths ["dogfood/skills/clajent/proc.edn" "dogfood/skills/clajent/context.edn" "dogfood/skills/clajent/recall.edn"]
               :lessons ["dogfood/attempts/008/024-memory-focused/lessons.md" "dogfood/attempts/008/025-compressed-bb/lessons.md"]
               :commands (case kind "focused" focused "full" full)}]
    (assert (not (.exists (io/file output))))
    (dogfood.integrate-pr/save! output input)
    (prn {:prepared output})))
