# Managed-session contract work

The public owned-session facade is `clajent.session`. It delegates to existing native
ownership/admission authorities without changing request shapes, waits, handles or signals.
Existing public one-shot `clajent.core/plan`, `start!`, `run!`, `snapshot` and host
`cancel!` retain their current contracts. Native interrupt and host cancellation are separate.
Pure `clajent.session/plan` permits partial opening intent; actual `open!` requires complete
Codex setup before launch. All following contract details apply to the public facade; earlier
internal names remain implementation authorities.

```clojure
(require '[clajent.session :as session])
(session/plan {:provider :codex
               :cwd "/tmp"
               :provider-options {:ephemeral false
                                  :config {"future_extension" [false nil "literal"]}}})
```

The closed ordinary-map envelope requires `:provider` (`:claude` or `:codex`) and an
absolute, nonblank, NUL-free `:cwd` string. Optional `:provider-options` must be an
ordinary map; absent and empty remain distinct in the retained request. Explicit nil,
records, wrong provider types and unknown opening fields reject without coercion.
Cwd is lexical host-path validation only: it is not resolved, normalized, checked for
existence, created or read. Real launch still requires an existing directory.

Provider options have an explicit stage boundary:

| Provider | Transport | Option authority/stage | Planned process |
| --- | --- | --- | --- |
| Claude | `:claude-duplex` | Existing `claude-duplex/argv`, spawn-time typed options | `claude` plus pinned stream-json args |
| Codex | `:codex-app-server` | Existing `codex-thread/params`, typed thread/start options | `codex app-server --listen stdio://` |

Common cwd is explicitly mapped to process cwd and Codex thread/start cwd. Native
`:binary`, `:cwd` and `:argv` overrides inside provider options reject as owned fields.
The pure plan uses provider-named binaries when :binary is absent. The internal opener
executes initialization/thread creation and native filesystem admission as described below. It
injects no model/approval/persistence/effort/capability settings. Thread option false
values and designated string-keyed JSON config extension data retain native types and
presence. Claude launch options keep their existing typed/conflict validation. Unsupported
turn-only fields do not become opening options just because another transport accepts them.

The returned plan contains `:status :planned`, the exact original `:request`, provider/
transport, a process description and `:native-options` with `:stage :launch` or
`:thread-start`. It contains no observed session, connection ID or initialized/ready
fact. This pins a local implementation path, not a runtime capability negotiation or
native setting-adoption proof. Explicit native interrupt and host termination remain
separate operations; Claude steering/queues are not invented by this envelope.

Codex accepts an optional explicit initialization intent:

```clojure
{:provider :codex :cwd "/tmp"
 :initialization {:params {"clientInfo" {"name" "clajent" "version" "0.0"}
                           "capabilities" {"experimentalApi" false}}
                  :timeout-ms 2000}}
```

`:initialization` is a closed ordinary map requiring ordinary-map `:params` and
`:timeout-ms` (an integer from 1 through Integer/MAX_VALUE). Absence keeps the earlier
plan unchanged and inserts no initializer or wait. Explicit nil rejects. Claude rejects
this Codex-only container. A successful plan retains exact params/wait under
`:initialization` with `:stage :initialize`; it neither executes a handshake nor reports
capabilities/ready state. No capability is automatically enabled.

`codex-initialize/validate!` is the single pure native input authority, also called by
`codex-connection/initialize!` before phase mutation/RPC/write. It preserves the existing
direct-native domains/errors: clientInfo name/version strings (including empty/NUL),
capabilities omitted/null/map, experimentalApi omitted or exact boolean, and unknown
native extension fields. Explicit nil experimentalApi remains invalid. Direct-native
map records remain accepted; the common outer params container requires an ordinary map.
Native extension data remains opaque: this input check does not prove JSON encodability,
server schema compatibility or capability negotiation. Serialization/server validation
still apply when a caller executes the native transport. Requested capability values do
not become negotiated facts during planning.

Optional top-level `:binary` selects one exact nonblank NUL-free command string. It
is preserved as the process executable, without lookup, path normalization, shell
splitting, home expansion or reading an executable. Relative/absolute command names,
spaces and literal punctuation are permitted; a string containing command-like words
is still one executable name. Omission uses the provider name. Explicit nil/false,
blank strings and NUL reject. Provider-options binary/argv/cwd overrides remain owned,
and selecting a binary never changes the pinned protocol arguments or native options.

Optional `:thread-timeout-ms` is Codex-only and uses the same bounded integer domain
as initialization waits. It appears beside thread-start params as `:native-options`
`:timeout-ms`, never inside the RPC params. It limits the opener's local wait on the projected
thread creation result, separately from `:initialization :timeout-ms`. Existing native
thread/start still returns distinct write/reply/result promises and has no added wait or
retry. A timeout is not evidence of remote cancellation or absence of thread effects.

