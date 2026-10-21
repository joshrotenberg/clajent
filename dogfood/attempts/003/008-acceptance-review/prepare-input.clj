(load-file "dogfood/workflows/prepare_git_review.clj")
(dogfood.prepare-git-review/-main "work/pr3-review008.edn" "008-acceptance-review" "006-fixed-verification")
(require '[clojure.edn :as edn])
(let [file "work/pr3-review008.edn"
      input (-> (edn/read-string (slurp file))
                (update :previous-attempts conj "003/007-acceptance-review")
                (update :prompt str
                        "\nThe human now explicitly authorizes all sends to Claude for this session. "
                        "The earlier 007 host denial produced no provider result. "
                        "This remains a tools-disabled, supplied-source acceptance review.\n"))]
  (spit file (binding [*print-length* nil *print-level* nil] (pr-str input)))
  (prn {:attempt (:id input) :characters (count (:prompt input)) :provider (:provider input)}))
