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
ordinary map; absent and empty remain distinct in the retained request. Optional
`:context` is checked as data here; `plan` and `open!` read its files and seal
the launch, so the plan's argv is the one launched (see
[CONTEXT-HERMETICITY.md](CONTEXT-HERMETICITY.md)), and the opening facts
report it under `:context`. Optional `:follow-up-limit` is an integer from 0 through
1024 that bounds the local follow-up queue (see [Follow-up turns](#follow-up-turns));
absence means 0, no queue. Explicit nil,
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

`clajent.internal.session-request/open-plan` checks complete setup intent before opening: Codex requires both explicit
initialization and a thread wait. It returns the same planned description, without a
ready/executable-availability fact. `plan` keeps partial inspection compatible when
setup fields are absent. Claude needs no Codex setup intent and rejects supplied Codex
waits/initialization. Filesystem admission, encoding/server acceptance, bounded cleanup
and process ownership belong to execution; this check performs none of them.

```clojure
(require '[clajent.internal.session-request :as session-request])
(session-request/open-plan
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
explicit. A settled cleanup of a hermetic Codex session adds `:codex-home`, what happened
to its generated home: `{:status :removed}`, `{:status :restored}` (a replaced `auth.json`
was copied back first), `{:status :kept :path}` when that copy failed, or
`{:status :pending :path}` when the child outlived termination (see
[CONTEXT-HERMETICITY.md](CONTEXT-HERMETICITY.md#limits)). A close is host termination, not native turn interruption or descendant proof.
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
 :identity {:requested-id nil :observed {:status :unknown}}
 :queue {:limit 0 :queued 0}}
```

`:queue` reports the opening's follow-up limit and how many follow-up turns are waiting
locally; it holds no prompts.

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
Native guards reuse extracted pure authorities with unchanged accepted domains/errors.

Planning performs no stream claim, RPC registration, input/write, worker, queue/steer
fallback, counter increment or session-init adoption. It observes current availability,
not a reservation or a complete future write-admission guarantee. Native execution must
recheck ownership/state/admission before writing; they can change after planning. The native turn adapter below executes this intent. Shape validation
and optional Malli schema come from common descriptors; native option semantics remain
in their typed authority. Native input/state error paths are bounded/prefixed by
`:provider-options` or `:session`; opaque/oversized keys become `:unknown-key`, raw values/
exception payloads are omitted and feature markers are bounded. Wrong handles reject before
native reads or request validation. Existing public one-shot/native APIs retain behavior.

`session/start-turn!` starts once through the native starter after `turn-plan`
preflight and returns an opaque internal `OwnedTurn`. Claude uses its native two-argument
starter. Codex preserves legacy three-argument calls when provider-options are absent and
uses four arguments only when that container is explicitly present. Actual starters still
validate ownership, availability, experimental state and write admission; preflight is not
a reservation. Closure/capability changes after preflight reject without turn input.
No retry, steer fallback, implicit turn timeout or automatic termination is added. A session
opened with a positive `:follow-up-limit` queues a turn requested while another runs; see
[Follow-up turns](#follow-up-turns).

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
Plain terminal results, side observations and controls are described below; serialized public
operation references are not provided. Do not serialize handles or native promise/resource objects.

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
are not copied into this managed-session contract. No runtime interoperability with Due
is claimed.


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
error. Completed roots require an exact string answer and nil error. Other terminal
statuses (`:failed`, `:interrupted`, `:closed`, and `:not-started` for a queued follow-up
that never started) require nil answer; native output is retained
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

Control handles/promises/raw native receipts remain outside plain fact serialization. The bounded common receipt/wait contract is described below.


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
summaries retain explicit side/pre-ack overflow reasons. The common smoke diagnostics use
this observation API.


`session/next-root-observation!` polls the turn's separate root queue with the same budget
rules and wrapper shape, source managed-root. Each frame the turn consumes as root evidence
is copied there after the evidence update: Claude root assistant, stream_event and result
frames for the observed session; Codex scoped `item/agentMessage/delta`, agent-message
`item/completed` and `turn/completed`. Every consumed frame reaches exactly one of the two
queues, so a Claude root `tool_use` block is visible here and not on the side queue. Answer
evidence, the preview and the side queue's 64-entry fail-on-overflow rule are unchanged.

```clojure
(let [observation (session/next-root-observation! turn 0)]
  (when (= :observed (:status observation))
    (get-in observation [:native :frame "message" "content"])))
```

The root queue holds 256 entries. Once full, later root frames are not queued and are
counted in turn-snapshot `:root-queue {:limit 256 :dropped-count n}`; a full root queue never
fails, closes or changes the turn. Poll it while the turn runs to see every root frame.

`session/pending-callbacks` lists the turn's still-pending native callbacks under the
connection lock, in observation order: Claude root can_use_tool permission requests
(`:request-id`, `:tool-name`, `:input`, `:native {:request ...}`) or Codex command approval
requests (`:request-id`, `:method`, `:item-id`, `:command`, `:native {:params ...}`). It
consumes nothing and grants nothing. `:closed?` is true once terminal observation or close
expired the tracker. A follow-up that has not started lists none.

`session/respond-callback!` replies once to one listed request ID with an exact
provider-native decision: Claude `{:behavior "allow"}`, `{:behavior "allow" :updated-input m}`
or `{:behavior "deny" :message s}`; Codex `"accept"`, `"acceptForSession"`, `"decline"` or
`"cancel"`. Nothing is mapped or defaulted, and no request is answered unless the caller asks.
It returns an opaque control: `control-signals` gives `:action :callback-response` with
written/result promises, and `await-control` gives a receipt with status `:written`,
`:closed` or `:pending`. Neither provider acknowledges a reply, so `:written` is local flush,
not acceptance or tool execution. An unknown, answered or expired ID throws `:invalid-input`
at `[:request-id]`; an invalid decision at `[:decision]`; a turn no longer running at `[:turn]`.

```clojure
(doseq [{:keys [request-id tool-name]} (:requests (session/pending-callbacks turn))]
  (session/await-control
   (session/respond-callback! turn request-id
                              (if (= "Read" tool-name)
                                {:behavior "allow"}
                                {:behavior "deny" :message "Not allowed here"}))
   5000))
```

Claude callbacks arrive only when the session was opened with `:permission-prompts? true`;
Codex approvals only under an approval policy that asks.

The smoke recorder separates observation headers from raw native frames, bounds each drain
to64 observations and ends it on empty while continuing the root wait. Its2048 normal-record
cap fails explicitly; bounded failure/available-root-or-pending summaries can add two records.
No claim that stopped-child cleanup means the managed result promise settled immediately.
Failure reports retain common sanitized root errors, including queue overflow. Synthetic
checks verify native starters remain unwrapped and no replacement starts/retries occur.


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

The snapshot and common observation path are exercised live by the opt-in common smoke group
(see [LIVE-TESTS.md](LIVE-TESTS.md)). A Claude cleanup exit 137 can follow a successful root; the
common view proves the child stopped, without retained graceful/forced termination-stage evidence.
Universal capability/permission/descendant claims are not made.


## Follow-up turns

A session opened with `:follow-up-limit n` (1 through 1024) queues turns requested while
another runs, so a script can hand an agent more work without polling for the running
turn to finish. With the default 0, a busy session still refuses `start-turn!` with the
native `:busy` error.

```clojure
(let [handle (:handle (managed/open! (assoc opening :follow-up-limit 4) 5000))
      first-turn (managed/start-turn! handle {:prompt "Survey the repository."})
      follow-up (managed/start-turn! handle {:prompt "Now list the open questions."})]
  (:phase (managed/turn-snapshot follow-up))      ; => :queued
  (:queue (managed/snapshot handle))              ; => {:limit 4 :queued 1}
  (:answer (managed/await-turn follow-up 600000)))
```

`start-turn!` queues when the limit is positive and the latest turn started through the
session has an unsettled root, or turns are already queued; otherwise it starts directly
as before. Queueing validates the request envelope, native option mapping and owned thread
(Codex also its experimental gate) and writes nothing. A full queue throws
`{:kind :busy :path [:session] :reason :queue-full :limit n}` without blocking. The returned
turn is the same opaque type as a direct one.

Queued turns start in order, one at a time, through the same native admission as a direct
start, once the turn ahead has a root result. On Claude the root result can arrive before
an interrupt reply or the writer's record of a sent write, and Claude refuses a new turn
until both settle, so the queue also waits for them. If Claude never answers an interrupt
while the connection stays open, queued turns stay queued until they are cancelled or the
session closes. After an interrupt reply this client could not classify, Claude handover
stays `:interrupt-uncertain`; nothing is waited on, and each queued turn settles
`:not-started` with that refusal. A worker thread runs while
the queue is non-empty and exits when it drains. Only turns started through `start-turn!`
are tracked: native starts on the connection made outside this API are not waited on.
Once `close!` begins, `start-turn!` refuses with `:connection-not-ready`, even before its
cleanup has closed the connection.

Until it starts, a queued turn has no native operation:

| Operation | Queued turn |
| --- | --- |
| `await-turn` | The budget covers time in the queue, then the root wait; `:pending` when it runs out |
| `turn-snapshot` | `:source :local-queue`, `:phase :queued`, `:queue-position` (0 is next) |
| `next-observation!` | The budget covers time in the queue; `:empty` until it starts |
| `turn-signals`, `interrupt!` | Throw `{:kind :busy :path [:turn] :reason :turn-queued}` |
| `cancel-turn!` | Removes it: `{:status :cancelled}` |

Once started, every operation behaves as for a direct turn. `cancel-turn!` returns
`{:status :not-queued}` for a turn that is not waiting (started, settled or never queued);
use `interrupt!` for a running turn. A queued turn that never starts settles with
`:status :not-started`, nil answer, empty partial text, unknown identity and an error
naming the reason:

| Reason | Cause |
| --- | --- |
| `{:kind :cancelled :reason :queue-cancelled}` | `cancel-turn!` removed it |
| `{:kind :cancelled :reason :session-closed}` | `close!` ran while it waited; close settles queued turns before cleanup |
| Native refusal, for example `{:kind :invalid-input :reason :write-too-large}` | Native admission refused its start; no input was written |

A start that fails unexpectedly settles as `:failed` with reason `:turn-start`, whose native
effects are unknown, as for a direct start. Either way the next queued turn is then tried.
For a turn that settled without starting, `turn-snapshot` reports `:phase :not-started` or
`:failed`, and `turn-signals` and `interrupt!` throw `:turn-not-started`. Steering input into the running turn is not
part of this queue.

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
the local follow-up queue and its `cancel-turn!`, original native signals, bounded root/receipt waits, one side-observation poll and native interrupt.
Codex steering and command-approval replies are native-only; queue add/list/update/delete/reorder/
selected start are native-only, require explicit experimental initialization and retain the audited
0.162.0 source boundary. That version is source evidence, not an installed-version check or future
server compatibility guarantee. Experimental text options also retain the native opt-in guard.
Claude's tool-permission replies are native-only; its text API has no per-turn options container.
The unsupported table describes this client's missing native interfaces, not universal provider
inability; Claude's unsupported `:queue` is the native queue, not the common follow-up queue. Root streaming, serialized references, automatic turn adoption and alternate toolOutput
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
(managed/start-turn! handle text-request)       ; one native start or queued follow-up
(managed/cancel-turn! turn)                     ; remove a queued follow-up before it starts
(managed/turn-signals turn)                     ; original raw provider promises
(managed/await-turn turn positive-ms)           ; root only, pending != cancel
(managed/turn-snapshot turn)                    ; local progress, preview != answer
(managed/next-observation! turn nonnegative-ms) ; one poll, managed side evidence
(managed/interrupt! turn)                       ; opaque native control, not host kill
(managed/control-signals control)              ; original raw control promises
(managed/await-control control positive-ms)     ; receipt only, not root settlement
(managed/close! handle)                         ; settle queued turns, stored cleanup budget
```

Public capability descriptors mark `:surface :public` and include pure
`:plan`, alongside the native-only/unexposed/unsupported tables and experimental boundaries.
The namespace exports exactly these fifteen functions. It introduces no serialized references,
new defaults/model settings, silent option translation, automatic retries, worker/projection
promises, steer fallbacks or timeout cancellation; queueing happens only with an explicit
`:follow-up-limit`. Caller owns the handle after start/wait
errors; use explicit closure and inspect its outcome. `open!` setup failure returns bounded
cleanup/effect evidence; invalid preflight throws without launch. A local root timeout leaves
the turn active. A receipt or preview cannot substitute for the awaited native root.

`turn-signals` and `control-signals` are explicit native escape views, not normalized shared
response data. Provider usage/cost/settings remain raw and differently scoped; do not sum or
infer effective generation identity from requested settings. Opaque resource values are local,
not serializable authorization tokens. Native-only controls and permission replies retain their
existing internal/native entrypoints and admission; this public facade does not expose them.

The gated common smoke harness uses this public namespace. Synthetic peers exercise the full
public lifecycle/interrupt/receipt/root separation/reuse/close for both transports.

The separately gated public control group (see [LIVE-TESTS.md](LIVE-TESTS.md)) checks, on both
JVM and Babashka for each provider, a correlated interrupt receipt, the matching native root
(Codex interrupted, Claude scoped error_during_execution), distinct same-connection marker reuse
and a stopped child. The receipt remains separate from root proof. Action detection covers
tool/request evidence, not hook suppression or global activity; native configured hooks and MCP
servers may still run. Claude init/terminal accounting is raw reported evidence with unknown
normalized fields, with no summing or free-interruption claim. A Claude direct child can stop with
exit 137 after a completed reuse; no graceful-termination claim is made. Full parameter effects,
approvals, descendants, structured output on JVM and alternate toolOutput are not covered. See
[NATIVE-COVERAGE.md](NATIVE-COVERAGE.md).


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
native schema stage ownership are not supported. Noncompleted results still skip evaluation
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
Structured staging/extraction is not supported.
