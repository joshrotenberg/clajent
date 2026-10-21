(ns dogfood.prepare-recovery-checks
  "Prepare fresh issue9 process-owned check inputs; loading is passive."
  (:require [clojure.java.io :as io] [clojure.string :as str] [clajent.git :as git]))
(load-file "dogfood/workflows/integrate_pr.clj")
(defn -main [attempt output kind]
  (let [target (.getCanonicalPath (io/file ".")) id (str/replace attempt "/" "-")
        expr "(require 'clajent.schedule-test 'clajent.schedule-recovery-test) (let [r (clojure.test/run-tests 'clajent.schedule-test 'clajent.schedule-recovery-test)] (shutdown-agents) (System/exit (if (zero? (+ (:fail r) (:error r))) 0 1)))"
        focused [{:key :bb-focused :argv ["bb" "-e" expr]}
                 {:key :jvm-focused :argv ["clojure" "-Srepro" "-Sdeps" "{:paths [\"src\" \"test\" \"examples\"]}" "-M" "-e" expr]}]
        full [{:key :bb-suite :argv ["bb" (str "-Dclajent.test.command-id=" id "-bb") "test"] :expect-runtime :bb :command-id (str id "-bb")}
              {:key :jvm-suite :argv ["clojure" "-Srepro" (str "-J-Dclajent.test.command-id=" id "-jvm") "-M:test"] :expect-runtime :jvm :command-id (str id "-jvm")}
              {:key :bb-example :argv ["bb" "-m" "clajent.recovery-example"]}
              {:key :jvm-example :argv ["clojure" "-Srepro" "-M:repl" "-m" "clajent.recovery-example"]}]
        lessons (cond-> ["dogfood/attempts/004/007-final-review/lessons.md" "dogfood/attempts/011/013-boundary-verification/lessons.md" "dogfood/attempts/009/005-focused/lessons.md" "dogfood/attempts/009/008-history-restart-bb/lessons.md" "dogfood/attempts/009/009-history-restart-jvm/lessons.md" "dogfood/attempts/009/012-focused/lessons.md" "dogfood/attempts/009/013-final-restart-bb/lessons.md" "dogfood/attempts/009/014-final-restart-jvm/lessons.md" "dogfood/attempts/009/016-review/lessons.md" "dogfood/attempts/009/018-focused/lessons.md" "dogfood/attempts/009/019-reviewed-restart-bb/lessons.md" "dogfood/attempts/009/020-reviewed-restart-jvm/lessons.md"]
                  (.exists (io/file "dogfood/attempts/009/001-focused/lessons.md")) (conj "dogfood/attempts/009/001-focused/lessons.md"))
        input {:issue 9 :id id :attempt-dir (str target "/dogfood/attempts/" attempt)
               :goal "Verify bounded passive scheduler restoration and explicit reconciliation"
               :base (git/resolve-commit target "origin/main")
               :previous-attempts ["004/007-final-review" "011/013-boundary-verification" "009/005-focused" "009/008-history-restart-bb" "009/009-history-restart-jvm" "009/011-contract-regressions" "009/012-focused" "009/013-final-restart-bb" "009/014-final-restart-jvm" "009/016-review" "009/017-review-regressions" "009/018-focused" "009/019-reviewed-restart-bb" "009/020-reviewed-restart-jvm"]
               :skill-paths ["dogfood/skills/clajent/task.edn" "dogfood/skills/clajent/skills.edn" "dogfood/skills/clajent/proc.edn" "dogfood/skills/clajent/schedule.edn"]
               :lessons lessons :commands (case kind "focused" focused "full" full)}]
    (assert (not (.exists (io/file output))))
    (dogfood.integrate-pr/save! output input)
    (prn {:prepared output})))
