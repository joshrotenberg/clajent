# First-release API audit and accepted support boundary

Status: owner accepted this support boundary on October13,2026. It is not yet a shipped
compatibility guarantee. Audited library source
423a7bcea09a283513d1477e9209842110bde255 on unified-session-structured-contracts, October13,2026.
Mainba5f3e0 is a different saved baseline; app candidate89ade79 stays on dashboard-code-work.
Original round1 audit changed no implementation. Subsequent core hardening is recorded in WORK-LOG.md;
core cadence resumed, while publication/main integration/app restart remain separate decisions.

## Accepted boundary

Support the two native runner entrypoints, common one-shot lifecycle and common managed **text**
lifecycle. Mark optional work contracts, managed structured output, raw signal views and capability
table details experimental. Keep native-only/internal interfaces outside the supported public API.
Ship existing experimental code only with explicit documentation; do not finish the feature backlog
as a prerequisite. Supported means a documented library contract on a tested baseline, not proof of
every native option's effectiveness, a sandbox, durable recovery or universal provider parity.

Runtime inspection found27 exports across five production public namespaces. Accepted classification:
18 supported operations and9 experimental operations. [API-AUDIT.edn](API-AUDIT.edn) records every
export/arity and native recognized-key inventory. Classification is documentation only; nothing is
removed, renamed, rejected differently or given new runtime stability metadata.

| Surface | Supported operations | Experimental operations | Why |
| --- | --- | --- | --- |
| clajent.claude | query! | Advanced option paths below | Same native/common execution evidence; flat Claude vocabulary |
| clajent.codex | exec! | Advanced option paths below | Same execution evidence; exec differs from managed app-server |
| clajent.core | plan, start!, run!, snapshot, cancel! | Structured/resume request paths below | Mature shared sync/async path and portable handle/lifecycle fixtures |
| clajent.session | plan, open!, close!, snapshot, turn-plan, start-turn!, await-turn, turn-snapshot, next-observation!, interrupt!, await-control | capabilities, turn-signals, control-signals, await-structured-turn | Text lifecycle and scoped native controls verified; raw views/table/structured surface evolving |
| clajent.work | None in first supported boundary | prepare, check, prepare-session, check-session, check-structured-session | Useful optional host-code layer; definition/report/callback timing and structured staging still need a deliberate compatibility commitment |

This preserves the original runner/common-interface goal. Experimental work remains usable; it is
not deprecated, removed or evidence of a known defect. A later release can promote it after review.
Internal functions are packaged implementation dependencies, not additional supported facades.

## Arity and ownership audit

- query!/exec!: one option map, optional second host-options map. Native maps are flat; host keys
  binary/on-event remain separate. Native payloads keep provider JSON vocabulary.
- core plan/start!/run!: request, optional host-options. snapshot/cancel!: one actual local handle.
  run! starts a new invocation; it never collects a prior handle. Timed deref limits waiting only.
- session plan/snapshot/close!/turn-snapshot/interrupt!/raw views/capabilities take their documented
  one argument. open!/turn-plan/start-turn!/await-turn/next-observation!/await-control take two.
  await-structured-turn takes exactly three: owned turn, explicit provider format, positive wait.
- All five work operations take three arguments. Example namespaces are repository examples,
  not production API. Consumers cannot assume the examples classpath is part of a built artifact.
- Handle metadata, record/deftype classes, promise mutation, internal atoms/locks and serialization
  are not public contracts. Owned session/turn/control handles belong to the process that made them.
  Returned observed provider IDs are data, not live resources or delegation/permission authority.

## Input support boundary

The accepted ordinary one-shot settings are: provider/prompt/cwd/model/timeout-ms/
provider-options/metadata, plus host binary/on-event. Native counterparts include prompt/cwd/model/
timeout-ms/metadata. Freeze validation and mapping for the documented valid domains; native model
availability and permissions remain provider-owned. Common provider/cwd is explicit, prompt is stdin
data rather than shell interpolation. Provider options are nested only in common requests.

Accepted baseline native provider options for the first supported release:

