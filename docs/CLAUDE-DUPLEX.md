# Claude duplex connection foundation

This internal, fixture-validated connection/turn lifecycle is separate from the public one-shot
Claude print runner. A JVM managed live smoke now completed two sequential
root turns with an explicit fresh UUID and stopped-child cleanup. Permission/interrupt
actions remain unverified live; see LIVE-TESTS.md. Rust `claude-wrapper` at
`c65e12ac14df95a0aa1b381ab8b19ecb9ef541b8` (`src/duplex.rs`) and Elixir
`claude_wrapper_ex` at `150c1502d7533b9f314968f7d71ab22199d7a363`
(`lib/claude_wrapper/duplex_session.ex`) provide launch/envelope references.

## Owned process and launch

`internal.claude-duplex/open!` requires an explicit binary and absolute existing
cwd. Its pinned argv is `--print --verbose --output-format stream-json
--input-format stream-json`; boolean `:permission-prompts? true` adds
`--permission-prompt-tool stdio`. False/absence omits that flag. Unknown options,
explicit nil/non-boolean permission selection, and arbitrary argv are rejected.
Typed `:model`, `:system-prompt` and `:append-system-prompt` launch settings are
now mapped as described below. Tools and permission settings are mapped below; session selectors and broader
spawn options remain later work. The Rust reference omits
partial-message flags by default; the Elixir reference includes them. This stage
keeps the shared mandatory transport flags.

The references start the process without an initialization handshake before user
input. Connection phase ready means local process ownership and write admission,
not native readiness, authentication, session binding or provider capability.
Stdin stays open across explicit writes. There is no automatic login/config change,
prompt, retry or permission response. The Rust reference notes that print-mode
permission delivery is not established by merely adding the stdio flag; this
foundation does not claim otherwise.

```clojure
(require '[clajent.internal.claude-duplex :as duplex])
(def conn (duplex/open! {:binary "/explicit/fixture"
                         :cwd "/absolute/fixture-dir"
                         :permission-prompts? true}))
(duplex/next-message! conn 1000) ; raw event/control frame, not turn completion
(duplex/close! conn)            ; host cleanup, not native interrupt
```

## Shared bounded stdio

Claude and Codex reuse `internal.owned-stdio`: serialized writes, 64 queued writes
plus at most one writer task, 64 authoritative incoming messages, separate stdout/
stderr draining, a 1 MiB raw frame/outbound payload cap, first-cause closure and
shared normal/forced direct-child cleanup. Codex retains its own router, handshake,
request IDs and managed-turn controls. Existing Codex behavior passes regression
checks on both runtimes; sharing IO does not unify provider semantics.

`write!` accepts a Claude connection and explicit JSON object with string keys;
it returns a local-write promise only. Encoding occurs outside the closure lock.
Outgoing validation/oversize/queue rejection sends no frame and leaves the healthy
connection usable. Close resolves queued writes as unattempted, while admitted
writes may have unknown remote effects. Timed deref is wait-only. The raw helper
rejects writes while a managed turn owns the consumer, rechecking at queue admission
after encoding. It does not correlate replies or provide typed permission policy;
it is internal, not a public API/security boundary. Do not mix raw user-message
conversations with managed turns or infer completion from repeated raw writes.

Queue/frame excess, invalid framing and stream loss close explicitly and reap the
owned direct child. Native close/interrupt and complete process-group containment
are not established. Snapshot exposes compact queue/process/error/stderr facts;
done retains terminal cleanup evidence. State freezes at closure, except incoming
queue counts may change when callers drain retained messages.

## Incoming envelopes and limits

Strict JSON decoding requires one object with a nonblank string type. Known control
request shapes require a nonblank request_id and request.subtype; can_use_tool
also requires a nonblank tool_name. Control responses require an object response
with request_id/subtype; subtype error requires the error field, retaining its
actual JSON value. Unknown event and control subtypes remain raw messages.
Preserve full native metadata, original IDs and absent-versus-null input fields.
Malformed recognized envelopes are fatal, rather than silently skipped.

All messages, including orphan control responses and permission requests, stay in
the bounded caller queue. There is no automatic approval, denial, callback or
reply-table fallback. This is selected envelope validation, not full SDK schemas,
accounting or full SDK schema validation. The turn layer below adds root/child
scoping, observed session identity and result projection. Deferred permission
responses and correlated native interrupt are described below. Claude mid-turn
append/steer semantics are not assumed from Codex.


## One managed text turn

`internal.claude-turn/start!` takes a freshly owned Claude connection and one
nonblank literal prompt. It claims the consumer and writes the reference user
envelope: message.role user, literal content, parent_tool_use_id null. Reject
concurrent sends, raw readers/writes and outstanding raw writes. Rejected encoding/
oversize/admission releases the consumer without sending/retrying.

```clojure
(require '[clajent.internal.claude-turn :as turn])
(def op (turn/start! conn "Explain the fixture"))
@(:written op) ; local flush, not native start acknowledgment
@(:session op) ; observed root context, not proof a model turn started
@(:result op)  ; separate native terminal outcome
```

Frames queued at write admission are retained as context/orphans in a bounded side
queue, never completion. Root system/init binds a nonblank observed session string,
preserving spelling; no fabricated ID, unsupported UUID requirement or orphan-result
initialization. Binding persists for sequential turns. Changed root init identity is
fatal; each terminal requires its matching session explicitly. Parent-tagged child
records and foreign-session results stay in side messages and cannot bind/complete
the root. Use managed turns throughout; an init drained by raw callers is not adopted.

Root assistant/stream deltas supply partial text only, capped at 8,192 characters
with a 240-character snapshot preview. Success requires valid subtype/is_error and
final text result; narration cannot substitute. Provider errors/missing final text
are settled failed outcomes and leave the connection reusable. Malformed identity/
basic terminal shape and side-queue excess fail/close without retry. EOF/local close
retains queued root partial evidence and resolves waits; host cleanup is not native
interruption. Release ownership before result publication. All outcomes retain
turn-index, a consumed local sequence, not a native ID/model count/resume token.
Terminal outcomes retain raw native evidence; usage/cost remain nil. Fatal projection
errors retain compact preview/known session rather than full event history.

Remember at most 64 optional native terminal UUID strings to recognize exact
replays. Known repeats remain side messages even after the next turn starts.
This is not a general late-result guarantee: reference user/result envelopes carry
no expected-turn correlation ID. A previously unseen late same-session result,
a replay without an ID, or one beyond bounded history cannot reliably be distinguished
from the new turn's result. No synthesized native ID hides that limitation. Serialize
owned turns and await terminal outcomes before reuse. Live verification remains pending.


## Correlated active-turn interrupt

`internal.claude-turn/interrupt!` takes the same owned connection and active managed
turn. Write the reference envelope with type control_request, a fresh local client
request_id string and request.subtype interrupt. There is no native thread/turn
selector in this envelope. The client nonce is correlation, not a native turn ID.
Captured session/local turn-index remain attached to the returned operation.

```clojure
(def control (turn/interrupt! conn op))
@(:written control) ; local flush only
@(:result control)  ; matching control acknowledgment, error or closure
@(:result op)       ; separate native terminal result
```

