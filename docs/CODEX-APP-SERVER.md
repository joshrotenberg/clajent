# Codex app-server foundation

This is an internal, fixture-validated transport, separate from `codex exec`.
Opt-in live groups cover initialize, thread creation, one managed text turn,
steer/reuse, interrupt/settlement/reuse and several experimental queue sequences,
each with stopped-child cleanup. Native queued submissions are rejected on ephemeral
threads. Approval actions remain unverified live. Installed 0.162.0 schemas and the
Rust wrapper guide broader mappings. See [LIVE-TESTS.md](LIVE-TESTS.md) and
[NATIVE-COVERAGE.md](NATIVE-COVERAGE.md).

## Owned connection and request outcomes

Open only an explicit binary/argv/cwd. Connection initialization checks a reply
then flushes initialized; ready is a local sequence, not a notification ack.
Writes, incoming messages and RPC pending tables are bounded; frame payloads are
limited to 1 MiB. There are 64 queued writes plus at most one writer task. Separate
written/reply promises distinguish local flush from RPC acknowledgment. Timed deref
limits waiting only, without retry or abandonment. First close resolves pending
waiters and performs shared normal/forced host cleanup, not native interruption.
Managed server requests use the approval or decline-and-report paths below. See README.md for queue
loss/failure, closure and snapshot details.

The process/queue implementation lives in `internal.owned-stdio`, shared with
the Claude duplex foundation. Codex retains its own RPC router, initialization and
turn/control semantics.

## Typed thread creation

`internal.codex-thread/params` is a pure mapping; `start!` requires a ready owned
connection and returns write/reply/result promises. Omit optional keys; explicit
nil and unknown keys fail before RPC admission. All currently generated stable
thread/start request properties are covered below. Experimental fields, resume,
fork and turn settings remain separate contracts.

| Clojure key | Native field | Accepted value |
| --- | --- | --- |
| `:cwd` | `cwd` | Absolute nonblank path without NUL; planning does not check existence |
| `:model` | `model` | Nonblank string without NUL |
| `:model-provider` | `modelProvider` | Nonblank string without NUL |
| `:approval-policy` | `approvalPolicy` | `untrusted`, `on-request`, `never`, or typed granular JSON map |
| `:approvals-reviewer` | `approvalsReviewer` | `user`, `auto_review`, legacy `guardian_subagent` |
| `:sandbox` | `sandbox` | `read-only`, `workspace-write`, `danger-full-access` |
| `:ephemeral` | `ephemeral` | Boolean, including false |
| `:base-instructions` | `baseInstructions` | String without NUL; empty allowed |
| `:developer-instructions` | `developerInstructions` | String without NUL; empty allowed |
| `:config` | `config` | JSON object with string keys, vectors and compatible values |
| `:personality` | `personality` | `none`, legacy `friendly` or `pragmatic` |
| `:service-name` | `serviceName` | Nonblank string without NUL |
| `:service-tier` | `serviceTier` | Open nonblank string without NUL |
| `:session-start-source` | `sessionStartSource` | `startup` or `clear` |
| `:thread-source` | `threadSource` | Open nonblank string without NUL |

Granular approval is `{"granular": {...}}` with required boolean `rules`,
`sandbox_approval`, `mcp_elicitations`, and optional boolean `request_permissions`,
`skill_approval`; unknown nested keys fail. These are JSON/string keys, not keyword
aliases. Config/typed override resolution and support for custom strings remain
native-owned; passing a field is not proof it was applied. Native enums and RPC
string values do not need CLI leading-dash restrictions. No untyped param escape
hatch is introduced by this wrapper.

A valid matching RPC reply resolves the result as created with a reference:

```clojure
{:provider :codex
 :id "019b1e96-6935-7a02-a61e-325504b0b832"
 :connection-id "local-connection-uuid"}
```

Preserve the observed UUID spelling; require canonical hyphenated UUID syntax
without trimming/coercion, not a fabricated fallback ID. The generated schema says
new native IDs are UUIDv7; the client checks syntax, not version/ancestry. The
reference's connection identity is local, independent of native thread identity.
Full native RPC response is retained, including reported settings and unknown
metadata. Thread/start reply acknowledgment is not turn completion or proof of
persistence/policy enforcement/model execution. Full Thread/ThreadStartResponse
schema validation is not implemented.

Thread/started notifications have no client request correlation ID. They stay in
the connection's caller message queue, including interleaved/unrelated identities;
they never supply a missing response ID or replace it. RPC and identity failures
resolve failed without closing an otherwise usable connection or automatic retry.
Effects of a creation with an invalid/missing reply identity can remain unknown.
Connection EOF resolves the creation operation as closed, without binding a thread.
Repeated deref returns the same resolved creation result. This is an internal
reference, not a public portable-session or exclusive-thread ownership guarantee.

## One managed text turn

`internal.codex-turn/start!` accepts the ready connection, its created thread
reference, and one nonblank literal text prompt. Provider, thread UUID and local
connection ID are checked before admission. It sends `turn/start` with `threadId`
and a text input array. Other input types and turn settings are not mapped yet.

```clojure
(def turn (codex-turn/start! conn created-thread "Explain the fixture"))
@(:started turn) ; observed turn ID from the matching RPC reply
@(:result turn)  ; a separate terminal outcome
```

Written, raw start acknowledgment, observed start and result promises are separate.
A turn claims the connection's incoming message stream; overlapping starts and raw
readers fail busy. An already polling raw reader also prevents turn admission.
Release occurs before result publication, allowing a sequential turn immediately
after completion. This is local consumer ownership, not cross-process exclusivity.

At most 64 early frames are buffered while awaiting the start reply. Once its
nonblank opaque turn ID is observed, notifications must match both that ID and
the thread UUID (case-insensitive UUID comparison). Other messages, including
server requests, remain available through the turn's bounded 64-message side queue;
unsupported requests are declined and reported as described below. Early-buffer/side-queue excess explicitly
fails and closes the connection. Callers should drain side messages during a turn.

Streamed final-answer items are retained even when completion's items are empty.
Narration and deltas are partial evidence, never successful final-answer fallback.
Partial text is capped at 8,192 characters; snapshot preview at 240 characters.
Completed, failed, interrupted and transport-closed outcomes remain distinct.
Native terminal/error/item evidence is retained on terminal outcomes; accounting
is currently nil. Malformed identity/evidence and RPC start errors close conservatively
without retry. Missing final-answer evidence fails a settled completed turn but
leaves the connection reusable. EOF before start acknowledgment binds no turn ID;
EOF afterward retains partial text. Local close is host cleanup, not native interrupt.

This lifecycle has synthetic checks on both runtimes and opt-in native basic-turn
and steer/reuse checks. Structured inputs and full response validation remain
unimplemented; native coverage is limited to the groups in LIVE-TESTS.md.

## Active-turn steer and interrupt

`internal.codex-turn/steer!` takes the connection, managed turn and one nonblank
literal text prompt; `interrupt!` takes the connection and managed turn. They
derive the thread and observed turn ID from the handle. Steer sends `threadId`,
`expectedTurnId`, and a text `input` array; interrupt sends `threadId` and `turnId`.
These mappings follow the installed 0.162.0 generated schemas and Rust wrapper
`8af7cfbd54d87a5812f33196ece369160caee9d2` (`src/app_server.rs`). The optional steer
`clientUserMessageId` and structured inputs are not mapped.

```clojure
(def stop (codex-turn/interrupt! conn turn))
@(:result stop) ; RPC acknowledgment, failure or connection closure
@(:result turn) ; separate terminal outcome, possibly still pending
```

Controls return written/raw-reply/result promises. An acknowledged steer requires
its response's `turnId` to match the captured target; interrupt requires an object
response. Raw native metadata and RPC error code/data are preserved. Acknowledgment
does not establish model consumption, tool termination, queue delivery or terminal
interruption. Native `turn/completed` still governs the turn's terminal result.

Require the same owned connection, active message consumer and running observed
turn. Starting and settled targets fail before registration. Encoding happens
outside the connection lock; a constant-time final admission check runs under that
lock, serialized with observed terminal settlement. If the turn settled or its
consumer changed during encoding, reject without sending and retire the waiter.
The rejected request ID remains consumed. A control admitted before settlement
may still reach the native peer after completion; its explicit native turn-ID
precondition handles that race. No control is retargeted to a later turn.