`open-plan` checks complete setup intent before opening: Codex requires both explicit
initialization and a thread wait. It returns the same planned description, without a
ready/executable-availability fact. `plan` keeps partial inspection compatible when
setup fields are absent. Claude needs no Codex setup intent and rejects supplied Codex
waits/initialization. Filesystem admission, encoding/server acceptance, bounded cleanup
and process ownership belong to execution; this check performs none of them.

```clojure
(session/open-plan
 {:provider :codex :cwd "/tmp" :binary "./codex-wrapper"
  :initialization {:params {"clientInfo" {"name" "clajent" "version" "0.0"}}
                   :timeout-ms 2000}
  :thread-timeout-ms 3000})
```

The internal `session/open!` takes an opening request and an explicit cleanup wait:

```clojure
(require '[clajent.internal.session :as managed])
(let [opened (managed/open! {:provider :claude :cwd "/tmp"
                             :provider-options {:tools []}} 5000)]
  (when (= :opened (:status opened))
    (try
      ;; Use the owned handle in later managed operations.
      (:opening-facts opened)
      (finally (managed/close! (:handle opened))))))
```

Invalid cleanup budgets/incomplete request intent throw bounded local input errors
before launch. Native existing-directory admission and executable launch still apply.
Setup execution failures return `:status :failed`, `:stage :launch/:initialize/:thread-start`,
a small error summary and `:cleanup`; no raw native message/data/stderr, request or handle
appears in that failure result. Numeric RPC codes are retained only within signed32-bit
bounds. Unsupported native kind/reason values become local fallbacks rather than leaking
exception data. No retry/fallback/turn/tool response is issued.

Claude opening establishes local owned-process state only. It neither waits for/adopts a
native session init event nor drains/answers startup requests. Codex opening performs the
exact native handshake, starts one owned thread and waits on its projected result using
the independent thread budget. Success returns `:status :opened`, an opaque internal
`:handle` and `:opening-facts`. Connection ID/PID/phase/closed-admission/alive/exit-code are observations of
native managed state at setup completion; they are not perpetual liveness guarantees.
Codex facts additionally report initialization completed and the created thread's actual
UUID/connection owner. Creation is not model turn completion, persistence or effective
model/policy adoption. Claude facts include no invented observed session/thread.

The handle holds native resources internally and is not a serialized public session
reference or an authorization boundary. Callers must close successful handles explicitly.
`close!` closes local admission and uses the cleanup budget supplied to `open!` to await
native direct-child supervisor settlement. It is repeatable: `:closed` confirms the settled
child is stopped; `:timeout`, `:incomplete` (settled but still alive), or `:failed` remains
explicit. A close is host termination, not native turn interruption or descendant proof.
Setup failure performs the same cleanup when a native connection was returned. Before
an owned handle exists, known native input/launch refusal reports `:not-started`; an
unexpected exception reports cleanup `:unavailable`, without claiming no process effects.
Remote thread/init effects can remain after timeout/closure. Cleanup waits bound local
waiting on settlement, not arbitrary scheduler/lock latency or total native execution.

`session/snapshot` returns current plain bounded managed state under the native
connection lock. It does not poll/drain events, send protocol frames, create workers,
bind a queued init event or mutate the connection. Opening facts stay unchanged when
current state later closes. `:connection` includes native `:phase`, `:closed?` admission,
`:alive?`, nullable `:exit-code` and a nullable sanitized `:close-error`, plus owned
connection UUID/PID. Close cause uses the shared bounded error whitelist; raw native
messages/data/stderr are omitted. Closing admission
can be true while the cached managed state still says the direct child is alive;
only settled cleanup confirms stopped-child state.

```clojure
{:provider :claude :transport :claude-duplex
 :connection {:connection-id "019b1e96-6935-7a02-a61e-325504b0b832"
              :pid 42 :phase :ready :closed? false :alive? true :exit-code nil :close-error nil}
 :identity {:requested-id nil :observed {:status :unknown}}}
```

Identity is explicit: `:requested-id` is the exact caller-selected Claude session/resume
UUID, or nil; it never supplies an observed ID. Codex `:observed` is `:known` after the
acknowledged thread creation, with `:kind :thread` and `:source :thread-start`. Claude
remains `:unknown` until existing native managed-turn code binds the observed session
init; then `:kind :session`/`:source :managed-init` and the exact ID are retained. Known
observations carry their native connection owner. They remain historical observations
after close, not a live remote session, ancestry or persistence guarantee. Local turn
indices are not exposed as invented common native IDs.