Register before queueing, and route matching root control responses at the connection
reader even after the old turn ends. Unknown IDs, duplicates and parent-tagged child
responses remain caller messages; they cannot resolve/retarget a pending operation.
A success subtype resolves acknowledged; error fails with its original JSON payload.
A matching unknown subtype fails the control and marks the connection's handover
uncertain. Malformed envelopes still follow fatal stream closure/cleanup rules.
Snapshots expose pending count, uncertainty, closure and unmatched count, without
promises/payloads. One pending interrupt per owned connection blocks further controls.

Require running observed session/consumer ownership and the exact connection. Reject
starting, settled and stale handles; recheck ownership/phase under the final admission
lock after encoding. Settlement during encoding rejects without sending and retires
the waiter. Encoding stays outside the closure lock. Native error/unknown subtype
does not kill or restart the active turn, automatically retry, or create a new turn.
EOF/local close resolves pending controls and turn waits; ordinary host cleanup is
separate from native interruption.

After a terminal result releases the consumer, both managed and raw user-message
handover remain blocked while an admitted interrupt is pending. The reader can still
resolve its late matching response. A valid success/error acknowledgment clears the
pending barrier; unknown matching subtype leaves an uncertainty barrier, requiring
explicit close/a fresh owned connection. The latter has no automatic host-kill or
retry fallback. Rejected admission removes its waiter because no control was sent.
This guards local handover; an acknowledgment is not proof of model consumption,
tool termination, cancellation cause or delayed-effect completion.

Do not relabel error_during_execution as interrupted merely because a control was
acknowledged: other provider errors can race it. The separate native terminal remains
completed/failed/closed under the current projection, preserving raw errors. Paid
live verification and broader settings remain pending; typed permission responses
are described below. Existing late same-session terminal ambiguity is unchanged.


## Explicit deferred permission response

`internal.claude-turn/respond-permission!` takes the exact owned connection, active
turn, observed request ID and decision map. Own only root can_use_tool requests
observed during running managed consumption with matching session context when
provided. Pre-admission requests, child/foreign requests, unknown subtypes and IDs
remain raw side messages; they are never automatically approved or denied.

```clojure
(def reply (turn/respond-permission! conn op request-id
                                   {:behavior "deny" :message "Caller denied"}))
@(:result reply) ; local written/closed outcome, not permission acceptance
```

Allow uses `{:behavior "allow"}` to send the original observed JSON object input
as updatedInput, following the Elixir wrapper's explicit preservation rule. Missing/
null/non-object input requires an explicit `:updated-input` JSON object; there is
no invented empty-object default. Explicit nil and non-JSON/keyword-key input are
rejected. Deny requires `{:behavior "deny" :message string}` (empty allowed, NUL
rejected). Unknown keys/behaviors or fields from the other decision fail. Preserve
absent versus null input in the raw request. No hidden caller policy or fallback.

Write the reference control_response with response.subtype success, original
request_id, and response.response containing behavior/updatedInput or deny message.
This is a host response, not an outbound RPC needing native control acknowledgment.
Written/result promises and captured request/session/local turn-index describe local
flush only; they do not establish permission acceptance, tool execution or success.

Each turn tracks at most 64 distinct IDs, including already admitted responses.
Same-ID exact duplicates cannot overwrite the request or enable a second response;
a changed request with the same ID fails/closes as protocol ambiguity. Reserve an
ID during encoding, recheck active ownership at admission, then mark it admitted.
Concurrent/duplicate responses are rejected. Encoding/oversize/admission failure
restores pending only if it sent nothing and the same turn/request is still active.
An admitted write is never automatically retried, including unknown effects on close.

Root terminal observation and connection closure expire all outstanding IDs.
Reject stale/settled/cross-connection responses; settlement or close during encoding
must never resurrect them. Snapshots expose counts/closed state without raw inputs.
Native permissions and their session/turn association still need live verification.
As with results, the reference permission envelope lacks native expected-turn
correlation; an unseen late request during a later owned turn remains ambiguous.
These internal handles are not a security boundary against caller mutation.

## Typed model and system-prompt launch settings

`open!` also accepts top-level `:model`, `:system-prompt` and
`:append-system-prompt`. They are spawn-time options, retained by the owned process
across sequential managed inputs; they are not runtime settings controls.

```clojure
(def conn
  (duplex/open! {:binary "/explicit/fixture" :cwd "/absolute/disposable/cwd"
                 :model "requested-model"
                 :system-prompt "Session instructions"
                 :append-system-prompt "Additional instructions"}))
```

Model is a nonblank string without NUL or a leading dash, consistent with the common
print-runner model restriction. Prompt strings may be empty/blank but cannot contain
NUL. Explicit nil or wrong types fail before process launch; error paths identify
the top-level launch key. Omission preserves native defaults. Prompts reuse print
option validation and scalar argv emission, including attached flag values for
leading dashes, so text cannot override the pinned stream-json transport arguments.
Emit model, system prompt and appended prompt before optional stdio permission flag.
No arbitrary argv or provider-options escape hatch is added.

The pinned Rust DuplexOptions builders and Elixir Query.spawn_args reuse guide
these mappings. Real synthetic child argv checks, two sequential managed turns and
invalid-before-launch checks pass on both runtimes. They establish local forwarding,
not actual model selection, native prompt application or provider readiness. Native
configuration resolution and interpretation of explicit empty prompts remain owned
by the provider. Public one-shot APIs remain unchanged.

## Mid-turn append/steer capability boundary

The pinned Rust and Elixir send handlers reject a new prompt while one is pending.
They expose interrupt and tool permission replies, without a typed steer/queue
command or an additional typed runtime settings control in these paths. Their
ordinary user envelopes provide no native expected-turn selector. A wrapper channel
or mailbox does not establish native queued delivery or completion correlation.

Clajent therefore keeps active overlapping starts and raw user/control writes
rejected as busy, without sending or retargeting them to the next turn. Sequential
managed inputs after terminal/settled control handover remain supported. Do not
transplant Codex expectedTurnId semantics or infer mid-turn steering from open stdin.
Known unseen late same-session result/request ambiguity remains unchanged.

This describes the audited reference/current implementation, not a general claim
that every Claude CLI/SDK transport lacks append/steer capabilities. Additional
native transport evidence and fresh bounded live validation are still needed before
such a contract is exposed. No new native control verb, hidden runtime mutation,
queue scheduler or capability fallback was invented in this checkpoint.

## Typed tool and permission launch settings

`open!` accepts four more top-level spawn settings using the same print-runner
validation/emission:

| Key | Accepted values / emission |
| --- | --- |
| `:tools` | Vector of individual nonblank tool names; comma-joined `--tools` scalar. `[]` emits an explicit empty value; omission preserves native defaults. |
| `:allowed-tools` | Vector of nonblank native pattern strings; repeat `--allowed-tools PATTERN`. Empty vector omits the flag. |
| `:disallowed-tools` | Vector of nonblank native pattern strings; repeat `--disallowed-tools PATTERN`. Empty vector omits the flag. |
| `:permission-mode` | String `acceptEdits`, `auto`, `bypassPermissions`, `manual`, `dontAsk` or `plan`; `--permission-mode VALUE`. |

