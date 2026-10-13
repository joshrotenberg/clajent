# Opt-in native integration checks

The user granted standing authorization on October 12, 2026 for testing both Claude
and Codex runners, including periodic paid provider calls. This supersedes the earlier
three-call limit for testing. It does not authorize unrelated model delegation or
unbounded runs. Use existing authentication; retain requested and observed settings
as separate evidence. Do not automatically retry failures or switch models/providers.

GitHub Actions hours are exhausted for the month. Local JVM/Babashka synthetic checks
are the merge gate; an Actions quota failure is separate from a local test failure.
No Actions workflow is configured in this repository. Avoid automatic paid CI checks.

```sh
# Disabled by default; no binary/auth/network probe occurs without exact opt-in.
clojure -Srepro -M:live
bb test:live

# Two fresh paid turns per invocation, one for each provider:
CLAJENT_LIVE_TESTS=1 clojure -Srepro -M:live
CLAJENT_LIVE_TESTS=1 bb test:live

# A deliberate single-provider diagnostic check (one call):
CLAJENT_LIVE_TESTS=1 clojure -Srepro -M:live codex
CLAJENT_LIVE_TESTS=1 bb test:live claude
```

Only the exact environment value `1` enables the runner and direct helper. The default
synthetic suite never includes the live test runner, even when the flag is set.
It tests the gate and validates the smoke plans without provider execution.

The initial group exercises Claude print and Codex exec through core/start!, so it
checks the native adapters plus common result, callback and process projection.
Each fresh turn asks for one fixed structured marker in a disposable empty cwd;
assert completed status, exact decoded marker, observed session, exit0, observed
events, stopped child and no cwd files. Results print curated evidence only, without
raw prompts/events/stderr/auth. Failed native results retain diagnostics under ignored
work/live-runs for local investigation; never stage or upload these raw files. Cleanup
deletes fixture symlinks without following them into other directories. A failed assertion remains a failure, not a skip.

Each turn has 90s host timeout and bounded cleanup, no automatic retry or continuation.
Claude uses tools[], dontAsk, safe-mode, strict MCP selection, three native turns,
no session persistence and requested 1 USD budget; model defaults to haiku for this
smoke only. Native budget is not a guaranteed hard billing ceiling. Codex requests
read-only sandbox, never approval, ephemeral mode, disabled web search/multi-agent
and low effort. The synthetic prompt asks for no tools, file access or delegation.
The harness does not enforce all native policy/model behavior. Optional explicit
model overrides: CLAJENT_LIVE_CLAUDE_MODEL / CLAJENT_LIVE_CODEX_MODEL. Do not set bare
mode or rewrite authentication for these probes.

## Cadence and evidence

Use the existing 15-minute heartbeat to run this two-turn group approximately hourly
when useful, alternating JVM and Babashka; also run a bounded relevant group after
transport/lifecycle changes or before a milestone merge. Record the last batch time,
runtime, count, actual outcomes and limits in WORK-LOG/VALIDATION so each interval does
not repeat paid work. First establishment may run both runtimes (four total calls).
Do not run unchanged paid tests every 15 minutes. A timeout/error ends that attempt;
investigate before a later deliberate test. The standing authorization remains valid.

The separate managed group below exercises basic duplex/app-server turns. Interrupt,
steer, permissions and queue consumption still need bounded groups with exact IDs
and separate acknowledgment/terminal assertions. Descendant cleanup is unverified.


## First established batch — October 12, 2026, 19:43 PDT

Installed versions: Claude2.1.296, Codex0.162.0. Five total fresh calls:

| Runtime/provider | Outcome | Observed duration |
| --- | --- | --- |
| JVM Claude print | Completed; all seven checks passed | 2,618 ms |
| JVM Codex exec, initial | Provider exit1; three assertions failed | 5,176 ms |
| Babashka Claude print | Completed; all seven checks passed | 2,374 ms |
| Babashka Codex exec | Completed; all seven checks passed | 6,246 ms |
| JVM Codex exec, deliberate diagnostic rerun | Completed; all seven checks passed | 6,451 ms |

Every call stopped its child and left the cwd empty. Initial JVM Codex failure cause
is unknown: the first harness projection omitted diagnostics. Subsequent harness
now retains failures locally, but the original evidence cannot be reconstructed.
This is an unresolved intermittent native failure, not proof of a fixed defect or
runtime incompatibility. No automatic retry. Last batch reference:2026-10-13T02:43Z;
next unchanged periodic batch should be no earlier than approximately03:43Z.
Claude reported0.000698 and0.00013446USD; Codex cost was unavailable. Token counters
are provider-native observations, not comparable billing units. These are one-shot
checks; managed duplex/app-server controls remain unverified live.


## Managed group — October 12, 2026, 20:10 PDT

```sh
# Disabled unless exact opt-in, separate from the one-shot group:
clojure -Srepro -M:live-managed
bb test:live:managed

# At most three model turns: two Claude sequential turns, one Codex turn:
CLAJENT_LIVE_TESTS=1 clojure -Srepro -M:live-managed
CLAJENT_LIVE_TESTS=1 bb test:live:managed
```

Optional single-provider argument works here too: claude selects two turns, codex
selects one. Helpers enforce the same gate. No group is included in default/CI tests.
Each turn has90s wait; Codex initialize/thread creation each have10s wait. Wait expiry
closes the owned connection and retains ignored local diagnostics, never retries or
retargets. Side observations are drained while awaiting root completion. Cleanup is
explicit and fixture deletion does not follow symlinks. Provider launch choices
preserve the same no-edit/auth policy as one-shot smoke; Claude requests a random
fresh UUID and Codex uses an explicit owned stdio endpoint, not daemon discovery.

JVM native group passed **2 tests / 29 assertions**, three completed model turns.
Claude observed requested session2fc73067-6460-4691-845e-1834ec4c89ad on indices0/1,
exact marker both times and event-count2 per root. Codex initialize/thread creation
and start acknowledgment passed; observed thread01a1333a-2540-7232-8b47-f511d758e307,
turn01a1333a-27d8-7372-b7d7-3ce249f64bf6, final marker and scoped event-count15.
Both children stopped with closed-phase closed, fixture directories empty. Usage/cost
remain unprojected/unknown for this managed API; no inferred billing equivalence.

Synthetic harness passed3tests/22assertions on both runtimes (full suite coverage),
including wait expiry/child cleanup/local diagnostic retention. Initial added timeout
test missed io alias; corrected test import. Initial REPL source load saw stale live
helper namespace missing delete-tree!; reloaded both helper files, pure gate/plans
then passed. No process namespace reset or provider call in REPL.

These observations establish this JVM basic managed turn/identity/sequential/cleanup
subset. Managed Babashka native execution, interrupt/steer/approval/queue consumption,
full parameter effectiveness and descendant cleanup remain separate validation.
The earlier one-shot Codex failure is still unclassified; current success does not
explain or prove it fixed. Most recent paid batch reference2026-10-13T03:10Z. Avoid
unchanged periodic calls until approximately04:10Z; alternate runtime when useful.


## Claude close/resume group — October 12, 2026, 20:35 PDT

```sh
# No launch without exact opt-in; separate from other groups:
clojure -Srepro -M:live-continuation
bb test:live:continuation
CLAJENT_LIVE_TESTS=1 bb test:live:continuation
```

At most two Claude model turns, on distinct owned processes. Request a fresh random
UUID and persistence enabled, seed a random toy recall token, await result and stop
first child, then exact resume in the same disposable cwd with a prompt omitting the
token. Check observed ID and exact token equality separately. First-turn or cleanup
failure prevents resume.90s per turn/5s cleanup, no automatic retry, tools[], dontAsk,
safe-mode, strict MCP, no edit/file/network/delegation inputs and existing auth.
The toy session intentionally persists in native history; cleanup deletes the cwd,
not native history. No manual history or authentication file reads are involved.

Four synthetic harness tests/28assertions cover the gate, launch intent, close-before-
resume, literal prompt separation, timeout preventing resume, and incorrect recall
failing despite matching identity. Default suites each378/8366 pass; neither paid
runner is included. Disabled entrypoints skip on both runtimes.

Explicit user-requested Babashka native run at2026-10-13T03:35Z passed1test/18assertions,
two turns without retry. Session86139b80-f03e-4c46-84e2-08ef5cf6d73b observed both times,
distinct child PIDs71446/71899, each turn-index0/event-count2, exact recall passed.
Both children closed/stopped; cwd empty. Installed Claude2.1.296, requested haiku;
observed model/usage/cost remain unprojected/unknown. This establishes immediate toy
history recall across process closure on BB; JVM native continuation, durability,
interrupt/steer/permissions/queues and descendants remain separate. Earlier initial
JVM Codex one-shot failure remains unexplained. Most recent paid batch03:35Z; avoid
unchanged repeat before approximately04:35Z. New targeted control probes are separate.


