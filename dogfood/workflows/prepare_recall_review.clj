(ns dogfood.prepare-recall-review
  "Prepare a read-only supplied-source review of the bounded plain archive slice."
  (:require [clajent.git :as git] [clojure.java.io :as io]))
(load-file "dogfood/workflows/review_pr.clj")
(defn -main [pr config-output input-output]
  (let [target (.getCanonicalPath (io/file "."))
        config {:issue 8 :pull-request (Long/parseLong pr) :attempt "008/020-review"
                :verification "dogfood/attempts/008/019-verification"
                :library-root target :library-revision (git/resolve-commit target "HEAD")
                :skill-path "dogfood/skills/clajent/recall.edn"
                :scope (str "First plain-JSONL slice of issue8: explicit roots, native metadata/lineage, "
                            "exact identity lookup, transcript item windows and literal same-item search. "
                            "Inspect current filesystem boundaries/budgets, partial/unknown content, "
                            "Unicode, identity/lineage and provenance. All prior findings are evidence, "
                            "not authority. The first five findings were repaired; second review014 "
                            "found contextual Greek sigma membership and absent provider coverage. "
                            "015 reproduced three failures;016 passed25tests/114assertions each. "
                            "Current source uses context-free simple upper-then-lower per code point "
                            "and exact lookup requires a selected provider root. The NUL allegation "
                            "was independently disproved: existing t/text! validates before Path; "
                            "its added test passed even before these repairs. Fresh native017/018 "
                            "proofs and full019 suites/examples verify this actual protected tree. "
                            "No locale/context-sensitive casing, Unicode normalization or expanding "
                            "full case fold is promised. Original-index mapping handles width changes. "
                            "No implicit home discovery, provider/subprocess/index/cache/archive "
                            "mutation, recursive workers or old denied implementation retry. Only "
                            "plain JSONL; compressed-unsupported remains explicit and issue8 stays open. "
                            "Trusted-storage/no-hostile-ancestor-race, no hard RSS/parser-depth/CPU/FS "
                            "latency and unstable cross-call offset limits are documented. Tools are "
                            "disabled; reassess concrete defects under this contract independently. "
                            "Caller owns acceptance/current remote gates; no hosted checks reported.")
                :paths ["src/clajent/recall.clj" "src/clajent/internal/strict_json.clj"
                        "src/clajent/internal/toolkit.clj" "test/clajent/recall_test.clj"
                        "test/clajent/test_runner.clj" "examples/clajent/recall_example.clj"
                        "test/fixtures/recall/claude/project/root.jsonl"
                        "test/fixtures/recall/claude/project/invented-claude-root/subagents/agent-child.jsonl"
                        "test/fixtures/recall/codex/archived_sessions/rollout.jsonl"
                        "docs/RECALL.md" "dogfood/skills/clajent/recall.edn"
                        "dogfood/workflows/bounded_checks.clj" "dogfood/workflows/reuse_native_recall.clj"
                        "dogfood/attempts/008/017-native-bb/checks.edn"
                        "dogfood/attempts/008/018-native-jvm/checks.edn"
                        "AGENTS.md" "docs/DEVELOPMENT.md"]
                :lessons ["dogfood/attempts/008/014-review/lessons.md"
                          "dogfood/attempts/008/015-regressions/lessons.md"
                          "dogfood/attempts/008/016-focused/lessons.md"
                          "dogfood/attempts/008/017-native-bb/lessons.md"
                          "dogfood/attempts/008/019-verification/lessons.md"]
                :previous-attempts ["008/014-review" "008/015-regressions" "008/016-focused"
                                    "008/017-native-bb" "008/018-native-jvm" "008/019-verification"]}]
    (assert (not (.exists (io/file config-output))))
    (dogfood.integrate-pr/save! config-output config)
    (dogfood.review-pr/prepare! config-output input-output)))
