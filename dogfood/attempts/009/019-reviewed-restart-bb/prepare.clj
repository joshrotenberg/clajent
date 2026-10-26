(ns dogfood.prepare-recovery-reuse
  (:require [clojure.java.io :as io]))
(load-file "dogfood/workflows/integrate_pr.clj")
(defn -main [attempt output runtime]
  (let [target (.getCanonicalPath (io/file "."))]
    (assert (not (.exists (io/file output))))
    (dogfood.integrate-pr/save! output
      {:id (clojure.string/replace attempt "/" "-") :attempt-dir (str target "/dogfood/attempts/" attempt)
       :runtime (keyword runtime) :skill-paths ["dogfood/skills/clajent/task.edn" "dogfood/skills/clajent/proc.edn" "dogfood/skills/clajent/skills.edn" "dogfood/skills/clajent/schedule.edn"] :previous-attempts ["004/007-final-review" "009/001-focused" "009/002-focused" "009/003-focused" "009/004-restart-bb" "009/005-focused" "009/011-contract-regressions" "009/012-focused" "009/016-review" "009/017-review-regressions" "009/018-focused"]
       :lessons ["dogfood/attempts/004/007-final-review/lessons.md" "dogfood/attempts/009/001-focused/lessons.md"
                 "dogfood/attempts/009/002-focused/lessons.md" "dogfood/attempts/009/003-focused/lessons.md" "dogfood/attempts/009/004-restart-bb/lessons.md" "dogfood/attempts/009/005-focused/lessons.md" "dogfood/attempts/009/011-contract-regressions/lessons.md" "dogfood/attempts/009/012-focused/lessons.md" "dogfood/attempts/009/016-review/lessons.md" "dogfood/attempts/009/018-focused/lessons.md"]})))