```clojure
(def conn
  (duplex/open! {:binary "/explicit/fixture" :cwd "/absolute/disposable/cwd"
                 :tools [] :permission-mode "dontAsk"}))
```

Wrong types, explicit nil, blank/NUL values and unknown modes fail before process
launch with top-level error paths. Tool names cannot start with a dash or contain
whitespace/commas; native patterns may contain spaces/parentheses but not leading
dashes or control characters. Unknown/raw permission-tool, bypass or transport
option keys are not accepted by this subset. Settings use stable print descriptor
order between model and the optional stdio exposure flag.

Tool availability, allow/deny patterns, permission mode and `:permission-prompts?`
remain separate native selections. No local policy conflict is invented for
independent filters, empty availability or mode plus stdio exposure. False/absent
stdio exposure only omits `--permission-prompt-tool stdio`; it does not mean prompts
are automatically denied. There is no local policy engine or automatic permission
response. Permission enforcement/request delivery and bypass semantics remain native
and unverified here; these flags are not a Clajent sandbox.

Both wrappers expose these spawn fields; installed help supplies the six current
permission choices and explicit empty tools value. The pinned Elixir legacy default
alias and the wrappers' empty-list omission are not copied over the existing print
contract.
Fixture checks verify exact argv, empty/default distinctions, invalid-before-launch,
startup-versus-active permission ownership, explicit deny responses, sequential turns,
and interrupt acknowledgment separately from the native error terminal. They prove
local forwarding and protocol handling, not native enforcement or actual tool effects.

## Typed budget launch settings

`open!` accepts three top-level budget settings through the existing print numeric
validators/emitter. Omission preserves native defaults; explicit nil and wrong
numeric types fail before process launch with top-level error paths.

| Key | Type / emission |
| --- | --- |
| `:max-turns` | Integer 1–9,007,199,254,740,991; `--max-turns N`. |
| `:max-thinking-tokens` | Integer 0–9,007,199,254,740,991; legacy `--max-thinking-tokens N`. |
| `:max-budget-usd` | Finite positive JSON number with a positive finite double representation; `--max-budget-usd AMOUNT`. |

```clojure
(def conn
  (duplex/open! {:binary "/explicit/fixture" :cwd "/absolute/disposable/cwd"
                 :max-turns 3 :max-budget-usd 0.25
                 :max-thinking-tokens 0}))
```

Turn/thinking counters are intentionally strict integers within the native
JavaScript safe-integer range. Legacy zero is forwarded explicitly; native thinking
mode/environment precedence can affect its meaning. Spend amounts reject ratios,
strings, booleans, nonpositive/NaN/infinite values and extreme decimals that overflow
or underflow to zero when represented as a double. Encode amounts through the same
JSON number path as print; no string coercion or silent default budget is added.

These settings are requested native launch limits, not a count of Clajent managed
prompts, host timeout, observed accounting or mid-turn mutation. No host budget
tracker/decrement or spend guarantee is added; the Rust reference describes native
post-hoc spend checking. Current managed :usage/:cost-usd remain nil rather than
being filled from a requested amount. Native cap-error subtype/errors are preserved
as provider failure evidence, not reclassified as timeout/cancellation or an inferred
amount spent. Actual scope/enforcement and tool/model effects remain unverified.

Rust duplex guides the turn/spend flags; Elixir's reused query spawn args and the
earlier installed-parser audit guide legacy thinking. No typed Rust legacy builder
is claimed, and its u32 turn type does not replace Clajent's existing print contract.
Synthetic checks cover numeric boundaries/decimals, invalid-before-launch, exact argv,
sequential managed inputs, nil accounting and provider-shaped cap terminals with
reusable connection. They establish forwarding/projection, not native enforcement.

## Typed effort and fallback-model launch settings

`open!` accepts top-level `:effort` and `:fallback-model` through the same print
validation/emitter. Effort is exactly one string: `low`, `medium`, `high`, `xhigh`
or `max`. Unknown strings fail as unsupported configuration; nil, keywords and
other wrong types fail as invalid input before child launch, with top-level paths.
Omission preserves native defaults and model capability remains native-owned.

```clojure
(def conn
  (duplex/open! {:binary "/explicit/fixture" :cwd "/absolute/disposable/cwd"
                 :model "primary-model" :effort "high"
                 :fallback-model "haiku"}))
```

Fallback-model is an opaque nonblank string without NUL. Preserve its literal form,
including a native comma-separated sequence; do not split it, coerce arrays, trim
or deduplicate. Scalar attached emission keeps leading-dash data from overriding
another flag. Fixed transport and optional stdio exposure stay unchanged. There
is no `:fallback-models`, `:reasoning-effort`, raw argv or retry-policy alias.

Both wrappers expose these shared spawn fields and installed help confirms the
current five efforts and native fallback sequence. CLI overload/fallback selection
and any primary retry behavior are provider-owned. Clajent forwards launch intent,
without stamping requested settings into observed result metadata, launching another
process, resending a failed prompt or adding runtime mutation. No extra conflict
with legacy thinking budgets is invented over the existing print contract.

Synthetic checks cover all accepted efforts, omission/literal/attached values,
invalid-before-launch, exact actual argv, sequential turns and native failure with
no extra local retry/fallback. Model/effort selection and overload recovery remain
unverified; these fixtures establish forwarding/projection only. Current managed
accounting stays nil unless supported observation is implemented separately.

## Typed directory and MCP launch settings

`open!` accepts top-level `:add-dir`, `:mcp-config` and `:strict-mcp-config`
through the shared print validators/emitter, with errors identifying the top-level
key before process creation.

| Key | Accepted values / emission |
| --- | --- |
| `:add-dir` | Nonblank string without NUL, or vector of such strings; repeat `--add-dir VALUE`. Empty vector omits the flag. |
| `:mcp-config` | Nonblank string without NUL, or vector of config strings and JSON-compatible objects with string keys; repeat `--mcp-config VALUE`, serializing objects as JSON. Empty vector omits; `[{}]` emits explicit `{}`. |
| `:strict-mcp-config` | Boolean; `true` emits the flag, `false` or absence omits it. It can be requested without explicit configs. |

```clojure
(def conn
  (duplex/open! {:binary "/explicit/fixture" :cwd "/absolute/disposable/cwd"
                 :add-dir ["relative directory"]
                 :mcp-config [{"mcpServers" {}}]
                 :strict-mcp-config true}))
```

Preserve literal paths, strings, order and duplicate entries. No shell expansion,
path resolution, existence check, local file read or JSON parsing of config strings.
Strings can therefore contain a path, inline JSON or native-invalid data; native
interpretation is deferred. Bare objects are not the top-level MCP option shape;
wrap them in a vector. Object validation establishes JSON compatibility, not MCP
schema validity. Attached values keep leading-dash data from becoming another flag.
Empty selection and false strictness do not disable native default configuration.