The shared observation limit is 1024 UTF-16 string code units. A longer native ID remains
valid in its native transport and is not truncated/coerced: snapshot returns
`{:status :withheld :reason :identity-too-large :observed-length n}`. Invalid identity
text is likewise withheld explicitly. Requested UUID domains and native identity
validation stay unchanged. No request/config/prompt/stderr/raw resource appears in the
snapshot. Wrong handle types reject before native reads; opaque handles remain internal,
and are not an authorization or serialization boundary.

`session-data` defines the shared closed ordinary-map connection/opening/snapshot/
cleanup shapes. The same descriptors/predicates supply a pure nil-pass checker,
shape validation with bounded first path/reason, and optional Malli schemas. Original
values and opaque keys are omitted from diagnostics. Runtime output checks guard plain
opening/cleanup/snapshot projections; core has no Malli dependency. Shape acceptance
alone proves neither provider/state consistency nor thread/session ownership, correlation,
remote readiness or completion; existing native admission/observation logic owns those
semantics. Schemas contain local predicates and are not a portable JSON Schema export.

`session/turn-plan` reads one opaque owned handle plus a closed plain turn request.
Required `:prompt` is an exact nonblank NUL-free string; optional `:provider-options`
is a plain map. Nil/records/unknown top-level keys reject. Caller thread/session/connection
IDs and raw input cannot replace the context stored in the handle.

```clojure
;; With an existing Codex handle:
(managed/turn-plan handle
                   {:prompt "Return a small answer"
                    :provider-options {:model nil :summary "none"
                                       :output-schema false}})
```

Claude currently has no typed per-turn option container: even a supplied empty map
rejects rather than being ignored. Its native intent is `{:stage :text-turn :prompt ...}`,
leaving input-envelope construction to the authoritative native starter. Codex uses the
existing 24-field `codex-turn/params` authority with the actual owned thread UUID, returning
`:stage :turn-start` and exact params. Omission/null/false/literal JSON and native conflicts
remain unchanged; no model/policy/effort defaults, capability enablement or prompt-system
injection. Native metadata attribution does not replace acknowledged native identity or
authorize delegation. Output-schema mapping is intent, not provider semantic support.

The returned `:status :planned` includes exact original request, provider/transport,
connection ID and native intent; no new turn/session ID, acknowledgment or delivery fact.
Typed mapping occurs outside the connection lock. Under that lock, planning checks the
current owned thread, shared message availability, existing read-only Claude control/
raw-write handover guards, or Codex source-aligned experimental opt-in. Experimental
null/omission stays stable; present empty/false granular data uses native feature markers.
Native guards now reuse extracted pure authorities with unchanged accepted domains/errors.

Planning performs no stream claim, RPC registration, input/write, worker, queue/steer
fallback, counter increment or session-init adoption. It observes current availability,
not a reservation or a complete future write-admission guarantee. Native execution must
recheck ownership/state/admission before writing; they can change after planning. The internal native turn adapter below now executes this intent; normalized result/
event/control facades remain separate. Shape validation
and optional Malli schema come from common descriptors; native option semantics remain
in their typed authority. Native input/state error paths are bounded/prefixed by
`:provider-options` or `:session`; opaque/oversized keys become `:unknown-key`, raw values/
exception payloads are omitted and feature markers are bounded. Wrong handles reject before
native reads or request validation. Existing public one-shot/native APIs retain behavior.

`session/start-turn!` now starts once through the native starter after `turn-plan`
preflight and returns an opaque internal `OwnedTurn`. Claude uses its native two-argument
starter. Codex preserves legacy three-argument calls when provider-options are absent and
uses four arguments only when that container is explicitly present. Actual starters still
validate ownership, availability, experimental state and write admission; preflight is not
a reservation. Closure/capability changes after preflight reject without turn input.
No retry, queue/steer fallback, implicit turn timeout or automatic termination is added.

```clojure
(let [op (managed/start-turn! handle {:prompt "Return a small answer"})
      native (:native (managed/turn-signals op))]
  (deref (:result native) 5000 ::still-running))
```

`turn-signals` reads an owned operation without creating a worker or consuming events.
It returns provider/transport and an explicitly `:native` container of original promises:

| Provider | Native signals | Meaning |
| --- | --- | --- |
| Claude | `:written`, `:session-context`, `:result` | Local flush, observed session context, scoped native root result |
| Codex | `:written`, `:start-ack`, `:observed-turn`, `:result` | Local flush, RPC acknowledgment, validated observed start identity or failure, scoped native root result |

