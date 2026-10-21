(ns dogfood.prepare-skills-checks
  "Prepare issue11 inputs for the saved public Clajent check workflow. Passive load."
  (:require [clojure.java.io :as io] [clojure.string :as str] [clajent.git :as git]))
(load-file "dogfood/workflows/integrate_pr.clj")
(defn -main [attempt output kind]
  (let [target (.getCanonicalPath (io/file ".")) id (str/replace attempt "/" "-")
        expr "(require 'clajent.skills-test) (let [r (clojure.test/run-tests 'clajent.skills-test)] (shutdown-agents) (System/exit (if (zero? (+ (:fail r) (:error r))) 0 1)))"
        focused [{:key :bb-focused :argv ["bb" "-e" expr]}
                 {:key :jvm-focused :argv ["clojure" "-Srepro" "-Sdeps" "{:paths [\"src\" \"test\" \"examples\"]}" "-M" "-e" expr]}]
        full [{:key :bb-suite :argv ["bb" (str "-Dclajent.test.command-id=" id "-bb") "test"] :expect-runtime :bb :command-id (str id "-bb")}
              {:key :jvm-suite :argv ["clojure" "-Srepro" (str "-J-Dclajent.test.command-id=" id "-jvm") "-M:test"] :expect-runtime :jvm :command-id (str id "-jvm")}
              {:key :bb-example :argv ["bb" "-m" "clajent.skills-example" target]}
              {:key :jvm-example :argv ["clojure" "-Srepro" "-M:repl" "-m" "clajent.skills-example" target]}]
        input {:issue 11 :id id :attempt-dir (str target "/dogfood/attempts/" attempt)
               :goal "Verify explicit namespace skills through ordinary Clajent checks"
               :base (git/resolve-commit target "origin/main")
               :previous-attempts ["008/042-review" "008/041-verification" "008/038-focused"]
               :skill-paths ["dogfood/skills/clajent/task.edn" "dogfood/skills/clajent/context.edn" "dogfood/skills/clajent/proc.edn"]
               :lessons ["dogfood/attempts/008/042-review/lessons.md" "dogfood/attempts/008/041-verification/lessons.md" "dogfood/attempts/008/038-focused/lessons.md"]
               :commands (case kind "focused" focused "full" full)}]
    (assert (not (.exists (io/file output))))
    (dogfood.integrate-pr/save! output input)
    (prn {:prepared output})))
