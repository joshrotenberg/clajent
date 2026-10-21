(ns dogfood.prepare-context-review
  "Prepare the bounded issue6 review; no provider call when loaded."
  (:require [clojure.java.io :as io] [clojure.edn :as edn] [clajent.git :as git]))
(load-file "dogfood/workflows/review_pr.clj")
(def source-path *file*)
(defn -main [config-path output & [overrides-path]]
  (let [target (.getCanonicalPath (io/file "."))
        config {:issue 6 :pull-request 17 :attempt "006/005-review"
                :verification "dogfood/attempts/006/003-verification"
                :library-root target :library-revision (git/resolve-commit target "HEAD")
                :brief-selection "dogfood/attempts/006/004-context-reuse/brief-selection.edn"
                :skill-path "dogfood/skills/clajent/context.edn"
                :scope (str "Issue6: explicit scoped context records, immutable exact brief versions, "
                            "bounded queries and real prior-lesson reuse. No hidden injection/discovery. "
                            "Review correctness, portability, publication, scan limits, provenance, "
                            "input correspondence, tests and docs. Original lesson text/hash is preserved "
                            "in record and earlier explicit input; brief1 is deliberately supplied below "
                            "despite brief2 existing. The denied worker did not consume its input. "
                            "Source is guarded against the selected verification's fingerprints; "
                            "review evidence/guidance/preparation scripts too. No hosted CI is configured.")
                :paths ["src/clajent/context.clj" "src/clajent/history.clj"
                        "src/clajent/internal/toolkit.clj" "test/clajent/context_test.clj"
                        "test/clajent/test_runner.clj" "examples/clajent/context_example.clj"
                        "docs/CONTEXT.md" "README.md" "AGENTS.md" "docs/DEVELOPMENT.md"
                        "dogfood/skills/clajent/context.edn" "dogfood/workflows/reuse_context_brief.clj"
                        "dogfood/workflows/review_pr.clj"
                        "dogfood/attempts/006/004-context-reuse/checks.edn"]
                :lessons ["dogfood/attempts/014/006-strict-evidence-reuse/lessons.md"
                          "dogfood/attempts/006/003-verification/lessons.md"
                          "dogfood/attempts/006/004-context-reuse/lessons.md"]
                :previous-attempts ["006/001-implement" "006/002-preflight"
                                    "006/003-verification" "006/004-context-reuse"]}
        config (merge config (when overrides-path
                               (edn/read-string (slurp overrides-path :encoding "UTF-8"))))]
    (assert (not (.exists (io/file config-path))))
    (dogfood.integrate-pr/save! config-path config)
    (dogfood.review-pr/prepare! config-path output)))
