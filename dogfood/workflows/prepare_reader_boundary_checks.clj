(ns dogfood.prepare-reader-boundary-checks)
(require '[clojure.java.io :as io] '[clajent.git :as git])
(load-file "dogfood/workflows/agent_attempt.clj")
(defn prepare! [attempt mode path]
  (let [target (.getCanonicalPath (io/file ".")) directory (str target "/dogfood/attempts/" attempt)
        expr (fn [runtime]
               (str "(do (prn {:test-runtime " (pr-str runtime) " :command-id " (pr-str (str attempt "-" (name runtime))) "}) "
                    "(load-file \"dogfood/workflows/agent_attempt.clj\") "
                    "(assert (= " (pr-str (dogfood.agent-attempt/sha (slurp "dogfood/workflows/reader_boundary_probe.clj"))) " (dogfood.agent-attempt/sha (slurp \"dogfood/workflows/reader_boundary_probe.clj\")))) "
                    "(load-file \"dogfood/workflows/reader_boundary_probe.clj\") "
                    "(dogfood.reader-boundary-probe/-main " (pr-str mode) " "
                    (pr-str (str directory "/raw/" (name runtime) "-facts.edn")) ") (shutdown-agents))"))
        input {:issue 11 :id (clojure.string/replace attempt "/" "-") :attempt-dir directory
               :goal (str "Round2 " mode " baseline before source changes") :base (git/resolve-commit target "origin/main")
               :fixture-pin {:path "dogfood/workflows/reader_boundary_probe.clj" :sha256 (dogfood.agent-attempt/sha (slurp "dogfood/workflows/reader_boundary_probe.clj"))}
               :previous-attempts ["009/039-review" "009/049-caller-steered-host-delivery" "009/051-evidence-audit" "009/056-revised-checkpoint-review"]
               :skill-paths ["dogfood/skills/clajent/task.edn" "dogfood/skills/clajent/proc.edn" "dogfood/skills/clajent/skills.edn"]
               :lessons ["dogfood/attempts/009/039-review/lessons.md" "dogfood/attempts/009/049-caller-steered-host-delivery/lessons.md"
                         "dogfood/attempts/009/051-evidence-audit/lessons.md" "dogfood/attempts/009/056-revised-checkpoint-review/lessons.md"]
               :commands [{:key :bb-probe :argv ["bb" "-e" (expr :bb)] :expect-runtime :bb :command-id (str attempt "-bb")}
                          {:key :jvm-probe :argv ["clojure" "-Srepro" "-Sdeps" "{:paths [\"src\" \"test\" \"examples\"]}" "-M" "-e" (expr :jvm)] :expect-runtime :jvm :command-id (str attempt "-jvm")}]}]
    (assert (not (.exists (io/file path))))
    (dogfood.agent-attempt/save! path input)))
