(require '[clojure.edn :as edn] '[clojure.java.io :as io] '[clajent.git :as git] '[clajent.skills :as skills])
(load-file "dogfood/workflows/integrate_pr.clj")
(let [p "dogfood/skills/clajent/schedule.edn" old (slurp p :encoding "UTF-8") d (edn/read-string old)
      archive "dogfood/skills/versions/clajent/schedule/1.edn"
      revised (-> d (assoc :version 2)
                  (update :pitfalls conj "Reconcile is a pure evidence check; do not create a new history envelope just to validate it."
                          "Checkpoint ordering is structural and independent of caller printer bindings.")
                  (assoc-in [:provenance :library-revision] (git/resolve-commit (.getCanonicalPath (io/file ".")) "HEAD"))
                  (assoc-in [:provenance :source-sha256] (into {} (map (fn [p] [p (dogfood.integrate-pr/sha (slurp p))]) ["src/clajent/schedule.clj" "src/clajent/internal/schedule_store.clj"])))
                  (update-in [:provenance :sources] conj "dogfood/attempts/009/011-contract-regressions/lessons.md" "dogfood/attempts/009/012-focused/lessons.md")
                  (update-in [:provenance :observed-usage-attempts] into ["009/011-contract-regressions" "009/012-focused"]))]
  (assert (= 1 (:version d))) (assert (not (.exists (io/file archive))))
  (io/make-parents archive) (spit archive old :encoding "UTF-8")
  (assert (:valid? (skills/validate revised)))
  (dogfood.integrate-pr/save! p revised)
  (println :schedule-v1-preserved-and-v2-published))
