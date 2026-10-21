(ns dogfood.verify-skill-plan
  "Explicit data/reference checks; loading launches no work."
  (:require [clajent.internal.toolkit :as t] [clajent.git :as git] [clojure.java.io :as io]
            [clojure.string :as str]))
(defn check!
  ([value] (check! value "Skill plan validation failed"))
  ([value message] (when-not value (throw (ex-info message {})))))
(defn -main []
  (doseq [path ["dogfood/templates/attempt.edn" "dogfood/skills/clajent/task.edn"
               "dogfood/skills/versions/clajent/task/1.edn"
               "dogfood/skills/versions/clajent/task/2.edn"
               "dogfood/skills/versions/clajent/task/3.edn"]]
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
  (check! (= (slurp "dogfood/skills/clajent/task.edn")
             (slurp "dogfood/skills/versions/clajent/task/3.edn")))
  (doseq [path ["dogfood/workflows/integrate_pr.clj" "dogfood/workflows/agent_attempt.clj"]]
    (git/git (.getCanonicalPath (io/file ".")) "cat-file" "-e"
             (str "74ad17f6d343447ddc9e323cd3851f200fade542:" path)))
  (check! (not (str/includes? (slurp "dogfood/attempts/README.md")
                             "There are no real product attempts here yet")))
  (check! (not (.exists (io/file "src/clajent/skills.clj"))))
  (prn {:runtime (if (System/getProperty "babashka.version") :bb :jvm)
        :task-skill-and-references :passed :skills-runtime :not-implemented}))
