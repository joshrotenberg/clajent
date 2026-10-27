(ns dogfood.prepare-registration-checks
  (:require [clajent.git :as git] [clojure.java.io :as io] [clojure.string :as str]))
(load-file "dogfood/workflows/agent_attempt.clj")
(load-file "dogfood/workflows/prepare_skills_checks.clj")
(def lessons ["dogfood/attempts/executable-work/002/lessons.md"
              "dogfood/attempts/executable-work/002/007-focused/lessons.md"
              "dogfood/attempts/009/049-caller-steered-host-delivery/lessons.md"])
(defn witness-commands [attempt kinds]
  (let [directory (str (.getCanonicalPath (io/file ".")) "/dogfood/attempts/" attempt)
        helpers {"selection" ["dogfood/workflows/registration_selection_probe.clj" "dogfood.registration-selection-probe"]
                 "guard" ["dogfood/workflows/registration_guard_probe.clj" "dogfood.registration-guard-probe"]
                 "scope" ["dogfood/workflows/registration_scope_probe.clj" "dogfood.registration-scope-probe"]}
        pins (into {} (map (fn [p] [p (dogfood.agent-attempt/sha (slurp p))])
                           (concat ["dogfood/workflows/test_registration_probe.clj" "dogfood/workflows/agent_attempt.clj"] (map first (vals helpers)))))]
    (vec (for [runtime [:bb :jvm] kind kinds]
           (let [[file ns] (helpers kind) id (str attempt "-" (name runtime) "-" kind)
                 expr (str "(do (prn {:test-runtime " (pr-str runtime) " :command-id " (pr-str id) "}) "
                           "(load-file \"dogfood/workflows/agent_attempt.clj\") "
                           "(doseq [[p h] " (pr-str pins) "] (assert (= h (dogfood.agent-attempt/sha (slurp p))))) "
                           "(load-file " (pr-str file) ") (" ns "/-main " (pr-str (str directory "/raw/" (name runtime) "-" kind "-facts.edn")) ") (shutdown-agents))")]
             {:key (keyword (str (name runtime) "-" kind)) :command-id id :expect-runtime runtime
              :argv (if (= runtime :bb) ["bb" "-e" expr] ["clojure" "-Srepro" "-Sdeps" "{:paths [\"src\" \"test\" \"examples\"]}" "-M" "-e" expr])})))))
(defn prepare! [attempt kind output]
  (let [target (.getCanonicalPath (io/file ".")) directory (str target "/dogfood/attempts/" attempt)
        selection? (= kind "selection")
        fixture (if selection? "dogfood/workflows/registration_selection_probe.clj" "dogfood/workflows/test_registration_probe.clj")
        sha (dogfood.agent-attempt/sha (slurp fixture))
        commands (mapv (fn [runtime]
                         (let [id (str attempt "-" (name runtime))
                               expr (str "(do (prn {:test-runtime " (pr-str runtime) " :command-id " (pr-str id) "}) "
                                         "(load-file \"dogfood/workflows/agent_attempt.clj\") "
                                         "(assert (= " (pr-str sha) " (dogfood.agent-attempt/sha (slurp " (pr-str fixture) ")))) "
                                         "(load-file " (pr-str fixture) ") "
                                         "(" (if selection? "dogfood.registration-selection-probe" "dogfood.test-registration-probe") "/-main " (pr-str (str directory "/raw/" (name runtime) "-facts.edn")) ") (shutdown-agents))")]
                           {:key (keyword (str (name runtime) "-registration"))
                            :argv (if (= runtime :bb) ["bb" "-e" expr]
                                      ["clojure" "-Srepro" "-Sdeps" "{:paths [\"src\" \"test\" \"examples\"]}" "-M" "-e" expr])
                            :expect-runtime runtime :command-id id})) [:bb :jvm])
        full (when (= kind "full")
               (let [prior (dogfood.agent-attempt/read! "dogfood/attempts/executable-work/003/004-focused/raw/root.edn")]
                 (assert (= :completed (:status prior)))
                 (assert (= (get-in prior [:value :candidate-files]) (dogfood.integrate-pr/fingerprints target)))
                 (assert (empty? (git/git target "diff" "HEAD" "--" "src" "test" "examples" "deps.edn" "bb.edn")))
                 (dogfood.prepare-skills-checks/-main attempt output "full")
                 (:commands (dogfood.agent-attempt/read! output))))
        input {:issue 25 :id (str/replace attempt "/" "-") :attempt-dir directory
               :goal (str "Round3 " kind " registration/coverage checks") :base (git/resolve-commit target "origin/main")
               :fixture-pin {:path fixture :sha256 sha}
               :previous-attempts ["executable-work/002/008-verification" "executable-work/002/009-review"]
               :skill-paths ["dogfood/skills/clajent/task.edn" "dogfood/skills/clajent/proc.edn" "dogfood/skills/clajent/skills.edn"]
               :lessons lessons :commands (vec (concat commands full
                                                       (case kind "focused" (witness-commands attempt ["selection" "guard" "scope"])
                                                                  "full" (witness-commands attempt ["scope"]) [])))}]
    (when-not (= kind "full") (assert (not (.exists (io/file output)))))
    (dogfood.agent-attempt/save! output input)))