Both pinned wrappers supply repeatable directory/config flags and strict selection;
installed help describes config files or JSON strings. Object serialization reuses
Clajent's existing print API, beyond the wrappers' string builders. Strict selection
is requested native behavior, not proof of isolated configuration or access policy.
No MCP server is started by Clajent, no effective server/access metadata is inferred,
and fixed stream-json transport and sequential managed inputs remain intact.
Synthetic tests verify actual child argv and lifecycle forwarding on both runtimes;
provider directory access, MCP loading/startup and strict enforcement remain unverified.

## Typed settings and setting-source launch options

`open!` accepts top-level `:settings` and `:setting-sources` through the shared
print validator/emitter. Validation errors identify the launch key before a child
is created; fixed stream-json transport remains owned by the runner.

| Key | Accepted values / emission |
| --- | --- |
| `:settings` | Nonblank string without NUL, or JSON-compatible object with string keys; `--settings VALUE`, serializing objects as JSON. `{}` is an explicit object. |
| `:setting-sources` | Vector of source strings or comma-separated string, with each entry exactly `user`, `project` or `local`; emit one comma-joined `--setting-sources VALUE`. `[]` or `""` emits an explicit empty value; omission emits no flag. |

```clojure
(def conn
  (duplex/open! {:binary "/explicit/fixture" :cwd "/absolute/disposable/cwd"
                 :settings {"permissions" {"defaultMode" "plan"}}
                 :setting-sources []}))
```

Settings strings are opaque file/JSON values, passed without local parsing, path
resolution or file reads. JSON-compatible objects need not satisfy native settings
schema; actual loading/interpretation remains provider-owned. Leading-dash strings
use attached emission. Source entries preserve order and duplicates; do not trim,
coerce keywords or silently remove invalid/empty entries. Unknown source strings
fail as unsupported configuration; wrong API types fail as invalid input.

Both pinned wrappers preserve explicit empty source strings and forward settings.
The Clojure API's object/vector conveniences reuse its print contract. Empty source
selection requests native source exclusion; it is not an observed configuration seal.
Explicit settings can coexist with empty sources and strict MCP selection, without
invented conflicts or implied strict/exclusion/bare/hermetic flags. Managed results
retain observed session/text separately from requested configuration, without inferred
effective settings. Sequential fixture checks pass on both runtimes; native settings
loading, precedence and isolation remain unverified. Hermetic presets remain separate.

## Hermetic launch presets and dynamic-prompt exclusion

`open!` accepts top-level `:hermetic` and
`:exclude-dynamic-system-prompt-sections`, using shared print validation/expansion.

| Option | Emission / contract |
| --- | --- |
| `:hermetic true` or `"full"` | Expand to empty setting sources, strict MCP config and dynamic-prompt exclusion. |
| `:hermetic "project"` | Expand to only `"user"` setting sources, strict MCP config and dynamic-prompt exclusion. |
| `:hermetic false` or omission | No preset expansion; explicit options still apply. |
| `:exclude-dynamic-system-prompt-sections` | Boolean; true emits the native flag, false/absence omits. |

```clojure
(def conn
  (duplex/open! {:binary "/explicit/fixture" :cwd "/absolute/disposable/cwd"
                 :hermetic "project"
                 :append-system-prompt "Review the supplied patch."}))
```

Matching explicit source/strict/exclusion settings are accepted without duplicate
flags. Contradictory explicit settings fail as unsupported configuration before
launch, with root path `[]`, reason `:conflicting-option` and the involved `:keys`.
Wrong types and unknown scope strings retain top-level single-option error paths.
Standalone or preset exclusion also conflicts with a replacement `:system-prompt`,
even an explicit empty string, because native help says exclusion is ignored with
custom replacement prompts. An appended prompt is compatible. Replacement prompt
files now have the same conflict rule; appended prompt files remain compatible.

This deliberately preserves Clajent's stricter print API rather than copying either
reference's override precedence: Rust applies the preset at setter time, so a later
source setter overrides it; Elixir expands at build time, favoring explicit sources.
Both references guide the same three expanded flags and full/project scope values.
No `--hermetic` or `--bare` is emitted, and no authentication selection is added.

The native exclusion flag requests moving machine-dependent system sections into
the first user message. Clajent forwards the flag and keeps its literal caller user
envelopes unchanged; it does not perform that transformation. These are requested
launch settings, not proof of a hermetic process or native configuration isolation.
Explicit settings/MCP configs and appended prompts remain supported. Sequential
fixtures retain observed session/text separately, without inferred isolation or
accounting fields. Native prompt transformation, source loading, auth and isolation
effects remain unverified; no live configuration or authentication changes were made.

## Typed agent selection and definition launch options

`open!` accepts top-level `:agent`, `:agents` and `:agents-json` through the shared
print validators/emitter, preserving fixed stream-json transport.

| Key | Accepted values / emission |
| --- | --- |
| `:agent` | Nonblank string without NUL; emit `--agent NAME` as literal data. |
| `:agents` | Nonblank string without NUL or JSON-compatible object with string keys; emit `--agents VALUE`, serializing objects as JSON. `{}` is explicit. |
| `:agents-json` | Nonblank string without NUL; emit the same `--agents VALUE` flag. Wrapper-compatible string alias, mutually exclusive with `:agents`. |

```clojure
(def conn
  (duplex/open! {:binary "/explicit/fixture" :cwd "/absolute/disposable/cwd"
                 :agent "reviewer"
                 :agents {"reviewer" {"description" "Review code"
                                       "prompt" "Review the supplied patch."}}}))
```

Both definition keys together fail before launch as unsupported configuration,
with root path `[]`, conflicting-option reason and `[:agents :agents-json]` keys,
even when values agree. Other invalid shapes have top-level option paths. Definition
strings pass through as opaque JSON/file data without parsing, path resolution or
file reads; objects are JSON-compatible, not validated against the native agent
schema. Names preserve spelling and whitespace; leading-dash values use attached
emission. Clajent does not check a name against inline definitions or on-disk agents.

Both pinned wrappers provide string agent/agents_json builders and shared spawn
flags; installed help describes JSON-or-file definitions with print mode. Object
encoding is Clajent's established API convenience. The pinned Rust comment warns
that its referenced older CLI can silently fall back for unknown names; this is
not verified behavior of the installed CLI. Resolution, definition precedence and
unknown-name handling remain native-owned, without a local fallback or persona
adoption guarantee. Source and hermetic options can accompany explicit definitions.

No host subagent, agent directory or delegated-worker process is created from these
options. They express settings for the owned Claude process; its observed session
and root turn lifecycle remain separate. Sequential fixture checks verify exact argv,
literal user envelopes and nil accounting, without inferred persona/subagent metadata.
Native persona selection, definition loading and agent execution remain unverified.

## Typed system-prompt file launch options

`open!` accepts top-level `:system-prompt-file` and `:append-system-prompt-file`,
reusing print string validation/emission. Each takes a nonblank path string without
NUL; omission emits no flag. Relative/absolute paths, spaces, Unicode and literal
shell-like text are retained as one argv value. Leading-dash paths use attached
emission so data cannot override the fixed stream-json transport.

```clojure
(def conn
  (duplex/open! {:binary "/explicit/fixture" :cwd "/absolute/disposable/cwd"
                 :system-prompt-file "replacement prompt.txt"
                 :append-system-prompt-file "appended prompt.txt"}))
```