- Claude: tools, allowed-tools, disallowed-tools, permission-mode, max-turns, system-prompt,
  append-system-prompt. These are requested native settings, not independently enforced grants/tool
  suppression. Other recognized spawn/config/integration/session/agent/debug/budget/effort options
  remain version-bound experimental. Existing explicit unsupported values stay unsupported.
- Codex exec: sandbox and approval-policy. Other recognized reasoning/search/config/profile/image/
  budget/OSS/fork/feature/worktree/native-program options remain version-bound experimental.

Exact recognized-key inventories are recorded in EDN. A recognized key may admit only a fixed
transport assertion or false value; recognized does not mean every value or activity is supported.
These are stability labels, not new option allowlists in code. Valid experimental options keep working.

One-shot session/resume/fork/latest selectors and schema paths (common output-schema, native Claude
json-schema/Codex output-schema) remain experimental for the first release.
Validation/mapping is fixture-tested and selected native behavior exists, but durable continuation,
ancestry and every schema/provider path are not established. Native-only controls remain internal.

Managed text support includes the closed opening/turn container and owned thread/connection admission.
Opening uses explicit provider/cwd/optional binary. Claude baseline launch model/tools/permission-mode/
max-turns and Codex ephemeral/sandbox/approval-policy/reviewer user are in the supported boundary. Codex
requires explicit initialization params/wait and separate thread-start wait. Unknown native initialization
extensions, experimentalApi opt-in, other reviewer modes and advanced thread/turn settings remain
experimental. Codex per-turn model intent is in the supported boundary; other optional typed turn fields
are experimental for this first boundary. Claude has no per-turn options container, including empty.

Important existing differences to preserve, not normalize away:

- core/plan validates that cwd currently exists; session/plan checks lexical intent, can return a partial
  Codex plan and does not establish executable availability. open! requires complete setup.
- One-shot optional nil is generally invalid; omit it. Selected managed turn fields explicitly allow
  nil/false/empty values. They have per-field native authorities, not one shared defaults policy.
- Managed root/control/setup/cleanup waits are explicit positive1..Integer/MAX_VALUE; observation
  polling accepts0..Integer/MAX_VALUE. One-shot optional request timeout is positive signed64.
- One-shot request timeout-ms is an invocation deadline leading to host stop; a timed deref or managed
  wait expiry is only waiting. No implicit managed turn deadline/timeout kill.
- Plan/preflight is not a reservation. Start rechecks state; overlap, closure, foreign ownership or
  unsettled control handover can reject even after a valid plan or root settlement.

## Result, event and error promises

Supported one-shot outer result vocabulary: run-id/provider/status/text/data-presence/session/
usage/cost-usd/duration-ms/schema-validation/error/native, plus documented optional diagnostics.
Status completed/failed/cancelled/timed-out is not the managed status vocabulary. Present data nil
means JSON null; absent data means unavailable. Completed requires native root evidence, not exit0
alone. Raw usage/cost and provider payloads are not normalized accounting or frozen protocol schemas.
Native facades expose library lifecycle fields with provider-native terminal/last-message fields;
raw JSON payload structures and new native event subtypes remain provider/version owned.

Managed text result is closed/tagged: pending has wait-status expired without answer/identity; settled
completed has exact answer/error nil, while failed/interrupted/closed have answer nil and separate
partial-text/error. Terminal reports carry original historical identity. Claude observed session/local
index differs from Codex observed thread/native turn ID. Unknown/withheld IDs remain explicit; requested
or current-next-turn identity never fills them. Native control receipt statuses acknowledged/failed/
closed/pending are separate from root status, and do not prove interruption cause or tool termination.

Support observation polling's wrapper and one consuming poll, not a normalized event schema/full wire
or durable replay stream. Native frame is open version-bound data; queue owner is not each foreign/
child frame's ancestry. Empty does not mean closed or permanently exhausted. Old turn queues remain
historical and do not steal a new turn's lease. Concurrent pollers share consumption. Overflow/loss
semantics follow the documented native buffers; no reliable-delivery guarantee is added.

