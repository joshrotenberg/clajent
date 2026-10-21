(ns dogfood.verify-skill-plan
  "Current seed/reference and archived-byte checks; passive on load."
  (:require [clajent.internal.toolkit :as t] [clajent.git :as git] [clojure.java.io :as io]
            [clojure.string :as str]))
(defn check!
  ([value] (check! value "Skill plan validation failed"))
  ([value message] (when-not value (throw (ex-info message {})))))
(defn -main []
  (doseq [path ["dogfood/templates/attempt.edn" "dogfood/skills/clajent/task.edn"
               "dogfood/skills/versions/clajent/task/1.edn"
               "dogfood/skills/versions/clajent/task/2.edn"
               "dogfood/skills/versions/clajent/task/3.edn"
               "dogfood/skills/versions/clajent/task/4.edn" "dogfood/skills/clajent/run.edn"]]
    (check! (= 1 (count (t/read-values path)))))
  (doseq [skill-path ["dogfood/skills/clajent/task.edn"
                       "dogfood/skills/versions/clajent/task/3.edn"]
          :let [skill (first (t/read-values skill-path))]]
    (require (:namespace skill))
    (doseq [[operation facts] (:operations skill)]
      (check! (= (str (:namespace skill)) (namespace operation)))
      (check! (contains? (ns-publics (:namespace skill)) (symbol (name operation))))
      (doseq [{:keys [path var section]} (:examples facts)]
        (check! (.isFile (io/file path)))
        (when section
          (check! (re-find (re-pattern (str "(?m)^#{1,6}\\s+" (java.util.regex.Pattern/quote section) "\\s*$"))
                          (slurp path))))
        (when var
          (require (symbol (namespace var)))
          (check! (resolve var)))))
    (doseq [path (get-in skill [:provenance :sources])]
      (check! (.isFile (io/file path)))))
  (doseq [path ["docs/SKILLS.md" "dogfood/README.md" "dogfood/attempts/README.md"]
          [_ link] (re-seq #"\]\(([^)]+)\)" (slurp path))
          :when (not (re-find #"^(?:https?:|#)" link))]
    (check! (.exists (io/file (.getParentFile (io/file path)) (first (str/split link #"#"))))
            (str path " -> " link)))
  (check! (= (slurp "dogfood/skills/versions/clajent/task/1.edn")
             (git/git (.getCanonicalPath (io/file ".")) "show"
                      "a3ca6253b22b57af2fea08bde3380b8db58597f3:dogfood/skills/clajent/task.edn")))
  (check! (= (slurp "dogfood/skills/versions/clajent/task/2.edn")
             (git/git (.getCanonicalPath (io/file ".")) "show"
                      "c09d2cc:dogfood/skills/clajent/task.edn")))
  (check! (= (slurp "dogfood/skills/versions/clajent/task/4.edn")
             (git/git (.getCanonicalPath (io/file ".")) "show" "c1259d374de91abb3688c615a8eaec6c2a034574:dogfood/skills/clajent/task.edn")))
  (check! (= (slurp "dogfood/skills/versions/clajent/git/3.edn")
             (git/git (.getCanonicalPath (io/file ".")) "show"
                      "c1259d374de91abb3688c615a8eaec6c2a034574:dogfood/skills/clajent/git.edn")))
  (doseq [path ["dogfood/workflows/integrate_pr.clj" "dogfood/workflows/agent_attempt.clj"]]
    (git/git (.getCanonicalPath (io/file ".")) "cat-file" "-e"
             (str "74ad17f6d343447ddc9e323cd3851f200fade542:" path)))
  (check! (not (str/includes? (slurp "dogfood/attempts/README.md")
                             "There are no real product attempts here yet")))
  (check! (.isFile (io/file "src/clajent/skills.clj")))
  (require (quote clajent.skills))
  (doseq [target (quote [clajent.run clajent.task clajent.git clajent.skills])]
    ((requiring-resolve (quote clajent.skills/read-catalog))
     (.getCanonicalPath (io/file "dogfood/skills")) target {}))
  (prn {:runtime (if (System/getProperty "babashka.version") :bb :jvm)
        :task-skill-and-references :passed :skills-runtime :explicitly-validated}))