The library does not resolve paths, test file existence, read files or insert file
contents into caller user envelopes. File reading and prompt composition are owned
by the native process. Inline/file system and append prompts can be supplied together
without invented pairwise conflicts. Native composition and precedence remain
unverified; local forwarding does not guarantee loading or effective prompt content.

Replacement `:system-prompt-file` conflicts with dynamic-prompt exclusion, including
exclusion introduced by hermetic presets. Fail before child launch with root path
`[]`, conflicting-option reason and exclusion/file keys. Appended files can accompany
exclusion/hermetic options. False preset/exclusion settings add no such conflict.
Wrong types/nil/blank/NUL paths identify the top-level file option. No raw argv or
prompt-file alias is introduced.

Pinned Elixir file builders are reused by its duplex spawn path. The prior installed
CLI 2.1.296 declaration audit confirms these hidden flags and inline/file composition;
they do not appear in the public help snapshot. Pinned Rust duplex/shared spawn has
no typed file builder, so this does not establish typed Rust parity. The Clojure
implementation shares its existing print contract, leaving public one-shot APIs intact.

Synthetic tests record actual child argv, reject malformed inputs/conflicts before
launch and preserve literal inputs/observed root results across sequential turns,
including appended-file plus hermetic selection. They prove forwarding/lifecycle,
not native file loading, prompt adoption or configuration isolation. No live provider
or prompt-file probe was performed. Subagent prompt variants are documented below.

## Appended subagent prompt launch options

`open!` accepts top-level `:append-subagent-system-prompt` and
`:append-subagent-system-prompt-file` through the shared print validator/emitter.

| Key | Accepted values / emission |
| --- | --- |
| `:append-subagent-system-prompt` | String without NUL; explicit empty/blank text is preserved as `--append-subagent-system-prompt TEXT`. |
| `:append-subagent-system-prompt-file` | Nonblank path string without NUL; `--append-subagent-system-prompt-file PATH`. No local file read or path resolution. |

```clojure
(def conn
  (duplex/open! {:binary "/explicit/fixture" :cwd "/absolute/disposable/cwd"
                 :append-subagent-system-prompt "Prefer evidence from the supplied patch."}))
```

Omission emits no flag; empty inline text remains explicit. Both variants together
fail before process creation, even with empty inline text or equal values, as
unsupported configuration with root `:path []`, conflicting-option reason and both
`:keys`. Wrong types/nil/NUL or blank file paths identify the top-level option.
Literal Unicode/newline/shell-like text is retained and leading-dash values attach
to their flag, preserving the fixed stream-json transport. Root prompts, agent
selection and hermetic settings can accompany either single variant.

Neither pinned Rust nor Elixir reference has typed setters for these flags. Their
mapping comes from the prior installed Claude Code 2.1.296 hidden-declaration audit
and Clajent's existing print contract: print-only inline/file flags with a native
mutual exclusion. Duplex already owns print mode; this does not establish typed
wrapper parity or actual native prompt adoption. The audit records native handling
of its append-subagent feature switch; Clajent adds no environment-setting API or
host-side environment mutation.

Clajent does not read files, inject the append text into root user envelopes or
start delegated workers from these settings. Native subagent spawning, file loading
and prompt composition stay native-owned and unverified. Sequential fixtures record
exact argv and unchanged literal root inputs/observed session/text with nil accounting,
without inferring child execution or effective subagent prompt metadata. No live
subagent/provider/prompt-file probe was performed.

## Prompt snapshots and session-persistence launch options

`open!` accepts top-level `:system-prompt-snapshot` and `:no-session-persistence`
through the shared print validator/emitter.

| Key | Accepted values / emission |
| --- | --- |
| `:system-prompt-snapshot` | Exactly string `"on"` or `"off"`; emit `--system-prompt-snapshot VALUE`. Absence emits no flag. |
| `:no-session-persistence` | Boolean; true emits `--no-session-persistence`, false/absence omits. |

```clojure
(def conn
  (duplex/open! {:binary "/explicit/fixture" :cwd "/absolute/disposable/cwd"
                 :system-prompt-snapshot "off"
                 :no-session-persistence true}))
```

Wrong types/nil fail as invalid input and unknown snapshot strings as unsupported
configuration, identifying the top-level option before process creation. Explicit
snapshot-on plus no-session-persistence is accepted; no unsupported conflict or
implicit snapshot default is invented. These settings can accompany inline/file
prompts and retain fixed stream-json transport. Session selectors remain separate.

Both pinned wrappers map the persistence flag through shared spawn arguments;
neither audited wrapper has typed snapshot setters. Installed help guides snapshot
on/off and notes that recording can have no effect where the native feature is not
enabled. It describes on recording/reusing a conversation's prompt through later
requests/resume until compaction, off rendering fresh, and no-session-persistence
avoiding resumable disk history. These descriptions are native intent, not observed
recording/persistence behavior here.

Clajent adds no local prompt cache, transcript deletion or session re-identification.
Observed native session IDs are preserved across managed sequential inputs, even
with no-session-persistence requested. They do not establish durable history or
later resumability; results do not infer persistent/resumable/recorded-prompt fields.
Synthetic checks verify argv, validation and current-process lifecycle on JVM and
Babashka. Native prompt recording, disk writes and privacy/durability effects remain
unverified; no live persistence or resume experiment was made.

## File resources, plugins and beta launch options

`open!` accepts top-level `:files`, `:plugin-dirs`, `:plugin-urls` and `:betas`
through the shared print validators/emitter.

| Key | Accepted values / emission |
| --- | --- |
| `:files` | Vector of nonblank strings without NUL; repeat `--file VALUE`. Native resource grammar is `file_id:relative_path`. |
| `:plugin-dirs` | Vector of nonblank strings without NUL; repeat `--plugin-dir VALUE`. |
| `:plugin-urls` | Vector of nonblank strings without NUL; repeat `--plugin-url VALUE`. |
| `:betas` | Nonblank string without NUL or vector of such strings; repeat `--betas VALUE`, treating a scalar as one literal entry. |

```clojure
{:files ["file_fixture:doc.txt"]
 :plugin-dirs ["plugins/reviewer"]
 :plugin-urls ["https://fixture.invalid/reviewer.zip"]
 :betas ["beta-a" "beta-b"]}
```

Absent options and empty vectors emit no flags. Preserve order, duplicates, literal
Unicode/whitespace/shell-like data and leading-dash attached values; do not split beta
strings on commas or normalize names/paths/URLs. These validators establish string
API shape, not native resource grammar, URL validity, available beta names or file
existence. Singular aliases, scalar files/plugins, nil/blank/NUL and wrong element
shapes fail before process creation with top-level paths. Fixed transport stays intact.

Both pinned wrappers expose file/plugin/beta spawn fields. Rust beta is one scalar;
Elixir lists use one variadic flag followed by the values. Clajent deliberately keeps
its established print representation of repeated beta flags; this is not identical
wrapper argv or proof of effective native header equivalence. Installed help and a
read-only constant check of the resolved 2.1.296 executable confirm variadic file/
beta syntax and repeatable plugins; native header/resource effects remain unverified.