These are the same native promises, not copied/projected values or newly manufactured
receipts. Claude context is not a native turn-start acknowledgment. Codex acknowledgment/
observed start is not terminal completion. Waiting with a timeout leaves the operation
running; it neither cancels nor retries. Native root statuses/errors/evidence remain unchanged
under this explicit native view, including partial text on failed/interrupted roots.
Plain terminal results are now available below; event streams/control methods and serialized
public operation references remain later contracts. Do not serialize handles or native promise/resource objects.

Preflight invalid/busy/closed input throws bounded existing diagnostics before native start.
Known synchronous native input/admission failures are also bounded/prefixed; native oversized
frames report `:write-too-large` without sending input or retaining prompt in error data.
A native failed start can advance local bookkeeping (Claude's local index, for example),
so no generic rollback or provider turn-ID inference is claimed. Explicit later caller reuse
is distinct from automatic retry. Unexpected synchronous native failure reports a sanitized
transport/classification/stage with `:native-effects :unknown`; it does not expose native
exception messages/payloads/resources or infer no effects. The caller still owns the session
and can close it explicitly. No operation handle is fabricated on these failures.

Error data contains bounded indexed paths/reasons, with native paths prefixed by
`:provider-options` and opaque/oversized native keys replaced by `:unknown-key`. It
omits original values, bulk unknown-key lists and native exception payloads. Original
request/config remains in a successful plan for caller inspection, not diagnostic output.

`envelope-schema` is optional Malli shape data derived from the envelope descriptors and
shared predicates. Core has no Malli runtime dependency. The optional pilot proves shape/
explainer parity; it does not duplicate native option validation or export a portable
JSON Schema for arbitrary predicates. Native semantic/state/identity validation remains
in existing authorities. Spec-compatible nil-pass work checkers remain unchanged.

Source reference: clean Due commit `76d33d410319d860425a2dd3609863a4ba5ca565`,
`src/request.rs`, `src/contracts.rs`, `schemas/run-request.schema.json`. Useful design
boundaries are a closed request shape, omission/null distinctions, shape validation
separate from merged semantic validation, and offline contract inspection. Due's partial
profile/CLI overlays, nullable defaults, relative cwd, effort enum and native-args surface
are not copied into this managed-session contract. This was read-only source inspection;
no Due execution, worker review, A/B trial or runtime interoperability is claimed.


`session/await-turn` waits only on the operation's original native result promise. The explicit
budget bounds local waiting, with `{:status :pending :wait-status :expired ...}` when it
expires. That outcome does not cancel, retry, terminate, or imply native failure. Repeated
waits can later return the terminal result. Written/context/start signals cannot satisfy it.

```clojure
(let [turn (managed/start-turn! handle {:prompt "Return a small answer"})
      result (managed/await-turn turn 5000)]
  (when (= :completed (:status result)) (:answer result)))
```

The plain terminal contract includes provider/transport/status/identity/answer/partial-text/
error. Completed roots require an exact string answer and nil error. Other native terminal
statuses (`:failed`, `:interrupted`, `:closed`) require nil answer; native output is retained
as partial/error text, never promoted to success. Missing final answers remain native failure.
Raw evidence and provider-reported usage/cost/settings stay in the native signal view; no
common normalized accounting fields or effective generation identity are manufactured.
Answer/partial data remains exact under native transport limits, not truncated for diagnostics.

Identity uses the result's historical observation, never current next-turn state or requested
IDs. Observed session/thread source and owner remain explicit. Codex has bounded actual
native-turn-id/source start-ack; Claude has nullable local-turn-index, not a native turn ID.
Absent IDs are unknown, oversized IDs withheld under the1024-code-unit rule without altering
native domains. A completed old result remains stable during later reuse. Error summaries
retain bounded kind/reason/transport and optional signed32 RPC code, omitting native payloads.
Malformed native result data raises a bounded contract error instead of invented completion.

`session-data/turn-result` defines shared closed plain predicates, nil-pass checker, runtime
projection validation and optional Malli shape. Shape validation is not provider correlation,
ancestry/authority/liveness/persistence proof; those native semantics are unchanged. Handles
and raw native evidence are excluded. Common controls/events and public promotion remain open.


`session/interrupt!` accepts only the opaque owned turn and invokes its native interrupt
once with the original native operation and owning connection. It returns an opaque control,
not terminal settlement, causal interruption proof or host termination. Native active-turn,
ownership, handover and write-admission guards remain unchanged. No caller identity, retry,
steer/queue fallback, implicit wait or session restart is added.

```clojure
(let [control (managed/interrupt! turn)
      receipt (deref (get-in (managed/control-signals control)
                            [:native :acknowledgment]) 5000 ::pending)
      root (managed/await-turn turn 5000)]
  {:native-receipt receipt :root root})
```

`control-signals` exposes provider/transport/action interrupt plus explicitly native original
`:written`, `:reply` and `:acknowledgment` promises. The acknowledgment promise can resolve
acknowledged, failed or closed; it is never the root result. Raw native identity/error/evidence
is provider-scoped. Native Claude root interruption evidence is an error terminal, not a
Codex-style interrupted status/cause. Failed control receipt need not fail/settle the root.

Late acknowledgment retains the original request and turn scope. Claude pending/uncertain
controls conservatively block reuse until native handover permits it; Codex native receipts
can settle independently after a root has completed and a later turn begins. The wrapper does
not unify these temporal contracts. Settled/preack targets reject before control writing;
settlement during serialization still triggers native admission rechecks. Wrong handles reject
before native calls; shared diagnostics omit payloads and prefix known errors with `:turn`.
Unexpected synchronous failure retains sanitized stage/classification/native-effects unknown,
with caller still owning the session. No automatic close/retry or inferred absent effects.

Control handles/promises/raw native receipts remain outside plain fact serialization. The bounded common receipt/wait contract is described below; event/capability/public
promotion work remains separate.


`session/await-control` waits on the original native projected control receipt with an
explicit integer1..Integer/MAX_VALUE budget. It returns acknowledged/failed/closed, or
pending/wait-status expired. Neither written/raw replies nor root completion satisfy it.
A receipt never establishes native interruption causality, tool termination or permission.

```clojure
(let [control (managed/interrupt! turn)
      receipt (managed/await-control control 5000)
      root (managed/await-turn turn 5000)]
  {:receipt receipt :root root})
```

Plain receipts contain provider/transport/action/status/request-id/identity/error. Request
IDs preserve exact strings or signed64 integers under source native-control; absent IDs are
unknown, oversized/invalid values withheld, never coerced to a universal UUID/control ID.
This is a bounded shared observation domain, not a change to native request ID acceptance.
Claude identity/local index comes from the historical receipt; Codex thread identity is the
original native operation's immutable creation observation, and turn ID comes from the
receipt. Mutable current/next-turn state never fills missing fields. An acknowledged receipt
requires nil error; failed/closed errors are sanitized with known reasons and optional RPC
code. Raw native evidence remains available via control-signals. Malformed native receipt
raises bounded contract errors. Closed predicates/runtime validation/optional Malli share one
authority; shapes do not duplicate native temporal/correlation/authority validation.

The separately opted-in common smoke group uses common opening/start/await-turn/snapshot/
close/next-observation for one fresh toy turn per provider. Native starter wrappers/direct
side polling have been removed; raw root evidence remains in explicit native signal access. Bounded side observations detect unexpected
tool/control activity; detection cannot undo an action and does not prove universal inactivity.
This group validates completed random-marker roots and cleanup, not live interrupt receipts.


`session/next-observation!` polls at most one entry from the owned turn's original native
managed side queue with an explicit0..Integer/MAX_VALUE budget. Zero is nonblocking; a
positive value bounds local waiting. It returns observed or empty. Empty is no returned
observation, not root completion, permanent exhaustion or stream closure. Timed side polls
have no special closure wakeup/sentinel; use explicit short budgets and separate result state.

```clojure
(let [observation (managed/next-observation! turn 0)]
  (when (= :observed (:status observation))
    (get-in observation [:native :frame])))
```

The closed wrapper includes provider/transport/connection-id/source managed-side/status, plus
an explicitly native frame container for observations. Raw frame fields and provider type
remain exact/open; no universal normalized event/token stream or acknowledgment is invented.
Native frames can be foreign/child/unrelated/deferred tool or permission requests and must be
treated as data. The header connection ID identifies the owned queue, not verified ancestry
or authority of every frame. Observing a request neither grants it nor answers it. Root/control
receipts use separate promises and wait APIs.

One poll consumes one queued entry at most; native ordering/capacity/closure behavior is
preserved with no duplicate lease/worker/subscriber/callback/replay. Concurrent callers share
consumption, not independent subscriptions. Historical old-turn queues remain drainable after
close or during newer turn reuse, without taking its connection stream lease. Native queues
hold64 entries; overflow fails the native turn with explicit capacity reason and stops its
child, buffered data remains observable. No drop count/reliable delivery/full wire claim.

Shared descriptor/checker/optional Malli schema validates the common shape and uses existing
EDN-data predicates to reject runtime resources in raw frame containers. This does not validate
provider protocol meaning or export portable JSON. Malformed polled data produces bounded
contract errors without automatic replay. Unexpected native poll errors are sanitized with
observation-effects unknown. Interrupted local polling restores the calling thread's flag and
reports observation-interrupted; it does not cancel the provider turn. Shared native root error
summaries now retain explicit side/pre-ack overflow reasons. Public capability/reference/API
promotion remains separate; common smoke diagnostics now use this observation API.


The smoke recorder separates observation headers from raw native frames, bounds each drain
to64 observations and ends it on empty while continuing the root wait. Its2048 normal-record
cap fails explicitly; bounded failure/available-root-or-pending summaries can add two records.
No claim that stopped-child cleanup means the managed result promise settled immediately.
Failure reports retain common sanitized root errors, including queue overflow. Synthetic
checks verify native starters remain unwrapped and no replacement starts/retries occur.
The13:54Z BB native batch predates this diagnostic migration; new common observation-path
native evidence, current turn snapshots and public capability/reference work remain separate.


`session/turn-snapshot` reads the original owned operation's native state under its connection
lock. Local phase, partial text-preview (native240-code-unit tail), event-count and original
result promise realization are separate facts. A completed local phase may precede result
delivery; preview is not final answer. Use await-turn for actual root completion. Connection
process/liveness/closure facts are current observations, not perpetual readiness or ancestry.

```clojure
(let [view (managed/turn-snapshot turn)]
  (select-keys view [:phase :text-preview :result-realized? :callbacks]))
```

Original Claude managed session/local index and Codex immutable created thread/observed native
turn ID retain their provenance and unknown/withheld bounds. Requested or newer-turn IDs never
fill missing identity. Pending/observed/encoding/admitted callback counts and tracker closure
are scoped to native permission or command-approval tracker; no callback IDs/payloads/grants
are returned. Raw config/request/resources are omitted, error summaries bounded. Invalid native
preview/state domains throw bounded shape errors, with no new native semantic/admission checks.
Snapshots do not consume queues/promises, launch workers, write or respond to callbacks. Signals
can settle independently; this is local visibility, not an atomic provider-state transaction.

The new snapshot and common observation diagnostic path have one bounded JVM live pair, passed
14:38Z with native completed roots and stopped children. Prior BB13:54Z remains a separate old
observation-harness scope. Claude cleanup exit137 follows a successful root; the common view
proves child stopped, without retained graceful/forced termination-stage evidence. Common native
interrupt receipt delivery, universal capability/permission/descendant claims and public API
promotion remain separate.


## Implemented client capabilities

`session/capabilities` returns a static closed descriptor from the opaque handle's immutable
provider. It works after closure and does not read native connection state, inspect an executable,
configuration or credentials, consume messages, negotiate features or change experimental opt-in.
Its source is `:implemented-client-contract` and surface is `:public`. An implemented
operation still requires its ordinary native ownership/state/admission checks when invoked.

```clojure
(get-in (managed/capabilities handle) [:native-only :queue :requires])
;; Codex => :initialize-experimental-api-true
```

Both transports implement common opening, closing, session/turn snapshots, text planning/start,
original native signals, bounded root/receipt waits, one side-observation poll and native interrupt.
Codex steering and command-approval replies are native-only; queue add/list/update/delete/reorder/
selected start are native-only, require explicit experimental initialization and retain the audited
0.162.0 source boundary. That version is source evidence, not an installed-version check or future
server compatibility guarantee. Experimental text options also retain the native opt-in guard.
Claude's tool-permission replies are native-only; its text API has no per-turn options container.
The unsupported table describes this client's missing native interfaces, not universal provider
inability. Root streaming, serialized references, automatic turn adoption and alternate toolOutput
remain unexposed. This descriptor proves no provider entitlement, model support, current readiness,
permission/delegation grant, completion or billing fact.


## Public facade signatures

```clojure
(require '[clajent.session :as managed])
(managed/plan opening-request)                  ; pure, may be partial
(managed/open! opening-request cleanup-ms)      ; complete intent, no model turn
(managed/capabilities handle)                   ; static client contract
(managed/snapshot handle)                       ; current process/historical identity
(managed/turn-plan handle text-request)         ; pure preflight, no reservation
(managed/start-turn! handle text-request)       ; one native start, opaque turn
(managed/turn-signals turn)                     ; original raw provider promises
(managed/await-turn turn positive-ms)           ; root only, pending != cancel
(managed/await-structured-turn turn format positive-ms) ; root separate from local decode
(managed/turn-snapshot turn)                    ; local progress, preview != answer
(managed/next-observation! turn nonnegative-ms) ; one poll, managed side evidence
(managed/interrupt! turn)                       ; opaque native control, not host kill
(managed/control-signals control)              ; original raw control promises
(managed/await-control control positive-ms)     ; receipt only, not root settlement
(managed/close! handle)                         ; stored explicit cleanup budget
```

Public capability descriptors now intentionally mark `:surface :public` and include pure
`:plan`; all prior native-only/unexposed/unsupported tables and experimental boundaries remain.
The namespace exports exactly these fifteen functions. It introduces no serialized references,
new defaults/model settings, silent option translation, automatic retries, worker/projection
promises, queue/steer fallbacks or timeout cancellation. Caller owns the handle after start/wait
errors; use explicit closure and inspect its outcome. `open!` setup failure returns bounded
cleanup/effect evidence; invalid preflight throws without launch. A local root timeout leaves
the turn active. A receipt or preview cannot substitute for the awaited native root.

`turn-signals` and `control-signals` are explicit native escape views, not normalized shared
response data. Provider usage/cost/settings remain raw and differently scoped; do not sum or
infer effective generation identity from requested settings. Opaque resource values are local,
not serializable authorization tokens. Native-only controls and permission replies retain their
existing internal/native entrypoints and admission; this public facade does not expose them.

The gated common smoke harness now imports this public namespace. Prior14:38Z JVM native
success is the underlying internal path, not a new public-facade native batch. Synthetic peers
exercise the full public lifecycle/interrupt/receipt/root separation/reuse/close for both
transports. New public-path paid probes remain separately gated and bounded.


The separately gated public control harness now has one BB Codex native batch15:30Z: correlated
request receipt, matching interrupted root, distinct marker reuse and stopped child. Public
receipt remains separate from root proof; native configured user sessionStart hook execution was
also observed. Action detection covers tool/request evidence, not hook suppression/global activity.
Claude public common receipt/JVM counterpart remain separate; see LIVE-TESTS/NATIVE-COVERAGE.


Both providers now have separately bounded BB public control batches: Codex15:30Z interrupted
native root and Claude15:40Z scoped root error, each followed by same-connection marker reuse.
Receipt remains independent from actual terminal proof. Claude curated init/terminal accounting
is raw reported evidence with unknown normalized fields, no summing/free-interruption claim.
Native public-control JVM counterparts remain separate from direct-native JVM baseline. Core
public/session contracts unchanged; the coherent bounded BB control milestone is ready to merge.


JVM Codex public control counterpart15:53Z passed1test16assertions, exact written/correlated
receipt/matching interrupted native root/distinct same-thread marker reuse/stopped child.
Codex public scoped control now has JVM and BB evidence; Claude JVM remains separate. No new
public API or defaults. Native configured hook/MCP activity and raw usage remain separate from
tool/request acceptance and normalized accounting. See LIVE-TESTS for exact source/runtime scope.


JVM Claude public control counterpart16:08Z passed1test16assertions, matching receipt/native root
error and same-session next-index marker reuse. Public control/runtime baseline now has both
providers/JVM/BB scopes. Direct child stopped exit137 after completed reuse, no retained termination
stage/graceful claim. Raw accounting remains per terminal/unknown normalized fields. Work-check
integration/full parameter effects/approvals/descendants/structured-JVM/toolOutput remain separate.


## Local text work checking

`clajent.work/check-session` accepts `[work-definition input common-turn-result]` and returns
a separate local contract report. It validates the shared closed turn-result shape before any
checker. Receipt/snapshot/record/resource/malformed values reject with existing bounded shape
paths; shape validity is not evidence of native completion/permission. Use actual await-turn
output when checking a real operation, retaining its original historical identity.

Completed exact `:answer` is supplied to output checking; `:partial-text` is never an answer.
Acceptance receives `{:input original-input :result original-result :value exact-answer}`,
without renaming/copying the native result or trimming/parsing/coercing text. Output rejection
short-circuits acceptance, and nil alone passes; nonnil plain problems reject while exceptions/
invalid checker returns are errors under the existing work semantics. The native result status
is never rewritten to reflect local acceptance. Noncompleted/pending outcomes are not-evaluated;
completed results without checks return no-checks. Prompt/input preparation is not rerun.

On completed results, presence of `:output/:json-schema`, including nil/false, rejects with
`:structured-session-output-unsupported` before invoking a checker. Structured extraction and
native schema stage ownership remain separate work. Noncompleted results still skip evaluation
regardless of schema intent. JSON-looking answer strings remain strings. Checkers are ordinary
caller host code and may intentionally perform verification I/O; no purity/sandbox/authorization
is implied. The adapter itself does not wait/poll/launch/write/create worker/control a provider.
Existing one-shot work/prepare and work/check retain domains/reports/order/errors/context behavior.


## Local text work preparation

`work/prepare-session` takes `[work-definition input options]` and returns
`{:work-id local-id :request common-turn-request}`. The work ID is local provenance;
it never enters native metadata, identity, lineage or permissions. Options must be
an explicit closed plain map: `{}` or `{:provider-options plain-native-map}`.
Absence and an explicit empty container stay distinct. Nil/records/unknown top-level
keys reject before input checking or rendering. The common turn's field predicates
also validate the exact rendered prompt, including its NUL restriction.

Existing work definition, nil-pass input checking and prompt rendering authorities
are reused, with legacy error/cause behavior. Exact prompt whitespace and original
native option containers are preserved. No provider/cwd/identity/defaults are added.
Native option values, ownership and admission remain `session/turn-plan` and
`start-turn!` authorities: preparing an empty Claude container or invalid Codex option
is possible, but session planning rejects it. Preparation does not reserve admission,
create a worker, read config, launch or send. Caller functions remain host code and
may have effects; this API does not make them pure or sandboxed.

Presence of work `:output/:json-schema` or native `:provider-options/:output-schema`,
even nil/false, explicitly rejects before callbacks. This text boundary does not
stage schema output or parse JSON-looking answers. Legacy one-shot `work/prepare`
retains its existing metadata/schema/domain/ordering; `check-session` remains separate.


## Composed text workflow example

`examples/clajent/managed_work.clj` requires and runs its command-line entrypoint without
provider activity: it only prepares/prints one text request. REPL execution forms require
`CLAJENT_LIVE_TESTS=1` and an explicitly caller-owned handle; no opening/start/cleanup defaults.
The flow is prepare-session -> turn-plan -> explicit start-turn! -> bounded await-turn ->
check-session, with close! owned by the caller. The example is not a live-test harness or an
observation/action audit. Text input/output/acceptance are ordinary nil-pass host callbacks.

Synthetic composition covers both transports with actual scoped roots: output rejection and
acceptance rejection leave native completion intact, accepted exact text preserves input/result/
historical identity, failed roots skip checks, and pending waits can be explicitly awaited again
without cancellation or extra inputs. Stopped direct children are checked separately from roots.
This closes the text work milestone; structured staging/extraction remains separately unsupported.


Structured work starts with a separate internal schema-stage intent, documented in
[STRUCTURED-WORK.md](STRUCTURED-WORK.md). Codex literal turn-option staging is planned;
Claude managed launch schema mapping is now implemented at opening only. Text-work APIs, native
raw option domains, ownership/admission and public capabilities unchanged; no answer extraction.


Native Claude schema-requested root completion may now be structured-only. Common await-turn
remains a text API: it raises bounded :unsupported-configuration/:structured-only-result instead
of fabricating an empty answer or adding :data. Original native signals retain completed status
and exact data/presence. Common projection of real text alongside data stays text-only. Missing
requested output projects a failed result with bounded :missing-structured-output diagnostic.
Structured waiter described below; existing text work schema guards retained.


A public await-structured-turn facade over the internal adapter now requires explicit provider-specific format and
original supported schema intent on the OwnedTurn. It waits only the original root, returns
pending/expired or settled root plus separate decoded/error/not-evaluated output, preserving
historical identity and native completion. Strict Codex JSON decoding never rewrites root status;
Claude native data presence is exact. Public facade/capability promotion is implemented; structured work adapter remains pending.
See STRUCTURED-WORK.md. Execution remains portable; app-owned saved reports/memory/one-off flows
are separate from this transport contract and existing one-shot APIs remain usable independently.


The fixed3-arity public structured waiter delegates once with exact turn/format/budget, return/resource
and exception identity. Static descriptors list the operation with provider format native-structured-output
(Claude)/json-document (Codex), schema stage opening/turn-start, required object-or-boolean original
intent and schema-validation not-performed. No default/negotiation/current state/schema adoption facts.
Synthetic public roots prove original promises, exact false data, retained reports after reuse/close,
text coexistence, local Codex decode error without root rewrite, invalid pre-wait intent/no sends and
legacy one-shot compatibility. This promotion has no new live efficacy evidence; work remains text-only.


Structured work checking now has its own work/check-structured-session entrypoint over the plain
structured report, using exact decoded value and original input/report in shared existing nil-pass
output-then-acceptance machinery. Shape/schema-root policy checks precede callbacks; no schema
validator/native adoption/matching/capability changes. Pending/noncompleted/local decode errors are
not evaluated; local rejection/error remains separate from native root success. Text/legacy APIs
retain accepted domains and diagnostics. Structured exception messages/data omitted, kind/bounded
class retained; caller functions ordinary host code. Preparation still separate; see STRUCTURED-WORK.
