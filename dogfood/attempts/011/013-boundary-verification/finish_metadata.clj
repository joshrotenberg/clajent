(require '[clojure.edn :as edn] '[clojure.java.io :as io] '[clajent.skills :as skills])
(load-file "dogfood/workflows/agent_attempt.clj")
(let [dir "dogfood/attempts/011/012-review/" raw (str dir "raw/")
      g (edn/read-string (slurp (str raw "runtime-guidance.edn")))
      text (slurp (str raw "skill.edn") :encoding "UTF-8")
      d (edn/read-string text) context (slurp (str raw "skill-context.txt") :encoding "UTF-8")
      pin (dogfood.agent-attempt/guidance-pin d text context g)
      rerender (skills/render (:selection g) {:max-chars (get-in g [:rendered :max-chars])})
      manifest (edn/read-string (slurp (str dir "attempt.edn")))]
  (assert (= (:text rerender) context))
  (assert (= 3324 (count context)))
  (assert (= (:sha256 rerender) (:rendered-sha256 pin) (get-in manifest [:skills 0 :rendered-sha256])))
  (assert (= (:sha256 pin) (get-in manifest [:skills 0 :sha256])))
  (assert (not (.exists (io/file (str dir "guidance-binding.edn")))))
  (dogfood.agent-attempt/save! (str dir "guidance-binding.edn")
    {:format :clajent.guidance-binding/v1 :attempt "011/012-review"
     :binding-source :caller-post-execution-verification
     :id (:id pin) :version (:version pin) :namespace (:namespace d)
     :raw-content-sha256 (:sha256 pin) :canonical-definition-sha256 (:definition-sha256 pin)
     :selected-operations (:operations pin) :rendered-context-sha256 (:rendered-sha256 pin)
     :rendered-chars (count context) :exact-retained-inputs? true}))
(let [dir "dogfood/attempts/011/013-boundary-verification/"]
  (doseq [p ["prepare_skills_boundaries.clj" "probe_skills_bounds.clj" "verify_skill_plan.clj" "agent_attempt.clj"]]
    (spit (str dir p) (slurp (str "dogfood/workflows/" p) :encoding "UTF-8") :encoding "UTF-8")))
(println :actual-guidance-bound-and-supplemental-workflows-retained)