Native Claude can download resources, fetch plugins and start plugin components from
these options. Clajent forwards intent without local downloading, URL/path resolution,
file reads, plugin discovery/loading, auth changes or inferred effective inventory/
headers. Beta capability and authentication requirements remain provider-owned.
Synthetic checks verify actual argv and sequential literal managed inputs with nil
accounting and no inferred resource/plugin fields. No live resource/plugin/beta call
was made. The workspace REPL duplex-load issue was resolved by a narrow shared-helper
refresh, documented below; fresh JVM/Babashka suites also validate duplex behavior.

## Debug launch options and bounded owned capture

`open!` accepts top-level `:debug`, `:debug-filter` and `:debug-file` through the
shared print validators/emitter.

| Key | Accepted values / emission |
| --- | --- |
| `:debug` | Boolean; true emits bare `--debug`, unless a filter supplies its value. False/absence emits no bare flag. |
| `:debug-filter` | Nonblank string without NUL; `--debug FILTER`, preserving literal categories/exclusions and text. |
| `:debug-file` | Nonblank string without NUL; `--debug-file PATH`, preserving literal relative/absolute path intent. |

```clojure
{:debug true
 :debug-filter "api,!file"
 :debug-file "debug.log"}
```

A filter replaces the bare flag when debug is also true, avoiding duplicate debug
options. Filter/file settings alone express enabling intent. Explicit debug false
with either fails before launch as unsupported configuration, with root `:path []`,
conflicting-option reason and debug/filter-or-file keys. Invalid types/nil/blank/NUL
identify the top-level field. Leading-dash values attach to their flags; fixed
stream-json transport stays intact. No filter grammar, path/existence or writability
check, local log-file creation/read or configuration mutation is added.

Both pinned wrappers provide filter/file builders and shared spawn emission. The
boolean convenience reuses Clajent's print contract and installed help's optional
filter grammar, without claiming a typed bare-debug duplex builder in each reference.
Installed help says a debug file implicitly enables debug; actual routing/file writes
remain provider-owned and unverified.

Requested debug settings do not resize or bypass owned capture: snapshots retain
only a 512-character stderr preview and connection closure retains at most 16,384
characters. A synthetic startup burst independently verifies both tails alongside
two sequential literal root inputs and stopped-child state; the fixture does not
create a requested debug file. Root results do not infer effective debug settings or
accounting. These checks prove forwarding and host capture, not native log routing,
file creation, filter interpretation or sensitive-data handling. No live debug probe.

## Event launch options and root/child observation

`open!` accepts boolean `:include-partial-messages`, `:include-hook-events` and
`:forward-subagent-text` through the shared print validator/emitter. True emits the
matching bare native flag; false/absence omits it. The existing launch default and
fixed print/verbose/input-output stream-json flags remain intact, without duplicates.
Wrong types/nil/aliases or transport overrides fail before process creation.

```clojure
{:include-partial-messages true
 :include-hook-events true
 :forward-subagent-text true}
```

The pinned wrappers differ: Elixir Query.spawn_args removes its partial setting and
DuplexSession.build_args always adds the flag; Rust calls it transport-owned in its
comment but the audited build/shared/global paths do not automatically add it.
Clajent preserves its own existing omission default and adds an explicit typed
choice, without copying Elixir's default or claiming identical wrapper behavior.
Both wrappers expose hook flags. Forwarded subagent text has installed-help/print
contract evidence, without typed setters in the audited wrappers. Installed help
requires print and stream-json for partial/forwarded text, and stream-json for hooks;
the owned transport already supplies those requirements.

Flag intent does not imply observed delivery, active suppression when omitted, child
execution or terminal completion. Clajent processes actual frames independently of
requested flags. Hook-shaped system subtypes and opaque native metadata remain side
messages. Parent-tagged child assistant/user/delta/result frames stay separate from
root narration and completion; only the matching root terminal settles the turn.
Root partial progress remains separate from final result text. Existing bounded
queues and correlation limits remain unchanged.

A synthetic per-turn extra-events script supplies hook frames with opaque data and
parent-tagged user/delta frames under both true and false launch choices. Tests retain
these frames exactly, keep root partial text intact, reject child/foreign completion,
and require an explicit gated root result before sequential reuse. A later fixture
turn has no scripted hook frames even with hook flags requested, without fabricating
delivery. No native hook/partial/subagent emission, execution or delivery guarantee is
established; no live event probe was performed.

## Persistent workspace REPL compatibility

The workspace nREPL had older private `process/daemon!` and one-argument private
`process/terminate!` definitions. Current stdio expected public helpers and two-argument
cleanup with diagnostics. Source now explicitly marks both helpers public and keeps
one-argument cleanup delegating to the current implementation with a no-op diagnostic,
so older loaded workers can finish while current stdio code uses its diagnostic form.

Recovery evaluated only the two helper definitions and two cleanup constants from
current source. It preserved the existing process handle marker and snapshot/cancel
function roots, then reloaded current owned-stdio/duplex/turn namespaces. A synthetic
public handle started before the refresh remained inspectable and cancelled correctly;
its direct child was independently confirmed stopped. Current duplex loaded, completed
two sequential synthetic turns, and closed/reaped its child with literal inputs intact.

This resolves the observed duplex loading failure in the existing JVM REPL. It does
not migrate older loaded common snapshot/result formats or establish arbitrary whole-
namespace reload safety. No new REPL server, provider call or process-namespace reset.
Portable tests cover stale private helper redefinition, daemon values/errors, and
real child cleanup through both call arities on JVM and Babashka. SCI allows qualified
private evals, so its visibility test checks metadata explicitly as well as execution.


## Safety and skill launch options

`open!` accepts boolean `:restricted`, `:safe-mode`, `:disable-slash-commands`,
`:dangerously-skip-permissions` and `:allow-dangerously-skip-permissions` through
shared print validation/emission. True emits the matching bare native flag;
false/absence omits it, preserving native defaults. Wrong types and explicit nil
fail before process creation. Restricted true with active skip-permissions or
permission-mode `"bypassPermissions"` retains the existing shared conflict: root
path `[]`, `:reason :conflicting-option`, and the existing three-key diagnostic.

```clojure
{:restricted true
 :safe-mode true
 :disable-slash-commands true
 :permission-prompts? true}
```

Allow-bypass makes a native choice available according to installed help; it does
not itself enable bypass. Restricted plus allow-bypass is forwarded without a new
host conflict. Safe-mode, tool selection, explicit settings/MCP and stdio permission
exposure remain independent inputs. The library does not add a policy engine,
automatic approval, environment mutation, skill loading, configuration filtering
or extra conflicts based on assumed native adoption.

Both pinned wrappers provide typed skip-permissions, safe-mode and slash-command
builders with shared spawn emission; Elixir duplex reuses Query.spawn_args. Neither
audited typed surface exposes restricted or allow-bypass. Those two mappings use
the installed-help and existing print contracts without claiming wrapper parity.
Installed help describes restricted resource/settings limits and safe-mode disabling
customizations while auth, model selection and permissions remain native. These are
requested native semantics, not fixture-verified enforcement or host isolation.

