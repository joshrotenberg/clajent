# Caller-steered recovery delivery, round 1

The two-phase script chain completes source050 and evidence051 in distinct native
controller processes (PID38116/start23:24:26.816Z/exit0, then PID47963/start23:31:40.877Z/exit0).
Caller judgment/disposition occurs between them. This is a completed-boundary
continuation, not arbitrary crash recovery. Failed prototypes023/027 remain failed.

Both reviewers approve with five lows each and ran no checks. Product acceptance
uses actual045 (838/14368 BB,838/14370 JVM), owner-exit043/044, unchanged187 protected
paths, explicit per-finding dispositions and exact reviewed artifact snapshots.
Source050 reviewed the release helpers; evidence051 did not, so byte-bound054
corroborates those exact source050 helper hashes. Actual final-head release gates,
merge and postmerge verification remain pending at this checkpoint.

047 native authentication failure preserved verification and review preparation,
but required caller diagnosis of sandbox versus existing host authentication and
a fresh authorized attempt. No credentials/accounts changed.052 witness code
shadowed binding;053 passed BB but mishandled JVM's wrapped expected guard error.
Both failed attempts remain failed.054 fixes the fixture and passes both runtimes.
No original provider work is replayed. Newly selected log excerpts use new names;
earlier selected excerpts and namespace-skill versions remain unchanged.

The ledger's initial creation timestamp was stale after later edits. The exact
reviewed ledger is now archived/hash-bound; retrospective recording and native
event timestamps are distinguished. Static evidence hashes are checked separately
from advancing parent manifests. Relative artifact spellings and assertion-enabled
admission remain explicit caller obligations. These job-specific trusted scripts
are not a general recovery engine or hostile-tamper security boundary.

Seven unique native Claude calls across the logical round report about$4.52 and
1,383,254ms. Caller planning/implementation time and model cost are not captured.
Several Sonnet roles advise/review; the caller implements. No matched baseline,
cheaper implementation-worker parity, or causal quality/cost improvement is shown.

Executable boundaries preserved useful checks across a permission failure and
prevented replay of started attempts. Up-front plans still missed obligations,
and harness code introduced authoring, portability and evidence-recording faults.
The source reviews exposed real parser defects after the procedure audits. The
case supports selective continuation and inspectable methods; it does not prove
that more harness code improves overall outcomes. Round2 should use a smaller
predeclared evidence bundle and explicit native permissions/assertion/path rules.

PR #22 merged b60c049 on 2026-10-26T23:46:01Z; #9 closed. Expected merge parents, whole admitted tree, tested 187-path tree, app absence and all three parked refs verified. No original app/runtime restart. Pre-ready first rejected a missing no-CI acknowledgement after caller supplied invalid relative cwd. GitHub's first mark-ready mutation returned a server error. Caller then prematurely ran the final read-only gate; it rejected the still-draft PR. This is an actual ordering lapse, not successful adherence. Fresh read confirmed draft before a new mark-ready succeeded; final gate and merge then passed. Original errors and failed gates remain. A passive postmerge-summary draft had an extra delimiter and failed before invocation; preserved and corrected without replaying effects.