RPC rejection or invalid control response resolves the control as failed, without
failing the active turn, closing the healthy connection, retrying or invoking host
termination. Remote effects may remain unknown; use the separate terminal outcome.
Late control replies can resolve after the old turn completes and a new one starts;
they retain the original captured target. Connection loss closes pending controls
and the active turn. Repeated calls are explicit requests, not automatic retries.
No steer-to-new-turn/queue fallback is provided. These are internal maps/functions,
not a public session API or a security boundary against caller mutation.

The opt-in `test:live:codex:steer` group checks a captured active turn, matched
acknowledgment, a scoped completed terminal with a fresh marker supplied only in the
steering input, then same-thread marker reuse with a new turn ID. The opt-in
`test:live:codex:interrupt` group checks observed active partial, correlated interrupt
acknowledgment, a matching native/projected interrupted terminal and same-thread/new-turn
marker reuse. Both check stopped-child/empty-cwd cleanup; see LIVE-TESTS.md.
Interrupt acknowledgment retains the captured target; the native response does not
echo a turn ID. Neither text check proves tool termination or descendant containment.
Synthetic events remain fixture evidence only.

## Server request responses

The public managed-session surface is `clajent.session/pending-callbacks` and
`clajent.session/respond-callback!` (see UNIFIED-SESSIONS.md). Command approvals
(`item/commandExecution/requestApproval`) take `"accept"`, `"acceptForSession"`,
`"decline"` or `"cancel"`. File-change approvals
(`item/fileChange/requestApproval`) support the simple `"accept"` and `"decline"`
decisions through the same path. Responses use the existing decision envelope:
`{"id": request-id, "result": {"decision": decision}}`. No additional file-change
fields or policy-amendment objects are mapped.

Approvals must match the active thread and turn. Command requests validate
`itemId` (string), `startedAtMs` (signed 64-bit integer), and optional `kind`
(`command` or `writeStdin`). Preserve full raw params and the exact native method
in pending callbacks. The historical pending/snapshot kind
`:codex-command-approval` now includes file-change and manually handled requests;
use each request's `:method` to distinguish them. `:item-id` can be nil for an
unsupported request. RPC IDs are distinct from `itemId` and `approvalId`; strings
and signed 64-bit numbers are retained without coercion.

Permissions approval response fields are not documented in this repository, so
permissions requests follow the unsupported-request path, along with user input,
MCP elicitation and unknown methods. By default, a managed turn immediately sends
`{"id": request-id, "error": {"code": -32601, "message": "Unsupported Codex server request: METHOD"}}`.
It retains the request as a side observation, with the outgoing envelope at
`[:native :frame :response]` in `session/next-observation!`. This is local response
admission evidence, not a native acknowledgment. These requests do not remain
pending and cannot stall the turn waiting for an unavailable callback response.