Synthetic peers verify exact argv for omission, false, restricted/safe/skills,
restricted plus allow-bypass and active bypass plus allow-bypass. Controlled turns
emit actual permissions independently of argv: both restricted and bypass launches
leave them pending until explicit allow/deny responses. The original allow input
remains exact, repeated responses fail, local writes do not settle the root, and
only the scripted root terminal permits a second literal turn. Child cleanup and
nil accounting remain intact. No effective restriction, bypass, skill suppression,
provider acceptance or native permission delivery is established. No live probe.


## Advisor and auto-compaction launch options

`open!` accepts `:advisor` as a nonblank string without NUL and `:autocompact` as
an integer from 100,000 through 1,000,000, `"auto"`, or a numeric string with a
`k`/`m` suffix inside that window. Shared print validation/emission preserves
spelling, case, units and whitespace in opaque model names; leading-dash advisor
values use attached argv. Omission preserves native defaults. Nil, wrong types,
out-of-window values, padded token strings and bare numeric strings fail before
process creation with top-level option paths. The current print API deliberately
requires integer token counts or explicit suffixes; it does not adopt native numeric
string/shorthand normalization.

```clojure
{:advisor "opus"
 :autocompact "0.5m"}
```

Neither pinned wrapper exposes typed advisor/autocompact setters. The installed
2.1.296 binary audit confirms the hidden `--advisor <model>` declaration and public
`--autocompact <auto|tokens>` grammar; cached help describes the token window. These
are explicit print-contract extensions without typed wrapper parity or new parser
interpretation. Advisor model availability/compatibility and native compaction
behavior remain provider-owned. No advisor invocation, local compaction, token
estimation, window enforcement, retry, session mutation or effective setting/
accounting inference is added.

Synthetic checks verify exact argv, explicit units/boundaries, invalid-before-launch
and two sequential literal root inputs with stopped-child cleanup. A scripted
compact_boundary system frame remains an opaque side observation and cannot replace
root completion; a later turn without that frame does not fabricate a compaction
event from requested settings. Observed session and root text remain intact; usage
and cost remain nil. No native advisor/compaction/provider call was performed.

## Remaining launch-field ownership audit

After the fresh-session addition below, 15 shared print descriptors remain outside the
duplex allowlist.
These are deliberate current exclusions, not a claim that all are inherently
incompatible with native duplex. Public print options remain unchanged. Neither raw
argv nor print transport assertions are accepted as a way around duplex ownership.

| Remaining print fields | Current duplex boundary / next work |
| --- | --- |
| `:permission-prompts`, `:permission-prompt-tool` | Dedicated boolean `:permission-prompts?` controls stdio exposure; observed requests and explicit replies are managed separately. Other prompt handlers need a distinct typed contract. |
| `:continue-session`, `:from-pr`, `:fork-session` | Native session selection needs requested/observed identity, continuation/fork admission and result contracts. Rust exposes resume/continue/new ID/fork while excluding from-pr; Elixir shared spawn forwards its query selectors. No implicit selector or identity inference. |
| `:brief`, `:prompt-suggestions` | Rust explicitly excludes these from typed duplex while Elixir shared spawn forwards them. Communication/stream behavior requires separate evidence; do not reinterpret brief as answer length. |
| `:chrome` | Integration selection is outside the current owned-process contract; no implicit browser interaction. |
| `:output-format`, `:input-format`, `:verbose`, `:prompt-via-stdin`, `:replay-user-messages` | Fixed duplex transport and managed stream ownership. Print assertion values do not represent duplex format choices; replay needs correlation evidence. |
| `:ide`, `:tmux` | Terminal/integration lifecycle is not owned here. Print required-false assertions are not duplex features. |

Rust's transport-owned partial comment differs from its shown automatic emission;
Clajent's explicit partial option and preserved omission default are documented in
the event section. Advisor/autocompact evidence does not justify opening remaining
fields wholesale. One-shot retries, callbacks, process environment and group cleanup
are host concerns outside this descriptor inventory.


## Session label and worktree launch options

`open!` accepts `:name` as a nonblank no-NUL string and `:worktree` as true, false,
or a nonblank no-NUL string through shared print validation/emission. Name emits
`--name VALUE`. Worktree true emits bare `--worktree`; a string emits a named form;
false/absence omits it. Literal case, whitespace, Unicode, shell-looking text and
path-like values are preserved, without local name/path normalization. Leading-dash
strings use attached argv. Wrong types/nil/blank values fail before process creation
with top-level option paths. Omission preserves native defaults.

```clojure
{:name "Review session"
 :worktree "review-workspace"}
```

Both clean pinned references expose label and unnamed/named worktree builders.
Rust duplex name/worktree setters use SharedSpawnArgs; Elixir duplex reuses Query
name/worktree emission. Installed help describes a native session display name and
optional worktree name. Clajent retains its established print descriptor order and
attached-value behavior without claiming byte-identical wrapper argv.

These are native launch requests. Clajent does not create/check/remove a Git worktree,
change the caller cwd, resolve a name into a session selector, read label/history files,
or mutate Git/configuration. The explicit cwd still selects ProcessBuilder's initial
working directory. A provider may later use a different workspace; a requested
worktree name is not an observed path, and a display name is not a session ID.
No guessed conflict with no-session-persistence, safe-mode or other independent launch
intent is added. Session selectors, tmux, bare/auth and transport overrides stay separate.

The synthetic peer now records its startup cwd in cwd.txt independently of argv.
Checks verify omission, false, bare/named and leading-dash forms; exact child cwd;
no fixture worktree creation; two literal root turns with observed session/indices,
root text and stopped-child cleanup. Scripted workspace metadata remains exact raw
side observation even when its label/path differ from requests; it does not populate
inferred result settings. A later turn without metadata fabricates no workspace frame.
Usage/cost remain nil. No native label/worktree creation or provider call was performed.


## Explicit minimal-mode launch

Boolean `:bare` reuses shared print validation: true emits `--bare`, false/absence
omits. Hermetic and safe-mode never imply bare. Explicit combinations forward
without invented conflicts. Both wrappers expose a shared bare builder. Installed
help describes skipped customizations and first-party authentication restricted to
API key/apiKeyHelper, excluding OAuth/keychain; third-party providers retain their
own credentials. This differs from safe-mode and hermetic settings selection.

Clajent forwards intent only: no authentication read/change, env override, local
configuration filtering or claim of native minimal/auth adoption. Synthetic tests
verify exact argv, presets not implying bare, invalid values before launch, explicit
child cwd, two sequential root turns and stopped-child cleanup. No effective auth
metadata is fabricated. No live bare/auth/provider call was made.


## Explicit fresh session identity

`open!` accepts `:session-id` through the shared print UUID validator/emitter. Require
a canonical hyphenated UUID string, preserving case; reject nil, whitespace, names,
compact/URN/braced strings and UUID objects before process creation with top-level
`:path [:session-id]`. No UUID version/ancestry requirement, saved-history lookup or
native duplicate-ID check is invented. Absence retains current native-default session
behavior, including non-UUID observed strings. Exact resume selection is described below; latest/fork selectors remain unsupported
duplex launch fields in this checkpoint.

