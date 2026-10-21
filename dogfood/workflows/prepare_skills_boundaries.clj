(ns dogfood.prepare-skills-boundaries
  "Prepare supplemental caller-boundary verification without replaying model work."
  (:require [clojure.java.io :as io] [clajent.git :as git]))
(load-file "dogfood/workflows/integrate_pr.clj")
(defn -main [attempt output]
  (let [target (.getCanonicalPath (io/file "."))
        probe "(load-file \"dogfood/workflows/probe_skills_bounds.clj\") (dogfood.probe-skills-bounds/-main)"
        seeds "(load-file \"dogfood/workflows/verify_skill_plan.clj\") (dogfood.verify-skill-plan/-main)"
        input {:issue 11 :id "011-013-boundary-verification"
               :attempt-dir (str target "/dogfood/attempts/" attempt)
               :goal "Close four approved-review lows: exact validation bounds, archived seeds, actual review guidance pins and conservative token contract"
               :base (git/resolve-commit target "origin/main")
               :previous-attempts ["011/008-focused" "011/009-runtime-bb" "011/011-verification" "011/012-review"]
               :skill-paths ["dogfood/skills/clajent/skills.edn" "dogfood/skills/clajent/task.edn" "dogfood/skills/clajent/context.edn" "dogfood/skills/clajent/proc.edn"]
               :lessons ["dogfood/attempts/011/012-review/lessons.md" "dogfood/attempts/011/008-focused/lessons.md" "dogfood/attempts/011/009-runtime-bb/lessons.md"]
               :commands [{:key :bb-bounds :argv ["bb" "-e" probe]}
                          {:key :jvm-bounds :argv ["clojure" "-Srepro" "-Sdeps" "{:paths [\"src\" \"test\" \"examples\"]}" "-M" "-e" (str probe " (shutdown-agents)")]}
                          {:key :bb-seeds :argv ["bb" "-e" seeds]}
                          {:key :jvm-seeds :argv ["clojure" "-Srepro" "-M:repl" "-e" (str seeds " (shutdown-agents)")]}]}]
    (assert (not (.exists (io/file output))))
    (dogfood.integrate-pr/save! output input)
    (prn {:prepared output})))
