# Issue 5: immutable terminal history

This slice implements an explicit passive store, terminal agent/workflow adapters,
immutable atomic publication and strict bounded exact reads. Listing/querying,
retention and restart/replay remain follow-up work in
[issue #5](https://github.com/joshrotenberg/clajent/issues/5).

## Attempts

1. [001-implement](001-implement/attempt.edn): real Codex work through
   `clajent.run` and `clajent.task/agent!`. Native/host completion produced a
   candidate with a JVM example-path integration concern. The exact workflow,
   selected skill, inputs and native evidence were preserved.
2. [002-integration](002-integration/attempt.edn): a caller-owned Clajent workflow
   renamed the example, registered tests, and used the new history API to save
   and reread the original real agent and workflow results, plus its own run.
   This was a local workflow, not another model call.
   [Independent checks](002-integration/checks.edn) passed on the captured candidate.
3. [003-review](003-review/attempt.edn): independent read-only Claude review,
   supplied explicitly selected candidate source and earlier observations.
   It found a serialization defect despite the green suites. Its completed
   workflow was also saved/reread through the history API.
4. [004-roundtrip-reproduction](004-roundtrip-reproduction/attempt.edn) and
   [004b-jvm-roundtrip](004b-jvm-roundtrip/attempt.edn): caller-owned Clajent
   workflows confirmed all three reported failure cases on BB and JVM. A Date
   literal control round-tripped, while Instant, a whitespace keyword and Float
   either became unreadable or changed after publication.
5. [005-repair-roundtrip](005-repair-roundtrip/attempt.edn): a bounded Codex
   repair through the same public task adapter, using the review and both
   reproductions as explicitly selected prior evidence.
6. [006-roundtrip-validation](006-roundtrip-validation/attempt.edn): the caller
   repeated the reproduction on the repair; all invalid cases were rejected and
   Date remained equal. [Repaired-candidate checks](005-repair-roundtrip/checks.edn)
   passed independently on both runtimes.
7. [007-final-review](007-final-review/attempt.edn): Claude approved the repair,
   explicitly selecting the learned history skill. Two low-priority documentation
   clarifications were addressed without changing tested runtime code.

The shared [agent workflow](../../workflows/agent_attempt.clj),
[integration workflow](../../workflows/integrate_history.clj),
[caller checks](../../workflows/verify_history.clj),
[cross-process check](../../workflows/cross_process_history.clj) and
[reproduction workflow](../../workflows/reproduce_history_roundtrip.clj) are
ordinary Clojure. Each attempt retains its exact workflow copy; check receipts
pin and retain their exact script under local raw evidence. Changing a shared
script does not change an earlier attempt's captured code.

## Evidence and limits

Before the review finding, caller-owned BB/JVM suites each passed 673 tests /
13,189 assertions, both examples passed, and separate publisher processes had
one winner and one collision. These are historical results for that candidate,
not acceptance of the later repaired version. After repair, caller-owned BB/JVM
suites each passed **675 tests / 13,209 assertions**, both examples and the
cross-process check passed, and independent re-review approved the candidate.
Each receipt identifies the tested base plus hashes of the uncommitted files;
documentation clarifications followed without runtime changes.

The [current history skill](../../skills/clajent/history.edn) is v2; the
[v1 selected by the final review](../../skills/versions/clajent/history/1.edn)
remains unchanged. Exact skill/context hashes make that distinction inspectable.

Selected manifests, check receipts and lessons are committed. Full prompts,
native results, journals, command output and original candidate file snapshots
remain local in each ignored `raw/` directory. Requested settings and native
observations stay separate; missing model/cost metadata remains unknown.
Implementation and review had different assignments; their native counters
cannot establish a provider/model ranking.
