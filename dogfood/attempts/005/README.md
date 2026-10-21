# Issue 5: immutable terminal history

Issue [#5](https://github.com/joshrotenberg/clajent/issues/5) implements an explicit
passive store, terminal agent/workflow adapters, immutable atomic publication,
strict bounded exact reads and bounded deterministic summary queries. Retention
and restart/replay remain outside this issue.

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

The first slice produced history skill v2, now retained in the
[versions directory](../../skills/versions/clajent/history/2.edn); the
[v1 selected by the final review](../../skills/versions/clajent/history/1.edn)
remains unchanged. Exact skill/context hashes make that distinction inspectable.

Selected manifests, check receipts and lessons are committed. Full prompts,
native results, journals, command output and original candidate file snapshots
remain local in each ignored `raw/` directory. Requested settings and native
observations stay separate; missing model/cost metadata remains unknown.
Implementation and review had different assignments; their native counters
cannot establish a provider/model ranking.

## Query completion

Query work began with the following eight attempts, using v2 and selected earlier
lessons rather than discarding the first batch:

1. [008-query-implement](008-query-implement/attempt.edn): Codex implemented the
   API through the saved Clajent task runner. Worker checks passed, but an
   independent probe exposed a flaw in the caller's initial path contract.
2. [008b-root-probe](008b-root-probe/attempt.edn) and
   [008b-jvm-root-probe](008b-jvm-root-probe/attempt.edn): the same Clajent probe
   confirmed on BB and JVM that lexical normalization of `symlink/../history`
   could make query address a different directory from publication/exact lookup.
3. [008c-root-repair](008c-root-repair/attempt.edn): another bounded Codex task
   corrected the contract to exact store-path identity, with a real symlink/`..`
   pagination regression and safe fixture cleanup.
4. [008d-root-validation](008d-root-validation/attempt.edn) and
   [008d-jvm-root-validation](008d-jvm-root-validation/attempt.edn): the unchanged
   probe passed on both runtimes at the same repaired source hash.
5. [009-query-acceptance](009-query-acceptance/attempt.edn): caller-owned
   [saved-history workflow](../../workflows/query_saved_history.clj) imported
   14 real workflows and six real agent results. Twenty records traversed seven
   pages; filters, byte/entry boundaries, corruption outside filters, fresh
   BB/JVM cursor readers and publication ahead of a cursor all passed.
6. [010-query-review](010-query-review/attempt.edn): independent read-only Claude
   review selected history skill v3, incorporating the query/root-path lessons.
   It requested changes despite the green caller suites.

Before this review, caller-owned [full checks](008c-root-repair/checks.edn) passed **688 tests /
13,400 assertions on each runtime**, both examples and the separate-process
publication check. That candidate's focused history namespace had 29 tests / 375 assertions.
Receipts pin the exact runtime, example, guidance and verification-workflow hashes.
The [root probe](../../workflows/probe_history_root.clj),
[evidence verifier](../../workflows/check_evidence.clj), exact attempt workflow
copies and all failed local fixtures remain available. Requiring these workflow
files starts no work.

The query review found a JVM StackOverflowError identity gap, inconsistent
dangling-root handling and case-variant filename omission. Follow-up attempts:

1. [011-review-reproduction](011-review-reproduction/attempt.edn): isolated
   BB/JVM processes confirmed the first two. A direct case-only rename was a
   no-op, so it did not establish the third.
2. [011b-case-reproduction](011b-case-reproduction/attempt.edn): a two-step rename
   and actual directory inspection confirmed the case-variant omission too.
3. [012-review-repair](012-review-repair/attempt.edn): Clajent drove a bounded
   Codex repair, adding specific StackOverflowError wrapping, consistent missing
   roots, and explicit deterministic invalid-name errors.
4. [013-review-validation](013-review-validation/attempt.edn): the saved
   [isolated probe](../../workflows/probe_history_review.clj) repeated all cases
   and verified repaired outcomes on both runtimes.
5. [014-query-validation](014-query-validation/attempt.edn): 28 real records
   (20 workflows/eight agents) traversed ten pages. Fresh BB/JVM readers, filters,
   bounds, corruption and concurrent-publication semantics passed again.
6. [015-final-query-review](015-final-query-review/attempt.edn): final independent
   review selected v4, including the newly verified lessons.

Final caller-owned [full checks](012-review-repair/checks.edn) passed **692 tests /
13,437 assertions per runtime**, both examples and the separate-process publication
check. The focused history namespace has 33 tests / 412 assertions. Candidate
source/test/docs/example/guidance/workflow hashes stayed unchanged during checks.
Final review approved; one filesystem-case documentation clarification followed
without changing runtime/tests/examples/guidance/workflows.

The [current history skill](../../skills/clajent/history.edn) is v4. Original
[v2](../../skills/versions/clajent/history/2.edn) and
[v3](../../skills/versions/clajent/history/3.edn) remain unchanged. Every query
scans the full directory within entry and aggregate source-byte budgets;
exceeding either fails rather than returning
partial evidence. History reuse is not interpreter recovery, current process
liveness or acceptance of the answers stored in earlier results.