```clojure
{:session-id "c5bcce9c-3562-4d6f-b665-447d9b410333"}
```

Both pinned wrappers provide new-session ID setters and shared spawn emission.
The connection stores caller intent as requested-session-id, separately from its
initially nil observed session state. The first valid root system/init compares
case-insensitively against an explicit request and binds only a match, retaining the
native spelling in session/result/snapshot references. Subsequent root init changes
retain the existing exact observed-identity rule and session-changed precedence.
Child/foreign frames cannot supply root identity. Requested ID is never injected
into user envelopes or substituted for missing observation.

A mismatch produces protocol/session-mismatch with original expected-session-id and
observed-session-id, then closes/reaps the owned child without retry or reuse. It
leaves observed session state unbound and resolves session/result waits as failed.
Missing/invalid root init retain their existing errors; matching root provider failures
retain native error projection and permit the existing sequential reuse behavior.
No local persistence or later resume guarantee follows from a requested fresh ID.

Identity checking currently follows write admission and root-frame consumption,
even when startup init was already queued. A rejected mismatch can follow prompt
delivery; this is not an early no-effects guarantee or an initialization handshake.
The observed mismatch stays in error diagnostics without binding it as accepted
context. Native terminal matching and late same-session correlation limits remain
unchanged.

Synthetic checks cover exact argv, UUID boundaries, fresh intent versus observation,
both case directions, sequential literal turns, child-init isolation, missing/root-
invalid/mismatch closure and stopped child. Existing default sessions, provider errors
and changed-init behavior remain covered. The subsequent JVM managed smoke observed
the requested fresh UUID through two completed root turns; see LIVE-TESTS.md for the
exact subset and limits. No live mismatch, continuation/fork or control probe yet.


## Exact resume selection

`open!` accepts `:resume` as a canonical hyphenated UUID string. It emits
`--resume ID` after optional model, before shared spawn settings. Preserve caller
case; reject names, latest/picker values, booleans, nil, padded/compact/URN/braced
strings and UUID objects before process creation with top-level path `[:resume]`.
Both pinned wrappers provide resume setters and shared emission; installed help
also has an optional interactive picker form. This API deliberately implements
only the bounded explicit-ID path, not every native selector form.

```clojure
{:resume "c5bcce9c-3562-4d6f-b665-447d9b410333"}
```

Fresh and resume UUID syntax use the same internal validator, with existing print
UUID behavior unchanged. Shared print session-combination validation receives resume
as request-level session context; its diagnostic key is remapped to `:resume` for
this top-level API. Resume plus `:session-id` conflicts even for identical IDs before
launch: kind unsupported-configuration, root path[], reason conflicting-option,
keys session-id/resume/fork-session. Fork remains unsupported here, so this checkpoint
allows neither fresh-plus-resume nor fork selection. Latest/from-PR/raw overrides
remain outside the typed duplex surface.

The explicit resumed ID feeds the same requested-session-id intent slot as fresh
selection. Observed state stays nil until matching root init, case-insensitive against
intent and native spelling preserved. Mismatch/invalid/missing root identity retains
existing failure/closure; no requested ID substitutes for missing context. Changed init
identity still follows the existing strict rule. Sequential turns use the observed
context, with no ID injection into user messages or local retry/fallback.

No saved-history lookup, reconstruction, name resolution, availability check or native
resume fallback is performed by Clajent. Matching observed ID is identity evidence;
it does not prove copied/loaded history, durable persistence or absence of native
fallback effects. No extra conflict is invented with no-session-persistence: this flag
requests future native history behavior without establishing whether prior state loads.
Inspection remains after write admission and may follow prompt delivery.

Synthetic checks cover exact argv, selector conflict/UUID boundaries, case-preserved
observations, false/true persistence intent, sequential literal inputs, mismatch/missing/
changed-init closure and stopped children. Current default/fresh and shared print tests
pass on both runtimes. A separately gated Babashka live probe now passes immediate
close/resume token recall: two distinct owned children, same observed session, random
token in first prompt only, both stopped. See LIVE-TESTS.md for exact evidence. This
validates that toy native history path, not generalized durability or fallback behavior.


## Native interrupt/reuse evidence

A separately gated Babashka native probe observed root partial text on an active turn,
sent the typed interrupt, received its correlated acknowledgment and awaited the scoped
root terminal: error_during_execution/is_error=true, projected failed. A subsequent
marker turn completed at index1 with the same session on that connection. The child
then closed/stopped, disposable cwd empty. See LIVE-TESTS.md for the exact run/settings.
This establishes the observed BB text interrupt/settlement/reuse subset. Acknowledgment
alone is not completion; terminal status is preserved rather than relabeled. It does
not prove tool termination, permission behavior, steering or descendant cleanup. JVM
native control testing remains separate. Synthetic harnesses exercise ack-only timeout
blocking reuse and completion-before-control failure without retry.


Native immediate close/resume token recall now has scoped JVM and Babashka evidence.
The live harness retains per-child success/failure stages and requires stopped distinct
positive PIDs, matching observed session and exact token recall (second prompt omits it).
Requested model/settings remain separate from reported init and terminal usage/cost
metadata; resumed aggregate counters must not be added to earlier counters. See
[native coverage](NATIVE-COVERAGE.md) and [bounded live evidence](LIVE-TESTS.md) for
remaining JVM interrupt, durability and descendant limits.


Native controlled interrupt/root-error-settlement/reuse now has JVM and BB observations.
The bounded probe rejects natural-success or unrelated-error terminals after an ack,
then requires native root-success marker reuse on the same connection/session at the
next local index. Claude raw error status remains failed; it is not converted into a
Codex-style native interrupted state. Success traces and raw metadata stay local, and
zero interrupted-result accounting does not prove zero model activity or charges.


## Structured schema at launch

Optional `:json-schema` is a JSON-compatible string-keyed object or boolean using the same
root predicate as one-shot output-schema. It emits `--json-schema` with one JSON-encoded argv
value before process creation; absence omits, false/true/empty object retain presence.
Null/preencoded strings/file paths/records/non-JSON values reject before launch. NULs inside
schema strings are JSON escapes, not NUL argv bytes. Common opening uses
`:provider-options {:json-schema schema}`; schema change is not a per-turn operation.

This is requested launch intent only. The managed text projector is unchanged and still
requires terminal result text; raw structured_output evidence is not a supported normalized
structured answer. Scope-preserving extraction and public structured work contracts follow
separately. No schema semantics/reference resolution/local validation or provider effectiveness
is inferred. Shared spawn/one-shot defaults and exact native errors remain unchanged.


Native schema-requested turns now retain original successful root structured_output as :data
with presence (null/false/scalars/objects/arrays), and :text nil if the terminal has no text.
Missing requested field fails explicitly; malformed present text/provider failure cannot pass.
Without schema request, legacy text projection unchanged/unexpected structured field remains raw.
Raw schema is not added to snapshots. The common text waiter raises :structured-only-result for
structured-only completion without rewriting native status; separately typed structured API pending.