## Claude native interrupt/settlement/reuse group

```sh
clojure -Srepro -M:live-controls
bb test:live:controls
CLAJENT_LIVE_TESTS=1 bb test:live:controls
```

Separately gated at most two model turns: a bounded text-generation request with
partial messages enabled, then a marker turn only after correlated interrupt ack
and observed root terminal both settle. The control is admitted only after observed
session and root partial text on an unfinished active turn. Early completion fails
as not-exercised; it never becomes a control success or an automatic retry.
Local flush, native acknowledgment, original terminal status/subtype/is_error and
subsequent reuse are distinct facts. The harness does not relabel a success terminal
as interrupted or prove tool termination. Native controls keep their existing scope
and race limits. Tests request no tools/files/network/delegation, fresh UUID, safe/
dontAsk/strict MCP, no persistence, 90s active/terminal/reuse waits,10s control wait,
5s cleanup. Requested max budget1USD/native max-turns3 are not guaranteed billing caps.
The group is outside default/CI tests, even with the environment flag set.

Four synthetic harness tests/30assertions cover disabled launch, active partial
admission, ack-versus-terminal separation, root-error projection with successful reuse,
ack-only timeout preventing reuse/retry, early completion reported not-exercised,
owned-child cleanup and local-only diagnostics. Both runtime opt-out entrypoints skip.


Babashka targeted native run at2026-10-13T03:40Z passed1test/14assertions, two turns,
no retry. Observed session2dd6ed64-c6d1-4493-983d-54f169d14fd9 and correlated control
f639dae2-6c5d-4476-b853-14776a2de429: partial output on active turn, local written,
native acknowledged, root terminal failed/error_during_execution/is_error=true. A new
marker turn completed at index1 on the same connection/session. Child closed/stopped,
cwd empty. Requested haiku/installed Claude2.1.296; model/usage/cost observation unknown.
This validates that BB text interrupt/settlement/reuse subset, not tool termination,
permissions, steer/queue behavior or JVM native controls. Default suites each382/8396
pass. Four total model turns this work batch (recall2/control2), no retries. Most recent
paid batch03:40Z; avoid unchanged repeat before approximately04:40Z. Next new targeted
Codex steer/reuse group remains separate, followed by interrupt/owned queue consumption.


## Codex native steer/reuse group

```sh
# Separate group; no binary/auth/network probe without exact opt-in:
clojure -Srepro -M:live-codex-steer
bb test:live:codex:steer
CLAJENT_LIVE_TESTS=1 clojure -Srepro -M:live-codex-steer
```

At most two turn/start requests and one turn/steer input on one owned stdio endpoint.
A steering input can cause additional model generation within that turn; the request
count is not a guaranteed billed-call ceiling. Start one ephemeral read-only/never
thread with disabled web/multi_agent and low effort, using existing authentication.
Wait for started acknowledgment, observed active turn ID and root partial text with
pending result. Ask for a bounded800-line counting answer; steer with a fresh random
marker supplied only in that later input. The pinned Rust reference documents input
consumption at an item boundary, so acknowledgment may precede visible effect.

Require local flush and native acknowledgment for the captured expectedTurnId, then
matching root completed terminal and exact final marker. Only after those pass start
one fixed marker turn on the same thread, require a distinct turn ID and exact answer.
Wrong marker, missing terminal, RPC error or completion before control are failures;
no retry, queue/new-turn steering fallback or permission changes.90s active/terminal/
reuse waits,10s initialization/thread/start/control waits,5s cleanup. Native model/
usage/cost remain unprojected; do not infer billing from request counts or effort.
Failure traces and stopped-child stderr remain local under ignored work/live-runs.
Default/CI suite excludes the paid runner even with opt-in set. Disposable cwd deletion
avoids following symlinks. Test prompts forbid tools/files/network/delegation, without
claiming those textual instructions independently enforce every native behavior.

Six synthetic tests/46assertions verify the gate/plans, exact control target/input,
active partial admission, scoped final marker/new-turn reuse, receipt with wrong answer
failing without reuse, ack-only timeout, RPC rejection/no retry and early completion
reported not-exercised. Invented fixture answers are harness evidence only. Both
runtime disabled entrypoints skip without launch; default suites pass388/8442 each.


Targeted JVM native invocation at2026-10-13T03:52Z passed1test/19assertions: thread
01a13363-7c09-7071-9fa8-4ed470fae2a6; active partial on turn
01a13363-7e20-7923-bacf-d25a104abdac; steer request3 written/acknowledged/matching,
root completed/scoped/exact random marker. Reuse completed on the same thread at turn
01a13363-9662-7b21-90ea-ca9eae2477d6 with the fixed marker. Child closed/stopped, cwd
empty. Two turn starts/one steering input, no retry. Native model/usage/cost remain
unprojected/unknown; installed Codex reference0.162.0. This establishes the JVM text
steer/reuse subset, not BB native controls, interrupt, approvals, queue consumption,
full parameter effectiveness or descendants. The earlier one-shot Codex failure stays
unclassified. Last paid batch03:52Z; no unchanged repeat before approximately04:52Z.
The next new targeted interrupt/reuse probe is separate.


## Codex native interrupt/settlement/reuse group

```sh
# Separate exact-opt-in group; disabled entrypoints do not launch a child:
clojure -Srepro -M:live-codex-interrupt
bb test:live:codex:interrupt
CLAJENT_LIVE_TESTS=1 bb test:live:codex:interrupt
```

At most two turn/start requests on one owned ephemeral read-only/never thread.
Reuse the bounded800-line no-tool counting input and active partial gate from the
Codex steering harness. After started acknowledgment, require observed active root
partial text and pending result, then send typed turn/interrupt with captured threadId/
turnId. Check local written and correlated RPC acknowledgment separately from the
matching root native interrupted terminal. The interrupt response does not echo a
turn ID; correlation retains the captured target. Require projected interrupted AND
native status interrupted before one same-thread/distinct-turn exact marker turn.
A completed/failed terminal after acknowledgment fails this probe without reuse;
it is never relabeled interrupted. Early completion fails not-exercised, no retry.

90s active/terminal/reuse waits,10s setup/start/control,5s cleanup. Existing auth,
disabled web/multi_agent/low effort, no file/network/tool/delegation toy inputs,
no persistent daemon discovery or host-kill fallback presented as native interruption.
Final owned-child close is cleanup even on failure. Failed probes retain original
settled result when available, active snapshot and stopped-child stderr locally under
ignored work/live-runs. Native model/usage/cost remain unprojected/unknown. Neither
acknowledgment nor a text interruption proves tool termination or descendant cleanup.
The group is absent from default/CI tests even when the opt-in flag is set.

Seven synthetic tests/56assertions verify exact gating, active target/wire, interrupted
terminal with reuse, completed/failed false-positive rejection, ack-only timeout,
RPC rejection/no fallback, early completion with preserved original result, wrong
reuse marker and owned-child cleanup. Both runtime disabled entrypoints skip; default
JVM/BB suites pass395/8498 each. Fixture forced-terminal-status extension preserves
prior defaults; shared harness waits have no new production API or fallback behavior.


Targeted Babashka native invocation at2026-10-13T04:05Z passed1test/18assertions:
thread01a1336f-4423-76c1-99c3-100aabd5cb1e, active partial on turn
01a1336f-4659-70f0-8ca1-fc04f75a327c, control request3 written/acknowledged/captured
target matched. Matching root projected/native interrupted terminal arrived. Same-thread
new turn01a1336f-52c3-7270-84b0-4a88c68963c4 completed with the exact marker. Child
closed/stopped, cwd empty; two turn starts, no retry. Model/usage/cost unprojected/unknown;
installed Codex reference0.162.0. This establishes that BB text interrupt/reuse subset;
JVM native interrupt, BB native steering, tool termination, approvals, queues and
runtime/parameter completeness remain separate. Earlier initial one-shot Codex failure
is still unexplained. Last paid batch04:05Z; no unchanged repeat before approximately
05:05Z. Next new targeted owned queue-consumption group remains separately bounded.


## Codex idle owned queue-consumption group

```sh
clojure -Srepro -M:live-codex-queue
bb test:live:codex:queue
CLAJENT_LIVE_TESTS=1 clojure -Srepro -M:live-codex-queue
```

