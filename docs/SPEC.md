# Clajent execution specification

Current public surface and canonical examples: [PUBLIC-API.md](PUBLIC-API.md).
The original one-shot design below is retained with current scope corrections; native managed
contracts are specified separately in [UNIFIED-SESSIONS.md](UNIFIED-SESSIONS.md).

## Purpose and boundaries

Clajent is one Clojure library targeting both JVM Clojure and Babashka, wrapping the existing Claude Code and Codex CLI agents. It explores making individual agent sessions interchangeable resources through plain functions and data. It does not implement model reasoning/tool loops, a work kernel, an MCP server, a dashboard, a scheduler, or a platform. Due is the simple execution baseline; Custode is the broader platform experiment. This workspace is independent of those repositories. The library is saved privately in Git. App development is parked on its separate branch; this consolidation does not deploy or add features.

Clojure MCP's persistent nREPL is a possible consumer: a manager can evaluate successive forms against this library. Its legacy agent toolkit is a different approach. No MCP configuration changes are required. REPL state survives calls, not process loss; events do not automatically wake a manager conversation.

## 1. Package and public API

One pinned `deps.edn` library provides:

- `clajent.claude/query!`: the expanded Claude print-runner option surface.
- `clajent.codex/exec!`: the Codex exec runner, expanded in verified checkpoints.
- `clajent.core/plan`, `run!`, `start!`, `snapshot`, `cancel!`: common execution.
- `clajent.session`: explicit owned reusable sessions, root/receipt waits, native interruption and observations.
- `clajent.work`: optional local preparation/checking, separate from provider execution; see current public guide.

Adapters, parsers and process machinery are internal. There is no public adapter protocol, registry, builder, macro, workflow language, shared permission boolean, shared effort/system-prompt mutation, or environment-management API. JVM and Babashka portability is an explicit design target. Keep the same public request/result/work-definition API across runtimes, and exercise actual fixture execution and handle behavior on both. Prefer shared implementation; isolate any unavoidable runtime-specific code internally. Native coverage is intentionally incomplete; scoped duplex/app-server turn and control evidence is recorded in NATIVE-COVERAGE.md. Internal native modules are not additional public facades.

`plan`, `run!`, and `start!` take a request and an optional execution-options map. `plan` returns inspection data without launching or creating temporary files. `run!` returns a terminal result. `start!` returns an opaque derefable handle immediately after validation. `@handle` has the same result shape as `run!`; timed deref bounds the wait only and never cancels work. Handles support `realized?`. `snapshot` is a nonblocking, compact, printable data view. `cancel!` requests cancellation of that invocation. Blocking and asynchronous calls, with and without callbacks, use one parser/execution path.

## 2. Requests and plans

```clojure
{:provider :claude                 ; required, :claude or :codex
 :prompt "..."                     ; required, nonblank string
 :cwd "/absolute/project"          ; required, explicit existing directory
 :model "..."                      ; optional native default when absent
 :session {:provider :claude :id "..."} ; exact native continuation
 :output-schema {"type" "object"}   ; optional JSON-compatible JSON Schema
 :timeout-ms 120000                ; optional invocation deadline; no default
 :provider-options {}
 :metadata {}}                     ; caller-owned, never sent to provider
```

Host options are separate: `{:on-event (fn [event] ...) :binary "/path/to/cli"}`. There is no implicit provider/cwd/model selection, configuration discovery, profile database, or implicit latest-session resume. Claude's native `:continue-session true` is an explicit caller choice; it is never inferred. `:from-pr` is rejected because the installed native print path does not perform PR-linked session lookup. Native CLIs may still read their own normal configuration. Caller composition is ordinary `merge` and `assoc`.

Reject unknown common/native keys, invalid types, cross-provider sessions, and conflicting native/common settings before launch. Metadata is the open extension point. No library retries, automatic model/provider fallback, output repair or coercion. Explicit Claude `:fallback-model` delegates that behavior to the native CLI. Malformed requests/programmer misuse throw `ex-info`.

Codex common `:session :id` and native `:resume` require a canonical 36-character hyphenated UUID string (8-4-4-4-12 hexadecimal digits); case is unrestricted. Reject names, compact UUIDs, URNs, braces, UUID objects, and surrounding whitespace with `:invalid-input`; do not trim or coerce. Preserve the caller's string in the plan. Claude's continuation validation is unchanged. This narrower selector prevents Codex 0.162.0's unmatched-name lookup from starting a fresh thread: its UUID path instead requests explicit resume and errors when unavailable. [Version-matched native execution implementation](https://raw.githubusercontent.com/openai/codex/rust-v0.162.0/codex-rs/exec/src/lib.rs).

Plans describe executable, argv, cwd, stdin and required temporary artifacts using explicit placeholders. Prompts are stdin data, never shell interpolation. Plans are inspection surfaces, not a second public run-input format, and do not prove authentication, model availability, or provider schema support.

## 3. Native adapters

Native entry points accept ordinary provider option maps plus optional host settings. Their events/results retain native vocabulary and include command exit metadata and terminal payload. Common results project from exactly the same collected execution evidence. Arbitrary provider JSON and structured object keys remain strings; Clajent-owned keys are keywords.

Native option surfaces:

- Claude: print-compatible runner options from the Rust and Elixir references, reconciled against installed CLI 2.1.296. [CLAUDE-OPTIONS.md](CLAUDE-OPTIONS.md) is the full types/mapping/conflict reference. This includes provider-specific system/subagent prompts and files, effort/budgets/autocompact, tool and permission controls, settings/MCP/agents/plugins, explicit session selection/forking, worktrees, events/debug controls, and matching transport assertions. Common requests put these only under `:provider-options`; native calls use the same keys in a flat map.
- Codex: sandbox/approval policies, typed reasoning effort/summary, verbosity and web search, profiles, OSS/local-provider selection, added directories, color, plus image/feature/configuration-loading and other typed exec options, documented with fresh/resume restrictions in [CODEX-OPTIONS.md](CODEX-OPTIONS.md). Other exec-family commands remain separate upcoming checkpoints.

Installed help and relevant hidden declarations were checked for the expansion. Version evidence: Claude 2.1.296 and Codex 0.162.0. New Claude parameters are verified by plans and synthetic fixtures, not additional live calls or a claim of native feature/account/model availability.

- Claude: `--print --output-format stream-json --verbose`; continuation adds `--resume ID`; schema uses `--json-schema JSON`.
- Codex fresh: `exec --json --output-last-message FILE -`.
- Codex continuation: `exec resume --json --output-last-message FILE UUID -`.
- Codex schemas use `--output-schema FILE`; resume capability must be verified explicitly.
- Use process cwd for both. Codex resume lacks `--cd` and `--sandbox`; carry the supported sandbox config, such as `sandbox_mode`, explicitly instead of dropping it.

