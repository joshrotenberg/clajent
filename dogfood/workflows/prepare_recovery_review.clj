(ns dogfood.prepare-recovery-review
  "Prepare supplied-source independent recovery review; loading starts nothing."
  (:require [clajent.git :as git] [clojure.java.io :as io]))
(load-file "dogfood/workflows/review_pr.clj")
(defn -main [pr config-output input-output]
  (let [target (.getCanonicalPath (io/file "."))
        config {:issue 9 :pull-request (Long/parseLong pr) :attempt "009/022-review"
                :verification "dogfood/attempts/009/021-verification"
                :library-root target :library-revision (git/resolve-commit target "HEAD")
                :skill-path "dogfood/skills/clajent/schedule.edn" :guidance-renderer :clajent.skills :guidance-max-chars 12000
                :scope (str "First bounded passive scheduler restoration/reconciliation slice, contract pinned02768c9 before code. "
                            "Checkpoint versioned definitions/cursors, strict bounded immutable storage, pure explicit-result reconciliation, "
                            "all-paused/inactive restore with no handles/timer, and explicit future admission with missed policy and unknown acknowledgement. "
                            "Inputs are plain bounded EDN with no runtime objects/metadata; standard UUID/instant/character data is allowed, custom readers/eval are not. "
                            "Inspect schema/format/counter/cadence/identity checks, depth-before-parse, byte+1 limits, strict UTF8, normalized no-symlink paths, "
                            "same-dir hard-link create-without-replace and honest cleanup outcomes. Trusted storage/no fsync/crash transaction/hostile race/hard CPU/RSS/FS-latency guarantees. "
                            "Evidence must match latest run UUID, name and input; older terminal summaries do not settle a newer run. "
                            "No evidence is unknown, not success. Retained journal-error remains incomplete persistence even when supplied same-run result omits it. "
                            "Loading/reconciliation/restore are passive; report is pure and restored resume requires :missed :skip/:coalesce plus explicit unknown acknowledgement. "
                            "Exhausted one-shots require a new identity. Single-owner precondition is explicit; no lease, daemon, automatic retry, provider reconnection or arbitrary journal/VM replay. "
                            "Preserve native scheduler overlap/cancel/failure semantics. Full current021 includes new regressions: no reconciliation clock read and printer-independent checkpoint ordering. "
                            "Old010 green candidate and failed011 regression remain historical; actual current021 tests the repaired protected tree. "
                            "Final019BB/020JVM are real separate owner-process exit/restore proofs on the same source, with explicitly selected immutable terminal history, "
                            "unknown/never-started distinction, zero restored starts/calls, acknowledgement/skip and before/after source/history evidence. "
                            "Their synthetic blocked daemon is owned by that child alone; no original app/provider/runtime is stopped. "
                            "Current review itself consumes learned schedulev3 via public skills read/select/render; v1 selected earlier is archived unchanged. "
                            "Prior proofs observe APIs and do not retroactively consume a later guide. Inspect docs/guide claims and exact current files; no tools or executed checks claimed. "
                            "Review016 requested changes; inspect the preserved per-finding disposition independently. Checkpoint diagnostics now summarize bounded text with explicit omission/encoding/truncation markers, preserving original full errors. Evidence is projected before limits; unrelated values/tasks do not participate. A newer owned launch supersedes live recovery flags, with latest-run-only checkpoint lineage explicitly bounded. Native add! input compatibility is intentionally broader; checkpoint paused before enabling when persistence is required. Pending frontier counts before push; the old billion-push estimate was not reproduced. Native recurrence/journal limitations are documented, not silently fixed. Final019/020 additionally preserve10001 actual error-data entries in full history while restored diagnostics are bounded. "
                            "Caller owns independent validation/acceptance and current head admission. No recursive work, denied worker retry, services/frontends or new workflow framework.")
                :paths ["src/clajent/schedule.clj" "src/clajent/internal/schedule_store.clj" "src/clajent/run.clj"
                        "src/clajent/history.clj" "src/clajent/internal/toolkit.clj" "src/clajent/internal/data.clj"
                        "test/clajent/schedule_recovery_test.clj" "test/clajent/schedule_test.clj" "test/clajent/test_runner.clj"
                        "examples/clajent/recovery_example.clj" "docs/RECOVERY.md" "docs/WORKFLOWS.md" "README.md"
                        "dogfood/skills/clajent/schedule.edn" "dogfood/skills/versions/clajent/schedule/1.edn" "dogfood/skills/versions/clajent/schedule/2.edn"
                        "dogfood/attempts/009/016-review/disposition.edn"
                        "dogfood/workflows/reuse_schedule_restore.clj" "dogfood/workflows/schedule_restart_fixture.clj"
                        "dogfood/workflows/agent_attempt.clj" "dogfood/workflows/review_pr.clj"
                        "dogfood/attempts/009/019-reviewed-restart-bb/checks.edn" "dogfood/attempts/009/020-reviewed-restart-jvm/checks.edn"
                        "AGENTS.md" "docs/DEVELOPMENT.md"]
                :lessons ["dogfood/attempts/004/007-final-review/lessons.md" "dogfood/attempts/009/005-focused/lessons.md"
                          "dogfood/attempts/009/011-contract-regressions/lessons.md" "dogfood/attempts/009/012-focused/lessons.md"
                          "dogfood/attempts/009/019-reviewed-restart-bb/lessons.md" "dogfood/attempts/009/020-reviewed-restart-jvm/lessons.md"
                          "dogfood/attempts/009/021-verification/lessons.md" "dogfood/attempts/009/016-review/lessons.md"
                          "dogfood/attempts/009/017-review-regressions/lessons.md" "dogfood/attempts/009/018-focused/lessons.md"]
                :previous-attempts ["004/007-final-review" "009/005-focused" "009/011-contract-regressions" "009/012-focused"
                                    "009/019-reviewed-restart-bb" "009/020-reviewed-restart-jvm" "009/021-verification" "009/016-review" "009/017-review-regressions" "009/018-focused"]}]
    (assert (not (.exists (io/file config-output))))
    (dogfood.integrate-pr/save! config-output config)
    (dogfood.review-pr/prepare! config-output input-output)))
