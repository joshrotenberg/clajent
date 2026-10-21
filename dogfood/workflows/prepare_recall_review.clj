(ns dogfood.prepare-recall-review
  "Prepare a read-only supplied-source review of the bounded plain archive slice."
  (:require [clajent.git :as git] [clojure.java.io :as io]))
(load-file "dogfood/workflows/review_pr.clj")
(defn -main [pr config-output input-output]
  (let [target (.getCanonicalPath (io/file "."))
        config {:issue 8 :pull-request (Long/parseLong pr) :attempt "008/014-review"
                :verification "dogfood/attempts/008/013-verification"
                :library-root target :library-revision (git/resolve-commit target "HEAD")
                :skill-path "dogfood/skills/clajent/recall.edn"
                :scope (str "First bounded plain-JSONL slice of issue8: explicit caller roots (directory "
                            "or exact file), native Claude/Codex projections/metadata/lineage, exact "
                            "provider-ID lookup, transcript item windows and literal same-item search. "
                            "Review filesystem boundaries, budgets, active/malformed inputs, byte "
                            "accounting, Unicode, diagnostics, identity/partial scan semantics, "
                            "provenance and public API. No home discovery, cache/index writes, rg/zstd "
                            "or provider launch. Compressed files explicitly diagnose unsupported; "
                            "issue8 stays open for optional bounded decompression, not claimed done. "
                            "Trusted-storage/non-hostile-race, no hard RSS/parser-depth/CPU/FS latency, "
                            "unknown event projection and unstable cross-call offset limits are explicit. "
                            "Fresh full BB/JVM suites and examples plus independent original-record "
                            "native proof receipts are supplied. Native proof root/query/transcript "
                            "remain local and are not included. 001 is pre-assertion load failure; "
                            "002 reproduced six failures;003 fixed them;004 suites passed but the "
                            "example failed and acceptance was withheld; the example/test is repaired "
                            "and all five008 review findings are repaired in actual013 checks: "
                            "exact lookup ignores child visibility, unsupported root files diagnose "
                            "incomplete, same-provider overlap is rejected, expanded ROOT lowercase "
                            "indices map to original snippet positions, and first parent observations "
                            "are retained with lineage-conflict. 009 reproduced nine failures;010 "
                            "passed22tests/110assertions each; fresh native011/012 proofs passed. "
                            "Reassess independently; old findings are evidence, not authority. "
                            "No recursive model workers, app scope, denied "
                            "implementation retry or unchanged-provider adapter review is requested. "
                            "Caller owns acceptance and current remote gates. Identify concrete bugs "
                            "under this documented contract. No hosted checks are configured.")
                :paths ["src/clajent/recall.clj" "src/clajent/internal/strict_json.clj"
                        "src/clajent/internal/toolkit.clj" "test/clajent/recall_test.clj"
                        "test/clajent/test_runner.clj" "examples/clajent/recall_example.clj"
                        "test/fixtures/recall/claude/project/root.jsonl"
                        "test/fixtures/recall/claude/project/invented-claude-root/subagents/agent-child.jsonl"
                        "test/fixtures/recall/codex/archived_sessions/rollout.jsonl"
                        "docs/RECALL.md" "dogfood/skills/clajent/recall.edn"
                        "dogfood/workflows/bounded_checks.clj" "dogfood/workflows/reuse_native_recall.clj"
                        "dogfood/attempts/008/011-native-bb/checks.edn"
                        "dogfood/attempts/008/012-native-jvm/checks.edn"
                        "AGENTS.md" "docs/DEVELOPMENT.md"]
                :lessons ["dogfood/attempts/008/008-review/lessons.md"
                          "dogfood/attempts/008/009-regressions/lessons.md"
                          "dogfood/attempts/008/010-focused/lessons.md"
                          "dogfood/attempts/008/011-native-bb/lessons.md"
                          "dogfood/attempts/008/013-verification/lessons.md"]
                :previous-attempts ["008/008-review" "008/009-regressions" "008/010-focused"
                                    "008/011-native-bb" "008/012-native-jvm" "008/013-verification"]}]
    (assert (not (.exists (io/file config-output))))
    (dogfood.integrate-pr/save! config-output config)
    (dogfood.review-pr/prepare! config-output input-output)))