Codex `:reasoning-effort`, `:reasoning-summary`, `:verbosity`, and `:web-search` map respectively to string-valued `-c model_reasoning_effort`, `model_reasoning_summary`, `model_verbosity`, and `web_search` on fresh and resumed turns. Effort is an open nonblank string without NUL or unpaired UTF-16 surrogates because native effort supports custom strings; exact model capability is provider-owned. Summary accepts auto/concise/detailed/none, verbosity low/medium/high, and web search disabled/cached/indexed/live, all as strings. Omission preserves native configuration, while web search disabled is explicit. The native resolver gives explicit web-search mode precedence over legacy search feature flags, so no local conflict is added for that combination. Aliases `:effort`/`:search`, boolean search values and shared top-level reasoning fields remain unsupported. Emit typed config in stable sandbox/approval/effort/summary/verbosity/search order and encode values as strings, never raw TOML or shell syntax.

Preserve native resolution of these requested settings. In particular, native effective full-access permissions can promote an explicit cached web-search setting to live unless provider or managed requirements prevent it; cached is not a library-enforced cache-only guarantee. Do not invent a pairwise conflict policy to conceal this native behavior. Model capabilities can suppress summary/verbosity or normalize effort, so configured values do not promise the exact values eventually sent to a model. [Version-matched native per-turn search resolution](https://raw.githubusercontent.com/openai/codex/rust-v0.162.0/codex-rs/core/src/config/mod.rs).

Codex `:profile`, `:oss`, `:local-provider`, `:add-dirs`, and `:color` emit their native exec flags in that order before an optional `resume` subcommand, so all five apply to fresh and resumed requests. Profile names match the native ASCII `[A-Za-z0-9_-]+` grammar and select `$CODEX_HOME/NAME.config.toml`; a missing file is a native empty layer, not a planning error. OSS is boolean; local-provider is an open nonblank string without NUL, including built-ins lmstudio/ollama and native configured provider IDs. It requires explicit `:oss true` because native otherwise ignores it; provider setup and model support remain native. Profile conflicts with `:ignore-user-config true`, which suppresses both base and selected profile layers. Add-dirs is a vector of nonblank strings without NUL, allowing commas; color is always/never/auto and affects stderr ANSI color, not JSON stdout. Omitted values, false OSS, and an empty directory vector emit no parent flag. Planning does not read profiles or validate added directory existence; the common cwd check remains. Added directories request workspace roots and do not override a read-only sandbox, so no local conflict is added for that combination.

Claude keeps the single text-stdin/stream-json execution path. `:output-format "stream-json"`, `:input-format "text"`, `:verbose true`, and `:prompt-via-stdin true` are optional assertions of that path; alternatives fail before launch. Replay-user-messages, tmux, and IDE auto-connect can only be explicitly false. These print/exec entrypoints do not select duplex/app-server transports. Use the separate common managed interface for implemented owned sessions; other alternate/background/cloud/interactive/service modes, raw argv, host env management and retry objects remain unsupported here.

`:tools []` still disables native tools. Pattern vectors retain spaces and parentheses as individual argv values. Ordinary inline/file system prompts can be combined by native Claude; subagent inline/file prompt variants conflict. Native prompt snapshots can retain the original system prompt across resume unless explicitly disabled where supported. Hermetic presets expand to setting sources, strict MCP config, and dynamic-prompt exclusion; contradictory explicit settings fail rather than being overridden.

Claude exact resume and explicit latest-session continue are mutually exclusive. Fork requires a selector. Caller-selected `:session-id` is a UUID and requires fork when combined with selection. Common exact `:session` remains a same-provider reference; Codex adds the UUID restriction above. With no-session-persistence, an observed Claude session ID does not guarantee a durable future continuation.

Codex `:approve-for-me` and `:full-auto` are strict booleans. Automatic review
emits a parent flag after color, before optional resume; native selects reviewer
auto_review, on-request approvals and workspace-write. Full-auto is a
sandbox-only compatibility mapping, emitting workspace-write once through the
existing config key on either path and leaving approval policy untouched.
Both true options reject explicit non-workspace-write sandbox or true bypass;
automatic review also rejects explicit approval never. Matching settings and
the two options together are accepted. False omits the setting. Neither selects
a different transport or changes request/result contracts.

Codex `:rollout-budget` is an ordinary map with required positive signed-64-bit
integer `:limit-tokens`. Optional `:reminder-at-remaining-tokens` defaults to []
and must contain positive integers strictly below the limit. Preserve threshold
order and duplicates. Optional sampling/prefill-token-weight defaults to 1.0;
accept nonnegative numeric values finite as native 64-bit floats. Reject nil,
records and unknown fields with nested diagnostics. Emit one enabled inline TOML
table after string-valued config on fresh/resume. Reject rollout_budget in either
feature vector alongside the map; native toggles can replace the table. This
requests native backend-unit/weighted accounting, with response-boundary overshoot,
and is separate from host timeout or a portable token/cost ceiling.

Codex `:config-overrides` is an ordered string vector. Split the first equals
only to validate a bare dotted ASCII key and compare normalized paths; preserve
the entire original entry as argv data and leave RHS TOML/fallback parsing to
native. Reject duplicate and parent/child paths, including the canonical native
use_legacy_landlock alias. Common/library controls are always reserved; selected
typed settings, presets, feature names and budget subtrees reserve their config
paths. Active permission settings conservatively reserve permissions. Diagnostics
include entry index, keys and owner where applicable. Emit after typed config
in caller order; there is no implicit precedence. No config-file read or raw
argv escape hatch is introduced.

Codex `:fork-from` is an exact hyphenated UUID string in provider options/native
flat maps. It selects exec fork, conflicts with exact session/resume, and preserves
the caller's source spelling in the positional before stdin. Parent/shared
settings and schema/image handling remain available. Fresh/fork permit new-thread
worktree/source controls; resume retains its restrictions. Require a valid observed
child UUID distinct from the source ignoring case, preserving its spelling and
existing error precedence. Missing/invalid child or source reuse is a protocol
failure with diagnostics under native session-error. JSONL exposes no ancestry;
do not invent it, substitute source identity, or claim copied-history verification.
The prompt remains required; no fork-only lifecycle operation is added.

## 4. Results, events, and lifecycle

```clojure
{:run-id "local-unique-id" :provider :codex
 :status :completed                ; :failed, :cancelled, :timed-out
 :text "final answer"
 :session {:provider :codex :id "019b1e96-6935-7a02-a61e-325504b0b832"} ; illustrative; nil if not observed
 :usage nil :cost-usd nil :duration-ms 123
 :schema-validation :not-requested ; :not-performed when schema requested
 :error nil                        ; or {:kind keyword :message string ...}
 :native {}}
```

`:data` exists only when structured output was actually obtained/decoded. Present `:data nil` is JSON null; absence means unavailable. Test with `contains?`. Unknown accounting remains nil, never an invented zero or universal price/total. Preserve original accounting in native evidence. Completion means a provider turn completed, not that its assignment is correct.

Runtime failures resolve terminal data preserving observed session and partial output. Error categories distinguish invalid input, unsupported capability/configuration, executable/transport failure, provider failure, protocol/decode failure, output limit, timeout and cancellation. Do not guess authentication subtypes from prose.

Claude final text comes from its terminal result; check `is_error` and subtype. Its `structured_output` is separate from ordinary text. Codex final text comes from the isolated per-invocation last-message file, not narration. Codex success requires proper turn completion and usable final evidence, not merely exit zero. Missing/invalid terminal evidence and malformed JSON lines fail explicitly. Unknown valid event types remain observable without failing the run. Missing/malformed requested structured output fails with invalid candidate/native evidence retained.

Successful Codex continuation additionally requires an observed `thread.started` identity matching the requested UUID case-insensitively. Missing or mismatched identity on an otherwise successful turn produces a `:protocol` failure while preserving raw observed evidence. The common result's session and native `:thread-id` retain the observed UUID's original spelling, never a fallback substituted from the request. These checks verify completion evidence; they do not guarantee native policy enforcement, durable persistence, or cancellation before effects. Verification for this continuation checkpoint is synthetic, with no added live call.

Sending a schema and decoding JSON is not independent JSON Schema validation. This POC has no general schema validator; configured local work checkers report exactly what they check.

Events have `{:run-id "..." :provider :claude :type keyword :data {} :native {}}`. A small vocabulary covers run state, text/message progress, tools, and unknown native events without claiming provider parity. Do not retain unbounded event history by default. Snapshots include identity, starting/running/stopping/terminal status, observed session and compact progress. Callback exceptions become diagnostics without killing parsing or orphaning the process. Callbacks should be quick; no event bus/subscriber system is needed.

Isolate temporary artifacts; drain process streams without deadlock; resolve a handle once; clean up on ordinary completion; provide honest basic deadlines and cancellation. Recovery, complete process-group ownership and native interruption remain deferred. Document practical limits.

Fatal parser/protocol-evidence or stdin/stdout/stderr I/O failures notify the
supervisor without waiting for natural child exit. The first failure atom and stop
claim are recorded together; failure-first rejects later cancellation, while an
earlier cancellation/deadline remains primary. Stop and wait for the owned
direct child; cleanup failure remains diagnostic. Stream evidence commits share
the failure gate and stop after failure/finalization. Preserve the first error
under native process-error, including stream identity where known. This does not
add complete descendant containment or a guarantee that arbitrary already-running
callback code can be stopped.

Normal host termination uses `Process.destroy`, a fixed 500 ms direct-child grace,
then `destroyForcibly` and at most a further 1,000 ms wait. Visible descendants are
requested to stop normally, then any still alive are forced best effort. This is
not native SIGINT or provider protocol interruption, and does not establish process-group containment. Total invocation deadlines include stop/drain overhead rather
than hard real-time cutoff. Cleanup signal failures remain bounded diagnostics.

Snapshot `:elapsed-ms` advances from invocation start until finalization, then
freezes to result duration. Its `:process` map also appears in common terminal
`:native :process` and directly in native facade results. It contains PID,
`:phase` (`:not-started`, `:running`, `:stopping`, `:draining`, `:exited` or
`:stop-failed`), last observed `:alive?`, optional `:stop-reason` and `:exit-code`.
Stop facts add `:termination` (`:already-exited`, `:exited-after-terminate`,
`:forced`, `:still-alive`), `:grace-ms` when attempted and `:descendants-observed`
(nil if enumeration unavailable). Forced means a force request was made; normal
exit after a termination request does not prove native cleanup. Natural exit has
no termination field; launch failure remains not-started. Snapshots do not probe
OS liveness on every read or infer provider activity from elapsed time. Host
termination may close stdio before a handler's output is collected.

Callback observation is asynchronous and separate from authoritative parsing.
One optional daemon observer admits FIFO events from a fixed 64-entry queue;
overflow drops the incoming observation, never protocol evidence. Once execution
and stream drains end, delivery gets at most 100 ms, shortened by the remaining
invocation deadline; stop/failure skips that grace. The time spent in this bounded observer wait is excluded from deadline accounting;
result projection still counts. Observer backlog therefore cannot turn completed
execution into a timeout. Duration can include this bounded delivery overhead.

Callback facts are stored in snapshot `:observer` and common `:native :observer`
(native results expose them directly): capacity, enqueued/started/completed counts,
overflow/discarded counts, closed and in-flight flags. Closure clears queued events
and accounts all enqueued-but-unadmitted observations as discarded, including an
event already dequeued but not admitted. Started means admitted under the closure
lock, not proof of the exact instant arbitrary user code entered. Already-admitted
code may enter/finish later; no admission occurs after closure. In-flight in a final
view describes the closure boundary. Completed includes a throwing callback;
errors before closure remain diagnostics. Late callbacks cannot publish state or
diagnostics. Queue bounds count events, not heap bytes; stdout frames have the
separate raw byte cap below.
Blocking arbitrary callbacks cannot be revoked; their observer thread may outlive
the handle. Authoritative evidence commits close before result projection.

Stdout framing uses a fixed 1 MiB raw payload-byte limit before decoding/parsing.
LF, CR and CRLF delimit frames without contributing to payload size, including
across fixed 8 KiB buffer boundaries. Empty frames remain empty strings; a final
unterminated frame is returned at EOF. Exactly-at-limit payloads are accepted.
The first excess byte throws output-limit/frame-too-large with stdout identity,
limit-bytes and observed-bytes (limit plus one). Do not retain the oversized frame
in errors or parse a truncated prefix. That first error reaches the existing
supervisor, preserves earlier evidence and stops/reaps the direct child even if
no newline, EOF or invocation timeout arrives. Buffered read-ahead is bounded but
observed-bytes does not claim the whole frame size. This caps frame accumulation,
not total parser heap, aggregate output or final-message artifacts. Decoding keeps
the previous UTF-8 behavior; strict JSON syntax/envelope validation remains shared.

Codex final-message artifact reads count every raw byte against a separate fixed
1 MiB limit before UTF-8 decoding or structured-answer parsing. Read at most the
limit plus the first excess byte, enforce the count during reading and never use
only a pre-read file-size check. Exact-limit plain/structured files are accepted;
excess throws output-limit/artifact-too-large with artifact=last-message, limit
and first-excess counts. Do not assign a truncated answer or expose structured
data from it. Preserve terminal/session/partial evidence and owned-path cleanup.
Existing earlier stop/failure precedence remains unchanged.

Only regular non-symlink files qualify; NOFOLLOW_LINKS guards the open as well as
the preliminary type inspection. Missing files, directories or preexisting links
return no answer to the existing protocol-completion check. Opening/reading I/O
errors carry transport kind and artifact identity. Cleanup never follows owned
links into outside targets. Byte counting catches growth during reading but does
not establish an atomic content snapshot, complete filesystem race exclusion or
bounded total parsed heap. Decoding/validation semantics remain separate.

### Internal Codex app-server envelope/router foundation

Share strict JSON decoding with CLI events and structured final answers, but keep
app-server envelope grammar separate from exec type events. Classify string method
plus optional signed-i64/string ID as notification/request; ID plus exactly one
result/error as response/error. Preserve null result and optional params/error-data
presence, native extra fields and unknown methods. Error code is signed i64 and
message is a string. Reject null/decimal/out-of-range IDs, batches, malformed JSON,
ambiguous reserved envelope fields and incomplete responses. No jsonrpc version
field is required or negotiated; unknown extra metadata is preserved.

Internal per-connection router state holds at most 64 pending promises and numeric
IDs allocated monotonically without reuse. Registration precedes future writing.
Server request IDs retain their type and belong to their own inbound namespace;
they do not resolve outbound waiters even when numbers coincide. Matching replies
resolve once as ok or rpc-error with original method/native response. Unknown,
string-mismatched, late or duplicate replies are returned as unmatched and counted.
Abandonment retires a waiter without retry or proof of remote cancellation. First
closure preserves its cause, clears pending state and resolves every waiter as
closed; malformed incoming frames trigger that closure before rethrowing. Snapshot
contains counters/close facts, without pending promises or unbounded event history.
Admission, response, abandonment and closure share a lock; promises execute no
caller callback under it. Incoming server requests are never auto-approved.

These remain internal foundations with no public native turn/control API. An owned
stdio connection now accepts only explicit binary/argv/cwd (no daemon discovery),
uses shared process termination plus separate reader/writer/stderr/supervisor
threads, and bounds incoming/outgoing queues to 64 entries. Writers serialize
complete JSON lines and flush; frames are capped at 1 MiB, with oversized outgoing
serialization rejected before queue admission. Incoming message overflow closes
the connection with an explicit capacity cause. Matched responses resolve promises;
notifications/server requests/unmatched replies enter the bounded caller queue.

Request registration precedes queueing. Separate written and reply promises
preserve local flush versus remote RPC response. First closure rejects new writes,
clears queued writes and resolves both pending reply/write waiters. Unattempted
versus attempted writes are distinguished; attempted means admitted to try I/O,
not proven peer receipt. An attempted write racing closure may
have unknown remote effects. Timed promise deref is wait-only. Child cleanup runs
separately to done; shared normal/forced host stop is not native interruption or
verified protocol EOF shutdown. Snapshot hides promises and raw RPC-error payloads,
limits stderr preview to 512 characters and exposes queue counts/compact close facts.
Terminal state freezes; caller consumption can still change message queue counts.

Initialization minimally validates clientInfo name/version and a positive bounded
local wait, receives an ok reply with the installed schema's required string fields,
then waits for local initialized-notification flush. Only then mark ready. RPC
initialization errors retain native error code/data rather than becoming malformed
reply errors. Timeout/error closes without retry, not proof of zero remote effects.
Initialization results are returned without adding large raw payloads to snapshots.
Further capability/typed-field validation belongs to later contract work.

Actual Python process fixtures establish handshake order, serialization, interleaved
messages, EOF/malformed/broken-stdin cleanup, inbound overflow, local close and
initialization failure. Additional outbound fixtures cover a paused reader and
blocked writer, queue saturation, closure during admitted I/O or gated encoding,
exact/oversized frames and wait-only timeouts. These are fixture observations;
full native process/turn behavior remains unverified.
Snapshot includes queue capacities and current pending/attempted-write counts.
One leased/admitted writer task can coexist with 64 queued frames, so pending-write
count can reach 65. Encoding caller data must occur outside the close/admission lock;
recheck closure when offering a complete frame. Oversize/serialization/write-queue
rejection retires the associated RPC waiter without sending, retrying or closing
the healthy connection. Consumed request IDs are never reused. Wire-byte limits
apply after JSON serialization and do not bound serialization heap. A timed reply
wait must leave the same pending request intact and may resolve after a later reply.

No actual provider app-server, thread/turn, steer or queue was exercised.

### Internal owned thread creation

Map all 15 stable generated thread/start properties from explicit Clojure keys;
[CODEX-APP-SERVER.md](CODEX-APP-SERVER.md) records types/native names. Pure validation
rejects unknown/nil/type-invalid options before registration. Require a ready owned
connection; register and send through the same no-retry write/reply path. Each
operation adds one result promise resolved from the matching immutable RPC reply.

Bind only a canonical hyphenated observed UUID from result.thread.id, preserving
spelling. Created result returns provider/id/local connection-id and complete native
RPC response. Connection identity is generated per owned connection, distinct from
provider thread ID, to support future cross-connection checks. Validate identity
without fabricating fallback IDs or claiming full response-schema/persistence/
permission/model execution proof. Thread/started notifications have no request ID,
remain in the caller message queue and cannot replace the response identity.

RPC errors and invalid response identity resolve failed with native evidence;
otherwise healthy connection remains usable. EOF/connection failure resolves closed
without a thread reference. Native config resolution is not guessed or overridden
by extra pairwise rules. These internal references are not a public session API,
exclusive native-thread ownership.

### Internal managed text turn

Require a ready connection, its provider/UUID/local-connection-bound thread reference,
and a nonblank literal text prompt. One consumer owns incoming messages during the
turn; reject overlap and existing raw pollers before sending. Separate local write,
raw RPC acknowledgment, observed start and terminal result promises. Do not fabricate
turn identity; gate early events through a bounded 64-frame buffer until reply identity
is observed. Only same-thread/same-turn notifications project terminal evidence.

Keep unrelated messages/server requests in a bounded side queue without approval
fallback. Explicitly fail/close on excess or malformed evidence. Preserve streamed
final-answer items when terminal items are empty; narration/deltas cannot substitute
for a completed answer. Terminal provider failure, interruption and connection loss
are separate outcomes. Native errors/items and partial text remain inspectable;
accounting is nil at this stage. Release consumer ownership before result publication.
Use the shared implementation on both runtimes. Text input is the only mapped turn
input; settings and queue contracts remain separate work.

### Internal experimental queue-add

Latch only an explicit boolean experimentalApi opt-in after successful initialize;
reject malformed values before handshake admission. Queue-add requires this opt-in,
ready owned endpoint and matching connection-tagged Codex UUID thread reference,
with a final admission check after encoding. Emit caller message ID and one typed
literal text input. Preserve written/raw-reply/result separation. Selected receipt
validation requires submission ID, matching client message ID and input array;
retain native metadata. Do not infer idempotency, turn start, model consumption,
durability, cross-process routing or input equality. Queue-change notifications
remain bounded caller/turn-side evidence. Native errors/invalid replies leave the
healthy connection reusable; EOF resolves closed. Waits never retry and unadmitted
writes retire waiters. Other queue operations and structured inputs remain separate.

### Internal experimental queue listing

Use the same opt-in/endpoint guard for one queue-list page. Map only nullable
opaque cursor and nullable uint32 limit; preserve absence/null, empty cursor and
zero without trimming/default substitution. Validate data array and selected
submission id/clientUserMessageId/input shapes; preserve ordered raw metadata,
input variants and duplicate IDs. Validate optional nextCursor while retaining
absence separately from null. RPC correlation retains the requested thread;
queue-change hints supply no fallback identity/data. Do not infer a live queue
mirror, automatic pagination/refresh, model delivery or turn start. Preserve
write/reply/result separation and healthy connection after malformed/RPC-error
replies. Verify active-turn visibility and admission/closure on both runtimes.

### Internal experimental queue deletion

Remove one explicit opaque queuedSubmissionId with threadId on the ready opted-in
endpoint/thread reference, checking admission after encoding. Preserve exact ID
without caller-message/RPC-ID aliases. Require boolean deleted in the RPC object;
retain true/false as acknowledged evidence with target IDs/native metadata, never
invent false for malformed replies or a cause for false. Do not equate removal
with active cancellation, nonconsumption, delivery or tool termination. Native
errors/invalid replies leave healthy connections reusable; EOF preserves captured
target with unknown effects. Timed waits never retry. Encoding/queue rejection
retires waiters without sending; no refresh/replacement/interrupt/kill fallback.
Keep change hints as messages and verify add/list/delete visibility with fixtures.

### Internal managed queued-turn start

Add explicit start-queued! with optional nullable opaque submission selection,
preserving omission/null/exact ID. Use opted-in endpoint/thread guard before
launch and at final admission. Share managed text launch's consumer, pre-ack/side
buffers, approval tracker, active controls and scoped terminal projection. Final
admission checks the consumer lease for both methods. Retain start-method/params
as intent in handles/results, excluding raw params from compact snapshots.
Bind selected nonblank reply turn ID separately from terminal evidence, without
full Turn validation, reply-status terminal fallback, submission-consumption claim,
automatic retry, exec or steer fallback. Start RPC errors/malformed identity retain
the conservative connection-close policy. Verify early terminal, queued/text reuse,
exclusivity, controls/approvals, EOF and encoding/backpressure using both runtimes.

### Internal experimental queued-text replacement

Replace one explicitly selected opaque submission input with literal text on the
ready opted-in endpoint/thread reference, with final admission checks. Selected
reply validation requires matching submission ID, string client message ID and
input array; retain native metadata/raw variants without full UserInput validation
or equality claims. Updated receipt remains separate from active steering/start,
consumption/delivery and current queue state. Native errors/invalid replies leave
healthy connections usable; retain unknown mutation effects on malformed reply/EOF.
No automatic retry, rollback, ID replacement or add/start/steer fallback. Verify
size/encoding/backpressure rejection without writes or waiter leaks and later ordered
listing during a running turn on both runtimes.

### Internal experimental queue reordering

Map an explicit ordered vector of nonblank opaque IDs with threadId using the same
opt-in/endpoint/admission guards. Preserve empty/duplicates as permitted by schema
shape, without local uniqueness/completeness inference, filling or deduplication.
Object RPC reply yields acknowledgment with captured requested vector/native metadata,
not observed order. Read later order explicitly. Keep change hints separate from
reply, active steering/start and delivery evidence. Native errors/malformed replies
leave a healthy connection; remote mutation effects can remain unknown on invalid
reply/EOF. No auto-list, queue mirror, retry, rollback or fallback. Verify later
ordering/content preservation and closure/backpressure on both runtimes; fixture
complete-permutation policy is not a claimed native requirement.

### Internal command approval replies

Own only commandExecution/requestApproval server requests for the observed active
thread/turn. Preserve raw params and exact string/signed-64-bit RPC ID; selected
itemId/startedAtMs/kind validation follows the installed schema. Support the four
simple native string decisions, without amendments or automatic policy. Keep host
responses separate from client RPC waiter routing. Bound observed IDs to 64,
retain exact duplicates without reopening, and fail changed same-ID payloads.
Reserve during encoding, verify ownership under the admission lock, and mark
admitted after a successful queue offer. Restore only unadmitted still-active
requests; terminal/close expiry cannot be undone. Reject stale/cross-connection
responses. Expose compact counts and separate written/result local flush evidence,
never native acceptance, session-cache revocation, tool execution or interruption.

### Internal active-turn controls

Expose steer/interrupt only for an active observed managed turn on its same owned
connection and message consumer. Derive target IDs; steer carries expectedTurnId
and literal text input, while interrupt carries turnId. Reject starting/settled/
cross-connection targets. Encode outside the close lock, then recheck active identity
at queue admission under that lock, serialized with observed terminal settlement.
Retire rejected waiters without sending, reusing IDs or blocking host close.

Return separate written/raw-reply/projected-result promises. Validate steer reply
identity and interrupt object response. Preserve native metadata/RPC error details.
Acknowledgment is not model consumption or terminal interruption; only the turn's
scoped terminal event settles its result. Controls admitted before local settlement
can reach the peer later; native expected-ID preconditions govern that race. Late
replies retain captured identity even after a new turn begins. Rejection/malformed
control ack must not restart/fail the turn or imply host-kill/queue fallback. EOF
resolves control and turn waiters. Fixtures verify both runtimes; live behavior is
unverified. Do not claim queue delivery, optional client message IDs or structured
steer inputs in this stage.

### Internal Claude duplex foundation

Keep the public one-shot runner unchanged. Pin print/verbose/input-format and
output-format stream-json, with optional explicit stdio permission prompting.
Require an explicit binary/cwd; reject arbitrary launch argv/unknown options.
Reuse shared bounded owned stdio, retaining provider-specific framing/routing.
Local ready is process/write ownership, not a native initialization handshake.

Strictly decode one JSON object with a nonblank type. Validate recognized control
IDs/subtypes and can_use_tool names, retain full unknown metadata and absence/null
distinctions. Expose every event/control frame through a bounded caller queue,
including orphan responses. No automatic approval/denial or user callback on the
reader loop. Raw write accepts explicit Claude-connection JSON objects and returns
local flush only; active managed ownership rejects raw writes, without reply
correlation or a typed permission API.

Shared machinery must preserve Codex lifecycle behavior while verifying Claude
open stdin, exact argv/literal input, concurrent writes, overflow, malformed/oversized
frames, EOF/broken stdin, saturation and first-cause cleanup on both runtimes.
The managed layer below adds root scoping/session identity and result projection.
Settings remain later contracts; permission responses and interrupt correlation
are implemented in separate layers below.
References do not establish native permission delivery or mid-turn append.

### Internal Claude duplex launch settings and mid-turn boundary

Map top-level model/system-prompt/append-system-prompt spawn settings following
both pinned duplex wrappers. Reuse print prompt validation/emission; require model
nonblank/no NUL/not leading dash, explicit text prompts including empty/blank,
without NUL. Reject wrong types/nil/unknown keys before launch and report top-level
paths. Preserve mandatory stream-json flags and optional stdio permission flag.
Local argv/sequential reuse is not provider model/prompt adoption evidence.

Audited Rust/Elixir send handlers reject active overlapping prompts and provide
no native expected-turn selector or typed queue/steer/additional runtime setting
control. Retain managed overlap/raw-write and control handover guards. Document
this as a reference/current-path limitation, not general Claude impossibility;
no guessed control envelope or queued-delivery fallback. Verify no writes on busy
and unchanged terminal projection on both runtimes.

### Internal Claude duplex tool/permission launch group

Add top-level tools, allowed-tools, disallowed-tools and permission-mode using
print validation/emission with top-level paths. Preserve absent defaults, explicit
empty tools as empty scalar, and empty filter vectors as omitted flags. Installed
help's six permission modes override legacy reference aliases. Keep model/mandatory
transport and optional stdio exposure order stable. Separate availability, filters,
policy and stdio exposure; do not invent conflicts or an automatic policy response.
Raw permission tool/bypass/transport overrides remain outside the typed subset.
Verify argv and root permission/control behavior with fixtures, without enforcement,
tool-effect, adoption or mid-turn mutation claims.

### Internal Claude duplex budget launch group

Add top-level max-turns/max-budget-usd/legacy max-thinking-tokens through print
numeric validators/emission. Positive/nonnegative counters are bounded by JS safe
integer maximum; preserve zero thinking and absent defaults. Require finite positive
JSON spend amount with positive finite double representation, without ratio/string
coercion, overflow or underflow-to-zero. Reject invalid-before-launch with top-level
paths. Rust guides turn/spend; Elixir/installed parser guides legacy thinking, without
inventing a Rust typed setter or copying its narrower u32 bound.

Keep requested budgets separate from host timeout, local prompt count and observed
usage/cost. No host budget tracker, guaranteed spend ceiling, automatic stop/retry or
runtime mutation. Preserve provider cap-error subtype/errors; do not relabel as host
timeout/cancellation or fabricate accounting. Verify exact argv and sequential
fixture projection on JVM/Babashka; native scope/enforcement remains unverified.

### Internal Claude duplex effort/fallback launch group

Add top-level effort/fallback-model through print validation/emission and top-level
paths. Accept the five native effort strings; preserve opaque nonblank/NUL-free
fallback scalar, including native comma-separated sequence and attached leading-dash
data. Preserve omission and fixed transport; do not accept arrays/aliases or infer
capability, chosen model/effort or overload recovery from request intent. Native
fallback/primary retry remains native-owned, without local process/prompt retry or
runtime mutation. No invented conflict with legacy budgets. Verify exact argv,
sequential managed inputs and provider failure without local fallback on both runtimes.

### Internal Claude duplex directory/MCP launch group

Add top-level add-dir/mcp-config/strict-mcp-config through shared print validation/
emission and top-level error paths before launch. Directory takes a nonblank NUL-free
string or vector; MCP takes such a string or vector of config strings/JSON objects.
Preserve repeats/order/literal strings; serialize objects, without validating MCP
schema or reading/resolving files. Empty vectors omit; [{}] is explicit JSON; strict
true emits, false/absence omits, even without explicit configs. Attached leading-dash
values cannot override transport. No local server startup, config/access guarantee
or effective metadata inference. Verify actual argv, invalid-before-launch and
sequential managed forwarding on both runtimes. Native effects remain unverified.

### Internal Claude duplex settings/source launch group

Add top-level settings/setting-sources through print validation/emission with launch
error paths before process creation. Settings accepts opaque nonblank/NUL-free file/
JSON strings or JSON-compatible string-keyed objects. Serialize objects without native
schema validation, file reads or path resolution. Sources accepts a vector or comma-
separated string of exact user/project/local values, preserving order/duplicates with
no trimming/coercion. []/empty string emits explicit empty scalar; omission leaves
native defaults. Wrong types are invalid input; unknown source strings unsupported
configuration. Keep transport/optional stdio fixed; infer no config seal, effective
settings or extra hermetic/strict flags. Verify actual child argv and sequential
managed forwarding on JVM/Babashka; native loading/precedence remains unverified.

### Internal Claude duplex hermetic/exclusion launch group

Add hermetic and exclude-dynamic-system-prompt-sections through print validation,
preset expansion and top-level errors. true/full expands to empty sources; project
to user; both enable strict MCP and exclusion. false/absence adds no preset. Matching
explicit fields coalesce; contradictions fail before launch with root [] path, keys
and conflicting-option reason. Exclusion conflicts with explicit replacement system
prompt, including empty, while appended prompts remain allowed. Preserve this existing
Clajent contract rather than either wrapper's override precedence. Emit no hermetic/
bare flag or auth selection; leave native prompt transformation/source isolation
unverified. Verify exact actual argv and literal sequential user envelopes, without
inferred observed seals, on JVM/Babashka. Public one-shot contracts stay unchanged.

### Internal Claude duplex agent/definition launch group

Add agent/agents/agents-json through shared print validation/emission. Agent and
alias values are opaque nonblank/NUL-free strings; agents also accepts JSON-compatible
string-keyed objects. Encode objects, preserve literals/attached leading-dash values,
without local file/name resolution or native schema validation. Reject both aliases
together before launch with root [] conflict path/reason/keys. No host delegation,
persona inference or selected-name existence check; native source/definition resolution
remains provider-owned. Verify exact actual argv and sequential managed inputs with
source/hermetic settings on JVM/Babashka. Native agent loading/adoption stays unverified.

### Internal Claude duplex system-prompt file launch group

Add system-prompt-file/append-system-prompt-file through shared print string validation/
emission with top-level errors. Preserve nonblank/NUL-free literal paths and attached
leading-dash values without local reads, path/existence checks or user-envelope content
injection. Inline/file combinations remain allowed. Replacement files conflict with
exclusion/hermetic presets via root [] reason/keys before launch; appended files remain
compatible. Elixir shared spawn and existing installed-parser audit guide flags; no
typed Rust file-builder parity is claimed. Verify exact actual argv and sequential
managed inputs on JVM/Babashka; native loading/composition remains unverified.

### Internal Claude duplex appended-subagent prompt launch group

Add append-subagent-system-prompt and append-subagent-system-prompt-file through
shared print validation/emission. Inline text allows explicit empty/blank without
NUL; file is a nonblank/NUL-free literal path. Both together conflict before launch
with root [] keys/reason. Preserve literals/attached leading dashes and compatible
root prompt/agent/preset combinations. Installed-parser audit guides hidden print-
only flags; neither pinned wrapper has typed setters. No local file read, root input
injection, environment API or host worker creation. Verify actual argv and sequential
root inputs/metadata on JVM/Babashka; native child execution/adoption stays unverified.

### Internal Claude duplex snapshot/persistence launch group

Add system-prompt-snapshot/no-session-persistence through shared print validation/
emission. Snapshot uses exact on/off strings without a local default; persistence
is boolean, true flag and false/absence omission. Preserve single-field top-level
error kinds/paths before launch; no guessed conflict between requested recording and
no disk history. Both wrappers guide persistence; installed help/audit guides snapshot
without typed-wrapper parity. No local cache, file deletion, session re-identification
or durable/resumable metadata inference. Verify actual argv and observed-session
sequential reuse on JVM/Babashka; native recording/persistence stays unverified.

### Internal Claude duplex resource/plugin/beta launch group

Add files/plugin-dirs/plugin-urls/betas through shared print validation/emission.
Files/plugins use nonblank/NUL-free string vectors; betas also accepts a scalar.
Empty vectors omit; preserve repeated order/duplicates/literals/attached leading
values with top-level errors before launch. No resource/URL/path/header validation,
file reads/downloads/plugin discovery/loading or inferred effective inventory.
Both wrappers guide flags, with Elixir's beta list variadic representation differing
from retained Clajent repeated flags; no native effect equivalence claimed. Verify
exact actual argv and sequential literal inputs on JVM/Babashka; native startup/
resource/plugin/header effects remain unverified and authentication native-owned.

### Internal Claude duplex debug launch group

Add debug/debug-filter/debug-file through shared print validation/emission. Boolean
true emits bare flag unless filter provides its value; false/absence omits bare;
filter/file standalone express enabling intent. Explicit false plus filter/file
conflicts before launch with root [] keys/reason. Nonblank/NUL-free string values
remain literal/attached, without local file/grammar/path checks or log creation.
Wrappers guide filter/file; installed help/print contract guides boolean convenience.
Owned snapshot512 and closure16384-character stderr bounds remain unchanged. Verify
actual argv, invalid-before-launch, sequential root inputs and independent synthetic
stderr burst/stopped child on JVM/Babashka; native logging effects stay unverified.

### Internal Claude duplex event launch group

Add include-partial-messages/include-hook-events/forward-subagent-text through shared
print boolean validation. True flags, false/absence omit; preserve the existing base
and default, without transport duplication. Audit partial default differences: Elixir
pins true, Rust comments transport ownership without automatic flag in audited paths.
Hooks have typed wrapper mappings; forwarding uses installed-help/print evidence.
Do not infer delivery/suppression from flags. Preserve hook/opaque side frames and
parent-tagged child user/assistant/delta/result independently of intent; they must
not change root partial text or settle root completion. Verify actual argv and gated
root-only terminal/sequential handling under false and true options on JVM/Babashka.
Native event delivery/child execution remains unverified; bounded machinery unchanged.

### Internal managed Claude text turn

Claim the owned consumer for one nonblank literal prompt. Write the reference root
user envelope, rejecting overlap/raw reads/writes. Final raw-write admission rechecks
ownership after encoding. Retain pre-admission frames as context/orphans, not completion.
Require root system/init observed nonblank session identity and explicit matching
terminal session; preserve spelling without fabricated ID/unsupported UUID grammar.
Parent-tagged child records and foreign-session results cannot bind/complete the root.

Written/session/result promises distinguish local flush, observed context and terminal
outcome. Context is not native turn-start acknowledgment. Bind across sequential sends;
release ownership before result publication. Final text comes only from terminal result,
with narration/deltas retained separately. Provider failure/missing final text is settled;
malformed identity/basic shape or side overflow closes. EOF/local close drains queued
partial evidence without native-interrupt claims. Terminal raw evidence stays intact;
accounting is nil. turn-index is a consumed local sequence, never native ID/resume token.

Remember at most 64 optional native terminal UUIDs and sideline known replays. No
expected-turn ID exists in the reference envelopes: previously unseen late same-session
results, untagged replay or history expiry remain ambiguous. Document that limit; raw
conversations are not safely adopted. Broader settings and live validation remain
later work.

### Internal correlated Claude interrupt

Use the reference control_request/request_id/request.subtype interrupt envelope on
an active observed managed turn and its exact connection. Capture local turn-index/
session; no native expected-turn field is invented. Register the client nonce before
queueing. Recheck active consumer/phase at admission after encoding; reject starting,
settled, cross-connection or stale handles without sending/retry. Retire rejected
waiters and preserve responsive close during encoding.

Route matching root control responses at the connection reader independently of turn
consumption. Success is acknowledgment; error preserves native JSON error. Orphan/
duplicate/child responses remain messages, not fallback correlation. Unknown matching
subtype fails and makes handover uncertain. Malformed envelopes close under existing
stream policy. Written/reply/result promises stay separate from terminal outcome.

Block managed/raw new user-message handover while any interrupt is pending, including
after its old turn completes. Valid late success/error clears the barrier; unknown
subtype requires explicit close/fresh ownership. Native errors do not kill/restart the
turn or automatically retry. EOF/local close resolves waiters. Snapshot includes only
compact control facts. Acknowledgment does not prove tool termination/cancellation
cause; native error terminals remain failed, not inferred interrupted. Live behavior
remains separate work; deferred permission responses are described below.

### Internal deferred Claude permissions

Own only running root can_use_tool requests on the active managed consumer, matching
session when provided. Retain raw request/input presence, with no automatic policy.
Reject unknown/pre-admission/child/foreign/duplicate/stale IDs and cross-connection
responses. Allow sends original JSON object input as updatedInput unless explicitly
replaced; absent/null input needs explicit object replacement. Deny sends caller
string message. Reject unknown keys, invalid enums/JSON, explicit nil and mixed fields.

Bound distinct observed IDs per turn to 64, including admitted responses. Identical
native duplicates do not overwrite/re-enable an ID; changed request content under
one ID is fatal protocol ambiguity. Reserve during encoding outside the close lock,
recheck ownership at write admission, and mark admitted once. Restore pending only
after unadmitted failure on a still-active request; never resurrect expired IDs or
retry admitted writes. Expire at root terminal and closure. Snapshot exposes compact
counts. Write/result means local flush, not permission acceptance/tool execution.
Unseen late permission-to-turn correlation remains a reference-protocol limitation;
live behavior and broader native settings are not claimed.

## 5. Work definitions and contracts

```clojure
{:id :review/diff
 :input-check input-check-fn
 :prompt prompt-fn
 :output {:json-schema schema-map :check output-check-fn}
 :accept acceptance-check-fn}
```

Only `:prompt` is required; all check/schema fields are optional. Checkers return nil for pass, non-nil plain problem data for rejection; exceptions mean checker failure. `input-check` receives input. `output/check` receives decoded `:data` when schema requested, otherwise final `:text`. `accept` receives `{:input input :result execution-result :value checked-output-value}`. Never eval request/result strings or forms. Input and rendering functions should be pure. Acceptance can intentionally perform caller-controlled verification I/O: ordinary host code, not a sandboxed contract language. Spec/Malli checkers can be composed with `partial`; the library interprets no schema forms.

`(work/prepare spec input execution-options)` returns an ordinary EDN-compatible common request. It validates input, renders prompt, copies `output/json-schema`, and uses explicit provider/cwd/model/native settings. It performs no library-managed execution or I/O. Input rejection throws with `:stage :input` and problem data; checker/render exceptions become preparation errors. Reject caller-supplied conflicting `:prompt`/`:output-schema`. Add work id to metadata without a registry. Work definitions can contain functions and need not serialize.

`(work/check spec input result)` returns a separate contract report:

```clojure
{:work-id :review/diff :status :accepted
 :checks [{:kind :output :status :passed :problems nil}
          {:kind :acceptance :status :passed :problems nil}]}
```

- Non-completed execution: `:not-evaluated`; no local checkers run.
- Missing expected structured output: explicit rejection, including hand-built results.
- Output check runs first; rejection prevents acceptance.
- Acceptance runs only after required output checks pass.
- All configured checks pass: `:accepted`.
- No configured local checks: `:not-evaluated`, `:reason :no-checks`.
- Non-nil problem data: `:rejected`, retaining problems.
- Thrown checker or malformed checker return: `:error` with stage/error details.

Reports never relabel provider results or claim generic schema validation or real-world correctness. Keep result/report separate for usable continuation and evidence. Capture spec/input before starting, so redefining a work var cannot change that invocation's contract. No `work/run!`, `work/start!`, jobs, teams, queues or dependency graphs.

## 6. Demonstration

Provide a runnable REPL example reusing one bounded review definition for the same fixed `{:revision string :diff string :focus string}` input with both providers. JSON output is `{"revision": string, "findings": array-of-strings}`, both required, no additional properties. Check input types, render exact input, independently check returned shape, then verify returned revision matches requested revision. This verifies shape/correspondence, not review quality. Include a tiny `clojure.spec.alpha` checker composition example without adding Malli.

Capture definition/input in ordinary bindings. Prepare and inspect requests/plans first. Eagerly start both runs, inspect snapshots, collect with timed deref, and compute separate reports. Retain named runs with ordinary maps/functions, not a library registry. Demonstrate one explicit continuation with returned same-provider session and original execution settings plus a new literal prompt, without accidentally inheriting the original work schema/contract.

## 7. Verification and staged delivery

Stage A: pure validation/planning, preparation/checks, fixture normalization.
Stage B: actual CLI adapters plus handles and minimal cleanup.
Stage C: runnable REPL demo and bounded live evidence when local authentication permits.

Behavior tests cover four provider/fresh/resume launch cases; exact session/cwd/stdin (Unicode, multiline, leading flags); rejection before launch; shared callback/no-callback results; terminal answer versus narration; native/nonzero/protocol/missing final failures; unknown events; nullable accounting; structured object/null/absence/malformed distinctions; concurrent isolation; eager start and wait-only deref; one-shot cancellation; work preparation rejection/check rejection/acceptance rejection/checker exception/execution skip; and EDN round trips. Invented fixtures must be labeled synthetic, not presented as current captures.

Live calls are limited initially to one tiny fresh turn per provider and one same-provider continuation in a disposable directory with native no-edit controls. Never change login, user/MCP config or real projects. If blocked, complete fixture work and disclose the limit; do not substitute raw model APIs or claim unobserved success. Deliver commands, concrete test counts, live evidence/limits and the smallest next experiment.

## Reference material

Read selectively; these are references, not edit targets:

- `/Users/joshrotenberg/Code/github.com/joshrotenberg/claude-wrapper` (runner expansion audited at `c65e12ac14df95a0aa1b381ab8b19ecb9ef541b8`; initial audit `0323fca9`).
- `/Users/joshrotenberg/Code/github.com/joshrotenberg/codex-wrapper`, `crates/codex-wrapper/src` (main `bedfaf12`).
- `/Users/joshrotenberg/Code/github.com/genagent/claude_wrapper_ex` (runner expansion audited at `150c1502d7533b9f314968f7d71ab22199d7a363`; initial audit `e8bbe6c`).
- `/Users/joshrotenberg/Code/github.com/genagent/codex_wrapper_ex` (main `c137253`).
- `/private/tmp/due-cli-ergonomics/source`.
- <https://github.com/bhauman/clojure-mcp>
- <https://clojure.org/guides/spec>
- <https://github.com/metosin/malli#json-schema> (optional later adapter).

Lessons: streaming and blocking must expose the same continuation; session refs are not live connections; unknown cost is nil; final Codex answer excludes narration; resume cannot drop options; exit success, JSON decode, and agent claims do not establish task correctness.

## Implemented POC decisions

The initial implementation is complete; see README.md and VALIDATION.md for runnable commands and observed evidence. Optional request keys are omitted rather than nil. Native enums use strings. Schema object keys must be strings. `work/prepare` uses pure data validation; `core/plan` additionally checks cwd existence without creating files. Codex resume supports output-schema in the installed version and preserves it. Native Claude continuation uses `:resume`; native results retain an observed `:session-id` even before a terminal result. Native Codex exposes `:thread-id` and raw `:error-event` separately from lifecycle errors.

Partial progress is bounded (8 KiB text, 16 KiB stderr, 16 callback diagnostics); stdout frames have a 1 MiB raw byte cap; Codex final-message artifacts also have a 1 MiB raw read cap. JSON decimal values decode as BigDecimal to preserve precision. Work checker problem data has a 10,000-value traversal budget. Callback delivery uses a bounded asynchronous queue with explicit loss counters; an indefinitely blocked callback can outlive terminal handle resolution on its daemon observer thread. Cancellation targets the process and visible descendants best-effort, with no durable/process-group supervision. These are explicit POC limits, not claims of stronger lifecycle guarantees.


## Babashka workbench target

An agent can create small useful tools during real work, test them, and retain them as documented `bb.edn` tasks for later Claude or Codex sessions to discover and reuse. This is ordinary source code plus Babashka's existing task runner, not a Clajent registry, scheduler, workflow language, or automatic self-modification subsystem.

The toolbox demonstration gathers a pinned revision, diff and relevant facts into deterministic EDN. It prepares the same input for both providers, checks reports with local functions, and collects findings. Inputs/results are explicit artifacts when crossing one-shot task processes. A persistent Babashka REPL or nREPL can retain values and active handles across manager calls; one-shot `bb` tasks cannot. No MCP server or nREPL configuration is added. Future clojure-mcp integration can be considered independently. The eventual experiment is one agent creating a useful task and a different agent discovering and reusing it.

Compatibility checks cover dependency availability, Java interop, JSON semantics, process APIs, concurrency, `IDeref`/`IBlockingDeref`/`IPending` behavior, planning, preparation/checking, fixture execution, snapshots, timed waits and cancellation. Namespace loading alone is insufficient evidence. Keep the original three-live-call budget; this portability work uses fixtures only. Findings and exact tested versions belong in `docs/PORTABILITY.md`.

Implemented findings: the original custom handle's `IBlockingDeref` implementation was not supported by Babashka. A shared native promise with private per-handle metadata preserves deref, timed wait and `realized?`, without a registry or runtime branches. JSON, planning, contracts and process fixtures pass unchanged on both runtimes. The JVM JSON dependency is pinned to 2.5.2, matching tested Babashka's bundled version. The full suite passes 94 tests / 1,396 assertions on each runtime. Direct-child cancellation is verified; local sandbox restrictions prevented verifying descendant enumeration. `bb.edn` exposes context/plans/fixture/collect tasks; explicit artifacts support separate invocations, while persistent REPL values retain active handles. No additional real provider calls were made.
