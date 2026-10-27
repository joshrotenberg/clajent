# Library development and integration

Main is the portable library. Apps are preserved on `apps-paused` and excluded
from main; [PARKED-APPS.md](PARKED-APPS.md) records the return path. Existing app
checkouts, ignored evidence and any running server remain untouched by library
integration. Do not interpret a remote main update as an app deployment.

Use the clean owned checkout
`/Users/joshrotenberg/Code/github.com/joshrotenberg/clajent-mainline`.
The old shared repository under Documents contains malformed duplicate refs that
prevent fetching. It and the history trial checkout remain evidence; repairing
or deleting their refs is not a prerequisite for this work.

## Cadence and queue

The `clajent-45-minute-issue-cadence` heartbeat recorded in ISSUE-CADENCE.edn
runs every 45 minutes. Treat that as a target
work/checkpoint window, not a deadline. Reconcile in-flight work before starting
another mutation; continue an oversized issue in another interval. The durable
queue is [ISSUE-CADENCE.edn](ISSUE-CADENCE.edn); resolve current state from GitHub
and actual refs rather than replaying a cached plan.

App parking (#15/#16) and the entire PR stack #3/#4/#12/#13/#14 are complete.
The continuous-stack override is fulfilled. Issues #6/#7 merged through PRs #17/#18;
issues #8/#11/#9 are integrated through PRs #20/#21/#22. The remaining finite work is executable-work experiment round 3 (#25), on the 45-minute checkpoint cadence; round 2 merged through #24. The user
authorized merging owned PRs after review and checks; routine milestones do not
require asking again.

For each PR, fetch current main, inspect the exact diff/review findings, reconcile
conflicts, run meaningful checks for the combined candidate, and bind acceptance
to actual source hashes. Retarget stacked PRs only after dependencies land. Merge
with a merge commit, never force-push/rewrite history, and ensure older branches
do not restore apps, dashboard aliases or outdated current-direction guidance.

## Checks

```sh
bb test
clojure -Srepro -M:test
```

Root tests use synthetic native CLIs; they do not launch real providers. Run
relevant examples and narrower checks when their contracts change. Tests from
an earlier revision do not verify a changed candidate. Repeat broad suites only
for new changes, failures or unresolved combined-code concerns.

## Product dogfooding and provider calls

Josh's October 14 authorization covers task-related Claude/Codex calls and
reviews; October 20 direction explicitly requests saved Clajent workflows to
build the toolkit. Do not ask again solely for provider-call authorization.
On October 21 Josh explicitly said, "Approve all sends to claude for the session."
That covers private source/test/evidence bundles and their review revisions in
this chat, including its heartbeat runs (01a15a0c-7cb2-7650-9a7c-25ab18707dfa).
Use ordinary public run/task/agent functions for these product trials, select
prior evidence and namespace skills explicitly, and keep every failed/partial
attempt. Obtain an independent other-provider review when available. The caller
checks actual effects; provider success does not establish acceptance.

Earlier stack workflows explicitly loaded `clajent-agent-work` commit 30903a2;
those original trials and source identities remain untouched. New issue6 work
selects integrated mainline source, initially 7799fea, with exact revision/dirty
snapshots. The implementation worker was rejected before launch by host review;
caller implements directly and retains that denial. Authorized read-only Claude
review and ordinary Clajent verification/product workflows remain the selected
path. No direct Codex worker retry or alternate implementation delegation.
File/command/manifest helpers and skill rendering remain explicit bootstrap gaps
until library APIs replace them.

Issue #6 merged as `44c86d1` after exact source/tree gates. Its ten retained attempts
and integration witness are under dogfood/attempts/006. The clean integration
checkout advanced main to that merge, then seeded bounded-process-tools with
the post-merge checkpoint. Issue #7 then added the bounded process boundary;
its verified merge is recorded below. Select and
pin current integrated source for new attempts instead of silently reusing an
older driver revision. Preserve all original evidence/source identities.

Issue #7 merged as `4e3d896` through PR #18 after independent review, fresh
process-owned checks and exact source/whole-tree gates. Its sixteen attempts,
including failed drafts/regressions and raw local evidence, remain retained.
Main advanced to that verified merge and initially seeded native-session-recall
with its post-merge queue/witness checkpoint. The first plain-JSONL #8 slice
merged through PR #19 as d9c5190. Completion PR#20
adds optional explicit zstd through clajent.proc and repairs the three retained
findings. Actual039/040 codec/native proofs, full041 (800tests/14094assertions each
BB/JVM, both examples) and independent042 approval bind all181 protected paths to
tested4682a64. Accepted classification/encoding/native-resource limits remain in
RECALL.md; no universal native-layout or resumability guarantee is made. PR#20
merged as c1259d3 after exact-head admission; #8 is closed. Fresh postmerge gates
confirmed expected parents, whole-tree identity and unchanged parked app refs.
The integration-followup.edn witness records this separately from the first plain
slice. Main advanced to that verified merge and seeded namespace-skills-runtime
with only this docs/receipt checkpoint. The later #11 integration is recorded below; #9 is the remaining bounded issue.

The Due source trial is disabled by the latest human instructions. Do not use
Due or its policy/reporting/comparison workflow unless explicitly requested again.
Use the authorized saved public Clajent product workflows. No recursive workers,
credential repair, automatic mutation retry or reset/replay of the original
exhausted document trial. Host permissions still apply. Keep raw prompts, state
and native transcripts local and ignored.

Issue #11 is in PR #21 with full011 on ef53360 passing814tests/14184assertions each
BB/JVM, seed checks and examples. Actual009/010 runtime-guidance reuse proofs agree
on3238characters/hash; independent012's real Claude review consumed skillsv1 via
public read/select/render at3324characters. It approved the source with four lows,
closed by supplemental013 helper/boundary checks and documentation. Caller accepted
all184 protected paths. PR21 merged as15881a9, #11 is closed, and fresh postmerge
checks confirm expected parents, whole admitted tree and exact actual-tested
protected tree. All13
attempts/lessons and raw local evidence are retained, including the pre-API failure;
canonical guidance binding is separate from raw-byte/rendered hashes. Existing
selected versions and original app/runtime/document-trial evidence remain intact.

Main advanced to verified15881a9, then seeded recovery-reconciliation with only
postmerge docs/receipts. PR #22 now implements the first bounded #9 slice; current checks/review gates are recorded below. The heartbeat remains
active for that final finite-queue item; #10 continues as the retention method.
The integration witness is dogfood/attempts/011/integration.edn; all three parked
app refs remain unchanged, and original checkouts/runtime/trials stay preserved.


Issue #9 PR #22 retains all attempts, including noncompiling/metadata fixtures,
provider-requested changes and failing regressions. Review016 found captured error
data could block checkpoints; focused018 verifies bounded diagnostic summaries,
structural tick order, superseded recovery flags and evidence projection. New
restart/full/review receipts must bind this repaired candidate before admission.
No prior green check or rejected review admits later protected changes.

Historical021 on81bfa90 and019/020 are retained; they no longer admit the
changed protected source. Review022 stopped at native quota without a verdict;
its reported reset is past. Fresh authorized029 and039 completed with changes
requested. They are not approvals. Source039 found recursive reader-prefix and
character-token admission gaps after the earlier CR repair;041 reproduces these
and nil-diagnostic false markers (11failures each BB/JVM). Repairs require fresh
verification, restart proofs and independent review before acceptance. Current
attempts and exact bindings live in ISSUE-CADENCE.edn and WORK-LOG.md. Never replay
022, a started/unknown child or the two failed procedure prototypes023/027.


## October 26 executable-work experiment

The user resumed the cadence and then requested a finite few rounds of longer,
up-front executable plans with several agents per run. The explicit plan is
`dogfood/plans/executable-work.edn`: three rounds, initially sequential. Round1
finishes PR22 using procedure/source/evidence reviewers and a deliberate stop at
a completed boundary followed by a fresh controller invocation. Caller judgment
still owns findings, acceptance and integration. Never replay an unknown worker.

Record step coverage/order, completion/failure causes, preserved progress and
continuation effort, final quality and actual versus hypothetical steering. The
plan is case evidence, not a causal comparison or proof of cheaper-worker parity.
No general workflow engine, service, frontend or recursive delegation is added.
The prior finite-queue completion rule is superseded by these three bounded
experiment rounds; pause after their completion. Choose and pin actual work for
rounds2/3 before execution; do not create speculative library features.

Round1 uses caller-steered script phases after the two failed procedure audits.
Reuse a verification or restart receipt only under exact protected-tree equality;
fixture bytes must also match for restart evidence. Each new review carries its
pre-launch verification/source/supplied-file binding into its manifest and caller
acceptance. No prior approval admits later source. Read-only reviewers request
Sonnet/high through public agent APIs; observed identity/accounting stay separate.
clj-kondo is absent; BB/JVM checks do not imply lint coverage.

## Current result after PR22 integration

Issue #9 closed through merge b60c049 after actual 045 verification on c4d989f,
043/044 owner-exit proofs, source 050/evidence 051 approval and per-finding caller
disposition. 054 binds helper/guard checks to source 050's reviewed helper bytes.
Both real final-head admission gates eventually passed after a rejected first pre-ready gate (invalid relative cwd), a GitHub mark-ready server error and a rejected premature final gate. All are retained under 049; expected merge parents, whole
admitted tree, protected tested tree and parked app refs were verified. Earlier
current-state paragraphs are historical checkpoints, not instructions to replay.

Round 1 completed through caller-steered scripts; failed prototypes 023/027 remain
failed. Native 047 and witness 052/053 failures, rejected reviews, stale ledger
timestamps and a premature final-gate invocation remain retained. The seven round-execution Claude calls report about $4.52. This excludes the
separate checkpoint-publication reviews 055 and 056, whose accounting is in their
attempts. Caller time/cost and a comparative baseline are absent.
The result demonstrates selective continuation and safe gate rejection, not
causal superiority or cheaper implementation-worker parity.

The heartbeat remains active for rounds 2/3 in executable-work.edn. Next use a
smaller explicit bundle and pin native permissions, absolute cwd, assertion and
artifact-path conventions before calls. The current schedule alias selects v3,
which predates reader-subset repairs. Archive its exact bytes before publishing
v4 with provenance from attempts 043/044/045/054. Source inspection indicates that restored recovery policy/unknown acknowledgement
persist through pause/re-resume until the next owned launch. Re-verify that interim
behavior with a focused fixture before including it in future v4 guidance. No current app/runtime restarts or Due workflow are authorized.


## Final experiment round reviewed-ready

Round2 merged through PR24 as5219264. Final round3/#25 is in draftPR26, with
requirements002 changes-requested and all9 findings dispositioned before proposal.
Proposal003's3 exact edits applied unchanged. Actual005 on58f48dc passes842tests
14558assertionsBB and842/14560JVM, plus seeds/examples and scope proofs.006 approves;
010 closes evidence binding/name-set findings without changed protected source.
The normal namespace guard is local to unqualified deftest syntax; no macro
analysis framework is implied. Earlier rounds2/3-next paragraphs are historical.

This is a reviewed premerge checkpoint. Only after live PR26 admission, merge and
postmerge verification does round3 complete and the finite heartbeat pause. Final
publication is recorded in the PR26 conversation; do not create another checkpoint
PR. All failed/partial attempts, two cap rejections and caller aggregation draft
failure remain retained. No comparative baseline or total caller-cost measurement
exists; conclusions are bounded case evidence, not causal superiority.
