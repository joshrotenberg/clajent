(require '[clojure.edn :as edn] '[clojure.java.io :as io] '[clajent.git :as git] '[clajent.skills :as skills])
(load-file "dogfood/workflows/integrate_pr.clj")
(let [p "dogfood/skills/clajent/schedule.edn" old (slurp p :encoding "UTF-8") d (edn/read-string old)
      archive "dogfood/skills/versions/clajent/schedule/2.edn"
      revised (-> d (assoc :version 3)
                  (update :pitfalls conj "Register paused and checkpoint/save before enabling if durability is required: add! accepts broader local-work input data."
                          "Checkpoint diagnostics summarize class/message and explicitly omit exception data; retain full errors in original results/history."
                          "Reconciliation bounds only consumed summary fields; unrelated result values/tasks are not evidence."
                          "Checkpoints retain the latest run, not an acknowledgement ledger. Keep older immutable unknown checkpoints/history; a new run never settles an older unknown.")
                  (assoc-in [:provenance :library-revision] (git/resolve-commit (.getCanonicalPath (io/file ".")) "HEAD"))
                  (assoc-in [:provenance :source-sha256] (into {} (map (fn [p] [p (dogfood.integrate-pr/sha (slurp p))]) ["src/clajent/schedule.clj" "src/clajent/internal/schedule_store.clj"])))
                  (update-in [:provenance :sources] conj "dogfood/attempts/009/016-review/lessons.md" "dogfood/attempts/009/017-review-regressions/lessons.md" "dogfood/attempts/009/018-focused/lessons.md")
                  (update-in [:provenance :observed-usage-attempts] into ["009/017-review-regressions" "009/018-focused"]))]
  (assert (= 2 (:version d))) (assert (not (.exists (io/file archive))))
  (io/make-parents archive) (spit archive old :encoding "UTF-8")
  (assert (:valid? (skills/validate revised)))
  (dogfood.integrate-pr/save! p revised)
  (println :schedule-v2-preserved-and-v3-published))