Core callback envelope/run ownership and bounded observer facts are in the supported boundary. Native
callback payloads remain version-bound. Observer64-entry queue can drop new callback events while
parsing continues; FIFO applies to admitted events. Blocked callbacks can outlive terminal delivery
on a daemon thread. Local errors/pending/loss counters are observations, not callbacks-finished proof.
The [public callback reference](PUBLIC-API.md#one-shot-callbacks-and-event-loss) records the
supported envelope/counter meanings and native payload distinction. Local callback-error messages
keep the final2,048 UTF-16 code units separately from the16-entry diagnostic buffer; this does
not redact text or bound every diagnostic. Compatible local message hardening changes no native
payload/outcome, diagnostic kind, counter domain, export, arity or support tier.

Freeze documented error kinds/reasons/paths on supported paths, not arbitrary exception messages,
stack traces or provider JSON errors. Misuse throws before admission; runtime results retain failure
and possible effects honestly. Not all surfaces uniformly redact/bound caller/native prose: plans
contain prompts and raw native/work diagnostics can contain sensitive text. Avoid blanket redaction
claims. Shape-valid caller reports/work acceptance are not independently established provider evidence.

## Experimental and explicitly outside the promise

- await-structured-turn and work/check-structured-session: exact nil/false/data presence and strict
  explicit parsing exist, but full workflow/native efficacy/review is unfinished. No schema validator.
- Raw turn/control signals: original promise identity is tested; payloads and different provider
  signal sets are low-level diagnostic views. Do not treat Claude context as a Codex start receipt.
- capabilities: static implemented-client table, not negotiated entitlement/admission. Its detailed
  literal structure and feature inventory remain experimental; it currently includes experimental
  operations as implemented. Existing implemented marker is not a supported/stable marker.
- Internal queues/steer/permission/approval replies: native-only, version/opt-in/ownership scoped.
  Queues may automatically consume idle submissions; no common reliable message/adoption contract.
- No crash reattachment, durable handle storage, descendant containment guarantee, normalized billing,
  automatic retries/repair/model fallback, generic permission boolean or global tool-disable promise.
- App/frontend/Elixir/scheduler/MCP service/runtime/language implementation are outside this artifact.

## Findings requiring release disposition

1. Initial JVM Codex exec live exit1 is still unclassified because original diagnostics were omitted.
   Later BB exec and deliberate JVM exec diagnostic passed; app-server controls also passed separately.
   Triage as retained intermittent failure/known issue or close a specific current evidence gap with
   a purposeful bounded probe in round3. Do not invent its cause or label subsequent success a fix.
2. README JDK17+ minimum is broader than actual JDK21 testing. Recommend initial tested support
   baseline macOS, Clojure1.12.5/JDK21 and Babashka1.13.225. Other JDK/OS combinations unverified until
   checked or explicitly supported. Higher/other CLI versions are not automatically verified.
3. Accepted tested native baseline Claude2.1.296/Codex0.162.0. No automatic CLI version admission exists;
   binary overrides preserve user deployment choices. Upgrades require recorded compatibility
   checks; failure data stays honest. A version mismatch is not automatically auth/model failure.
4. Snapshot and capability shapes need named compatibility commitments. Closed fact descriptors
   do not make arbitrary extra fields automatically nonbreaking for strict consumers. Raw native
   leaves are excluded from stable schema promises; capacity/timing implementation values are not
   universal service guarantees. Keep native root and cleanup outcomes separate, including exit137
   after managed success and cancel! true meaning stop requested, not yet completed.
5. Work definition domains/errors differ from closed managed reports: ordinary host functions,
   legacy map acceptance and callback timing matter. prepare performs input/render before final
   one-shot request/schema validation, while prepare-session validates its options/schema boundary
   before callbacks. Keep work experimental rather than changing those semantics during the freeze.
6. Root license/artifact/version/build/consumer checks and exact-candidate independent review are
   still pending. Current synthetic count is strong evidence, not a consumable release or completed
   review. Actions quota is a tooling limit; no assertion of green remote CI.

## Accepted compatibility policy

Within the first selected minor release line, preserve supported names/arities, documented admitted
input domains and required output meanings; patches fix behavior without silent defaults/coercion or
semantic reinterpretation. Breaking pre-1.0 changes require a new minor line and explicit migration
notes. Experimental changes are called out in release notes even when the initial promise is weaker.
No artifact/version number selected here. Provider raw schemas/setting effectiveness are excluded;
new provider versions are checked rather than silently repaired. Exact candidate review/integration
and publication remain later gates. The owner accepted this boundary; package choices are proposed
separately in [PACKAGING.md](PACKAGING.md).

## Audit verification

JVM and BB public inventory/arities/native recognized-key sets match:27 exports, no hidden production
namespace promoted. Focused existing public/request/handle/result/control/example tests each40/880
passed zero failures/errors. These use synthetic peers only; no paid/native call. Prior full647/13983
and optional8/725 retain their original scope, not rerun here. No source/dependency/API/runtime metadata
changed, no new tests/features. Links/classification coverage checked separately. Independent review
unperformed/pending at that audit, with schedule then paused/app preserved/main untouched.
The later30-minute core/app cadences and checkpoints are recorded in DEVELOPMENT.md/WORK-LOG.md.


Post-audit wait hardening preserves caller thread interruption intent: the three managed root/
structured/receipt waits rethrow the original InterruptedException and restore the flag, with no
native cancellation, duplicate send or root-status rewrite. Arity/classification/report domains
remain unchanged; synthetic wait/recollection/cleanup evidence is recorded in VALIDATION.md.
The consolidated [public lifecycle reference](PUBLIC-API.md#lifecycle-and-interruption) distinguishes
these thrown wait exceptions from opening/cleanup failure reports and raw promise semantics.


Further supported-interface hardening: synchronous core/run!, claude/query! and codex/exec! now
restore caller interruption/rethrow the original wait exception without cancelling native work.
Both arities/option validation/native projection/status authorities remain unchanged; catch begins
only after start! returns the original handle. Raw handle/promise deref behavior is unchanged.
Callers needing later collection/cancel retain start! handles; no retry/recovery API is implied.
This is compatible hardening of3existing supported operations, not a new export/tier promotion.


Shared host-cleanup hardening: an interrupted internal terminate! wait now attempts force/exit
cleanup within the existing1000ms forced stage before rethrowing its first InterruptedException
with the worker flag restored. Repeated interruptions do not reset that stage budget. Existing
500ms normal grace/termination facts/legacy helper arities remain; failure to stop stays explicit.
No public worker-interrupt API, native interrupt/cancel semantics, export or support-tier promotion.
This is an internal resource-ownership fix, not a new guarantee of root/receipt settlement or
complete descendant cleanup. Current caller wait interruption still leaves native work running.


Owned-stdio supervisor hardening completes its original closure promise after cleanup rethrow
or interruption of a bounded task drain. It preserves the worker flag at exit and does not
repeat a task wait, change first close cause/native protocol settlement, or turn closure into
root completion. No new worker/control/promise, export, arity, data shape or support-tier change.
One-shot supervisors already settle in the controlled post-cleanup fault fixture; unchanged.


Early owned-supervisor interruption now closes admission with the existing transport/cleanup
failure, preserving any already recorded close cause, then uses the same owned-child cleanup
and original closure promise. One worker-wide interrupt record also retains caught cleanup/fallback
interruptions even if a timed wait consumed the flag. No native interrupt request/replacement
session/public worker-control API/descriptor/export/tier change. Compatible exceptional resource
ownership hardening; no new effective permissions or successful-root assertion.


Supported close! caller cleanup-wait hardening: preserve the existing failed cleanup report and
restore the caller's interrupt flag on InterruptedException. Admission is already closed; the
original supervisor/child/done promise continues, with explicit later collection on the same
handle. Shared failed-opening cleanup retains the outer setup error/no returned handle. This
is compatible flag preservation, not throw conversion/native interrupt/automatic retry/reopen/
worker/promise/export/tier/domain change. No blanket claim for every opening-stage wait.


Common open! setup-wait hardening restores the caller flag after its existing bounded failure
cleanup, retaining original stage/error/no handle and cleanup outcome. A collaborator-restored
flag is temporarily cleared so it cannot short-circuit the cleanup wait. Tested original Codex
initialize reply/thread-result promises; direct native initializer code/authorities remain
unchanged and are not a new supported interface. No throw conversion/retry/remote-effect denial/
new worker/promise/schema/export/arity/tier. Not a universal arbitrary-callback interruption claim.
