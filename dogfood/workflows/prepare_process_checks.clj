(ns dogfood.prepare-process-checks
  "Save explicit process-owned full-check inputs; loading starts no work."
  (:require [clojure.java.io :as io] [clojure.string :as str] [clajent.git :as git]))
(load-file "dogfood/workflows/integrate_pr.clj")
(defn -main [attempt output]
  (let [target (.getCanonicalPath (io/file ".")) id (str/replace attempt "/" "-")
        bb-id (str id "-bb") jvm-id (str id "-jvm")
        input {:id id :attempt-dir (str target "/dogfood/attempts/" attempt)
               :base (git/resolve-commit target "origin/main")
               :previous-attempts ["007/011-review" "007/012-regressions" "007/013-regressions" "007/014-regressions"]
               :skill-paths ["dogfood/skills/clajent/task.edn" "dogfood/skills/clajent/context.edn"]
               :lessons ["dogfood/attempts/007/011-review/lessons.md" "dogfood/attempts/007/014-regressions/lessons.md"]
               :commands [{:key :bb-suite :argv ["bb" (str "-Dclajent.test.command-id=" bb-id) "test"]
                           :expect-runtime :bb :command-id bb-id}
                          {:key :jvm-suite :argv ["clojure" "-Srepro" (str "-J-Dclajent.test.command-id=" jvm-id) "-M:test"]
                           :expect-runtime :jvm :command-id jvm-id}
                          {:key :bb-example :argv ["bb" "-m" "clajent.process-example" target]}
                          {:key :jvm-example :argv ["clojure" "-Srepro" "-M:repl" "-m" "clajent.process-example" target]}
                          {:key :jvm-diagnostic :argv ["clojure" "-Srepro" "-M" "-e"
                                                     (str "(load-file \"dogfood/workflows/probe_throwable_message.clj\") "
                                                          "(dogfood.probe-throwable-message/-main " (pr-str target) ")")]}]}]
    (assert (not (.exists (io/file output))))
    (dogfood.integrate-pr/save! output input)
    (prn {:prepared output})))
