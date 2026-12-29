# API reference

Contracts for the common turn API (`clajent.core`), its results and events, and lifecycle limits. The README has the overview and examples.

## Supported API and validation

Common requests accept only `:provider`, `:prompt`, `:cwd`, `:model`, `:session`,
`:output-schema`, `:timeout-ms`, `:idle-timeout-ms`, `:provider-options`, `:metadata`, and `:context`
(how much ambient context from the machine the turn sees; see
[CONTEXT-HERMETICITY.md](CONTEXT-HERMETICITY.md)). Optional
keys must be omitted instead of set to nil. `:session` contains exactly
`:provider` and `:id`, with the same provider as the request. Codex IDs must be
36-character hyphenated UUID strings, such as
`"019b1e96-6935-7a02-a61e-325504b0b832"` (illustrative). Uppercase hex is accepted;
names, compact/URN/braced UUIDs, whitespace, and nonstrings are rejected without
trimming or coercion. Claude's ID validation is unchanged. Metadata is an EDN
data map never sent to the CLI. `:output-schema` is a JSON Schema object or
boolean as JSON-compatible data (vectors for arrays, finite numbers). Object
keys are strings or keywords. Keyword keys and keyword values are written to
the CLI as strings (`{:type :object}` as `{"type":"object"}`, `:a/b` as
`"a/b"`), and an object with two keys that become the same string is rejected.
`:data` keeps string keys either way.

