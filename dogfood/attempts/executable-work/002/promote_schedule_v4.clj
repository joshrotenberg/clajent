(require '[clojure.edn :as edn] '[clojure.java.io :as io] '[clajent.git :as git] '[clajent.skills :as skills])
(load-file "dogfood/workflows/agent_attempt.clj")
(defn promote! []
  (let [path "dogfood/skills/clajent/schedule.edn" old-text (slurp path) old (edn/read-string old-text)
        archive "dogfood/skills/versions/clajent/schedule/3.edn"
        proof "dogfood/attempts/executable-work/002/002-schedule-proof"
        target (.getCanonicalPath (io/file "."))
        revised (-> old (assoc :version 4)
                    (update :pitfalls into
                      ["Checkpoint EDN has a conservative reader subset: no metadata/discard/custom tags. UUID/instant tags require direct strings; symbolic numbers direct literals; namespace maps direct ASCII headers. LF and CR end comments."
                       "Restored missed-policy/unknown acknowledgement requirements persist through pause/re-resume before the next owned launch. A new owned launch supersedes those local flags; this is not a durable acknowledgement ledger."])
                    (assoc :provenance
                      {:status :caller-reviewed :library-revision (git/resolve-commit target "HEAD")
                       :source-sha256 (into {} (map (fn [p] [p (dogfood.agent-attempt/sha (slurp p))])
                                                   ["src/clajent/schedule.clj" "src/clajent/internal/schedule_store.clj"]))
                       :sources ["docs/RECOVERY.md" "dogfood/attempts/009/043-restart-bb/lessons.md"
                                 "dogfood/attempts/009/044-restart-jvm/lessons.md" "dogfood/attempts/009/045-verification/lessons.md"
                                 "dogfood/attempts/009/054-bound-admission-witness/lessons.md" (str proof "/lessons.md")]
                       :observed-usage-attempts ["009/043-restart-bb" "009/044-restart-jvm" "009/045-verification"
                                                 "009/054-bound-admission-witness" "executable-work/002/002-schedule-proof"]
                       :verified-attempts [] :guidance-verification :caller-reviewed-api-evidence}))]
    (assert (= 3 (:version old)))
    (assert (= :completed (:status (edn/read-string (slurp (str proof "/raw/root.edn"))))))
    (assert (not (.exists (io/file archive))))
    (assert (:valid? (skills/validate revised)))
    (io/make-parents archive) (spit archive old-text :encoding "UTF-8")
    (assert (= old-text (slurp archive)))
    (dogfood.agent-attempt/save! path revised)
    (prn {:archive archive :v3-sha256 (dogfood.agent-attempt/sha old-text)
          :published-version 4 :verified-guidance-attempts [] :api-evidence-verified true})))
(promote!)
