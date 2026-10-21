(load-file "dogfood/workflows/prepare_git_review.clj")
(dogfood.prepare-git-review/-main "work/pr3-review004-base.edn")
(require '[clojure.edn :as edn] '[clojure.java.io :as io])
(let [base (edn/read-string (slurp "work/pr3-review004-base.edn"))
      target (:target base)
      directory (str target "/dogfood/attempts/003/004-authorized-review")
      note (str "\nCurrent caller clarification: the prior host-denied review never launched. "
                "The human has now explicitly authorized sending this private review bundle "
                "to Claude (Yes send it). This is a fresh read-only attempt, not a replay. "
                "The portable source/tests/dependencies remain identical to checked0a312ab. "
                "The previous prep helper's count of ten pins is historical: before this "
                "attempt the evidence checker verified eleven pins and ten journals. "
                "The host-denied attempt has no journal. Current selected evidence additions:\n"
                (dogfood.prepare-git-review/numbered "dogfood/attempts/003/003-independent-review/lessons.md")
                (dogfood.prepare-git-review/numbered "dogfood/workflows/record_git_review_block.clj")
                (dogfood.prepare-git-review/numbered "dogfood/skills/clajent/gh.edn"))
      input (-> base
                (assoc :id "003-004-authorized-review" :attempt-dir directory
                       :history-root (str directory "/raw/history"))
                (update :previous-attempts conj "003/003-independent-review")
                (update :prompt str note))]
  (spit "work/pr3-review004.edn"
        (binding [*print-length* nil *print-level* nil] (pr-str input)))
  (prn {:fresh-attempt (:id input) :characters (count (:prompt input))
        :provider (:provider input) :tools (get-in input [:provider-options :tools])}))