The optional second argument to `plan`, `start!`, and `run!` accepts only
`:binary`, `:on-event`, `:retain-events`, `:interrupt-grace-ms`, `:track-descendants?`,
`:frame-limit-bytes` (the stdout frame limit below, an integer from 1,024 to
268,435,456), and `:extra-env`. `:extra-env` is a map of variable name to
string value added to the environment the child inherits (on top of a prepared
turn's `:child-env`), for example a caller's run or task id. A plan lists its
names under `:extra-env`, never the values; a hermetic `:context` turn rejects
it, since that turn chooses its own environment. Binary overrides make deployment and deterministic
testing possible. No shell is used; even a Unicode, multiline prompt beginning
with `--` is stdin data. Unknown, conflicting, cross-provider, or wrongly typed
settings throw `ex-info` before launch. Plans include argv, cwd, stdin and named
temporary artifact placeholders; they do not prove authentication or capability.

A trusted CLI adapter that already computes a provider's complete ordered argv
and child environment can call `core/plan-prepared` or `core/start-prepared!`.
Both take the ordinary typed request, a launch map and optional execution
options.

```clojure
(def launch {:argv ["exec" "--json" "--output-last-message" "{clajent:last-message}" "-"]
             :env {"HOME" "/srv/agent" "PATH" "/usr/bin:/bin"}})
(def turn (core/start-prepared! {:provider :codex :cwd "/srv/project" :prompt "Summarize the README"}
                                launch {:binary "/opt/bin/codex"}))
@turn
```

The adapter selects the native switches and enforces its policy. Clajent passes
the vector directly to the executable, preserving repeated switches and empty arguments.
Keep this host-only input separate from user-provided request arguments. The
request still supplies stdin, timeout, expected session identity, typed provider
settings validation, and decoding. Use `:binary` with an absolute path for
predictable executable selection. `:env` completely replaces inherited
variables (an empty map clears them). The plan lists environment variable names.

For Codex supply exactly one `--output-last-message` followed by
`{clajent:last-message}`. A Codex request with `:output-schema` also requires
`--output-schema` followed by `{clajent:output-schema}`. Clajent creates the
files at launch, substitutes the operand paths and removes them on completion.
A prepared invocation cannot also request hermetic context, which constructs
its own argv, artifacts and environment. The trusted adapter can supply an opaque
Codex resume selector. Clajent checks the reported thread ID against the request,
comparing opaque IDs case-sensitively. A different identity fails the turn.
Ordinary `start!` takes UUID selectors. Prepared
handles use the same `snapshot`, `events`, `cancel!` and deref operations.

Native options use native **string** enum values. Claude exposes its expanded
print-runner settings; Codex adds typed exec settings in verified checkpoints:

| Provider | Supported options |
| --- | --- |
| Claude | System/subagent prompts and files, effort/budgets, tools and permission patterns, MCP/settings/agents/plugins, explicit session selection/forking, worktrees, event/debug controls, and fixed-transport assertions; [full types and mappings](CLAUDE-OPTIONS.md) |
| Codex | Sandbox/approval policies, automatic review, full-auto compatibility, rollout budgets, ordered config overrides, reasoning effort/summary, verbosity, web search, profiles, OSS/local providers, added directories, color, images, feature flags, configuration loading, ephemeral turns, worktree/thread settings, and transport assertions; [types, resume restrictions, and remaining scope](CODEX-OPTIONS.md) |

The library exposes these controls without choosing a permission policy for
the caller. Codex sandbox and approval settings use `-c` configuration arguments
on both fresh and resumed turns. Schema and model settings also survive resume.
Codex `:reasoning-effort`, `:reasoning-summary`, `:verbosity`, and `:web-search`
also use typed string `-c` settings on both paths. Effort accepts native custom
strings; the model determines which it supports. Omitting `:web-search` keeps
native configuration, while `"disabled"` explicitly requests disabled search.
Native full-access permissions can promote `"cached"` search to `"live"`; these
settings do not guarantee cache-only networking or exact values sent to a model.
There are no boolean search aliases or shared top-level reasoning settings.
Codex profiles, OSS/local-provider selection, added directories, and color use
parent exec flags before `resume`, so they also work on continuation. A local
provider requires `:oss true`; a profile conflicts with `:ignore-user-config true`.
Added directories do not make a read-only sandbox writable. Planning does not
read profile files or inspect the added directories.

Codex `:approve-for-me true` requests native automatic approval review with
on-request approvals and workspace-write sandboxing on both fresh and resumed
turns. `:full-auto true` is a sandbox-only compatibility option; it emits
workspace-write once without changing approval policy. Contradictory explicit
sandbox/approval settings and bypass mode fail before launch.
Claude controls stay in `:provider-options` on common requests; there are no
shared top-level effort/system-prompt/permission fields. For example:

```clojure
(agent/plan
 (assoc request :provider-options
        {:tools [] :permission-mode "dontAsk" :max-turns 3
         :effort "low" :append-system-prompt "Answer concisely."
         :prompt-suggestions false}))
```

Plans and synthetic fixtures verify the new parameter mappings; the expanded
surface has not been individually live-tested. Native settings can change tools,
auth behavior, integrations, and filesystem use. See the option reference for
dependencies, conflicts, and current Claude 2.1.296 limitations.

Native entry points use flat maps:

```clojure
(require '[clajent.claude :as claude] '[clajent.codex :as codex])
;; These forms launch new real turns when evaluated.
(claude/query! {:prompt "..." :cwd "/absolute/project"
                :tools [] :permission-mode "dontAsk"})
(codex/exec! {:prompt "..." :cwd "/absolute/project"
              :sandbox "read-only" :approval-policy "never"})
```

Both accept `:prompt`, `:cwd`, optional `:model`, `:resume` (Codex requires the
same hyphenated UUID string as common `:session`),
`:timeout-ms`, `:idle-timeout-ms`, `:metadata`, and their listed native controls. Claude's schema
key is `:json-schema`; Codex's is `:output-schema`. The second map accepts the
same host settings; native callbacks receive raw string-keyed JSON events.
Claude additionally supports explicit `:continue-session true`. It conflicts
with exact resume and is never selected implicitly. `:from-pr` is rejected because
the current CLI only performs PR-linked session lookup in its interactive path.
Native `:session-id` requires a UUID; combining it with a selected
conversation requires `:fork-session true`. Observing a session ID when
`:no-session-persistence` is enabled does not promise future resumability.
Native results include `:terminal`, `:exit-code`, `:stderr`, `:diagnostics`, and
lifecycle fields. Claude also exposes `:session-id` and its raw terminal as `:result`; Codex
exposes `:thread-id` and `:last-message`. The evidence/parser is shared with the
common API. Neither native API promises full CLI coverage.

Codex also accepts a typed `:rollout-budget` map with a required positive
`:limit-tokens`, optional reminder thresholds and optional nonnegative weights.
It emits the same native config on fresh and resumed turns and rejects feature
toggles that would replace the map. Native accounting units and response-boundary
overshoot make this distinct from a hard token or cost ceiling; see the parameter
reference for fields and defaults.

Codex `:config-overrides` accepts ordered raw `key=value` strings with bare dotted
keys. Native parses the values; Clajent preserves entries and rejects duplicates,
parent/child overlaps and overlap with common or selected typed settings. It
provides no arbitrary argv or config-map serializer. See the parameter reference
for key syntax and ownership rules.

Codex `:fork-from` selects an explicit source UUID through `exec fork` and conflicts
with native resume/common session. Put it in the native flat map or common
provider options. Completion requires a valid distinct observed child UUID,
which is returned as the session/thread ID and can be resumed. JSONL omits fork
ancestry, so this validates child identity without claiming copied-history proof.

## Results, events, and errors

Common result fields include `:run-id`, `:provider`, `:status`, `:text`,
`:session`, `:usage`, `:context-size`, `:cost-usd`, `:duration-ms`, `:schema-validation`, `:error`,
and `:native`, and `:context` when the request had one. Runtime failures resolve terminal maps with partial evidence.

`:context-size` is the conversation's size at the end of the turn,
`{:tokens n}`, with `:window` when the provider names the model's context
window, or nil when unknown. It is not `:usage`, which adds up every model
call in the turn. Claude's comes from the last root assistant message's usage
(input, cache read, cache creation and output tokens). Codex's comes from the
last `token_count` event its session rollout recorded for the turn
(`last_token_usage` and `model_context_window`), since `codex exec --json`
reports only the summed usage.
Statuses are `:completed`, `:failed`, `:cancelled`, and `:timed-out`.

`:completed` means the provider completed a turn. It does not prove the task
was performed correctly. Claude's terminal result overrides narration; Codex's
isolated last-message file overrides progress messages. Exit zero alone cannot
produce success. Malformed event JSON, invalid/missing terminal evidence, and
missing/invalid requested structured output are explicit failures. Unknown
valid events remain observable. Unknown usage/cost is nil; no estimated prices
or universal token totals are invented.

A Claude print invocation that continues after a background task emits more
than one root `result`. The last one is terminal; earlier ones are kept in
`:native :intermediate-results`, and `:usage` sums each count that every
result reports (a count any segment leaves out is unknown and omitted). Event
callbacks see each result as it arrives, so a continued invocation produces a
`:run-state` of `:completed` or `:failed`, then `:running` again, then the final
state. The handle's result is authoritative; do not treat the first terminal
`:run-state` as the end. See
[CLAUDE-OPTIONS.md](CLAUDE-OPTIONS.md#continuation-after-background-tasks).

Codex continuation additionally requires `thread.started` to report the requested
UUID, compared case-insensitively. Missing or mismatched identity makes an
otherwise successful turn fail with `:protocol`; raw evidence and any observed
UUID remain available, and the requested ID is never substituted for observation.
This avoids treating native name lookup's fresh-thread fallback as successful
continuation. It verifies completion, not policy enforcement or cancellation
before effects. The version-matched source and fixture-only verification limits
are in [CODEX-OPTIONS.md](CODEX-OPTIONS.md).

`:data` is present only when structured output was obtained or decoded. A
present `:data nil` means JSON null; absent `:data` means unavailable. Use
`contains?`. Provider JSON keys and generated object keys remain strings;
Clajent's own keys are keywords. Requests, results, and reports round-trip as EDN.

`:schema-validation` is `:not-requested` or `:not-performed`. Provider schema
submission and JSON decoding are **not** independent JSON Schema validation.

Public error kinds include `:invalid-input` and `:unsupported-configuration`
(thrown before launch), and `:executable`, `:transport`, `:provider`, `:protocol`,
`:decode`, `:output-limit`, `:timeout`, `:cancelled` in runtime results. Native failure details
remain in `:native`; arbitrary prose is not classified into authentication codes.

Five runtime kinds narrow `:provider` from structured native fields only, never
from message text. Each is a failure: the result has `:status :failed`.

- `:max-turns`: Claude result subtype `error_max_turns`.
- `:max-budget`: Claude result subtype `error_max_budget_usd`.
- `:invalid-schema`: a Codex `turn.failed` or `error` event whose message
  decodes as a JSON API error with `error.code` `invalid_json_schema`.
- `:capacity`: the provider is rate limited or overloaded. For Claude, a failed
  result with `api_error_status` 429, 503 or 529, or whose last root assistant
  message has `error` `rate_limit` or `overloaded`. For Codex, a `turn.failed`
  or `error` event whose message decodes as a JSON API error with `status` 429,
  503 or 529 or `error.code` `server_is_overloaded` or `rate_limit_exceeded`.
  Codex exec JSONL carries no other error code, so a Codex capacity failure
  reported only as text (such as "Selected model is at capacity") stays
  `:provider`. Session errors use `:capacity` for local queue bounds; that is a
  different surface.
- `:usage-limit`: the account's provider usage limit is reached, so the turn
  stopped before it finished and cannot continue until the limit resets. It
  outranks `:capacity`, so the `error` `rate_limit` and `api_error_status` 429
  of the same Claude turn do not make it `:capacity`.
  - Claude: a failed result with `api_error` `usage_limit_reached`, or whose
    last root assistant message has `api_error` `usage_limit_reached` (Claude
    Code sends a `<synthetic>` assistant message with it), or after a root
    `rate_limit_event` whose `rate_limit_info.status` is `rejected` (a later
    event replaces an earlier one) and that does not say overage covers it:
    with `isUsingOverage` true or `overageStatus` `allowed` or
    `allowed_warning`, the turn goes on, and a later failure keeps its own
    kind. `:resets-at` and `:limit-type` come from
    the `rate_limit_info` in the assistant message's `api_error_params`, else
    from a rejected `rate_limit_event`: `resetsAt` and `rateLimitType` (such
    as `"five_hour"` or `"seven_day"`, copied as is). `:native :rate-limit`
    holds that `rate_limit_info`, or the last root `rate_limit_event`'s.
  - Codex: `codex exec --json` reports the error as message text only
    ("You've hit your usage limit..."). The failed turn's own record in its
    session rollout, the `task_complete` event's `error`, has
    `codex_error_info` `usage_limit_exceeded`. For a failed Codex turn,
    clajent reads that record from `CODEX_HOME/sessions/YYYY/MM/DD/`
    (`CODEX_HOME` of the parent environment, default `~/.codex`; a hermetic
    turn's generated home links `sessions/` to it), finding the rollout by
    the turn's thread id, and keeps it as `:native :turn-error`. The record
    of an earlier turn (one that started before the invocation) and a
    compressed rollout are not read.
    `codex_error_info` on a `turn.failed` or `error` event counts too, as
    does a message that decodes as a JSON API error with `error.type` or
    `error.code` `usage_limit_reached` (with `error.resets_at`). Codex gives
    the reset time only in the message text, which is not parsed, so a Codex
    `:usage-limit` usually has no `:resets-at`. Without the rollout's record
    the message stays `:provider`. A usage limit from any of these, the
    `turn.failed` event, the last `error` event or the rollout's record,
    outranks the kind the others give, such as `:capacity` for a 429 or 503
    document.

  `:resets-at` is an ISO-8601 instant string such as
  `"2026-10-29T20:00:00Z"`, present only when the provider gave the reset
  time as Unix seconds.

Claude failures keep `:native-subtype`, and the native terminal or error event
stays in `:native`. `:native-subtype` is the `subtype` of Claude's own result
event, copied as is. Claude can report `"success"` there with `is_error` true,
for example when sign-in fails, so `:status :failed` next to
`:native-subtype "success"` is expected; `:status` and `:error :kind` are the
library's outcome. Other subtypes and codes remain `:provider`. Claude duplex
session turns are unchanged and still report `:provider` with `:native-subtype`.

Common callbacks receive `{:run-id ... :provider ... :type ... :data ...
:native ...}`. Types are `:run-state`, `:message`, `:tool`, and `:unknown`; this
is intentionally loose correspondence between native event systems. Provider
terminal events can precede process exit: the handle's result is authoritative
for the library outcome.

Every turn also keeps an event log on its handle, so a turn started without
`:on-event` can be read while it runs or after it ends. `events` returns the
logged events after a cursor (default 0), oldest first, each the callback map
plus `:cursor` (1 for the turn's first event):

```clojure
(agent/events turn)
;; => {:events [{:cursor 1 :run-id ... :provider :claude :type :run-state ...} ...]
;;     :next-cursor 4 :closed? true :dropped 0 :truncated 0
;;     :limit 256 :string-limit 4096}
(agent/events turn 4)  ; only events after cursor 4
```

Pass `:next-cursor` back to read only newer events; once `:closed?` is true the
turn adds no more. The log keeps the last 256 events. `:dropped` counts the
older ones it removed, so a first event whose `:cursor` is more than the cursor
asked for plus one means the events between were dropped. As with
`:retain-events`, strings longer than 4096 characters are cut to their first
4096, and `:truncated` counts the logged events that had a string cut. A cursor
beyond `:next-cursor` throws `:invalid-input`. The log is not part of the
result; use `:retain-events` to keep events in the result. No unbounded event
history is retained.

Live integration tests are opt-in: `CLAJENT_LIVE_TESTS=1 bb test:live` or
`CLAJENT_LIVE_TESTS=1 clojure -Srepro -M:live` makes two fresh paid provider turns.
Managed duplex and app-server controls beyond basic turns are covered by fixtures;
see [live tests](LIVE-TESTS.md) and [native coverage](NATIVE-COVERAGE.md).

## Lifecycle limits

One worker owns each invocation; stream draining and stdin writing use separate
daemon threads. Per-invocation files are deleted on completion, and cleanup
failures become diagnostics. There is no global run registry. Snapshots retain
compact progress; partial text is capped at 8 KiB, stderr at 16 KiB, and callback
diagnostics at the last 16 entries. Stdout frames and Codex final-message files
have separate raw-byte caps as described below.

Handles use built-in promises in both runtimes. Their metadata and delivery are
private implementation details: use only deref, timed deref, `realized?`,
`snapshot`, `events`, and `cancel!`. Use `snapshot` for a bounded printable view; printing a
realized promise directly can print its full result.

Print-turn snapshots include `:progress :last-event-ms`: milliseconds since the
last accepted event, or since the turn started if none has arrived. It grows
while the provider is silent and resets on each event; final snapshots freeze it.
Owned session turn snapshots expose `:last-event-ms` beside `:event-count` once
the turn starts (queued turns have no clock yet).

The optional positive integer `:idle-timeout-ms` stops a print turn when no event
has arrived for that many milliseconds, including the wait for its first event.
The clock starts when the child is launched, not during artifact or Codex-home
preparation, and it never overwrites a turn that already has its terminal event
or whose child has exited. Only provider events on stdout count; stderr output
does not reset it. It uses the same process cleanup as `:timeout-ms`, returning
`:status :timed-out` with `:error :kind :idle-timeout` and its own message; when
both timeouts are set, the earlier one wins with its own error kind. Owned session
turns have no invocation deadline path: `:idle-timeout-ms` on one is rejected with
an `:invalid-input` error, and an expiring `await-turn` still does not cancel them.
Delegation engine assignments and profiles may set `:idle-timeout-ms` (the MCP
spawn tool takes `idle_timeout_ms`); running inspect/list snapshots pass
`:last-event-ms` through `:progress`.

Callbacks run on one separate daemon observer thread per invocation, in admitted
FIFO order. A fixed queue holds at most 64 events; overflow drops the new callback
event while authoritative parsing continues. Keep callbacks quick when complete
observation matters. After execution/stream draining, quick callbacks get at most
100 ms of delivery grace (shortened by the invocation deadline); the queue then
closes and discards remaining unstarted events. Cancellation or failure skips this
extra grace. Backlog alone never fails or times out completed execution.

With a callback, snapshots expose `:observer` and terminal results retain the same
facts under `:native :observer` (native facades expose `:observer` directly):
`:capacity`, `:enqueued-count`, `:started-count`, `:completed-count`,
`:overflow-count`, `:discarded-count`, `:in-flight?` and `:closed?`. Started means
admitted under the closure gate; an admitted callback can enter or return after
closure. Final in-flight means unresolved at closure, not a later liveness probe.
Completed includes callbacks that threw; exceptions observed before closure add
bounded diagnostics and progress error counts. Later callback returns/errors
cannot mutate final results, diagnostics or snapshots. No new admission occurs
after closure. Queue capacity counts events, not heap bytes; stdout frames also
have the wire-byte limit below. Parsed values can use more memory than raw bytes.
An indefinitely blocked callback can leave its daemon observer alive after the
handle resolves. Clajent cannot revoke it or undo its external effects.

`:retain-events N` (a positive integer up to 10,000) keeps a bounded copy of the
turn's item events in the terminal result, independent of any callback. Codex
retains `item.completed` and `error` events: agent messages, reasoning, command
executions, file changes, MCP and other tool calls, as the CLI reports them.
Claude retains `assistant` and `user` records, which carry `tool_use` and
`tool_result` content, including subagent records tagged `parent_tool_use_id`.
Session start, streaming deltas, and the terminal event are not retained; the
terminal is already under `:native :terminal`. Retained events are the original
string-keyed maps with every string longer than 4096 characters cut to its first
4096. Retention keeps the first N qualifying events and counts the rest:

```clojure
(:native result)
;; => {... :events [{"type" "item.completed" "item" {...}} ...]
;;     :event-retention {:limit 200 :retained 12 :dropped 0
;;                       :truncated 1 :string-limit 4096}}
```

`:truncated` counts retained events with at least one cut string. Without
`:retain-events`, results have neither key. Native facades expose both keys at
the top level. This covers the CLI runners (`core`, `claude`, `codex`), not
owned app-server or duplex sessions.

Stdout frames are limited to 1 MiB (1,048,576 raw payload bytes) unless the
`:frame-limit-bytes` execution option sets another limit, excluding LF,
CR or CRLF delimiters. The reader checks before growing beyond that limit, so it
can reject an oversized unterminated frame without waiting for EOF or a newline.
Frames exactly at the limit remain valid; UTF-8 multibyte characters count by
encoded bytes. Empty frames and final unterminated frames retain the earlier
line-reader behavior and still go through strict JSON parsing.

An excess frame fails with `:kind :output-limit`, `:reason :frame-too-large`,
`:stream :stdout`, `:limit-bytes` and `:observed-bytes` (the first excess byte,
not a claimed total frame size). Oversized payloads are not copied into error data
or silently truncated into success. Previously accepted session/progress evidence
is preserved and the existing stop policy reaps the owned direct child. This is a
fixed host policy, not a native provider option. The fixed input buffer can read
ahead by up to 8 KiB; the cap bounds raw frame accumulation, not total JSON parser
heap, aggregate event volume or final-message artifact size. UTF-8 decoding behavior
is unchanged; JSON syntax/envelope validation follows bounded framing.

Codex final-message files also have a fixed 1 MiB raw-byte limit, applied during
reading before answer decoding. Unlike frame delimiters, every file byte counts.
A growing file cannot bypass the cap through a stale size check. The first excess
byte fails with `:kind :output-limit`, `:reason :artifact-too-large`,
`:artifact :last-message`, `:limit-bytes` and `:observed-bytes`; no oversized or
truncated answer becomes `:text`, `:data` or native `:last-message`. Native terminal,
observed session and earlier partial output remain available, and owned artifacts
are still cleaned. Plain and structured files exactly at the limit are accepted.

Only regular, non-symlink answer artifacts are read; the open also uses
`NOFOLLOW_LINKS`. Missing files, directories and preexisting symlinks supply no
answer and fail the existing completion contract. An I/O error while opening or
reading is a transport failure marked `:artifact :last-message`. Cleanup deletes
owned paths without following links. This is a read cap, not an atomic content
snapshot or a total parser-heap/aggregate-output bound. UTF-8 decoding stays as
before; structured JSON must still pass its separate decoding contract.

Fatal parsing, protocol-evidence or stream I/O failures signal the supervisor
immediately, stop the owned child and wait for its exit. The first failure
is retained under `:native :process-error`; earlier cancellation/deadline requests
keep their primary status. Accepted stdout evidence stops changing after the
failure. In-flight callbacks and descendant containment retain the limits above.

Deadlines cover the invocation, including draining, with small termination/drain
grace rather than hard real-time guarantees. After the child exits, each stream
gets 1,500 ms to drain. A stream still open then (a descendant inherited it and
outlived the child) fails the turn with `Timed out draining <stream>`, unless a
terminal event was accepted and the exit code was zero: then the stream is
closed, the result keeps its status, and `:native :diagnostics` gains
`{:kind :drain-timeout :stream :stdout}`. Cancellation requests resolve once
and stop the process and its visible descendants in three steps. First SIGINT,
the signal the CLIs handle as an interrupt, goes to the child and the descendants
visible then. Java has no SIGINT API, so this runs `kill -INT` on the pids; it is
skipped on Windows. The child gets `:interrupt-grace-ms` (an execution option,
0 to 60,000, default 2,000) to exit. Descendants are then listed again, so ones
started during the grace are included while the child is alive. Second, SIGTERM
(`destroy`) goes to the child and every known descendant still alive, with up to
500 ms to exit. Third, SIGKILL (`destroyForcibly`) goes to whatever remains, with
at most a further 1,000 ms wait for the child. This is best effort, not
process-group containment, recovery, or durable supervision: `ProcessBuilder`
cannot start a child in its own process group, and descendants that daemonize
or are orphaned before they are listed can escape.

For a one-shot turn, pass the boolean execution option `:track-descendants? true`
to sample descendants from launch through the provider's lifetime and interrupt
grace. This also works with `start-prepared!`. Tracking is off by default.
Clajent retains up to 256 PID and start-time identities per turn. On natural
exit as well as a stop, it sends TERM, then KILL if needed, to observed
descendants that still match. This sweep runs before waiting for pipe EOF.
Once the provider has exited, the sweep has its own grace periods (250 ms for
TERM and 500 ms for KILL). Its time counts toward `:duration-ms` and is
excluded from the invocation deadline.

Read `(get-in @turn [:native :process :cleanup])` for the final result.
`:observed` counts retained identities. `:surviving-pids` lists those still
seen alive and includes the provider if it survived. Java can report an
unreaped zombie as alive. When available, `:unverified-pids`,
`:inspection-failed?`, `:tracking-limited?` and `:signal-failed?` describe gaps.
A launched provider always gives `:confirmed false` with this tracker. Even an
empty final list cannot account for a child that reparented between samples.
A turn that never launched gives `:confirmed true`. The final snapshot exposes
the same report under `[:process :cleanup]`.

One JVM shutdown hook, installed on the first `start!`, runs the same sequence for
every handle still running when the host exits (normal exit, SIGINT, SIGTERM).
Handles leave the hook's set when they finish. Such stops report status
`:cancelled` with process `:stop-reason :host-shutdown`. After stopping a
turn's child, the hook also waits, for up to 3 seconds per handle, for the turn's
cleanup (per-invocation artifact files, a generated Codex home and the Codex auth
restore), so these are done before the host exits. Owned sessions are
covered too: each open connection is closed (stdin closed, then its child
terminated and killed, as `session/close!` does) and its generated context
directory and Codex home are released. SIGKILL of the host, or
the host dying without running shutdown hooks, still leaves the provider running.

Snapshots expose live `:elapsed-ms`, transient `:stopping` status, and a compact
`:process` map: PID, lifecycle phase, last observed liveness, stop reason and exit
code where available. Terminal results retain the same process facts under
`:native :process` (native facades expose `:process` directly); final snapshots
freeze elapsed time to result duration. Stop outcomes are `:already-exited`,
`:exited-after-interrupt`, `:exited-after-terminate`, `:forced` (force was
requested), or `:still-alive`. Stop facts also record `:interrupted?` (SIGINT was
sent), `:interrupt-grace-ms` and `:grace-ms`.
The latter also produces a cleanup diagnostic and `:stop-failed` phase. An exit
following normal termination does not prove provider-tool cleanup. Descendant
counts cover the pids seen across both enumerations, with nil for unavailable and zero for an empty
observed set. PID and liveness are facts, not evidence that a turn is busy or stuck.
Normal exit has no termination outcome; failed launch has a nil PID and
`:not-started` phase. Host termination may close stdio before cleanup output drains.

No library retry, automatic model/provider fallback, output coercion or repair
occurs. An explicit Claude `:fallback-model` delegates fallback to the native CLI.

Smallest next experiment: use this REPL against another fixed diff and add one
caller-owned acceptance check against observable evidence. Keep execution status,
local contract outcome, and human review quality as separate observations.

Live queue checks verify final answer markers, matching terminals and fresh empty
queue pages separately from receipts. Per-runtime coverage is in
[native coverage](NATIVE-COVERAGE.md).

Managed internal Codex turns also accept optional model, effort and summary overrides.
Omission and explicit null remain distinct on the wire; retained start parameters are
requested intent. See [managed parameter contracts](CODEX-APP-SERVER.md) for domains
and limits.

Managed Codex turns accept `:output-schema` as literal JSON data, preserving null and
boolean schema values. It uses the existing frame limits and retains requested intent;
local final-answer validation remains a separate caller step.

Managed turn cwd and sticky/per-turn service tiers have separate nullable mappings.
Requested native cwd remains separate from the connection's process cwd; no local path
resolution or inferred tier/cost effects are introduced.

Turn approval policy and reviewer overrides reuse thread policy validation, retaining
nullable turn intent and exact granular flags. These settings do not send approval
responses; pending requests still require explicit scoped decisions and expire normally.

## Conversations

`start!` and `run!` never continue a session on their own; a turn resumes one
only when its request has `:session`. `conversation` is the opt-in for a series
of turns in one native session, one process per turn (`clajent.session` keeps
one connection open instead):

```clojure
(def chat (agent/conversation (dissoc request :prompt)))
(:text @(agent/turn! chat "Pick a number from 1 to 10."))
(:text @(agent/turn! chat "Double it."))  ; resumes the first turn's session
```

`conversation` takes a request without `:prompt` and the execution options for
every turn, and validates both without reading files. A request without
`:session` is also validated as a resumed turn, so options that cannot be
combined with `:session`, such as Codex `:fork-from` or `:thread-source` and
Claude `:continue-session` or `:session-id` without `:fork-session`, are refused
by `conversation` rather than by the second turn. `turn!` starts a turn
with that request, the prompt, and the session the previous turn's result
reports, whatever its status, and returns the turn's handle. A resumed Claude
turn can report a new session; the next turn resumes that one. The first turn
resumes the request's `:session` if it has one. Each turn is validated as
`start!` validates, and a turn that fails validation leaves the conversation
unchanged.

`turn!` throws `:kind :turn-running` while the previous turn has not finished,
and `:kind :missing-session` (with the previous turn's `:run-id` and `:status`)
when it finished without a session, for example when its executable was not
found. It throws `:kind :session-mismatch` (with `:run-id`, `:status` and the
result's `[:native :session-error]` as `:session-error`) when a resumed Codex
turn reported a thread other than the one it resumed; that result's `:session`
is the other thread, which the conversation does not follow. To go on from an
earlier turn, start a new conversation whose request has that turn's `:session`.

## Managed connections

The Codex app-server and Claude stream-json duplex connections behind
`clajent.session` are documented in [CODEX-APP-SERVER.md](CODEX-APP-SERVER.md)
and [CLAUDE-DUPLEX.md](CLAUDE-DUPLEX.md): framing, request routing, owned stdio,
thread and turn parameters, interrupts, approvals, queues, and their limits.

## Listing runs

`clajent.mcp.engine/runs` and the `runs` MCP tool list delegated runs as compact
summaries; `inspect` has a run's result text, saved session and live progress.
A row is `{:run :session :state :provider :recipe :cwd :project-cwd :started-at
:owner :worktree}`: `:cwd` is where the run executes (a worktree run's worktree),
`:project-cwd` the project it belongs to (the repository for a worktree run, so a
checkout's view includes its worktrees), `:owner` is `{:pid}`, and `:worktree` is
`{:branch}`. A finished row also has `:finished-at` and `:outcome`. Over MCP the
keys are snake_case and the result is `{:runs [...]}`.

Options (tool parameters in snake_case):

- `:state`: `starting`, `running` or `finished`; `active` means the first two.
- `:since`: an ISO-8601 instant; runs started at or after it.
- `:recipe`: a recipe name.
- `:cwd`: runs executing in a directory or under it.
- `:project`: runs of a project, a checkout and its worktrees.
- `:all-projects` (`all_projects`): every project.
- `:limit`: default 50, at most 500; more is refused.

Directory filters match whole path components, so `/a/b` covers `/a/b/c` but not
`/a/bc`. Rows are newest first by start time, compared as instants, with ties
broken by the run number and then the id.

Scope: `:project` defaults to the engine's `:default-cwd` (the MCP part's). With
no default, one of `:project`, `:cwd` or `:all-projects` is required;
`:all-projects` removes the default and cannot be combined with `:project`.

With a store, rows are those of every engine sharing it. Running rows in scope
whose owner's process is gone are recorded as lost (outcome `lost`) before the
state filter and the limit apply, so a dead owner never reads as running and does
not drop out of a finished query. The process checks run outside any store
transaction; the transition is `store/lose-run!`, guarded on the run still
running under the observed owner, which releases only that run's hold on its
session and leaves the session's history (last run, native session id, context
size) alone. Startup recovery, `inspect`, `wait` and listing all use it. Rows
come from the store's records, not from re-validating the session, so a run whose
directory or worktree has been removed is still listed. Without a store, the
engine lists its own retained runs; queued spawns, which are not admitted, are
not listed.

`store/runs` takes `:state`, `:cwd`, `:project`, `:since`, `:recipe` and `:limit`
and returns records in the shape of `store/run`, which now has `:finished-at`,
`:cwd` and `:project-cwd`. The SQLite store keeps cwd, project and recipe name in
scalar columns beside the EDN; databases from earlier releases get the columns
and a backfill from their session configurations (a worktree session's project
is its recorded repository) and recipes when opened. A custom `Store` must
implement `runs`, `lose-run!` and `request-cancel!`.

## Interrupting a run across servers

`clajent.mcp.engine/interrupt` (the `interrupt` tool) cancels a run of another
engine sharing the store. Cancellation stays cooperative and owner-executed:
`store/request-cancel!` atomically records `{:id :at :by}` on the run row, only
while the run is running, and keeps the first request when several are made. The
run's own engine sees it within about 250 ms (`cancel-poll-ms`, checked by the
run's completion future) and cancels the handle itself; no engine ever signals
another engine's pid, which may own several runs. For its own run the engine
cancels at once, as before. For another engine's run, `interrupt` waits in the
store for `interrupt-settle-ms` and returns the snapshot with `:settlement`:
`"confirmed"` when the run was seen finished, whatever its outcome (a request
racing normal completion keeps the actual result, including success), or
`"unconfirmed"` when it was recorded but settlement was not seen in time.

Snapshots and `runs` rows carry `:cancellation {:id :at :by {:pid}}` once a
request was made, read from the store's row so a completion race cannot hide it.
Owners record `:control 1` in their owner map; interrupting a run whose owner
lacks it (an older release) is refused. The SQLite store adds a `cancellation`
column to databases from earlier releases when opened.

## Runs that outlive their server (detached)

`:detached true` on `clajent.mcp.engine/spawn` or `follow-up` runs the turn in a
worker process of its own, so it survives the server that started it. It is run
metadata like `:recipe`, not session configuration or affinity input. Ordinary
runs still end with their server. A detached run needs a store another process
can open (`store/reopen-spec`: SQLite with an absolute `:db` and `:pod`; the memory
store returns nil) and the engine's `:launcher`, `(fn [spec-ref] ...)`, supplied
by the embedding application. Without both, or with execution options or an
assignment that are not plain data (callbacks), it is refused. The library does
not embed a runtime command or discover a classpath: the launcher uses the
application's pinned version, must start the worker detached from the caller's
process group (a plain `ProcessBuilder` child cannot) with closed stdin and
redirected output, and call `clajent.mcp.worker/-main` with
`--store <EDN> --run <id> --token <token>`, or `clajent.mcp.worker/run!`.
`clajent.internal.detached/launcher` is a reference launcher for POSIX platforms
(below).

Launch sequence: the assignment is validated and resolved exactly as for an
ordinary spawn (provider choice, rendered prompt, resume source, worktree and
affinity rules) and frozen into a versioned EDN execution specification;
`store/put-starting!` records the run in state `"starting"` with a ticket
`{:token :expires-at :spec}` and the launching process's identity, atomically with
the session reservation (the hold is marked `:starting`, so not even the launching
engine's same-instance shortcut takes it); the launcher receives only references,
`{:store reopen-spec :run id :token token}`, never the prompt. The worker opens
its own store connection and `store/claim-launch!` moves the row to `"running"`
under the worker's owner, only when the token matches and the ticket
(`:launch-expiry-ms`, default 30 s) has not expired; a duplicate or late claim
starts no provider. `store/expire-launch!` fails an unclaimed expired run, found
by `inspect`, `wait`, `runs` or a late worker; `fail-launch!` settles a launcher
that threw. The launching engine never relaunches and holds no handle for the run:
`wait`, `inspect`, `runs` and `interrupt` reach it through the store, `"starting"`
counts as unfinished, reconciliation never marks it lost before expiry, and
`close!` leaves it and its worker alone. The worker then runs the turn through the
ordinary path (cancellation polling, worktree settlement, health recording,
terminal persistence) and exits only once its terminal result is committed,
after bounded retries; a failed write is reported on stderr and exits nonzero,
and the provider is never rerun to recover it. A detached run at a usage limit
fails and records the provider mark; it does not wait. SQLite databases from earlier
releases gain the ticket columns when opened.

### Ownership, the reference launcher and what survives

A detached run is owned by its worker: from the claim on, the run's owner is the
worker process, not the server that started it. Until the claim the run is
`"starting"` and the owner is the starting server; `runs` and snapshots show
`:detached true`. Any server sharing the store can `wait` on, `inspect` or
`interrupt` it; an interrupt is a cancellation request in the store (see above)
that the worker's polling carries out, so the run ends `cancelled` however far
away the interrupting server is. An interrupt of a `"starting"` run waits for the
claim like any request.

`(clajent.internal.detached/launcher {:command [...] :log-dir dir})` returns a
`:launcher` for the engine. `:command` is the worker's command as a vector of
strings, the application's pinned runtime (for example
`["bb" "-cp" "src" "-m" "clajent.mcp.worker"]`); the launcher appends `--store
<reopen spec as EDN> --run <id> --token <token>`. The arguments are a vector
handed to the operating system, never a shell string. The worker gets its own
session with `setsid` when the platform has one (Linux); on macOS, which has
none, it is started through `/bin/sh` with job control (`set -m`) as a
background job, which gives it a process group of its own and leaves it without
a parent (the command reaches the shell as positional parameters). Its stdin is
`/dev/null` and its stdout and stderr are appended to `<log-dir>/<run>.log`,
created with mode 0600. The launcher returns once the process has started, it
does not wait for the claim, and it throws when the process cannot be started or
on a platform that is not POSIX (Windows).

What survives: the starting server's exit, however it happens (`close!` leaves
the run alone), and signals sent to that server's process group. What does not:
a machine reboot, or a worker that is killed. Such a run reads as `lost` once its
owner is gone, and is never replayed; the provider is not rerun to recover it. A
run whose worker never claimed it within `:launch-expiry-ms` fails instead.

In `clajent.mcp`, `spawn` and `follow_up` take a boolean `detached`, and `part`
takes `:launcher` and passes it to the engine. Recipes (`clajent.mcp.recipe`)
take a boolean `detached` override: the MCP argument `detached`, and on a command
line the flag `--detached` with no value. A detached `recipe/run!` prints the
run reference on stdout and returns the starting snapshot instead of waiting.
