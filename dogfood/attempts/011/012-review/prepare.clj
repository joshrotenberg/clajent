(ns dogfood.prepare-skills-review
  "Prepare independent supplied-source issue11 review. Passive load."
  (:require [clajent.git :as git] [clojure.java.io :as io]))
(load-file "dogfood/workflows/review_pr.clj")
(defn -main [pr config-output input-output]
  (let [target (.getCanonicalPath (io/file "."))
        config {:issue 11 :pull-request (Long/parseLong pr) :attempt "011/012-review"
                :verification "dogfood/attempts/011/011-verification"
                :library-root target :library-revision (git/resolve-commit target "HEAD")
                :skill-path "dogfood/skills/clajent/skills.edn"
                :guidance-renderer :clajent.skills :guidance-max-chars 12000
                :scope (str "The bounded first clajent.skills runtime, pinned designfbebd0a before implementation. "
                            "Standalone pure validation, explicit bounded strict UTF8/EDN file/catalog reads, "
                            "canonical namespace/operation selection and deterministic whole-skill rendering. "
                            "No eval/reader tags/metadata/custom executable values, implicit API require/var "
                            "resolution/invocation, catalog/home discovery, hooks, permissions or provider adapters. "
                            "Inspect depth/byte/schema limits, source paths, optional caller API indexes, legacy "
                            "compatibility, identities/hash semantics, exact output budgets and portable errors. "
                            "Source/execution/provenance are data; nil revisions remain unknown with warnings. "
                            "Canonical operation keys are symbols. Several old guides use keywords; explicit "
                            "read/validate legacy conversion warns, then select consumes canonical definitions. "
                            "Old incomplete Git variants fail strict schema; new Gitv4 fills empty invariant "
                            "lists and preserves old selected bytes. Taskv4 was already symbol-keyed; new taskv5 "
                            "updates source/observed API-use provenance. Runv1/skillsv1 distinguish observed API "
                            "usage from an earlier attempt consuming a later guide. Status is not endorsement. "
                            "No immutable history is rewritten. File reads use at most max-bytes+1, lexical "
                            "depth/reader checks precede parsing; NOFOLLOW and before/after stamps require trusted "
                            "storage and do not promise hostile concurrent swap, hard RSS/CPU/FS-latency bounds. "
                            "Pure validation enforces node/depth/aggregate character limits and strict scalar "
                            "roundtrip. Source-byte, canonical-definition and rendered-context hashes differ. "
                            "Selection keeps full definitions and recheckable pins, rejects duplicate namespace/"
                            "ID/version ambiguity and missing requests rather than latest-wins. Rendering uses "
                            "atomic canonical EDN skill blocks, with complete? false and explicit omission facts "
                            "if blocks do not fit; it may fit later smaller blocks. No invariant clipping. "
                            "Caller print settings cannot change serialization. Prior009/010 BB/JVM saved "
                            "workflows used actual read/select/render and agree on3238characters and exact "
                            "context hash, catalog observations and source/history invariants. Current full011 "
                            "checks/examples/seed references verify the actual protected tree. This review's "
                            "own guide is explicitly read/selected/rendered by the runtime before the Claude "
                            "request, replacing manual-guidance bootstrap; tools are disabled and no checks "
                            "may be claimed executed. Distinguish concrete bugs from documented bounded limits; "
                            "caller owns acceptance and current-remote integration. No old denied worker retry, "
                            "recursive work, app reintroduction, services or new workflow DSL.")
                :paths ["src/clajent/skills.clj" "src/clajent/internal/toolkit.clj" "src/clajent/internal/data.clj"
                        "test/clajent/skills_test.clj" "test/clajent/test_runner.clj"
                        "examples/clajent/skills_example.clj" "README.md" "docs/SKILLS.md"
                        "dogfood/skills/clajent/run.edn" "dogfood/skills/clajent/task.edn"
                        "dogfood/skills/clajent/git.edn" "dogfood/skills/clajent/skills.edn"
                        "dogfood/workflows/reuse_namespace_skills.clj" "dogfood/workflows/verify_skill_plan.clj"
                        "dogfood/workflows/agent_attempt.clj" "dogfood/workflows/review_pr.clj"
                        "dogfood/attempts/011/009-runtime-bb/checks.edn" "dogfood/attempts/011/010-runtime-jvm/checks.edn"
                        "AGENTS.md" "docs/DEVELOPMENT.md"]
                :lessons ["dogfood/attempts/011/001-contract-regressions/lessons.md"
                          "dogfood/attempts/011/002-focused/lessons.md" "dogfood/attempts/011/005-focused/lessons.md"
                          "dogfood/attempts/011/008-focused/lessons.md" "dogfood/attempts/011/009-runtime-bb/lessons.md"
                          "dogfood/attempts/011/011-verification/lessons.md"]
                :previous-attempts ["011/001-contract-regressions" "011/002-focused" "011/005-focused"
                                    "011/008-focused" "011/009-runtime-bb" "011/010-runtime-jvm" "011/011-verification"]}]
    (assert (not (.exists (io/file config-output))))
    (dogfood.integrate-pr/save! config-output config)
    (dogfood.review-pr/prepare! config-output input-output)))
