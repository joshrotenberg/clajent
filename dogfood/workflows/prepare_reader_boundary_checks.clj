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
(load-file "dogfood/workflows/prepare_skills_checks.clj")
(defn prepare-tests! [attempt kind path]
  (let [target (.getCanonicalPath (io/file "."))
        directory (str target "/dogfood/attempts/" attempt)]
    (when (= kind "full")
      (let [prior (dogfood.agent-attempt/read! "dogfood/attempts/executable-work/002/007-focused/raw/root.edn")]
        (assert (= :completed (:status prior)))
        (assert (= (get-in prior [:value :candidate-files]) (dogfood.integrate-pr/fingerprints target)))
        (assert (empty? (git/git target "diff" "HEAD" "--" "src" "test" "examples" "deps.edn" "bb.edn")))))
    (dogfood.prepare-skills-checks/-main attempt path (if (= kind "full") "full" "focused"))
    (let [input (dogfood.agent-attempt/read! path)
          fixture-hash (dogfood.agent-attempt/sha (slurp "dogfood/workflows/reader_boundary_probe.clj"))
          compare-hash (dogfood.agent-attempt/sha (slurp "dogfood/workflows/compare_reader_catalog.clj"))
          extras (when (= kind "focused")
                   (vec (for [runtime [:bb :jvm] mode ["reader" "guidance" "catalog"]]
                          (let [id (str attempt "-" (name runtime) "-" mode)
                                output (str directory "/raw/" (name runtime) "-" mode "-facts.edn")
                                expr (str "(do (prn {:test-runtime " (pr-str runtime) " :command-id " (pr-str id) "}) "
                                          "(load-file \"dogfood/workflows/agent_attempt.clj\") "
                                          "(assert (= " (pr-str fixture-hash) " (dogfood.agent-attempt/sha (slurp \"dogfood/workflows/reader_boundary_probe.clj\")))) "
                                          "(assert (= " (pr-str compare-hash) " (dogfood.agent-attempt/sha (slurp \"dogfood/workflows/compare_reader_catalog.clj\")))) "
                                          (if (= mode "catalog")
                                            (str "(load-file \"dogfood/workflows/compare_reader_catalog.clj\") "
                                                 "(dogfood.compare-reader-catalog/-main "
                                                 (pr-str (str "dogfood/attempts/executable-work/002/010-catalog-baseline/raw/" (name runtime) "-facts.edn")) " " (pr-str output) ") ")
                                            (str "(load-file \"dogfood/workflows/reader_boundary_probe.clj\") "
                                                 "(dogfood.reader-boundary-probe/-main " (pr-str mode) " " (pr-str output) ") "))
                                          "(shutdown-agents))")
                                argv (if (= runtime :bb) ["bb" "-e" expr]
                                         ["clojure" "-Srepro" "-Sdeps" "{:paths [\"src\" \"test\" \"examples\"]}" "-M" "-e" expr])]
                            {:key (keyword (str (name runtime) "-" mode)) :argv argv :expect-runtime runtime :command-id id}))))]
      (dogfood.agent-attempt/save! path
        (-> input
            (update :commands (fn [commands]
                                (mapv #(update % :argv
                                               (fn [argv]
                                                 (update argv (dec (count argv))
                                                   (fn [expr]
                                                     (clojure.string/replace expr
                                                       "(let [r (clojure.test/run-tests"
                                                       "(doseq [n '[clajent.skills-test/reader-preflight-ends-comments-at-lf-or-cr clajent.skills-test/reader-preflight-admits-only-direct-bounded-namespace-map-headers clajent.skills-test/valid-definitions-survive-comment-terminators-and-namespaced-maps]] (assert (:test (meta (resolve n))) (str n))) (let [r (clojure.test/run-tests"))))) commands)))
            (assoc :goal (str "Round2 " kind " checks of the actual reader candidate")
                   :fixture-pin {:path "dogfood/workflows/reader_boundary_probe.clj" :sha256 fixture-hash})
            (update :commands into extras)
            (update :lessons into ["dogfood/attempts/executable-work/002/004-requirements/lessons.md"
                                  "dogfood/attempts/executable-work/002/005-proposal/lessons.md"]))))))
(defn summarize! [attempt]
  (let [d (str "dogfood/attempts/" attempt) root (dogfood.agent-attempt/read! (str d "/raw/root.edn"))
        m (dogfood.agent-attempt/read! (str d "/attempt.edn"))
        target (.getCanonicalPath (io/file "."))]
    (assert (= :completed (:status root)))
    (assert (= :checks-passed (get-in root [:value :state])))
    (doseq [c (get-in root [:value :checks])]
      (assert (:passed? c)) (assert (= :completed (get-in c [:cleanup :status])))
      (assert (every? #(and (get-in c [% :eof?]) (not (get-in c [% :truncated?]))) [:stdout :stderr])))
    (let [summary {:actual-tested-commit (get-in m [:target :revision])
                   :protected-file-count (count (get-in root [:value :candidate-files]))
                   :protected-tree-sha256 (dogfood.integrate-pr/sha
                                           (git/git target "ls-tree" "-r" (get-in m [:target :revision]) "--" "src" "test" "examples" "deps.edn" "bb.edn"))
                   :root-sha256 (dogfood.integrate-pr/sha (slurp (str d "/raw/root.edn")))
                   :checks (mapv (fn [c]
                                   (assoc (select-keys c [:key :passed? :reported-runtime :process])
                                          :cleanup (get-in c [:cleanup :status])
                                          :stdout (select-keys (:stdout c) [:eof? :truncated?])
                                          :stderr (select-keys (:stderr c) [:eof? :truncated?])
                                          :suite-counts (last (re-seq #"Ran (\d+) tests containing (\d+) assertions" (slurp (str d "/raw/" (name (:key c)) ".stdout"))))))
                                 (get-in root [:value :checks]))}]
      (dogfood.agent-attempt/save! (str d "/summary.edn") summary)
      (prn summary))))
