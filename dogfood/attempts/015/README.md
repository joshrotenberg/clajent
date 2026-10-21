# Issue 15: park applications and establish the integration cadence

1. [001-park-apps](001-park-apps/attempt.edn): caller-owned public Clajent
   run/task/Git workflow verified preserved app trees, removed tracked apps and
   three root aliases, and saved/reread its terminal result.
2. [002-verification](002-verification/attempt.edn): caller-owned BB/JVM suites
   on the combined current-main candidate; exact receipts and source hashes.
3. [003-review](003-review/attempt.edn): independent read-only Claude review
   through the saved Clajent agent task, explicitly selecting the new observed
   namespace Git skill.
4. [004-ref-verification](004-ref-verification/attempt.edn): caller follow-up
   verifies every documented exact backup ref and exercises the status API after
   review identified receipt/context gaps. Earlier effects are not replayed.
5. [005-final-review](005-final-review/attempt.edn): independent re-review of the
   staged candidate and corrected evidence, selecting Git skill v2. It found
   further failure-labeling/provenance gaps in the reusable trial helper.
6. [006-final-ref-verification](006-final-ref-verification/attempt.edn): revised
   helper records exact driver/target identity, merge parents, literal trees and
   non-app source equality. Earlier attempts remain unchanged.
7. [007-failure-probe](007-failure-probe/attempt.edn): injected read-only ref
   mismatch verifies a failed host check is retained as checks-failed.
8. [008-acceptance-review](008-acceptance-review/attempt.edn): final supplied-source
   review, selecting Git skill v3 and both positive/negative evidence.

The library driver is explicitly pinned to the separate toolkit checkout at
`30903a2`; the target starts from remote main `bf50bc1`. New APIs are not claimed
to exist on main before their PRs land. Raw results, prompts, journals, patches
and original outputs remain local and ignored. Exact scripts and deliberately
selected records/lessons are retained; host/provider/acceptance/integration are
separate facts. Existing older trials remain untouched.

Application return paths and known unaccepted work are in
[PARKED-APPS.md](../../../docs/PARKED-APPS.md). The 45-minute dependency queue is
[ISSUE-CADENCE.edn](../../../docs/ISSUE-CADENCE.edn). Reconcile actual GitHub state
on each interval; do not replay a saved mutation or start a second concurrent item.

Both root suites passed **625 tests / 12,836 assertions**, zero failures/errors.
Subsequent changes are guidance/metadata only; portable source/test/example/deps
and bb behavior remain unchanged. The initial review requested changes; its
findings and follow-up remain part of the attempt trail.