The decline is enqueued without blocking and never fails the turn. One connection-level
ledger, keyed by request ID, owns the answer state of every server request: `:received`,
`:claimed` (by a typed reply, a manual reply or the default decline), `:sent` or
`:send-failed`. Every path that answers goes through one compare-and-set from `:received`
to `:claimed` and then sends; the loser is a no-op (an explicit reply that loses gets
`:approval-not-pending`). A send that fails is reported as `:response-error` on the observed
frame, moves the entry to `:send-failed`, and is retried by the next connection write, a light
retry loop and the settlement sweep until it is sent or the connection closes. The ledger keeps
every ID the connection has answered (a `:sent` entry keeps only its ID and method), so a replayed
ID is never answered twice; a request the ledger no longer holds as `:received` is not exposed to a
later turn. A request whose ID the ledger already holds with a different method (including a typed
approval's ID reused by another request) leaves the existing entry untouched: it is reported as a
side observation with `:protocol-violation` and is neither answered nor claimed.

Each `:received` entry is tagged, when the connection receives it, with the turn that owned the
message lease at that moment (untagged when idle). A turn's settlement sweep only declines entries
tagged with that turn or untagged ones, so a slow sweep of an old turn never touches a newer turn's
request.

A turn declines only requests for its own thread, or with no `threadId`. Another thread's
request stays in the ledger and is declined at settlement; nothing is dropped at a cap. At
settlement (terminal, interrupt or close) every request still `:received` that belongs to
this turn or to no turn is declined, including requests that arrive after the terminal event
and manual requests the caller did not answer. Unsupported requests get the `-32601` error; typed
approvals left pending get their typed decline (`{"result": {"decision": "decline"}}`), so they
never accumulate. A manual reply still being
encoded when the turn settles is declined instead of sent, so it is answered once either way. The same handler declines
requests that arrive while no turn is consuming messages. Unsupported requests are not
tracked by the turn after the reply is queued and do not count against the typed cap below
(manual ones have their own cap of 64). The default `-32601` JSON-RPC error is a local choice;
how Codex handles it has not been verified live.
Notifications receive no response. Foreign thread/turn approvals remain side
observations and cannot be approved as part of this turn.

A caller that understands an otherwise unsupported method can explicitly opt into
manual handling before starting the turn:

```clojure
(def turn
  (session/start-turn! handle
    {:prompt "Do the work"
     :provider-options {:server-request-policy :manual}}))
;; Read pending-callbacks, then answer the exact observed ID:
(def reply
  (session/respond-callback! turn request-id {:result {"nativeField" "native value"}}))
(session/await-control reply 2000)
```

`:server-request-policy` is local and never sent in turn/start params. Its default
is `:decline`; only `:manual` opts into caller responsibility for unsupported
requests. The caller must drain observations, reply or interrupt, and bound its
waits. A raw reply has exactly one key: `:result` containing JSON-compatible data,
or `:error` containing a JSON object with integer `"code"` and string `"message"`
(and any native error data). The request ID is supplied separately; the caller
cannot replace it. Typed approval requests still require their typed decisions.

The internal `codex-turn/respond-callback!` uses the same tracker and response
path; `respond-command-approval!` remains an alias. Written/result promises retain
captured identities and report local flush only. Native execution, approval
caching and terminal completion remain separate evidence. Responses never resolve
client RPC waiters sharing the same ID.

Bound distinct typed approval IDs to 64 including admitted replies. Exact duplicates
never reopen a request; changed method or params under the same ID fail and close.
Reserve one response while encoding and recheck ownership at queue admission.
Encoding/queue rejection allows correction only while the request remains active.
Terminal settlement and connection closure expire outstanding requests, including
encoding reservations. Stale, foreign, duplicate-response and cross-connection
targets cannot send. Snapshots expose counts and closure only.

Fake app-server tests cover file-change accept/decline, unsupported-request default
errors and observations, explicit raw result/error replies, late and duplicate requests, retried failed declines,
foreign threads (more than 64), requests after the terminal event, encoding at settlement, bursts of unsupported requests, identity, duplicates, capacity, EOF and encoding/queue/closure races. Every new wait is bounded. Approval
and unsupported-request responses remain unverified live.

## Experimental owned queue submission

`internal.codex-queue/add!` supports one literal text input on this owned endpoint.
Initialization must explicitly declare `{"capabilities": {"experimentalApi": true}}`;
omitted/false values cannot admit queue calls. Invalid nonboolean opt-in fails
before initialization sends a frame. The snapshot records the declared opt-in after
successful initialization, not independently confirmed native capability support.
Other initialization capability fields retain their existing raw behavior.

```clojure
(connection/initialize!
  conn {"clientInfo" {"name" "clajent" "version" "0.0"}
        "capabilities" {"experimentalApi" true}} 2000)
;; Use the thread reference returned by internal.codex-thread/start!.
(def queued (codex-queue/add! conn created-thread "caller-message-1" "Follow up"))
@(:written queued) ; local flush
@(:result queued)  ; selected queue RPC acknowledgment, not turn completion
```

Require a ready connection and its connection-tagged Codex UUID thread reference;
check again after encoding at admission. There is no daemon discovery, cross-process
routing, portable session or exclusive native thread-ownership claim. The caller
supplies a nonblank opaque message ID and nonblank text without NUL. This text-only
subset emits threadId, clientUserMessageId and one text input with text_elements [].
The schema provides no expected-turn selector for add. The caller ID is not assumed
to be an idempotency key; repeated explicit calls are separate submissions.

Separate written/raw-reply/result promises retain the captured thread and caller ID.
`:queued` requires a queuedSubmission object, nonblank native submission ID, matching
client message ID and input array. Preserve the raw response and unknown metadata.
This is selected response validation, not complete UserInput validation or proof
of identical returned content. No start, steer, delivery, persistence or completion
is inferred. A native queue may change afterward; this is a receipt, not a queue
mirror. Native error/invalid reply fails this operation without killing a healthy
connection or retrying. EOF closes it; remote effects can remain unknown.

Wait timeouts only limit waiting. Encoding/queue rejection retires the RPC waiter
and sends no submission; closure during encoding stays responsive. Queue-change
notifications carry threadId and remain caller messages (managed-turn side messages
while a turn owns the consumer). Drain those bounded messages; they do not supply
missing receipt IDs or resolve operations. Structured input variants remain separate contracts.

The 0.162.0 experimental schema supplies this mapping. The pinned Rust wrapper has
generic RPC transport but no typed queue/experimental-opt-in helper; Elixir has no
app-server guide. Synthetic checks cover acknowledgment during an active turn,
opt-in, literal payloads, bad replies, foreign/closed targets, wait-only timeouts,
EOF, close during encoding and full writer queues on both runtimes. Native 0.162.0
rejects queued submissions on ephemeral threads (RPC -32600); the wrapper imposes no
local persistence restriction or fallback. On an idle non-ephemeral thread a receipt
can be followed by an empty listing because native idle dispatch may already have
started the input; see "Native idle queue automatic dispatch" below.

## Experimental queue listing and visibility

`internal.codex-queue/list!` reads one page for the same ready, opted-in endpoint
and its thread reference. Use the two-argument form for native defaults or pass
only `:cursor` and `:limit`. Cursor is an opaque string or nil: preserve empty
strings/whitespace without trimming, reject NUL. Limit is nil or an integer from
0 through 4,294,967,295, as the generated nullable uint32 declares. Zero is not
rewritten into a default; actual native behavior remains unverified. Omitted keys
are omitted on the wire; explicit nil becomes JSON null. Unknown keys/types fail
before RPC registration.

```clojure
(def page (codex-queue/list! conn created-thread {:limit 20}))
(def listed @(:result page)) ; :listed, :failed or :closed
(:submissions listed)        ; raw ordered selected-validated rows
(:next-cursor listed)        ; fetch another page explicitly if appropriate
```

Written/raw-reply/result promises remain separate. A `:listed` result requires a
data array whose rows contain nonblank string `id`, string `clientUserMessageId`
and an input array. Retain all raw input variants and unknown metadata; this is
selected field validation, not full UserInput validation or content equivalence.
Preserve order and duplicate IDs, without local deduplication. Native nextCursor,
when present, must be string or null. Preserve absence separately from explicit
null; do not fabricate an end-of-queue claim from an omitted cursor.

The RPC reply does not include threadId. The result retains its captured requested
thread and correlates the exact RPC ID; notifications never supply missing identity
or data. Interleaved matching/foreign queue-change hints remain caller messages,
or managed-turn side messages while a turn owns the stream. A page is native RPC
observation at one time, not a synchronized queue mirror. It can become stale after
receipt. There is no automatic refresh, pagination, model delivery or turn start.

Malformed selected evidence/native RPC rejection fails this operation without
closing a healthy connection or retrying. EOF closes it. Wait timeouts only limit
waiting; closure during encoding rejects without sending and retires its waiter.
Both runtimes' synthetic fixtures verify explicit pages/default/null boundaries,
raw structured input/metadata, active-turn visibility, change hints, bad replies,
endpoint/opt-in guards, timeouts, EOF and responsive closure. Live behavior remains
unverified. Queued-turn start is described below.

## Explicit queued-work removal

`internal.codex-queue/delete!` removes one explicit queued submission ID on the
same ready, opted-in owned endpoint and its thread reference. Take the opaque ID
from a queue receipt/page or supply it explicitly; it is distinct from caller
clientUserMessageId and RPC request ID. Require a nonblank string without NUL;
preserve spelling/whitespace without UUID parsing or coercion. Encode threadId
and queuedSubmissionId, with the same final admission guard after encoding.

```clojure
(def removal (codex-queue/delete! conn created-thread submission-id))
(def receipt @(:result removal))
(:deleted? receipt) ; native true/false only when :status is :acknowledged
```

Written/raw-reply/result remain separate. Require an object with boolean deleted;
both true and false produce `:acknowledged` and retain `:deleted?`, target thread,
submission ID, RPC ID and native metadata. Missing/null/nonboolean values fail
without fabricating false. The reply echoes no thread/submission identity, so RPC
correlation retains the captured target; change hints supply no fallback identity.
The native boolean has no reason field: false is not locally relabeled as missing,
consumed or cancelled. An acknowledged removal is not active-turn interruption,
tool termination, guaranteed nonconsumption or model delivery evidence.

Native errors/malformed replies fail this operation while leaving a healthy
connection reusable. EOF closes it with unknown remote effects and captured IDs.
Waits do not retry; full outbound queue or closure during encoding retires the RPC
waiter without sending. No queue refresh, replacement ID, interrupt or host-kill
fallback is provided. Change notifications remain bounded caller/turn-side messages;
read a new page explicitly for later observed queue state.

Both-runtime synthetic fixtures check add/list/delete visibility while a managed
turn remains pending, true/false replies, exact opaque IDs, metadata, change hints,
invalid replies/native errors, opt-in/foreign/closed endpoints, wait-only timeouts,
EOF, responsive close during encoding and write backpressure. Native deletion effects
are covered by the opt-in `test:live:codex:queue:mutation` group (see below).

## Managed queued-turn start

`internal.codex-turn/start-queued!` explicitly sends `thread/queue/start` through
the same opted-in ready endpoint and its thread reference. Two arguments omit
selection; the options map supports only `:submission-id`, a nonblank opaque string
without NUL or nil. Preserve omission, explicit null and exact spelling; native
selection behavior is not independently verified. There is no caller-message-ID
alias, local selection cache, automatic queue-start, exec or steer fallback.

```clojure
(def turn
  (codex-turn/start-queued! conn created-thread {:submission-id submission-id}))
@(:started turn) ; observed turn ID from the matching RPC reply
@(:result turn)  ; separate scoped terminal evidence
```

Queued/text starts share one consumer lease, bounded pre-ack/side buffers, approval
tracker, native controls and terminal projection. Check opt-in/endpoint before
claiming queued launch and again at final admission; verify the consumer lease
under the lock after encoding for both launch methods. Overlap/raw readers fail
busy. Rejected encoding/backpressure/closure releases the lease and retires the
waiter without sending or retrying. Release before result publication permits
sequential queued or text turns. Steer/interrupt and command approval responses use
the same active observed turn ID and owned connection after queued start.

Written/start acknowledgment/observed-start/terminal promises remain separate.
Reply binding checks the same selected nonblank turn ID evidence as text start,
not the full generated Turn schema. The reply's possible terminal status/items
are not a terminal fallback: a matching thread/turn event still governs completion.
Early scoped terminal events can precede acknowledgment and are projected once the
reply identity is known. Unrelated/queue-change messages remain bounded side evidence.
Full response validation and real native sequencing remain unverified/separate.

Handles and terminal results retain `:start-method` and `:start-params` for both
launch methods as request intent; snapshots omit these raw params. Queue-start reply
echoes no submission/thread identity, so it cannot prove which queued input ran or
that a selected input was consumed. An observed start is not successful completion
or model delivery proof. Missing answer/failed/interrupted/EOF outcomes stay distinct.
Malformed identity/evidence and native start RPC errors retain the existing
conservative connection-close policy. No automatic retry, selection replacement,
interrupt or host-kill fallback is invented.

Shared JVM/Babashka fixtures cover exact/default/null selection, exclusivity before
and after acknowledgment, controls/approvals, early terminal events, queue/text
sequential reuse, native errors, bad IDs, bounded early events, EOF, encoding/close
and writer saturation. Opt-in live groups cover sole-item selected consumption,
idle automatic consumption, and two-item non-head selection with automatic consumption
of the remainder; arbitrary concurrent queues are not verified.

## Explicit queued-text replacement

`internal.codex-queue/update!` replaces the input of one explicit opaque queued
submission with one literal text input on the same opted-in ready endpoint/thread.
Require nonblank text and submission ID without NUL; preserve exact ID/spelling.
Emit threadId, queuedSubmissionId and a text input with text_elements []. There
is no new client message ID, input append, active-turn steer or implicit start.

```clojure
(def update (codex-queue/update! conn created-thread submission-id "Revised text"))
@(:written update) ; local flush
@(:result update)  ; :updated selected receipt, :failed or :closed
```

Separate written/raw-reply/result outcomes retain the captured target and full
native reply. `:updated` requires queuedSubmission with the exact requested ID,
string clientUserMessageId and input array; retain that raw object as :submission.
No complete UserInput validation, input equality or native normalization behavior
is inferred. A receipt is not steering, consumption, model delivery, turn completion
or a synchronized queue mirror. Read later queue state explicitly if needed.

Unknown or stale native IDs can produce native errors; the wrapper does not replace
IDs, create a new submission, retry or fall back to start/steer. Native rejection
or malformed evidence fails the operation while preserving a healthy connection.
Remote mutation effects may remain unknown even after an invalid reply or EOF;
there is no automatic rollback. Opt-in/endpoint checks run before admission and
again after encoding. Encoding/frame-size/backpressure rejection sends no update
and retires its RPC waiter; closure stays responsive during encoding. Change hints
remain bounded caller/turn-side messages, without response fallback.

Both-runtime synthetic checks verify targeted replacement and later ordered listing,
retained client ID/metadata, active-turn separation, differing returned input,
identity mismatch/malformed/native errors, opt-in/endpoint guards, waits without
retry, EOF, oversized frames, encoding/closure and saturated writers. Native
interrupted-thread text mutation effects are covered by an opt-in live group; model
input delivery is not verified.

## Explicit queue reordering

`internal.codex-queue/reorder!` takes the same opted-in ready endpoint, its thread
reference and an explicit ordered vector of opaque submission IDs. Require vector
shape and nonblank string IDs without NUL; preserve exact order/spelling. The
installed schema declares neither minimum size nor uniqueness, so empty/duplicate
vectors are not silently changed. Native validity, completeness and staleness
remain server-owned. Do not replace IDs or fill a vector from an earlier page.

```clojure
(def reorder (codex-queue/reorder! conn created-thread [third-id first-id second-id]))
@(:result reorder) ; object acknowledgment, failure or closure
;; Read a later page explicitly for observed order.
```

Emit threadId and queuedSubmissionIds. Written/raw-reply/result promises retain
the captured thread and requested vector as :submission-ids. A matching RPC object
reply yields :acknowledged; no order/thread/submission echo is required by this
response schema. Preserve metadata and do not manufacture observed :submissions.
Acknowledgment is separate from later listed order, active steering, turn start,
consumption or delivery. Queue-change hints stay bounded caller/turn-side messages.
There is no automatic list, queue mirror, deduplication or retry.

Apply the same opt-in/endpoint checks before registration and after encoding.
Native rejection or malformed nonobject reply fails this operation while retaining
a healthy connection; remote mutation may remain unknown. EOF closes it with captured
intent. Encoding/oversize/full-writer rejection retires the waiter without sending;
closure remains responsive during encoding. No rollback or mutation/start/steer
fallback is invented.

Both-runtime fixtures verify exact order and later independent listing, unchanged
contents/client IDs, pending active turns, matching/foreign hints, empty and metadata
objects, malformed/native error replies, duplicate wire preservation, guards,
wait-only timeouts, EOF, size limits, encoding-close and writer saturation. The
fixture's complete-permutation rule is a synthetic test rule, not a native contract
or local wrapper restriction. Native interrupted-thread reorder is covered by an
opt-in live group with a fresh-listing check; model delivery is not verified.
All six installed queue methods have internal typed mappings for the supported
text-input subset; full structured inputs and native provider validation remain.


## Native idle queue automatic dispatch

Version-aligned0.162.0 queue service enqueue wakes loaded idle threads; idle dispatch
starts the next item and removes it when starting succeeds. A receipt may already be
absent from listing by the time it is read. Explicit selected start requires a remaining
queued item and idle thread; it is not a required step for automatic dispatch. Interrupted
idle lifecycle does not automatically dispatch. The opt-in
`test:live:codex:queue:observe` group observes an unsolicited matching-thread start,
matching-turn final marker/completed terminal and post-terminal empty queue on one fresh
owned thread/sole input, without explicit start/steer/replacement. This is scoped test
evidence, not a public automatic-turn adoption/correlation API or submission-ID echo
guarantee. Source links and limits are in LIVE-TESTS.md.

## Mid-turn queue selection validation

The opt-in `test:live:codex:queue:control` group first observes an active partial, lists a sole queued
input, observes matching native interruption, and lists that same item again before
calling `start-queued!` with its exact submission ID. A matching completed final marker
and empty queue are required independently. Version-aligned source excludes interrupted
idle state from automatic dispatch; source alone does not prove the native effect.
No early-completion success or replacement/steer fallback is used. This supplies
sole-item native evidence; multiple-item selection and mutation effects are not
inferred from it. See LIVE-TESTS.md.


## Native interrupted-thread queue mutation effects

The opt-in `test:live:codex:queue:mutation` group verifies exact initial input
listing, replacement text/preserved caller IDs, explicit third/first/second order
through independent listing, three true deletions and empty final page. One interrupted root and three queued inputs, no selected start
or queued-delivery claim. An owned message watcher fails on unexpected turn activity;
observation is bounded, not permanent inactivity proof. Mutation receipts remain distinct
from fresh listing effects. See LIVE-TESTS.md. Structured inputs and native approval
effects are not verified.


## Native non-head selection and automatic remainder

The opt-in `test:live:codex:queue:selection` group verifies selecting the second of
two exact listed inputs by native submission
ID, matching completed second marker, then distinct unsolicited matching-thread start/
completed first marker and empty queue. Available managed side/pre-ack observations are
retained across lease handover; a fast remaining start need not wait for local adoption.
This is scoped test evidence without a public automatic adoption API or native ID echo.
Two explicit starts/one interrupt/two inputs and three observed roots, no substitution/
retry. See LIVE-TESTS.md. Arbitrary concurrent queues, native approvals and
descendant cleanup are not verified.

## Managed turn model, effort and summary overrides

The internal `codex-turn/start!` accepts an optional closed options map; the existing
three-argument call retains the same wire request. `params` provides the pure mapping.

```clojure
(def op (codex-turn/start! conn created-thread "Literal prompt"
                          {:model "requested-model" :effort "low" :summary "none"}))
@(:result op) ; includes exact :start-params as requested intent
```

| Option | Accepted value | Native field |
|---|---|---|
| `:model` | nil or NUL-free string, including empty string | model |
| `:effort` | nil or nonempty NUL-free string | effort |
| `:summary` | nil or auto/concise/detailed/none string | summary |

Absent options are omitted; present nil emits JSON null. Preserve strings exactly;
no trimming, enum coercion, inferred defaults or local model availability check.
Model's schema has no nonempty constraint. Effort's schema is model-advertised text,
so future values and whitespace are forwarded as intent, not guaranteed native validity.
The NUL guard is a local text boundary, not an upstream schema claim. Summary's native
values are a closed set. Nil options map/records/unknown keys/string-key aliases and
owned threadId/input overrides fail before message lease or RPC admission, with indexed
paths and no original value in error data. Literal nonblank prompt and owned-thread
checks remain. The exact `:start-params` are returned on success or failure; they do not
prove observed model/effort/summary adoption, usage or cost.

Version-aligned0.162.0 TurnStartParams describes these overrides as applying to this
and subsequent turns. Local omission does not send a reset; explicit null and its native
interpretation remain distinct from local default insertion. Queued start and steer
have separate contracts; these options are not added to their requests. Start reply,
root completion, lease release and existing backpressure/encoding/close guards remain.
Reference Rust8af7cfb has typed model/effort setters and raw extra parameters (summary
is not a typed setter); Elixir5a886b5 has exec model/config mappings and no app-server
counterpart. Its builder semantics are not copied onto the managed transport.

JVM/BB fixtures verify pure domains/presence, exact wire/retained intent, legacy arity,
sequential reuse, invalid admission without lease/write/worker, active exclusivity and
native-shaped rejection without retry. Effective native settings remain unverified.

## Managed turn output schema

`:output-schema` maps to the native `outputSchema` field as literal JSON-compatible
data. It shares the optional closed turn options map and the existing `params` function.

```clojure
(def op (codex-turn/start! conn created-thread "Return the requested object"
                          {:output-schema {"type" "object"
                                           "properties" {"answer" {"type" "string"}}
                                           "required" ["answer"]
                                           "additionalProperties" false}
                           :summary "none"}))
```

Absent key is omitted, present nil emits null and false/true remain boolean values.
Nested string-keyed maps, vectors, strings and finite JSON numbers are forwarded exactly,
including raw extension data and escaped NULs inside schema strings. Non-JSON runtime
objects/functions/records/sets/lists/ratios/nonfinite floats and keyword-keyed objects
fail before message lease/RPC/worker admission. Error paths identify :output-schema
without retaining the original value. Native field names are explicitly mapped;
`"output-schema"` and `"outputSchema"` string keys and the `:outputSchema` keyword alias
remain unsupported.

The installed0.162.0 field is a JSON Value without a narrower declared shape, and the
pinned Rust8af7cfb setter accepts serde_json::Value. JSON compatibility is not JSON Schema
semantic validation or a claim that a provider accepts every JSON value. The wrapper
does not load a schema file, resolve references, infer an object type, insert defaults,
compile Malli or validate the final answer automatically. Elixir5a886b5 exec output_schema
is a file path emitted via --output-schema; it is a different transport contract.
Native requested constraints and local answer checking stay distinct. The exact schema
is retained in start-params; raw text completion remains raw text.

Real fixture requests verify nested data, false/null/absence, model-option compatibility
and sequential legacy reuse. Byte-counted exact1MiB request passes; excess fails without
sending and releases the consumer/RPC waiter, allowing reuse. Close/snapshot during
schema encoding remain responsive, with no turn request sent and the child stopped.
Existing shared frame/encoding limits apply. Native structured-answer effectiveness is
checked only by the opt-in structured group described at the end of this document.

## Turn cwd and service tiers

Managed turn options also include nullable `:cwd`, `:service-tier` and
`:service-tier-for-turn`, mapped to cwd/serviceTier/serviceTierForTurn respectively.

```clojure
(codex-turn/start! conn created-thread "Literal prompt"
                  {:cwd "relative/workspace"
                   :service-tier "requested-thread-tier"
                   :service-tier-for-turn "default"})
```

All three accept nil or NUL-free strings, including empty strings. Preserve exact
relative paths, whitespace and future tier values as caller intent; availability and
native path validity remain server-owned. Unknown/string/native-name keyword aliases
fail before lease/RPC/worker. Absence omits the field, nil emits null, false is rejected.
The schema has no local cwd absolute-path or tier enumeration constraint.

Version-aligned0.162.0 descriptions distinguish cwd/serviceTier overrides for this and
subsequent turns from serviceTierForTurn, which applies only when starting this turn.
Omitted/null per-turn tier inherits the thread tier without changing it, and does not
change a turn being steered. Both tier fields may be sent independently/together;
the client does not collapse them or infer native precedence/effects. Omitting them on
later requests sends no reset. No inference of effective workspace/tier/latency/cost.

This cwd is native turn intent. It does not change the connection's ProcessBuilder cwd,
resolve paths, create/check directories or reload settings locally. Rust8af7cfb has a typed
turn cwd setter and generic extras for tiers. Elixir5a886b5 separates exec --cd from
Config.working_dir subprocess launch; neither is a typed app-server tier guide.

JVM/BB fixtures verify exact domains/names, literal relative cwd/both tiers with schema
and model options, nil/omission/legacy sequential requests, invalid pre-admission values
and unchanged actual child cwd/PID. `fixture/cwd` is a synthetic peer diagnostic, not a
native app-server method or evidence that the provider ignores requested cwd. Native
parameter effects are not verified live.

## Turn approval policy and reviewer

`:approval-policy` and `:approvals-reviewer` map to nullable approvalPolicy and
approvalsReviewer. Omitted keys remain omitted; present nil emits null on turns.
Thread creation keeps its existing explicit-nil rejection. Both requests share
one internal approval-policy predicate and reviewer set.

```clojure
(codex-turn/start! conn created-thread "Literal prompt"
                  {:approval-policy {"granular" {"sandbox_approval" false
                                                 "rules" true
                                                 "mcp_elicitations" false}}
                   :approvals-reviewer "user"})
```

Policy accepts untrusted/on-request/never strings or the supported exact string-keyed
granular object. Required sandbox_approval/rules/mcp_elicitations and optional
request_permissions/skill_approval values must be booleans. Preserve false and optional
absence; no default insertion, nil flags, key coercion or extra fields. This retains
the existing thread predicate's accepted shape and indexed errors. Reviewer accepts
user/auto_review/guardian_subagent, with the legacy spelling forwarded exactly. No
reviewer default or alias normalization is invented. Invalid options/native key aliases
fail before turn lease/RPC/worker admission.

The0.162.0 schema describes policy and reviewer overrides as applying to this and later
turns. Retained start-params represent requested intent, not effective routing, native
permission grants or an approval receipt. Mapping settings sends no command-approval
reply. Explicit responses still require matching pending request/turn/connection and
expire with terminal/close. Native auto_review may use a provider reviewer; native
reviewer behavior is not verified live, and synthetic fixtures do not establish it.
Caller authorization remains separate from parameter availability.

Pinned Rust8af7cfb exposes typed approval_policy/raw extras; Elixir5a886b5 exec emits a
config override, with no equivalent app-server transport. Shared JVM/BB fixtures verify
policy/reviewer domains and thread compatibility, exact flags/null/omission/legacy wire,
manual response separation, pending requests and root-terminal expiry.


## Turn permissions profile and inline sandbox

Managed text turn options accept nullable `:permissions` (native permissions) and
`:sandbox-policy` (native sandboxPolicy). Profiles are literal NUL-free strings,
including empty strings; the client does not look them up. Both fields preserve
omission versus explicit null. The version-aligned handler rejects them together
only when both are non-null; the client rejects this conflict before admission.

```clojure
(codex-turn/start! conn created-thread "Literal prompt"
                  {:sandbox-policy {"type" "workspaceWrite"
                                    "writableRoots" ["/absolute/workspace"]
                                    "networkAccess" false}
                   :approval-policy "never"})
```

The supported string-keyed JSON object subset is:

| type | Optional fields |
|---|---|
| dangerFullAccess | none |
| readOnly | networkAccess boolean |
| externalSandbox | networkAccess string restricted/enabled |
| workspaceWrite | networkAccess, excludeSlashTmp, excludeTmpdirEnvVar booleans; writableRoots vector of absolute NUL-free strings |

The type field is required. Preserve omitted fields, explicit false and empty roots;
no defaults, key coercion, normalization or directory inspection/creation. Root checks
are lexical host absolute-path checks, not canonicalization, existence checks or proof
of the server's AbsolutePathBuf normalization. Records and malformed/unknown fields
are rejected as a closed client-supported subset; the native schema does not declare
all variant objects closed to extensions. Optional fields cannot be explicitly null.

Both native settings apply to this and subsequent turns. Exact start-params retain
requested intent, not effective permission grants, isolation or tool authorization.
Thread-start sandbox enum strings and CLI --sandbox are distinct from this tagged
turn object. Pinned Rust8af7cfb carries these fields through generic extras; Elixir5a886b5
has CLI sandbox enums, with no app-server counterpart. The0.162.0
[turn handler](https://github.com/openai/codex/blob/rust-v0.162.0/codex-rs/app-server/src/request_processors/turn_processor.rs)
checks non-null selection conflicts and loads named profiles on the server.

JVM/BB synthetic children verify all variants and literal wire, current/legacy reuse,
null/omission, indexed pre-admission errors, oversized frame lease/RPC release and
close during encoding without writing/still stopping the child. Native permission,
filesystem, tool and auto-review effects are not verified live.


## Turn disabled plugin IDs

`:disabled-plugin-ids` maps to disabledPluginIds as nil or a vector of NUL-free
strings. Empty strings, duplicates, whitespace and order are forwarded exactly;
there is no lookup, trimming, deduplication, plugin loading or default insertion.
Omission emits no field and nil emits null. The0.162.0 schema describes omitted/null
as preserving the thread list, while [] replaces it with an empty list. Requested
settings remain intent; the client does not claim observed disabling or clearing.

```clojure
(codex-turn/start! conn created-thread "Literal prompt"
                  {:disabled-plugin-ids ["plugin-one" "plugin-two"]})
;; A later explicit [] requests clearing; omission requests no list change.
```

Wrong containers, non-string members, embedded NULs and native-name/string aliases
fail before lease/RPC/worker admission with indexed bounded errors. Actual synthetic
child requests retain selections/duplicates/empty/null/omission and legacy/current
option reuse. Oversize lists send no request, release lease/RPC and allow reuse;
close during encoding remains responsive and stops the child without a turn write.
Native tool/plugin enforcement remains untested by these fixtures.

Pinned Rust8af7cfb TurnStartParams.param forwards arbitrary camelCase extras; there is
no typed disabled-plugin setter. Elixir5a886b5 exec --disable selects feature flags,
not this thread's plugin IDs. The version-aligned turn handler passes disabled_plugin_ids
through thread settings preview/start without client-side selection rewriting. These
transport boundaries do not establish native plugin effectiveness, which is not
verified live.

## Remaining turn/start surface audit

This audit uses the installed0.162.0 experimental schema and release-tag handler,
not a claim of complete runtime support. The closed managed text options map currently
covers twenty-four optional fields: model, effort, summary, outputSchema, cwd, serviceTier,
serviceTierForTurn, approvalPolicy, approvalsReviewer, permissions, sandboxPolicy,
disabledPluginIds, runtimeWorkspaceRoots, clientUserMessageId, turnTrigger and
additionalContext, responsesapiClientMetadata, collaborationMode, environments,
parentTurnId, rootTurnId, personality, multiAgentMode and cyberAccessProgram.
threadId/input remain owned by the managed text API. The remaining toolOutput field
is a different input path and is rejected by this text operation:

| Native fields | Required contract work |
|---|---|
| toolOutput | a different input path, conflicts with nonempty text input; separate operation |

There is no generic escape hatch to override managed input/identity or grant
authorization. Model-accounting and native parameter adoption remain unknown where not
observed. A structured-answer check must parse the returned JSON locally rather than
treating a request/ack as enforcement.


## Turn runtime workspace roots

`:runtime-workspace-roots` maps to runtimeWorkspaceRoots as nil or a vector of
literal host-absolute NUL-free strings. It shares lexical validation with sandbox
writableRoots through internal.codex-path, preserving the sandbox accepted domain.
Absent key is omitted, explicit nil emits null and [] is retained. Paths, duplicates
and order remain exact; no normalization, tilde expansion, existence checks, directory
creation or inferred access grants. The absolute-path check is a client-supported
boundary, not proof of native AbsolutePathBuf normalization or adoption.

```clojure
(codex-turn/start! conn created-thread "Literal prompt"
                  {:cwd "relative/workspace"
                   :runtime-workspace-roots ["/absolute/workspace"]})
```

The0.162.0 field describes replacing the thread's runtime roots for this and later
turns. Native build_environment_override handles cwd and roots together: default
environment updates use fallback roots, whereas explicit environment requests carry
their own roots and make top-level runtimeWorkspaceRoots a compatibility input.
The client does not invent a cwd conflict, calculate replacement roots or add/reset
omitted roots. Explicit environments are a separate option (see below). Runtime
roots and sandbox writableRoots are separate fields and may carry different lists.
These native settings do not change the owned child's ProcessBuilder cwd locally.

Pinned Rust8af7cfb forwards this setting through TurnStartParams generic extras;
Elixir5a886b5 exec --add-dir is a separate CLI directory setting. JVM/BB fixtures verify shared sandbox domain compatibility, invalid
containers/relative/non-string/NUL paths before admission, literal roots/[]/null/omission,
current options/legacy reuse and actual unchanged child cwd. Oversize/encoding-close
checks preserve no-write, lease/RPC release/reuse and child stopping. Native workspace
and permission effects are not verified live.


## Caller message ID and turn trigger

Managed text options `:client-user-message-id` and `:turn-trigger` map to
clientUserMessageId and turnTrigger. Both accept nil or exact NUL-free strings,
including empty/non-UUID/whitespace/future values. Omitted fields stay omitted;
explicit nil emits null. No generated IDs, UUID requirement, trigger enum, aliases,
trimming or local defaults. Invalid containers/types/NUL values and native-name keys
fail before lease/RPC/worker admission with indexed errors that omit original values.

```clojure
(codex-turn/start! conn created-thread "Literal prompt"
                  {:client-user-message-id "ui-message-17"
                   :turn-trigger "user"})
```

The0.162.0 handler places clientUserMessageId in user-input client_id and turnTrigger
in TurnStartOptions. The latter's schema describes caller source classification for
new starts, ignored when an already-active turn is steered. These are managed
turn/start options only; the separate steer/queue APIs do not carry them.
Raw native handling may reject/interpret text beyond the local supported boundary.
Retained start-params are requested metadata, not observed correlation/classification,
root/turn identity, replay suppression, lineage or authorization to delegate work.
Observed native IDs still scope completion; caller IDs cannot replace them or the
connection-bound owned thread reference. No effective metadata fields are synthesized.

Pinned Rust8af7cfb TurnStartParams uses generic extras for these fields; Elixir5a886b5
has no app-server counterpart (exec telemetry metadata is separate). JVM/BB synthetic children verify exact combined/current/legacy wire, empty/
null/omission and observed turn IDs independent from caller IDs, unrelated terminal
filtering and foreign connection rejection without a write. Oversize/encoding-close
checks preserve lease/RPC release/reuse, responsiveness/no write and stopped child.
Native classification and replay behavior are not verified live.


## Typed additional context

Managed text options accept nullable `:additional-context`, mapped to additionalContext.
The supported shape is a plain string-keyed map from opaque source IDs to plain maps
with exactly kind/value fields. kind must be the string untrusted or application;
value must be a string. Neither source nor value is a path or identifier to resolve.
Empty source/value strings and literal JSON content, including escaped NUL/newlines,
are preserved. Absent key is omitted, present nil emits null, and {} remains empty.

```clojure
(codex-turn/start! conn created-thread "Literal prompt"
                  {:additional-context
                   {"editor-selection" {"kind" "untrusted"
                                        "value" "Selected source text"}}})
```

Records, non-string sources/values, missing fields, invalid kinds, keyword keys and
extra entry fields fail before lease/RPC/worker admission with bounded indexed errors.
Exact kind/value fields are a closed client-supported subset; the native schema does
not declare entry extensions universally prohibited. No coercion/default kind, source
renaming, file loading or local insertion into the root text prompt. The native mapper
uses unwrap_or_default for omitted/null collections and copies source/value/kind into
its ordered core context collection. Local presence is preserved on the request rather
than imitating native internal defaults. Context is a turn input adjunct, not a sticky
thread setting inferred by the client.

Both kind labels can affect native prompt semantics. Shape validation does not establish
local trust, isolation, provider adoption, permission grants or delegation authority.
Retained start-params are caller intent. Native completion and owned-thread checks stay
independent. Separate steer and queued-start contracts do not carry this field. Pinned Rust8af7cfb
uses TurnStartParams generic extras; Elixir5a886b5 has no equivalent app-server context
map (its --add-dir option is a different transport setting).

JVM/BB fixtures verify exact nested literal wire, combined/current/legacy reuse,
empty/null/omission, unchanged root input, malformed pre-admission rejection, oversize
lease/RPC release/reuse and responsive encoding-close/no-write/stopped child. A plain
fixture answer is not native context-effect evidence; native context effects are not
verified live.


## ResponsesAPI client metadata

`:responsesapi-client-metadata` maps to the exact native responsesapiClientMetadata
field as nil or a plain string-to-string map. Preserve omission/null/{}/empty strings,
case and literal Unicode/NUL/newline JSON strings. Do not flatten entries into other
turn/start keys, encode a metadata JSON string locally, insert defaults or infer native
identity/model/usage/cost from caller metadata. Wrong types/records/keyword keys and
blocked keys fail before lease/RPC/worker admission with bounded indexed errors.

```clojure
(codex-turn/start! conn created-thread "Literal prompt"
                  {:responsesapi-client-metadata {"source" "editor"
                                                 "experiment" "toy-probe"}})
```

The version-aligned0.162.0
[Responses metadata source](https://github.com/openai/codex/blob/rust-v0.162.0/codex-rs/core/src/responses_metadata.rs)
filters 36 exact reserved keys from app-server client metadata; the client rejects them
instead of silently dropping input. internal.codex-metadata is the local authority:

```text
guardian_credits_requested mcp_attribution installation_id x-codex-installation-id
session_id thread_id agent_name turn_id window_id window_number context_window_id
x-codex-window-id x-codex-turn-metadata x-codex-parent-thread-id x-openai-subagent
request_kind compaction code_mode_tool_names tool_namespaces_info turn_started_at_unix_ms
history_ingest_requested analytics_enabled forked_from_thread_id forked_from_ordinal_exclusive
parent_thread_id parent_turn_id root_turn_id subagent_kind thread_source turn_trigger
sandbox sandbox_mode auto_review_enabled node_repl_auto_review_required node_repl_disabled workspaces
```

The client additionally excludes misalignment_override and parent_response_id because
[turn metadata source](https://github.com/openai/codex/blob/rust-v0.162.0/codex-rs/core/src/turn_metadata.rs)
gives them specialized reviewed-block and Guardian semantics. These two exclusions
are a local supported boundary, not members of the native reserved list. Their dedicated
contracts remain unsupported by this ordinary metadata mapping. Checks are exact and
case-sensitive, matching native reserved filtering; no key normalization is invented.

Native validate_extra_metadata applies ASCII/16-entry/64-key-byte/128-value-byte limits
to configuration metadata. App-server set_responsesapi_client_metadata instead calls
filter_extra_metadata; those config-only restrictions are not imposed here. The shared
1MiB outbound frame ceiling still applies. Native configuration metadata can take
precedence over matching client keys, and effective execution settings can overwrite
model/effort extras. Acknowledgment does not establish which values reach a provider.
The native payload flattens accepted extras into its JSON string under
client_metadata["x-codex-turn-metadata"], not arbitrary top-level client_metadata keys.
The wrapper retains only exact requested start-params, not a native HTTP/ws capture.

Pinned Rust8af7cfb uses TurnStartParams generic extras; Elixir5a886b5 exec telemetry is
a different metadata boundary. JVM/BB fixtures verify all36
reserved plus2specialized exclusions, literal/config-limit separation, exact nested wire,
no local flattening, current/legacy reuse/empty/null/omission, oversize lease/RPC release/
reuse and responsive encoding-close/no-write/stopped child. Native metadata effects,
reviewer and Guardian execution are not verified live.


## Typed collaboration mode

Nullable `:collaboration-mode` maps to collaborationMode as a plain object with
exact mode/settings fields. mode is plan/default. settings is a plain object with
required model (NUL-free string, including empty string), optional reasoning_effort
(nil or nonempty NUL-free model-advertised string), and optional developer_instructions
(nil or literal JSON string, including empty/escaped NUL/newline content). Nested
names use native snake_case; no aliases, keyword coercion or field rewriting.

```clojure
(codex-turn/start! conn created-thread "Literal prompt"
                  {:collaboration-mode
                   {"mode" "plan"
                    "settings" {"model" "requested-model"
                                "reasoning_effort" "low"
                                "developer_instructions" nil}}})
```

Absent option is omitted and nil emits null. Preserve omitted optional settings,
explicit null and empty strings exactly. Wrong types, records, required-field absence,
unknown modes/keys and malformed nested values fail before lease/RPC/worker admission.
The closed shape is a client-supported subset, not a universal native extension ban.
Top-level model/effort may coexist and stay unchanged in the request. The0.162.0 schema
says collaboration mode takes precedence over model/effort/developer instructions;
the wrapper does not simulate that precedence, inject prompt text or infer adoption.

The release-tag handler's normalize_collaboration_mode fills omitted/null developer
instructions only when it finds a nonempty built-in preset. Explicit empty strings
are not replaced by that normalizer. Native world-state instruction resolution can
also select model-catalog instructions; empty/custom input does not prove which
instructions reach the model. Native sticky setting intent and defaults are separate
from exact local wire presence. Mode selection grants no local permission/delegation
authority and does not alter owned thread/turn/control checks or separate steer/queue
APIs. The mapping never starts auxiliary workers.

Pinned Rust8af7cfb uses TurnStartParams generic extras; Elixir5a886b5 --model is a
separate exec transport option without an app-server collaboration counterpart.
JVM/BB fixtures verify exact plan/default/empty/null/omission,
future efforts/literal instructions, malformed pre-admission rejection, real combined
wire with different top-level versus mode model/effort, legacy reuse/unchanged root
input/no injected defaults, oversize lease/RPC release/reuse and responsive encoding-
close/no-write/stopped child. Native mode effects are not verified live.


## Typed turn environments

Nullable `:environments` maps to environments as a vector of supported plain objects.
Each entry requires native environmentId/cwd string keys, and optionally accepts
runtimeWorkspaceRoots as nil or a vector of strings. IDs and paths must be NUL-free;
strings are forwarded exactly, including empty or foreign-platform text. Entry order,
root duplicates, optional absence, nil and [] remain exact. Duplicate environment IDs
are rejected before admission, matching native validation. Unknown IDs are not looked
up locally. Records/missing/wrong/extra keys and malformed values fail with bounded
indexed errors; the closed entry shape is a local supported subset.

```clojure
(codex-turn/start! conn created-thread "Literal prompt"
                  {:environments [{"environmentId" "remote"
                                   "cwd" "C:\\workspace"
                                   "runtimeWorkspaceRoots" ["C:\\workspace"]}]})
```

LegacyAppPathString deserialization preserves raw strings; turn resolution later
requires parseable absolute POSIX or Windows syntax. This mapper preserves request
text rather than parsing with the caller's host filesystem. Relative/empty paths may
pass the local raw-string boundary and then fail native resolution; no native path
validity is claimed. The0.162.0 resolve_turn_environment_requests helper converts paths,
deduplicates interpreted roots, defaults missing/null roots to cwd, and validates cwd
byte limits/duplicate IDs/known environments. These are server operations, not locally
simulated parsing/defaults/lookup. Root [] differs from omitted/null on the native path.

The schema describes absent environments as using sticky environments, [] disabling
access for this turn and the first nonempty entry as current environment. Native
build_environment_override handles simultaneous cwd/runtime roots separately; explicit
environment requests own their roots, top-level runtimeWorkspaceRoots is compatibility
input for defaults, and fallback cwd can still be affected by top-level cwd. The client
adds no invented conflicts, roots or changes to ProcessBuilder cwd. Requested selection
is not proof of native environment startup, access grants, permissions or provider use.

Pinned Rust8af7cfb uses generic turn extras; Elixir5a886b5 exec --cd/--add-dir are distinct
transport settings, not an app-server environment vector.
JVM/BB synthetic children verify literal POSIX/Windows/UNC text/order/duplicate roots,
empty/null/omitted/nested-root presence, mixed settings/current+legacy reuse, unchanged
root prompt/actual child cwd, duplicate-ID/malformed rejection before admission and
oversize/encoding-close no-write/release/reuse/stopped child. Fake peers intentionally
accept raw relative text; this does not establish native path acceptance. Native
environment, path and remote execution behavior are not verified live.


## Requested parent and root attribution

Managed text options `:parent-turn-id` and `:root-turn-id` map to nullable parentTurnId
and rootTurnId strings. Preserve absence, null, empty/whitespace and non-UUID NUL-free
strings exactly. No trimming, derived/generated IDs, pairing requirement or ancestry
lookup is invented locally. Each field may be supplied alone. Wrong types/NULs/native
aliases fail before admission with bounded indexed errors; exact start-params retain
requested attribution independently of observed turn/thread identity.

```clojure
;; For work actually performed on behalf of another turn, with known attribution:
{:parent-turn-id "known-parent-turn"
 :root-turn-id "known-causal-root"}
```

The0.162.0 descriptions say user-direct work leaves parent unset; use a known parent's
root when available, and omitted new starts become their own root. The handler passes
both fields into start-only options, ignored when steering an existing turn. Native
TurnMetadataState setters ignore blank strings and retain nonblank text without UUID
validation. Local mapping does not imitate blank filtering or derive a causal root.
Native core uses parent presence in some ThreadSpawn/Review session admission branches;
client RPCs have separate host gates. This is a request with contextual native semantics,
not proof of parentage, a local grant, or authorization to delegate model work. Existing
caller policies still govern any actual delegation.

The managed operation's completion remains scoped to its actual acknowledged turn ID
and owned thread/connection. Caller parent/root IDs never replace those targets, never
promote another turn's completion, and are not projected as verified normalized lineage.
Raw provider-shaped rootTurnId may remain in acknowledgment/terminal evidence; it does
not establish causal ancestry. Separate steer/queue/control contracts do not carry these fields.

Pinned Rust8af7cfb uses generic extras; Elixir5a886b5 has only an exec boundary. JVM/BB fixtures verify independent field domains/presence, parent-only/root-
only requests, mixed current/legacy/null/empty/omission wire, provider root distinct from
requested root, actual turn identity/unrelated-terminal filtering/foreign connection
rejection, oversize release/reuse and responsive encoding-close/no-write/stopped child.
Synthetic provider root is explicit test configuration, not an echo or native ancestry
probe. Native ancestry handling is not verified live.


## Deprecated compatibility fields

Nullable `:personality` maps to personality using none/friendly/pragmatic strings.
Turn options accept explicit nil; thread/start keeps its earlier nil rejection. Both
validators share the exact personality set in internal.codex-policy without changing
the thread's accepted shapes/error paths. Nullable `:multi-agent-mode` maps to
multiAgentMode as explicitRequestOnly/proactive strings or a plain exact custom object
whose value is a literal string, including empty/NUL/newline text. Preserve omission,
null, strings and object content without coercion, alias conversion or defaults.

```clojure
;; Compatibility request values, not a worker launch:
{:personality "none"
 :multi-agent-mode "explicitRequestOnly"}
```

The0.162.0 turn handler does not consume multi_agent_mode, matching its ignored-field
schema description. No local conversion to effort ultra, instruction injection,
permission change or auxiliary worker launch is performed. Actual delegation remains
subject to caller authorization and policy. The compatibility field is not a means of
controlling provider delegation. Personality is passed through thread overrides and
stored by native step settings; it is not universally discarded. The API describes
friendly/pragmatic as no longer selecting style and says updates do not rewrite
existing instructions. Exact requested values are not evidence of effective style.

The client supports the declared current MultiAgentMode schema. Core's lower-level
legacy wire type also has a none->empty-custom conversion; that alias is outside this
local subset and is rejected rather than silently translated. The declared custom
object is closed; records, missing/unknown keys, non-string custom values and unknown
enums fail before lease/RPC/worker admission. Only keyword option names are accepted;
no native camelCase/string-key aliases. The separate steer/queue APIs do not carry these fields.

Pinned Rust8af7cfb forwards these via generic turn extras; Elixir5a886b5 has no app-server
counterpart. JVM/BB fixtures verify exact enums/custom literals,
thread personality compatibility/nil rule, mixed current/legacy/null/omission wire,
proactive request without synthesized effort/instructions, root prompt unchanged,
oversize release/reuse and responsive encoding-close/no-write/stopped child. Native
style and delegation effects are not verified live.


## Cyber-program intent and native experimental boundaries

Nullable `:cyber-access-program` maps to cyberAccessProgram as exact standard,
daybreakBlue or daybreakRed strings. Absent field is omitted, nil emits null, and
unknown/case-altered/snake_case/keyword values fail before admission. No defaults,
program aliases, auth lookup, model selection or configuration feature changes.

```clojure
{:cyber-access-program "standard"}
```

The0.162.0 API converts camelCase values into corresponding core enum values and
places them in start-only NewTurnContextOptions. Native provider/auth handling can
ignore selection for unsupported providers/auth, forward supported selection or reject
API-key sessions whose feature policy disables it. Entitlement/model restrictions stay
server-owned. Request shape/acknowledgment does not grant access or establish effective
program selection. The wrapper does not inspect authentication or enable features.

The API marks this field experimental. Native validation must use an explicitly
initialized experimental endpoint; the connection already supports
capabilities.experimentalApi=true and records that opt-in. Several earlier mappings
are also marked experimental in v2 source: responsesapiClientMetadata, additionalContext,
environments, runtimeWorkspaceRoots, permissions, collaborationMode, multiAgentMode,
and nested approval variants. Local mapping does not automatically enable capabilities
or claim that default non-experimental initialization accepts these values. Synthetic
mapping peers do not model native experimental rejection. Source-aligned local admission
checks protect managed text starts for those fields; native failures remain
failures, without automatic reinitialize/retry/fallback.

Pinned Rust8af7cfb uses generic turn extras; Elixir5a886b5 has no corresponding app-server
program option. JVM/BB fixtures explicitly initialize experimental
capability for program wire checks, verify all enums/null/omission, preserve existing
sandbox/reviewer/other settings, reject malformed options and toolOutput aliases before
admission, and verify combined oversize release/reuse/encoding-close no-write+stopped
child. Native program selection and access effects are not verified live.

## Final alternate-input audit

The version-aligned handler rejects non-null toolOutput alongside nonempty input and
requires nonempty toolOutput.name. Its supported name/optional namespace/output body
is converted into a named FunctionCallOutput response item with id/call_id unset. It
is client-supplied alternate input, not a receipt or a reply to a correlated pending
Clajent tool call. The handler also checks text limits and rejects remote image URLs.
The current text API always owns nonempty text input, so toolOutput remains unsupported,
including explicit nil. No prompt replacement, fabricated callback completion or raw
injection is added to turn/start. A separate owned named-input operation would need
its own content/state contract; approval replies and queue receipts do not cover it.

All27 native fields are accounted for:24 optional text-turn mappings,2 owned fields,
1 explicit alternate-input boundary. This is request coverage, not full parameter
runtime effectiveness. Broader approval, runtime and descendant behavior is not
verified live.


## Experimental text-turn admission

Managed turn/start checks native experimental usage before claiming its message
lease or registering an RPC, then rechecks the captured feature under the connection
lock at write admission. The predicate uses validated wire values and the0.162.0
ExperimentalApi derive's declaration order. Non-null values require an explicitly
opted-in ready connection, including empty maps/vectors/strings; omitted/null values
do not. Granular approval policy always requires the nested askForApproval.granular
feature, including all-false flags. Stable personality, disabled-plugin IDs, lineage,
tiers and outputSchema remain outside this gate. Output schema contents are literal
data and are never scanned for similarly named protocol fields.

| Field | Feature marker |
|---|---|
| responsesapiClientMetadata | turn/start.responsesapiClientMetadata |
| additionalContext | turn/start.additionalContext |
| environments | turn/start.environments |
| runtimeWorkspaceRoots | turn/start.runtimeWorkspaceRoots |
| approvalPolicy granular variant | askForApproval.granular |
| permissions | turn/start.permissions |
| collaborationMode | turn/start.collaborationMode |
| multiAgentMode | turn/start.multiAgentMode |
| cyberAccessProgram | turn/start.cyberAccessProgram |

```clojure
(codex-connection/initialize!
 conn {"clientInfo" {"name" "my-client" "version" "0.1"}
       "capabilities" {"experimentalApi" true}}
 2000)
```

Missing/false opt-in returns a bounded invalid-input error with reason
:experimental-api-required, the option path and native feature marker. No caller values,
capability upgrade, extra initialize request, fallback, retry or worker is added. Closed/
nonready experimental connections reject before admission. Pure params functions stay
capability-independent and preserve exact values/null presence; legacy stable starts
remain valid on non-experimental connections. This guard covers managed text turn/start;
queue endpoints retain their existing guard and raw/thread APIs retain their own contracts.

Synthetic option fixtures explicitly initialize experimental capability where they
exercise experimental requests. JVM/BB fixtures verify declaration-order/nested
usage detection, absent/null/false capability no lease/RPC/write/worker plus peer reuse,
stable/null/legacy admission, explicit empty-value admission, closed readiness and a
synthetic capability change during encoding. The latter abandons the waiter, releases
lease, writes no turn frame and permits stable reuse without closing the peer. Normal
initialize does not offer mutable capability updates; the test mutates internal state
to verify final admission recheck. Existing encoding-close/frame limits remain intact.
Local guards do not prove server entitlement, effective settings or native sampling.

Managed structured-answer effectiveness is checked separately with the opt-in
`test:live:codex:structured` / `:live-codex-structured` group; see
[LIVE-TESTS.md](LIVE-TESTS.md). Literal outputSchema mapping does not validate native
answers automatically. The harness parses the scoped final answer independently.

The steer and interrupt live groups request reviewer `user` explicitly and check reuse
start acknowledgment and native completed IDs before passing. A requested or reported
reviewer setting is not evidence of approval or reviewer execution, and neither group
proves tool or descendant interruption. See [NATIVE-COVERAGE.md](NATIVE-COVERAGE.md)
and [LIVE-TESTS.md](LIVE-TESTS.md) for limits.