Separate exact-opt-in group: one toy submission and at most one selected queued start,
one owned stdio connection and fresh non-ephemeral read-only/never thread. Native
history for this toy thread may persist; cleanup deletes the disposable cwd, not
provider history. Other smoke groups retain their ephemeral settings. Initialize declares
experimentalApi=true; recorded opt-in is client intent, not independent native acceptance.
Use existing auth, disabled web/multi_agent/low effort and no tools/files/network/
delegation inputs. Fresh random caller message ID and final marker, without treating
the caller ID as an idempotency key. Queue receipts do not imply delivery or billing.

Require local add flush, validated receipt, complete one-page listing containing the
exact native submission ID/caller ID/literal text, then explicit thread/queue/start
selection. Check local start flush, observed turn-start ID and scoped completed exact
marker independently, then require a fresh complete listing to be empty. A missing/
altered listing prevents start; acknowledgment/start without final answer, wrong
marker or leftover listing fails. No pagination/retry, alternate submission selection,
ordinary turn/steer fallback or daemon discovery. Native auto-consumption is not
assumed.10s setup/queue RPC/start waits,90s root result,5s cleanup; failed stage and raw
results/settled turn/child stderr remain local under ignored work/live-runs. Disposable
cwd deletion does not follow symlinks; no default/CI paid runner inclusion.

Seven synthetic tests/61assertions cover gate/explicit opt-in, exact selected start,
completed marker/observed removal, RPC add rejection, missing/altered listing preventing
start, absent completion timeout, wrong marker and nonempty post-completion listing.
No fixture changes needed. Final JVM/BB default suites each402/8559 pass, zero failures/
errors; both disabled entrypoints skip. Existing JVM nREPL helper load/pure disabled
gate/experimental declaration verified without process reload. Installed experimental
schemas supply queue methods; pinned Rust generic transport has no typed queue helper
and Elixir has no corresponding app-server guide. Native effects remain separately
recorded below; fixture responses do not establish provider behavior.


Initial JVM native probe at2026-10-13T04:20Z failed at queue-add after initialization
and thread creation. Native RPC-32600 explicitly rejected queued submissions on the
ephemeral toy thread01a1337d-8514-7603-b2a9-41c96d28fa90. No listing or explicit queued
start followed; child closed/stopped, cwd empty. Initial paid runner1test/20assertions
had13failures/0errors because subsequent effects were absent. Raw evidence stays at
ignored work/live-runs/codex-queue-c92d6f37-cd44-4620-9727-d7001ab92171.edn. The requested
opt-in flag alone does not establish support for every thread mode. Queue-consumption
remained unverified after this failure; model effects/accounting unknown.

Investigated the explicit native error before another invocation. Changed only this
queue group's fresh toy thread request to ephemeral=false and fixture-tested actual
wire intent. The original failure also exposed a harness report issue: client-message
match compared captured intent, so RPC rejection printed true. Corrected it to inspect
the native echoed clientUserMessageId; rejection now reports false. No production
queue validation restriction or fallback was invented. Any deliberate fresh validation
below follows this changed plan; it is not an automatic retry. Native history may
persist for this group, without manual history/auth reads.


Deliberate changed-plan JVM invocation at2026-10-13T04:25Z accepted the non-ephemeral
thread's queue receipt with matching native client echo, but first list returned
count0/nextCursor nil. Thread01a13381-f4fc-7be3-a56c-85f2981fec7b; native receipt
01a13381-f6e7-7812-91b8-7d75e9a3ccbb. Failed queue-before acceptance; no explicit queued
start followed. Live1test/21assertions had10failures/0errors. Child closed/stopped,
cwd empty. Raw evidence local ignored codex-queue-d5ce4f32-9c8b-44be-a7eb-56e85267d95d.edn.
Receipt exposes no state/status explaining disappearance. Auto-consumption remains
hypothetical; model activity/accounting/delivery/completion unknown. Two native
invocations this interval; no automatic retry or further provider calls.

Original drains discarded raw notifications; these initial traces cannot establish
unsolicited starts/completions. Final bounded recorder now retains such messages and
queue hints locally; fixtures verify retention. It has not run natively yet. The
selected-start native group remains failing, not skipped or reclassified as success.
Final default JVM/BB402/8559 pass. Last native batch04:25Z; no unchanged repeat before
approximately05:25Z. Next bounded investigation targets handler semantics and retained
notifications without creating another turn when listing is empty. Native queue
milestone stays unmerged; earlier initial Codex one-shot failure remains unexplained.


## Automatic owned queue-turn observation

```sh
clojure -Srepro -M:live-codex-queue-observe
bb test:live:codex:queue:observe
CLAJENT_LIVE_TESTS=1 bb test:live:codex:queue:observe
```

This separate diagnostic submits one no-tool marker input on a fresh owned non-ephemeral
thread, with explicit experimental opt-in and prior read-only/never/web/multi_agent/low
settings. No turn/start, thread/queue/start, replacement input or steer is sent. Claim
local incoming-message ownership before enqueue, reject any preexisting fresh-thread
turn, preserve pre-ack notifications and bind only matching-thread turn/started.
Require the observed turn ID for final agent message and root completed terminal,
exact random marker, then a fresh complete empty queue page. Missing start, foreign
thread, receipt-only or wrong marker fails. One fresh thread/sole queued input provides
bounded test correlation; no native submission-to-turn ID echo or general adoption
contract is invented.90s/2048frames root observation,10s setup/receipt/list,5s cleanup.
Native history may persist; no manual auth/history reads. Raw trace retained locally
under ignored work/live-runs even on success, never staged/uploaded.

Four fixture tests/28assertions cover gated launch, automatic start/completion without
explicit start, retained events, wrong marker, terminal before start, foreign-thread
ignore/timeout and receipt-only timeout. Shared fixture automatic modes leave other
modes unchanged. Default JVM/BB406/8587 pass; both disabled entrypoints skip. Existing
JVM nREPL helper load/disabled gate verified without process reload.

Source investigation found the installed native version0.162.0 and matching public
release ref rust-v0.162.0 (treec1382380de69521303b416720a52f42d51af6248). Guessed old
codex_message_processor.rs paths returned404; source index located the moved handler.
Version-aligned thread_queue_processor.rs rejects ephemeral threads and calls the
queue service. ext/queue/src/service.rs enqueue wakes a loaded idle thread; the idle
lifecycle dispatch starts the next queued input and deletes it when starting succeeds.
Thus a receipt can precede an empty listing without establishing final completion.
Explicit selected start also requires idle state and an item that remains queued;
it is not required for automatic idle dispatch. Source explains the earlier empty
listing, but original dropped notifications still cannot prove those past turns.
Official OpenAI app-server docs establish the general notification/terminal lifecycle,
not these experimental queue details. No delegated/Due execution or model comparison.


New purposeful Babashka diagnostic at2026-10-13T04:44Z passed1test/12assertions:
thread01a13392-ce66-7f72-8719-f46a2f1e1950, receipt
01a13392-d0dc-7401-9025-1f32314ed076, unsolicited automatic turn
01a13392-d0e1-7e81-8994-7dfe807cebcc, same-turn completed/exact random marker, complete
post-terminal empty queue page, stopped child/empty cwd. One submission, no explicit
start/steer/replacement and no retry. Raw complete observation trace stays ignored at
work/live-runs/codex-queue-observe-dbf55667-78f7-4dab-9120-ce086de1fd92.edn. Model/usage/
cost unprojected/unknown. This verifies that BB idle automatic-consumption subset;
JVM automatic parity, mid-turn queue/selected start, mutations/approvals/descendants
remain separate. Prior selected-idle probe still fails its wrong pre-start listing
assumption and is not relabeled success. Native ephemeral limitation remains. Last
batch04:44Z; avoid unchanged repeats before05:44Z. Next new mid-turn/interrupt/selected
start group uses observed pending state and version-aligned interrupted-idle behavior.

