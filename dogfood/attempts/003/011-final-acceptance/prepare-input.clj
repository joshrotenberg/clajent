(load-file "dogfood/workflows/prepare_git_review.clj")
(dogfood.prepare-git-review/-main "work/pr3-review011.edn" "011-final-acceptance" "010-final-verification")
(require '[clojure.edn :as edn])
(let [file "work/pr3-review011.edn"
      input (-> (edn/read-string (slurp file))
                (assoc :goal "Final acceptance of the bounded Git/GitHub follow-up repairs")
                (update :previous-attempts into ["003/008-acceptance-review" "003/009-follow-up-regressions"])
                (update :prompt str
                  "\nThe human authorized all sends to Claude for this session. "
                  "Review 008 approved the preceding candidate; subsequent small source changes "
                  "addressed its Git configuration/encoding and post-launch error notes. "
                  "This is a final bounded acceptance review of those changes and current contracts, "
                  "not a request for unrelated feature expansion. New code has fresh full-suite checks. "
                  "The caller will independently re-observe the exact final remote head before merge.\n"
                  (dogfood.prepare-git-review/numbered "dogfood/attempts/003/008-acceptance-review/review.edn")
                  (dogfood.prepare-git-review/numbered "dogfood/attempts/003/008-acceptance-review/lessons.md")
                  (dogfood.prepare-git-review/numbered "dogfood/attempts/003/008-acceptance-review/checked-commit.edn")
                  (dogfood.prepare-git-review/numbered "dogfood/attempts/003/009-follow-up-regressions/lessons.md")
                  (dogfood.prepare-git-review/numbered "dogfood/attempts/003/010-final-verification/checked-commit.edn")
                  (dogfood.prepare-git-review/numbered "dogfood/attempts/003/010-final-verification/verify-commit.clj")))]
  (spit file (binding [*print-length* nil *print-level* nil] (pr-str input)))
  (prn {:attempt (:id input) :characters (count (:prompt input)) :provider (:provider input)}))
