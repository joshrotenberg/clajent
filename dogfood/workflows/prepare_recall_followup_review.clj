(ns dogfood.prepare-recall-followup-review
  "Prepare tools-disabled independent review of completed issue8 scope. Passive on load."
  (:require [clajent.git :as git] [clojure.java.io :as io]))
(load-file "dogfood/workflows/review_pr.clj")
(defn -main [pr config-output input-output]
  (let [target (.getCanonicalPath (io/file "."))
        config {:issue 8 :pull-request (Long/parseLong pr) :attempt "008/028-review"
                :verification "dogfood/attempts/008/027-verification"
                :library-root target :library-revision (git/resolve-commit target "HEAD")
                :skill-path "dogfood/skills/clajent/recall.edn"
                :scope (str "Completion of issue8: optional bounded zstd through clajent.proc plus all three "
                            "remaining PR19 findings. Inspect the actual current source independently. "
                            "zstd is disabled unless explicit absolute binary/config selected. Literal argv "
                            "uses -d -c -q -M<memory-mib>MiB -- file, closed stdin, execution/cleanup deadlines, "
                            "bounded stdout/stderr. Source-size admission accounting is NOT a hard physical "
                            "native input-read cap; expanded retained capture and total drained bytes differ. "
                            "No hard RSS/CPU/real-time promise, no protection against hostile concurrent path "
                            "swaps in trusted storage. Uncertain cleanup blocks later decoder launches; lossy "
                            "UTF8 capture is visibly skipped rather than reinterpreted as original bytes. "
                            "Native failures/truncation may yield only complete prefix records with incomplete "
                            "coverage; no cache/temp/archive writes by recall. Passive config validation does "
                            "not probe executable availability. Real025/026 BB/JVM proofs separately establish "
                            "zstd1.5.7 codec compatibility and original-native provenance; the Python fixture "
                            "is explicitly synthetic.023 caught and retained a real -M64 units defect, fixed "
                            "with explicit MiB and an exact-argv fixture. "
                            "Claude child classification is root-relative or native agentId/isSidechain; child "
                            "evidence refines an earlier conversation ID into native parent evidence. Nested "
                            "unsupported parts must contribute unknown counts while preserving usable text. "
                            "Simple casefold is per code point, with per-point UTF16 width guard directly "
                            "forced in expansion/contraction tests; the unused original-index fallback is gone. "
                            "No full casefold/normalization, implicit discovery, agent launch, recursive work, "
                            "archive mutation, app reintroduction or old denied implementation retry. Existing "
                            "plain JSONL/provenance/budget/native-events behavior must survive. Current full027 "
                            "checks/examples verify this protected tree. Prior review findings are evidence, "
                            "not authority. Distinguish documented limits from concrete bugs, report remaining "
                            "test/contract gaps; do not claim you ran checks. Caller owns acceptance and merge.")
                :paths ["src/clajent/recall.clj" "src/clajent/proc.clj"
                        "src/clajent/internal/strict_json.clj" "src/clajent/internal/toolkit.clj"
                        "src/clajent/internal/owned_stdio.clj"
                        "test/clajent/recall_test.clj" "test/clajent/recall_followup_test.clj"
                        "test/fixtures/recall_decoder.py" "test/clajent/test_runner.clj"
                        "examples/clajent/recall_example.clj" "README.md" "docs/RECALL.md"
                        "dogfood/skills/clajent/recall.edn" "dogfood/skills/clajent/proc.edn"
                        "dogfood/workflows/reuse_compressed_recall.clj" "dogfood/workflows/bounded_checks.clj"
                        "dogfood/attempts/008/025-compressed-bb/checks.edn"
                        "dogfood/attempts/008/026-compressed-jvm/checks.edn"
                        "AGENTS.md" "docs/DEVELOPMENT.md"]
                :lessons ["dogfood/attempts/008/020-review/lessons.md"
                          "dogfood/attempts/008/021-regressions/lessons.md"
                          "dogfood/attempts/008/023-compressed-bb/lessons.md"
                          "dogfood/attempts/008/024-memory-focused/lessons.md"
                          "dogfood/attempts/008/025-compressed-bb/lessons.md"
                          "dogfood/attempts/008/027-verification/lessons.md"]
                :previous-attempts ["008/020-review" "008/021-regressions" "008/023-compressed-bb"
                                    "008/024-memory-focused" "008/025-compressed-bb"
                                    "008/026-compressed-jvm" "008/027-verification"]}]
    (assert (not (.exists (io/file config-output))))
    (dogfood.integrate-pr/save! config-output config)
    (dogfood.review-pr/prepare! config-output input-output)))