References: [official app-server lifecycle](https://learn.chatgpt.com/docs/app-server),
[0.162.0 queue request processor](https://github.com/openai/codex/blob/rust-v0.162.0/codex-rs/app-server/src/request_processors/thread_queue_processor.rs),
[0.162.0 queue service](https://github.com/openai/codex/blob/rust-v0.162.0/codex-rs/ext/queue/src/service.rs).

## Mid-turn owned queue, interruption and selected start

```sh
clojure -Srepro -M:live-codex-queue-control
bb test:live:codex:queue:control
CLAJENT_LIVE_TESTS=1 clojure -Srepro -M:live-codex-queue-control
```

Separate exact-opt-in group, at most two root starts, one queue submission and one
interrupt. One fresh owned non-ephemeral read-only/never thread, no tools/files/network/
delegation input, disabled web/multi_agent and requested low effort. Existing auth only;
native toy history may persist, disposable cwd is deleted without reading native history.
Require first turn to be unfinished with observed partial text, enqueue a fresh nonce
marker and verify a complete page with its exact native ID/caller ID/text while active.
Then require correlated interrupt acknowledgment AND matching-thread/turn interrupted
native root terminal. List again and require the same item remains before explicitly
starting its exact ID. Require a distinct matching completed turn with exact final
marker and a fresh complete empty queue page. Receipt/acknowledgment alone cannot pass;
early completion, disappearing input or a different terminal fails without replacement,
steer, alternate selection or retry.10s setup/RPC/start waits,90s active/root waits,
5s child cleanup. Bounded side observations and every stage retained in ignored local
work/live-runs even on success; no raw traces staged/uploaded. Other live groups remain
separate and the older failing idle-selected assumption is unchanged.

Four fixture tests/65assertions cover exact gate, full request sequence/ID selection,
raw terminal retention, rejected add, missing active/post-interrupt listing, completed
rather than interrupted root, acknowledgment-only timeout, wrong final marker and
early-completed root without mutation. Existing fixture modes suffice; no transport
change or public API promotion. Both default suites pass410tests/8652assertions, zero
failures/errors; disabled entrypoints skip, existing JVM nREPL load/disabled gate checked.
Native results are recorded below separately from synthetic evidence.

One purposeful JVM native batch at2026-10-13T04:57Z passed1test/16assertions. Fresh thread
01a1339f-be0c-74a0-ae05-93319ace8b87, first turn01a1339f-c8c2-7a31-b9f1-859456bb2360,
submission01a1339f-d448-78f2-a5c0-5d734bcedf18. Exact input was listed while active;
interrupt request5 acknowledged, matching native interrupted terminal observed, same
item remained listed. Explicit selected start then completed on distinct turn
01a1339f-d45a-72d3-8975-2d2694a98c37 with exact random marker and empty final queue.
Child closed/stopped, cwd empty. Two root starts, one add and one interrupt, no retry.
Raw available side observations/RPC replies/projected native terminals retained locally
at ignored work/live-runs/codex-queue-control-09fb5bd9-14cd-47cb-991d-1c1a8e3bf596.edn.
Managed projection consumes scoped deltas; this is not a full wire capture. Model/usage/
cost remain unprojected/unknown. Installed native version reference0.162.0. This verifies
that JVM sole-item mid-turn interruption/explicit-consumption subset, not multiple-item
selector enforcement, mutations, BB parity, approvals or descendant cleanup. The older
idle-selected probe still fails its pre-start listing assumption, not relabeled success;
earlier one-shot Codex failure remains unexplained. Latest batch04:57Z; no unchanged
repeat before approximately05:57Z. Local synthetic checks gate the scoped milestone;
no Actions usage. Next bounded group is queue mutations after observed interruption, removing all toy
inputs without intentionally starting them. Unexpected automatic activity must be reported.

## Interrupted owned queue mutation group

```sh
clojure -Srepro -M:live-codex-queue-mutation
bb test:live:codex:queue:mutation
CLAJENT_LIVE_TESTS=1 bb test:live:codex:queue:mutation
```

Separate exact-opt-in group on one fresh owned non-ephemeral no-edit/no-tool thread.
Observe active partial, send one correlated interrupt and require matching native
interrupted terminal before enqueue. Three fresh caller IDs/literal toy inputs; require
a complete exact initial page, replace second input and require fresh complete content,
reorder IDs third/first/second and require fresh independent order/content. Require
three native deleted=true receipts and a final complete empty page. Mutation receipts
cannot establish listing effects or delivery. No selected start/steer/replacement-root
fallback, automatic retry or consumption claim. Existing read-only/never/web-disabled/
multi_agent-disabled/requested low-effort settings and auth; native toy history may
persist, no manual history/auth reads/deletion. Disposable cwd cleanup does not follow
symlinks. One explicit root start, three submissions, one update/reorder/interrupt and
at most three deletes. Unexpected automatic generation from submitted inputs remains
possible and fails the probe, rather than implying a no-charge outcome.

Claim the message lease after interrupted root settlement; retain bounded raw side
notifications while awaiting mutation RPC results. Reject unexpected owned turn starts/
other turn IDs and stop further mutations once observed. Notifications may race RPC
replies, so up to three inputs may already be admitted before detection.2048 observation
record guard,10s setup/RPC/start waits,90s active/root waits,200ms final observation after
empty listing,5s cleanup. This finite observation window is not permanent inactivity
proof. Available native replies/terminals and side observations retained in ignored local
work/live-runs even on success, never staged/uploaded; managed scoped deltas are projected,
not a full wire recording. Remaining queue state/effects after failed mutations may be
unknown; no automatic rollback/delete retry.

Four fixtures/54assertions cover exact gate, mutation sequence/explicit order and fresh
content checks, wrong interrupted terminal, rejected update/reorder, missing update/
reorder effects despite receipt, false delete receipt, and unsolicited turn detection
without start/steer fallback. Existing fixture modes suffice; no public/API changes.
Native evidence is recorded separately below.

Both default suites pass414tests/8706assertions, zero failures/errors; disabled entrypoints
skip, existing JVM nREPL helper load/disabled gate verified without process reload.
Final focused fixtures pass on both runtimes after allowing the bounded notification/
RPC race in the unsolicited-start test. That race is not a provider retry.

One new bounded Babashka native batch at2026-10-13T05:10Z passed1test/17assertions.
Thread01a133ab-49a6-7183-bc20-2c3060b3cca2, interrupted root
01a133ab-4bb8-7881-93e7-8d88e0276a20; native submissions
01a133ab-5ba0-7a90-8420-728ab058ede5,
01a133ab-5ba2-7782-ab2c-95638086cce4,
01a133ab-5ba2-7782-ab2c-9589b373d90a. Fresh initial/replacement/reordered listings all
matched exact IDs/caller IDs/text; update receipt updated, reorder acknowledged,
three delete receipts true, fresh empty page. No unexpected owned turn observed during
RPC/final200ms window, child closed/stopped, disposable cwd empty. One explicit root
start, three submissions, one update/reorder/interrupt and three deletes, no selected
start/steer/retry. No queued input consumption or permanent inactivity claim. Raw trace
local ignored work/live-runs/codex-queue-mutation-caa24f75-4558-4092-94b5-9015e841ffb8.edn;
managed scoped deltas are projected, not a complete wire capture. Model/usage/cost unknown.
Installed Codex reference0.162.0. This verifies BB interrupted-thread text mutation effects;
JVM native mutation parity, multiple-item selected consumption, approvals, parameter
runtime effectiveness and descendants remain separate. Earlier failed idle-selected
assumption and unexplained initial Codex one-shot failure remain explicit. Latest paid
batch05:10Z, no unchanged repeat before approximately06:10Z; relevant new probes are
separate. No Due delegation/comparison/independent provider review. Local checks are merge
gate, no Actions usage or public publication.

## Non-head selected consumption and remaining automatic turn

```sh
clojure -Srepro -M:live-codex-queue-selection
bb test:live:codex:queue:selection
CLAJENT_LIVE_TESTS=1 clojure -Srepro -M:live-codex-queue-selection
```

Separate exact-opt-in group on one fresh owned non-ephemeral read-only/never thread.
Observe active partial/correlated interrupt/matching native interrupted terminal, then
add two literal random marker inputs with distinct caller IDs. Require exact complete
listing of both inputs, explicitly select the second ID while first remains queued,
and require matching distinct completed root with second marker. Observe the first
input's automatic matching-thread start/distinct-turn final first marker/completed
terminal; require final complete empty queue page. Two explicit starts, two submissions,
one interrupt and three expected total root turns including the automatic one. No
ordinary replacement/steer/retry/selection substitution, no invented native submission-
to-turn echo or public automatic adoption API. Existing auth only, disabled web/multi_agent,
requested low effort/no-tool/no-edit inputs. Native toy history may persist; no manual
history/auth reads. Disposable cwd removed without following symlinks.

Collect managed side observations while awaiting selected start and terminal, retain
pre-ack frames and replay them after the selected turn ID is known, then drain the final
managed side queue before claiming the connection lease. The automatic remaining turn
may already have started or completed at handover. Bind only matching-thread observed
start; exclude interrupted/selected IDs and require a sole distinct automatic ID.
Foreign/unbound terminal frames cannot establish completion; missing start times out.
Wrong selected/remaining marker, interrupted remaining terminal, extra observed start
or nonempty final queue fails. Available RPC/native terminals/raw side observations stay
in ignored local work/live-runs even on success, not a full wire capture.2048 observation
record guard/10s setup and start/90s active-root-automatic waits/5s cleanup; no permanent
inactivity or known billing/model claim. Unobserved activity/accounting stays unknown.

Four fixture tests/60assertions cover gate, exact second-ID wire selection, scoped two
answers/empty queue and automatic events before selected acknowledgment/managed handover,
wrong selected/remaining answer, interrupted remaining root, extra turn, leftover queue,
missing/foreign start timeout. New explicit auto_tail fixture setting leaves default
behavior unchanged. Initial helper parse failed due to one missing close delimiter;
repaired before any execution/native calls, then focused BB4/60 passed. Native outcome
is recorded separately below.

Default JVM/BB each418tests/8766assertions passed, zero failures/errors; both disabled
entrypoints skip and Python fixture compile passes. Existing JVM nREPL helper load/
disabled gate verified without process namespace reload.

One new bounded JVM native batch at2026-10-13T05:27Z passed1test/16assertions. Fresh
thread01a133ba-6d45-7e10-b07e-859f84c638d5, interrupted root
01a133ba-6fc3-7131-8d89-0354e565573a. Exact complete listing held submissions
01a133ba-80c0-73a1-8a54-9a7ceeb73e88 (first),
01a133ba-80c2-71d2-bffd-c8cca58b06e8 (second). Explicit second-ID selection completed
on turn01a133ba-80c6-7432-9961-45f6caaa5c37 with exact second marker. Remaining first
input automatically started on distinct turn01a133ba-90e2-7502-9355-d1b92fbbfccf,
observed through the connection lease, and completed with exact first marker; final
complete queue empty, child closed/stopped, disposable cwd empty. Two explicit starts,
two submissions, one interrupt, three observed roots, no retry/fallback. Raw available
evidence local ignored work/live-runs/codex-queue-selection-1cf76c20-cc52-4560-a683-3ced061ee3ad.edn;
managed scoped deltas are projected, not full wire capture. Model/usage/cost unknown.
Installed Codex reference0.162.0. This verifies JVM two-item non-head selection plus
automatic remaining consumption on this owned thread, not arbitrary concurrent queues,
native submission-to-turn ID echo or public adoption API. BB selection parity, JVM
mutation parity, approvals/full parameter effects/descendants remain separate. Older
idle-selected probe's wrong listing assumption remains a recorded failure and initial
Codex one-shot failure unexplained. Latest paid05:27Z; no unchanged repeat before06:27Z.
No Due delegation/comparison/independent provider review; local checks gate merges,
no Actions usage or public publication.

## Managed Codex structured final answer

```sh
clojure -Srepro -M:live-codex-structured
bb test:live:codex:structured
CLAJENT_LIVE_TESTS=1 bb test:live:codex:structured
```

Separately selected exact-opt-in group: one fresh owned ephemeral thread and one explicit
turn/start, no retry, steer, queue, continuation or replacement. Disposable toy input
asks for a JSON object with a random marker and integer value7. outputSchema requires
both properties, exact enum values and no extras. The harness independently parses the
entire scoped final answer and checks that exact contract, including integer type and
no trailing document. It is a checker for this probe, not a general JSON Schema engine.
Start acknowledgment/partial text cannot pass; matching acknowledged thread/turn and
native completed terminal are required. Requested schema and exact start params retained;
effective model, usage and cost remain unknown unless separately exposed.

Requests read-only sandbox, approval never/reviewer user, low effort/summary none,
ephemeral thread; disables shell_tool, multi_agent, apps and web search using version-
aligned feature/config names. Prompt/developer instructions request no tools/files/
network/delegation. These are requested controls, not proof that every tool is absent:
there is no universal disable-all-tools field in this typed turn API, and configured MCP
availability is not audited by this probe. Observed request frames or non-answer tool/
action items fail the probe and close the child; this is detection, not rollback of any
already executed action. No program, auto-review or delegated task is requested.

10s setup/start waits,90s root wait,2048 retained observation records,5s cleanup. Raw
available side frames, requested settings, managed final projection and closure saved
locally under ignored work/live-runs on success or failure; not a complete wire capture.
Disposable cwd is checked for unexpected files then removed without following symlinks.
Existing authentication only; no manual auth/history reads. Default/CI excludes this
paid group; standing user authorization covers this bounded native runner test.

Five synthetic tests/61assertions cover exact gate/no launch, independent schema-marker/
type/extra/trailing-text checking, nested exact wire and controls, foreign completion
filtering through existing fixture, receipt/rejection/missing-final/failed-root/timeout/
unexpected-action cases and no replacement/retry. Initial BB run had4failures from a
small PushbackReader buffer and incorrect raw-string access to managed keyword frame
keys; fixed the harness, preserving acceptance requirements. Focused BB then passed5tests/60assertions; one later observed-thread-settings
assertion brings this group to61. The added projection assertion initially wrongly expected an empty fixture reply; both
full503/10107 had1failure. Corrected it to the existing synthetic model/provider/approval/
sandbox reply; final full JVM/BB503tests/10107assertions pass.
Both disabled entrypoints skip; native evidence follows.

Sources: [0.162.0 feature names](https://github.com/openai/codex/blob/rust-v0.162.0/codex-rs/features/src/lib.rs),
[turn parameters](https://github.com/openai/codex/blob/rust-v0.162.0/codex-rs/app-server-protocol/src/protocol/v2.rs).

One purposeful BB native invocation at2026-10-13T10:20Z passed1test/12assertions:
thread01a134c6-961c-76a3-b9f2-b3aeaefd5865, turn01a134c6-9836-7943-9a52-5c2c957a760e,
matching completed terminal, exact random marker/integer7 final JSON, requested schema
retained/no observed actions/stopped child/empty cwd.44 available records saved only at
ignored work/live-runs/codex-structured-52e1459c-8baf-496d-a985-c7174f7f4299.edn.
Native thread/start reply reports gpt-6-astra; after this run the harness adds a curated
observed-thread-settings field, fixture-checked without another paid call. Effective
generation identity/usage/cost remain unknown. Native version0.162.0; read-only version
check exit0 emitted PATH-alias permission warning. No retry or alias mutation. This
verifies that BB structured-final subset, not every setting's effect/JVM parity/approvals/
descendants. Latest paid batch10:20Z; no unchanged repeat before about11:20Z. Other useful
new parity groups remain separately bounded. Earlier native failures remain explicit.


## Babashka steer counterpart and retained success evidence — October 13

Steer group now retains available stage replies/snapshots/managed terminal projections
and after-control side observations on success and failure under ignored work/live-runs.
2048 observation guard, same waits and two-start/one-input bounds, no third start/retry/
fallback. Explicit reuse start acknowledgment ID and native completed terminal required.
Requested settings and reported thread config are separate; effective generation model/
usage/cost remain unknown. Active-phase side draining is unchanged; not full wire capture.
Synthetic7tests/65assertions plus full JVM/BB504/10126 pass (one initial test delimiter
repair before execution; no acceptance failures). Both disabled entrypoints skip.

One purposeful BB group at2026-10-13T10:32Z passed1test/22assertions: thread
01a134d1-ab23-7081-afdb-ba72fbab886f, steered turn01a134d1-ad24-7810-8a3a-74e7ecf0fc18,
matching request3 acknowledged after observed active partial, exact random-marker final
completed root. Distinct reuse01a134d1-c683-7812-99d2-50470f865c75 acknowledged/completed
on same thread, fixed marker, child stopped/cwd empty. Two starts/one steering input;
not guaranteed billed-call count. Raw25records ignored
work/live-runs/codex-steer-fea3d382-051a-4e6a-b798-53ebadd2d526.edn, never staged/uploaded.
Reported thread gpt-6-astra/openai/low/never/readOnly network false/default tier and
inherited reviewer auto_review. No request frame retained; incomplete capture does not
prove reviewer inactivity or execution. Future steer plans now explicitly pin user,
fixture checked after this run with no paid repeat. Native reviewer behavior remains
unverified. Last native10:32Z; no unchanged steer repeat before about11:32Z. This closes
BB text steer/effect/reuse parity; broader tools/approvals/parameters/descendants remain.
See [native coverage matrix](NATIVE-COVERAGE.md) for other runtime gaps.


## JVM interrupt counterpart and retained success evidence — October 13

Interrupt group now saves available stage replies/snapshots/after-control side observations
on success and failure under ignored work/live-runs.2048 observation guard plus bounded
failure summaries; same10s setup/start/control,90s active/root/reuse and5s cleanup waits.
Explicit user reviewer thread plan. Reuse requires its own start acknowledgment, matching
ID and native completed terminal. No third start/retry/fallback on failed reuse or recorder
limit. Synthetic10tests/76assertions and full JVM/BB507tests/10146assertions pass; no
initial failures. Both disabled entrypoints skip; narrow existing JVM nREPL load/pin/gate
pass without process reload. Active-phase side draining is unchanged, so this is available
managed evidence rather than full wire capture.

One purposeful JVM group at2026-10-13T10:45Z passed1test/22assertions: thread
01a134de-4819-7911-9427-be6bf2102ac1, interrupted turn01a134de-49e5-7153-b249-eb6310b2b668,
request3 written/native acknowledged/captured target matched after active partial.
Matching projected/native interrupted root then distinct same-thread reuse
01a134de-5aaf-7600-8bb9-cabc2a197667 acknowledged and completed with exact marker.
Child closed/stopped, cwd empty; two explicit starts/one interrupt, no retry. Raw19records
local ignored work/live-runs/codex-interrupt-b42ea0d9-d716-405c-bb74-34e9654843d6.edn.
Native thread reply gpt-6-astra/openai/low/never/user/readOnly network false/default tier;
no retained request frame. Reviewer user is requested/reported, not reviewer execution
or native permission-effect validation. Effective generation model/usage/cost unknown.
Version0.162.0 exit0 alias warning, no mutation/retry. This closes text interruption/reuse
parity with prior BB group, not tool termination/full descendants/approvals/parameters.
Latest native10:45Z; no unchanged interrupt repeat before about11:45Z. Earlier steer/
structured windows and native failures stay separate; next JVM Claude recall/control.


## JVM Claude recall counterpart and per-child success traces — October 13

Continuation group now records success and failure with guarded2048 observations plus
bounded failure/closure summaries. Per-child open/result/close stages and available side
frames; local child-index is not a native turn ID. Retain requested settings/prompts,
exposed init fields and raw terminal usage/modelUsage/total_cost_usd separately. Require
root success/exact token/session/stopped child before resume and matching observed
session/distinct positive child PIDs for completed aggregate. Launch failure, wrong
identity/token, cleanup/timeout/recorder limit cannot start resume; no retry/third child.
Existing90s root/5s cleanup, tools[]/dontAsk/safe-mode/strict-MCP/requested haiku/budget
and intentional toy persistence limits unchanged. Managed projection is not full wire
capture or broader history durability proof. Python fixture metadata extension leaves
prior defaults unchanged. Synthetic8tests/56assertions and full JVM/BB511/10174 pass;
one focused metadata expectation initially mismatched existing BigDecimal decoding,
corrected expectation only. Both disabled entrypoints skip; JVM nREPL gate/prompt pass.

One purposeful JVM group at2026-10-13T11:03Z passed1test/21assertions: observed requested
session1bcb0f06-e0ad-4983-9a6a-fcdb824376ef both times; PIDs33596/34027 stopped/closed,
root successes/index0/event-count2 each, exact random token recalled with second prompt
omitting it, empty cwd. Two turns/no retry. Raw10records ignored
work/live-runs/claude-continuation-26e76e55-909a-46a3-99f8-344e71be9703.edn. Init reports
claude-haiku-5-5/dontAsk/2.1.296 for requested haiku. Native terminal usage/modelUsage/
cost fields retained; reported totals0.00049565 and0.00064546, resumed modelUsage
4 input/86 output versus resumed usage2 input/43 output. These counters have distinct
reported scopes; do not sum across resume or infer billed invoice/effective identity.
Native toy history intentionally remains, no manual auth/history reads/deletion. This
closes immediate JVM recall parity with earlier BB subset, not durable/general persistence,
tools/permissions/descendants. Latest native11:03Z; no unchanged recall repeat before
about12:03Z. Next new JVM Claude control counterpart is a separately bounded group.


## JVM Claude control counterpart and strict root settlement — October 13

Updated control group retains success/failure opened/active/written/acknowledged/terminal/
reuse/closed stages and available side observations.2048 guard plus bounded failure/
closure summaries; same90s active/root/reuse,10s control,5s cleanup and no-retry bounds.
Ack must match captured session/connection/local index and follow written status. Require
scoped failed root type result/subtype error_during_execution/is_error true before reuse;
natural success and unrelated error subtype fail without second turn. Reuse requires
native root success/exact marker/same session+connection/next local index. No invented
Codex interrupted status/native turn ID/cause code; this is controlled settlement evidence,
not universal interruption causality or tool/descendant proof. Requested settings and
reported init/raw terminal usage/modelUsage/cost fields remain distinct. Synthetic8tests/
70assertions and full JVM/BB515/10214 pass, no initial failures. Both disabled entrypoints
skip; Python compile/existing JVM nREPL narrow helper/gate pass without process reload.

One purposeful JVM group at2026-10-13T11:19Z passed1test/22assertions: session
6bf703db-7729-4b1d-8cfc-9479332cf215, PID59957, owned connection
f85a6248-5e73-4e43-9b7b-115e87e7b0ae, active partial/index0, control
50a46fb6-bc6c-44ab-842f-51fb6959ade0 written/correlated acknowledged, matching root
failed/error_during_execution/is_error true, then same-connection/session completed
exact marker at index1, child stopped/cwd empty. Two turns/one interrupt/no retry.
Raw17records ignored work/live-runs/claude-control-8407a33e-5409-4ce5-8d97-659deb27e055.edn.
Init reports claude-haiku-5-5/dontAsk/2.1.296 for requested haiku. Native error text is
opaque EDE diagnostic with result_type=user/last_content_type=n/a/stop_reason=null, not
interruption-cause enum. Error terminal reports zero usage/cost despite observed partial;
no billing completeness/free activity claim. Reuse total_cost_usd0.0001396 and raw usage/
modelUsage retained separately; no summed invoice or effective identity inference.
Core controlled text settlement/reuse now has JVM/BB evidence. Latest native11:19Z;
no unchanged control repeat before about12:19Z. Recall11:03Z has its own window; common
contract mapping work requires no paid repeat. Remaining limitations in NATIVE-COVERAGE.


## Common managed-interface smoke group

Commands: `CLAJENT_LIVE_TESTS=1 bb test:live:common` or
`CLAJENT_LIVE_TESTS=1 clojure -Srepro -M:live-common`. Optional provider selector claude/codex;
default runs one fresh turn on each, no retries/replacement turns/control submissions.
Exact environment gate applies before any resource creation; default/CI never runs this group.
Common open/start/await/snapshot/close/next-observation paths are used. No native starter
wrappers or direct side-queue calls remain in the harness. Available observation headers and
raw native frames/root signals are retained under ignored work/live-runs, capped2048 normal
records plus failure classification and available-root-or-pending summary (at most2050). Setup has explicit10s initialization/thread waits; root90s,
cleanup5s. Claude first observed init is included in the root wait, not guaranteed at opening.
Each uses a new disposable cwd/random literal marker, no-edit/no-tool/no-network/no-delegation
prompt. Claude requested haiku/tools[]/dontAsk/safe-mode/strict-MCP/max-budget1/no persistence.
Codex ephemeral/read-only/never/reviewer user/low with shell_tool/apps/multi_agent/web disabled
in requested thread config. Common process argv remains pinned; settings are intent, not
universal tool-disable/MCP audit or effective generation/accounting adoption proof.

Pass requires common completed exact marker after whitespace trim, native successful terminal
with actual matching connection/session-or-thread/turn identity, no unexpected observed action,
common closed/stopped direct child and empty cwd. Bounded side inspection catches available
actions; it cannot undo an execution or establish complete inactivity/wire capture/descendant
termination. This smoke does not interrupt roots: control receipts are synthetic evidence in
this batch. Raw metadata remains provider-scoped/ignored locally, no summed invoice or effective
model claims. Failure remains failure; no automatic retries or quota-failure relabeling.


## First BB common-path native batch — October 13

One new authorized BB common group at2026-10-13T13:54Z passed2tests18assertions, one fresh
Claude root plus one fresh Codex root/no retry/control call. Both common open/start/await/
snapshot/close paths completed exact random markers, matching native terminal identities,
stopped/closed direct children and empty disposable cwd; no action observed in available
managed side/terminal evidence. Claude sessiona2daa417-d3fd-477b-aa28-fdd6fdcabe9f/localindex0,
connectiond2f99100-a892-4d55-854f-42c4ea324968/PID63247. Requested haiku/init reports
claude-haiku-5-5/dontAsk/2.1.296; raw result usage/modelUsage/cost retained, total_cost_usd
0.0004932500000000001. No normalized invoice/effective generation identity inference.
Codex thread01a1358b-1a67-7991-add4-5519451cf051/turn01a1358b-1c25-72e3-964d-c7b30724ff9d,
connection819c1b46-bd4f-4c6f-bb01-873b0d92c4aa/PID63638; generation model/usage/cost unknown,
native creation configuration is not retained by this common harness. Raw4/40records ignored
common-claude-a40b2f7b-29ae-4dc5-9dd1-408fa3538a7d.edn and
common-codex-7b3039fb-196a-4b3e-839c-5387a2bb221b.edn. No universal tool-disable/MCP audit/
complete wire/inactivity/descendant/interruption/permission/every-parameter claim. Native
versions2.1.296/0.162.0 exit0; Codex read-only version check warned PATH alias permission,
no alias mutation/retry. BB common smoke closes this bounded basic-path gap; JVM common live
counterpart remains separate. No live interrupt/control receipt or reviewer execution claim.
Latest paid batch13:54Z; no unchanged common repeat before about14:54Z.


## Common observation-path harness migration — October 13

The common harness now uses only common observation polling and original native root signal
access, without rebinding native starters/direct polling. Existing bounds/settings/gate/no-retry
are unchanged. Empty ends one local drain, not root waiting. Native request/action detection
remains acceptance failure, future literal frames remain data. Failed root reports preserve
common sanitized error; post-cleanup diagnostics retain available root or explicit pending,
not assumed settlement from stopped child. Synthetic7tests97assertions and JVM/BB583/11847
pass after correcting two test assumptions (four initial assertion failures); optional Malli
5/472 unchanged. Disabled entrypoints skip. No native repeat this interval. The13:54Z two-root
BB batch used prior native diagnostic capture and is not relabeled as new-path native proof.
A separately bounded JVM common counterpart after about14:54Z remains useful before merge.


## Requested JVM common-path observation/snapshot batch — October 13

One explicitly requested new JVM counterpart batch started2026-10-13T14:38Z and passed
2tests22assertions: one fresh root per provider/no retry or live control call. Common opening/
start/observation/root wait/session snapshot/turn snapshot/close all exercised on JVM. Both
matching native successful random-marker roots, completed local snapshot/result-realized true,
callback counts0/closed trackers, no observed action, stopped direct children and empty cwd.
Codex thread01a135b3-3cab-7113-8d17-6e39cbc1d942/turn01a135b3-3ee7-7cb0-adbb-11ac511e2794,
connectiondd81923c-a332-4366-844a-9f0c59ba802f/PID76157; event-count38/cleanup exit0.
Claude session82c95242-3b20-4944-bc8f-372c0f14ea41/localindex0,
connectionaa050d45-8fba-46d4-ae53-434f2b0673da/PID77695; event-count2/cleanup exit137 after
successful root. Closed/stopped child verified; graceful shutdown/termination stage not
captured by common projection, do not claim graceful exit or treat cleanup exit as model root
failure. Requested haiku/init reports claude-haiku-5-5/dontAsk/2.1.296; raw usage/modelUsage/
total_cost_usd0.00017044 retained separately, no invoice/effective generation inference.
Codex generation model/usage/cost/creation config remain unknown in this common harness.
Raw40/4records ignored common-codex-442c386d-002b-4e4a-8c23-3603482f642d.edn and
common-claude-1f82d5d5-4d02-4afd-bbd1-0dedb988264a.edn. Managed side evidence is not full
wire/tool-disable/MCP/inactivity/descendant/approval/runtime parameter proof. CLI versions
0.162.0/2.1.296 exit0; Codex alias permission warning/no alias mutation or retry.
This is the requested new JVM observation/snapshot counterpart, not unchanged BB repeat:
prior13:54Z BB batch retains its old diagnostic-path scope. No common live interruption receipt
probe in this pair. Latest paid batch14:38Z; no unchanged common repeat before about15:38Z.


## Separately selected public common interrupt group

```sh
CLAJENT_LIVE_TESTS=1 bb test:live:common:controls codex
CLAJENT_LIVE_TESTS=1 clojure -Srepro -M:live-common-controls claude
```

Exactly one explicit `claude` or `codex` argument is required; omitted/both/duplicates reject
before resource creation. Exact live opt-in applies even to helper entrypoints. This is a
separate group from the ordinary common one-root-per-provider smoke: one fresh owned connection,
at most two start attempts and one interrupt attempt, no automatic retry/replacement/steer/queue
fallback. Counters record local attempts, not a billing ceiling or proof of absent remote effects
on immediate failure. A fresh random reuse nonce appears only in the second toy prompt.

Common opening/turn snapshots/side polls/interrupt/receipt wait/root wait/closure are the execution
path. Raw original native signal values are diagnostic evidence only. Require active scoped
partial and pending root before requesting interrupt; early natural completion fails rather than
skipping or sending another turn. Written acknowledgment must match the exact active identity
and raw native request ID. Root settlement must independently match that identity and actual
native terminal: Codex `interrupted`, Claude root `error_during_execution`/is_error true (opaque
native cause, no invented interrupted enum). Only then explicit reuse starts; require same owned
connection/session or thread, distinct observed Codex start/terminal ID or next Claude local
index, native success and exact trimmed nonce. Receipt alone never starts reuse or proves cause.

Production invocation budgets: initialization/thread creation10s each where applicable; active
partial90s; control receipt10s; first terminal90s; reuse terminal90s; individual native signal
waits10s; cleanup5s. Wait expiry fails and closes the direct owned child; closure cannot prove
remote inactivity/descendant interruption. Available evidence is capped at2048 normal records
plus at most two failure/closure summaries. Native64 side-buffer limits still apply; trace overflow
is explicit failure. Raw diagnostics only under ignored work/live-runs; never stage or upload.
Empty side poll is no observation, not exhaustive wire/terminal proof; owner identifies queue,
not every raw frame's ancestry. Deferred permission/approval requests or observed tool actions
fail acceptance; detection cannot undo an action or guarantee universal tool/MCP disablement.

Codex requests ephemeral/read-only/never/reviewer user/low and disabled shell/multi_agent/apps/web
through the existing common factory. Claude requests haiku (or explicit test model env), tools[],
dontAsk/safe mode/strict MCP/max budget1 USD/max turns3/no persistence and partial messages.
Requested controls remain distinct from exposed native init/configuration and actual model,
usage/cost/authority. Toy native history may still persist; no manual auth/history reads/deletion.
Raw native result usage/modelUsage/cost can be retained separately without normalization/summing.
Independent provider review/A-B/delegation is not part of this runner test group. First intended
new native probe is separately selected BB Codex after green synthetic JVM/BB checks; Claude and
remaining runtime counterparts are separate bounded work, not silently bundled.


## Public common Codex interrupt batch — October 13, 15:30Z

One new separately selected BB Codex batch passed1test/15assertions through public common
open/start/snapshot/side poll/interrupt/await-control/await-turn/close. Two start attempts yielded
observed distinct native roots, one interrupt attempt/request3 written and correlated to exact
active thread/turn/connection; matching native interrupted terminal settled before reuse.
Reuse completed exact random marker, same owned thread/connection, distinct start-observed and
terminal ID, stopped direct child exit0/empty cwd. No retry or provider fallback.
Connectiondee48d08-e2ee-417a-90cc-f83108181d72/PID88523,
thread01a135e3-15bd-7741-82f6-c79263f94fac,
interrupted01a135e3-1814-7aa2-831b-85295da6bbac,
reuse01a135e3-2cb4-7f70-a6cb-58847fa6017f. Reuse snapshotcompleted/result-realized/event-count36,
command callback counts0/closed tracker; not execution/grant/descendant proof.
Raw53records ignored common-control-codex-2b562d9d-ff17-4561-becb-1b793a611ecc.edn.

Acceptance action detection covers managed request/control-request frames, tool-use blocks and
non-text tool items, not every kind of CLI activity. Native user-source sessionStart hook
started/completed is explicitly observed, duration7ms; hook effects/commands were not investigated
or inferred.24 MCP startup status notifications are present, not an audit of MCP availability or
a tool-disable guarantee. No detected tool/request action under this predicate is not global
inactivity or hook suppression. Detection cannot undo actions. Read-only CLI0.162.0 check exit0
warned PATH alias creation permission/no mutation/retry. Requested never/user/read-only/ephemeral/
low/disabled features are retained; creation config/effective generation model/invoice unknown.

One raw thread/tokenUsage/updated notification is scoped to reuse turn: total/last both18335
(total input18302/cached input14592/cache-write input0/output33/reasoning output0), context
window258400. Retained as native report only, not normalized accounting: interrupted root usage
unknown, no summing/reconstruction/free-generation or invoice claim. Common report accounting
fields remain unknown even though this raw notification is exposed. Claude common receipt and
JVM Codex common receipt counterparts remain separate. Latest paid batch15:30Z; no unchanged
common Codex control repeat before16:30Z. Ordinary common root group's14:38Z window remains
separate; no ordinary-root repeat this interval.


## Claude public control diagnostic scope

The next separately selected Claude BB invocation uses the existing group/limits: one owned
connection, two start attempts/one interrupt attempt, active partial90s/control10s/root90s/
reuse90s/cleanup5s, no retry/fallback. New diagnostic projection selects only a root init matching
the actual active observed session and owner connection, never requested/foreign/child identity.
It retains init model/permissionMode/version and each raw terminal usage/modelUsage/total_cost_usd
separately; zero, null, missing and empty values remain distinct. Top normalized effective model/
usage/cost remain unknown. Action-detection scope is explicitly managed-tool-and-request-evidence,
not native hook/config inactivity. This is report enrichment, not an acceptance relaxation or
new model/tool/callback capability. The earlier BB Codex group remains1test15assertions; no paid
repeat for new metadata. The enriched runner adds one scope assertion,16 assertions per selected
new native invocation. Fixture request detection may occur after interrupt admission; acceptance
still fails and forbids reuse, without asserting the send can be undone.


## Public common Claude interrupt batch — October 13, 15:40Z

One separately selected BB Claude batch passed1test/16assertions, two start attempts and one
interrupt attempt, no retry. Public path observed active partial/localindex0 and known native
session/connection; written request51d1e5ae-92c0-41c3-ac94-5333f3b227fc receipt correlated to
that exact identity. Independent matching root terminal failed/error_during_execution/is_error
true before same-session/connection next localindex1 native success/exact random-marker reuse.
Native cause remains opaque EDE diagnostic, not a verified interruption-cause enum. Session
5fd4ab9f-f353-4d34-9b7a-5c6d2f0d981d/connection9df6dcbb-4699-423f-8974-fb3e993b90e7/PID95396,
reuse snapshotcompleted/result-realized/event-count19/zero permission callbacks/closed tracker.
Child stopped/closed exit0, empty cwd. Raw16records ignored
common-control-claude-7df549c2-7c4a-4e44-ac4b-5e5494678e3b.edn. No tool/request action detected
under explicit managed-tool-and-request-evidence scope; no global inactivity/MCP/hook/descendant
or permission-grant proof. Available system subtypes init2/status2/thinking_tokens2, no retained
hook events; absence of these events is not hook-suppression proof.

Read-only Claude2.1.296 version exit0. Requested haiku/partial/tools[]/dontAsk/safe/strict MCP/
max turns3/max budget1USD/no persistence retained; matching root init reports claude-haiku-5-5/
dontAsk/2.1.296 separately. Interrupted terminal usage fields0/modelUsage{}/cost0 despite active
partial: no free-generation/complete accounting inference. Reuse terminal raw total_cost_usd
0.00010172, usage2input/47output/cache-read2842/cache-create248; modelUsage reports
claude-haiku-5-5/canonicalModel/provider firstParty/costBasis list with corresponding raw
values. No sum/normalization/invoice or unqualified effective-generation identity inference;
common normalized fields stay unknown, exact per-terminal metadata preserved separately.
Latest paid batch15:40Z; no unchanged Claude public controls before16:40Z. Codex15:30Z retains
its53record scope/raw hook/MCP/token notification evidence and no repeat before16:30Z.
Ordinary common roots14:38Z remain separate. Public common control native evidence is BB on
both providers; JVM direct-native baseline/synthetic public contracts are distinct from a new
JVM public-control live counterpart.


## Public common JVM Codex interrupt counterpart — October 13, 15:53Z

One new separately selected JVM Codex public control group passed1test/16assertions at
unchanged source3b0315e/f23a9ca code tree. Two start attempts yielded two observed root turns;
one written interrupt/request3 receipt matched actual active thread/turn/connection. Independent
matching native interrupted root settled before distinct same-thread/connection start-observed
completed exact-marker reuse. PID36278/connection84fe66b6-4915-4dd9-be65-fb2bbe77cd87,
thread01a135f7-a740-7a71-8ba7-e0f430de3a54,
interrupted01a135f7-a988-7b13-9533-12660a08a636,
reuse01a135f7-b9d6-7a50-b35c-3acff84cdc2a. Native root startedAt/completedAt report
15:53:05/15:53:09Z and15:53:09/15:53:12Z. Reuse snapshotcompleted/result-realized/event-count37,
zero command callbacks/closed tracker. Direct child stopped/closed exit0/empty cwd/no retry.
Raw59records ignored common-control-codex-63d0245d-5b29-4acd-9abc-195f8cb4cd28.edn.

No tool/request action detected under explicit managed-tool-and-request-evidence predicate;
not global inactivity/tool-disable/permission grant/descendant proof. Native user-source
sessionStart hook started/completed8ms and30 MCP startup status notifications observed;
hook commands/effects uninvestigated, MCP availability/suppression unverified. Creation
configuration/effective generation identity/invoice remain unknown despite requested
read-only/never/user/ephemeral/low/disabled features. Codex0.162.0 read-only version exit0,
PATH alias creation permission warning/no mutation/retry. Per-terminal accounting maps empty,
not zero usage. One reuse-scoped tokenUsage notification reports total/last17208/input17174/
cached13440/cache-write0/output34/reasoning0/context258400. Raw counters are not normalized,
summed with interrupted generation or treated as invoice/free-generation evidence.

This closes scoped public Codex controls on JVM and BB (old BB15:30Z group1/15 retains its
prior harness-version scope); does not relabel direct-native10:45Z or BB native proof. Claude
public controls remain BB15:40Z only; JVM public counterpart separate next. Latest paid batch
reference15:53Z; no unchanged JVM Codex public controls before16:53Z. BB Codex16:30Z/BB Claude
16:40Z windows and ordinary common root14:38Z scope remain distinct. No other provider call.


## Public common JVM Claude interrupt counterpart — October 13, 16:08Z

One separately selected JVM Claude public group passed1test/16assertions at unchanged
source91cf23f/f23a9ca code tree. Log created16:08:39Z; two start attempts yielded active local
index0 and explicit reuse index1, one interrupt attempt, no retry/other provider call. Active
partial/actual session/pending root, written receipt requeste9a5c814-ae32-4913-a945-c75d22812dac
matched exact session/connection/index. Independent native root failed/error_during_execution/
is_error true before same-session/connection next-index success/exact random marker.
Opaque EDE diagnostic retained, not an invented interrupted enum/cause proof. Session
 d56bd0de-4679-4f94-9a45-502f79ba75c4, connectionba5b58f7-92b5-400c-b7ad-2dff88f649c2/PID68768;
reuse snapshotcompleted/result-realized/event-count17/zero permission callbacks/closed tracker.
Direct child stopped/closed exit137 after successful reuse, empty cwd; common view retains no
termination stage, so no graceful shutdown or force-stage inference/model-root failure claim.
Raw14records ignored common-control-claude-364531b5-6125-4104-a7ba-5b7102747ed7.edn.

Read-only CLI2.1.296 exit0. Requested haiku/tools[]/dontAsk/safe/strict MCP/partial/max turns3/
max budget1USD/no persistence retained; matching root init reports claude-haiku-5-5/dontAsk/
2.1.296 separately. Interrupted terminal reports usage0/modelUsage{}/cost0 despite partial,
not free or fully accounted generation. Reuse raw cost0.00015585000000000002, usage2input/
51output/cache-read2455/cache-create528; modelUsage raw firstParty/list/canonicalModel
claude-haiku-5-5 retained per terminal. No normalization/summing/invoice/unqualified effective
identity claim; common normalized fields unknown. System side subtypes init2/status2, no
retained hook events, not hook/MCP-suppression or global inactivity proof. No detected tool/
request action under managed-tool-and-request-evidence scope, not permission/descendant proof.

This closes scoped public control/runtime baseline for both providers on JVM and BB. Older
BB Codex15:30Z1/15 and BB Claude15:40Z1/16 retain exact prior harness scopes; direct-native
runs remain separate. Full parameters/native approvals/descendants/experimental queue parity/
structured-JVM/alternate toolOutput/public work integration remain explicit limits. Latest paid
batch16:08Z; no unchanged JVM Claude public controls before17:08Z, JVM Codex15:53Z before16:53Z,
BB Claude16:40Z/BB Codex16:30Z independent windows. No other paid group this interval.
