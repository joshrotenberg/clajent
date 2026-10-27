# Clajent build checkpoints

## Cadence and scope

The user requested one small, verifiable chunk per 15-minute interval, followed
by a structured status: done, next, decisions, blockers, and a representative
code snippet. The heartbeat `clajent-15-minute-build-cadence` is active in this
chat, created October 12, 2026 at 07:17 PDT. Its first scheduled follow-up is
approximately 07:32 PDT. Timing is scheduler-driven, not a hard real-time deadline.

Work order: stabilize both native runners and their parameter sets; verify process
management and visibility; add native live-control/queue capabilities with honest
transport distinctions; then harden the common interface and request/response
contracts using Due as a reference. Application ideas await the user's direction.
Preserve one shared JVM Clojure/Babashka API and implementation where possible.

The original three-call approval was used. October12 standing authorization now
allows bounded integration tests on both providers; see LIVE-TESTS.md. Regular checks
remain synthetic, with explicit opt-in periodic native runs and no automatic retry.
This supersedes the old testing cap, not authorization for unrelated delegation.

The latest supplied AGENTS instructions require Due exclusively for delegated model
work; direct caller implementation remains allowed. That supersedes the earlier
conditional native-subagent fallback. No delegation or Due execution is needed for
these runner integration probes, and they create no Due trial findings.

## Git workflow — adopted October 12

Remote origin is the verified private joshrotenberg/clajent repository; it had no
branches when adopted. Saved the tested checkpoint48 baseline on main as15345a4 and
pushed it. Local caches, nREPL port, generated outputs and work scratch stay ignored.
Imported linter caches are ignored; source/docs/examples/tests are tracked.

Use milestone branches with one focused verified commit per interval. Push each
checkpoint branch commit; merge a completed green milestone with --no-ff into main
and push main. Start a new branch for the next milestone. No force-push, reset or
rewriting user commits. Preserve user edits and inspect status before staging.
The first milestone branch native-runner-stabilization completed at658e62d and merged
to main as2681804; both were pushed. The following native-continuation-controls milestone now completes the Claude
close/resume and interrupt/reuse subset. The native-codex-controls milestone completes JVM steer/effect/reuse and BB
interrupt/settlement/reuse. Active next branch: native-codex-queues,
created/tracked from its green merge. The merged trees are identical to the tested
checkpoint trees. The first milestone covers explicit bare mode, fresh identity and
the smoke foundation; the second covers exact Claude resume/recall and interrupt/reuse.
Subsequent milestones can remain small instead of waiting for every experimental capability. Document fixture-only
limits when merging; a merge does not establish live provider validation.

The heartbeat now preserves this workflow and the data-contract direction in
DATA-CONTRACTS.md. Optional Malli checks run when that pilot changes, alongside
normal JVM/Babashka checks. Main receives each completed milestone through a merge commit. Live evidence remains
scoped to the recorded group; broader native behavior is not implied by a merge.

## Completed checkpoint — October 12, 2026, first interval

Implemented the first Codex parameter group in `internal/codex_options.clj`,
routed through both native `codex/exec!` and common execution:

- Images; enabled/disabled features; strict config, Git-check and configuration
  loading switches; ephemeral mode; worktree and thread-source controls;
  Cyber access program; explicit bypass flags; JSON/stdin transport assertions.
- Existing sandbox/approval settings retain their config-key mapping on fresh
  and resumed exec; unsupported or contradictory settings fail before launch.
- Reject ambiguous comma-containing image paths and protect the stdin marker
  from variadic image parsing with an explicit `--` separator.
- Worktree creation rejects resume, ephemeral, ignored user config, and explicitly
  disabled worktrees. Thread-source rejects resume because native ignores it.
- Native/common process fixtures verify argv, cwd, stdin, observed session and
  rejection-before-launch. Images are synthetic paths; no integration was invoked.

Evidence: Codex 0.162.0 installed help and version-matched upstream source;
Rust wrapper `8af7cfbd54d87a5812f33196ece369160caee9d2`; Elixir wrapper
`5a886b560cc0509294d179562ec31b5516ca2e7d`. See CODEX-OPTIONS.md.

Checkpoint complete at approximately 07:30 PDT. `clojure -Srepro -M:test` and
`bb test` each passed **94 tests / 1,396 assertions**, zero failures and zero
errors. The focused Codex options subset contains 11 tests / 250 assertions.
No live provider calls were made.

## Completed checkpoint — October 12, 2026, second interval

Codex continuation now requires a 36-character hyphenated UUID string in native
`:resume` and common `:session :id`. The native name lookup can return no match
and start a new thread; UUID selection takes the explicit resume path. Names,
compact UUIDs, URNs, braces, whitespace and UUID objects are rejected before
launch with `:invalid-input` / `:exact-session-required`. Case is preserved.

An otherwise successful resumed turn must report matching `thread.started`
identity, compared case-insensitively. Missing or different identity returns a
protocol failure with `:missing-session` or `:session-mismatch`. Observed identity,
terminal records and final text remain intact. Existing failures keep precedence;
identity diagnostics remain under `:native :session-error`. This is a completion
check, not early cancellation before native effects. Claude behavior is unchanged.

Pure tests cover input boundaries and failure precedence. Real synthetic process
tests cover rejection before spawn, fresh-to-resume identity reuse, uppercase
selection, missing/mismatched identity, and terminal snapshots through native,
common synchronous and common asynchronous entry points. Synthetic Codex toolbox
fixtures now use UUID IDs. References and examples document the stricter contract.

Checkpoint complete at approximately 07:40 PDT. `clojure -Srepro -M:test` and
`bb test` each passed **105 tests / 1,724 assertions**, zero failures and zero
errors. Independent read-only review found no actionable defects in validation,
identity preservation or error precedence. No live provider calls were made.

## Completed checkpoint — October 12, 2026, third interval

Added four typed Codex options on fresh and resumed turns: `:reasoning-effort`,
`:reasoning-summary`, `:verbosity`, and `:web-search`. Native flat options and
common `:provider-options` share validation and the same ordered string-valued
`-c` arguments. There are now 21 supported Codex provider options.

Reasoning effort is an open nonblank string because the installed native config
type supports custom model values. Closed enums cover summary, verbosity and
search. Omission emits no setting; `"disabled"` explicitly requests disabled
search. No new aliases, common top-level fields or raw config escape hatch were
added. Known/model-specific effort support and native normalization remain native.

String encoding preserves Unicode, slashes, quotes and controls as valid TOML
basic strings; invalid UTF-16 and NUL input is rejected. Stable config ordering
retains existing sandbox/approval mappings. Explicit web-search config takes
precedence over legacy search feature flags, without an invented local conflict.
The native turn resolver can promote even explicit cached search to live under
full-access permissions; documentation records this rather than promising
cache-only behavior. Summary/verbosity support remains model-dependent.

Evidence: the same Rust/Elixir wrapper revisions, installed Codex 0.162.0, and
version-matched config/protocol/session/client source. Pure tests cover enums,
custom values, ordering, omission and malformed inputs. Synthetic subprocesses
verify all four settings through native, common sync and common async paths for
fresh/resumed turns and rejection before spawn. An independent Python 3.13 TOML
parser roundtripped 37 generated string cases, including all accepted ASCII
control characters, DEL, supplementary Unicode, quotes and slashes.

Checkpoint complete at approximately 07:55 PDT. `clojure -Srepro -M:test` and
`bb test` each passed **113 tests / 1,966 assertions**, zero failures and zero
errors. Focused Codex options tests passed **17 tests / 432 assertions** on both.
Independent read-only review found no actionable defects. No live calls were made.

## Completed checkpoint — October 12, 2026, fourth interval

Added `:profile`, `:oss`, `:local-provider`, `:add-dirs` and `:color`, bringing the
Codex provider surface to 26 options. All five work on fresh and resumed turns:
the planner emits them on the `exec` parent, before the optional `resume`
subcommand. Existing plans without these options retain their previous argv.

Native source and an installed help-only parser probe establish parent placement;
source tracing confirms profile loader overrides, provider selection and runtime
workspace roots reach resumed configuration. Both wrappers omit these fields
from resume builders, but that API gap is not a native limitation.

Profile names match native ASCII `[A-Za-z0-9_-]+` and select a file overlay, not
a legacy profile table. Local-provider remains an open nonblank string because
configured custom providers are supported. Reject local-provider without explicit
OSS and profile with ignored user config: native execution otherwise ignores
the selections. Additional directories preserve commas, spaces and order and
do not independently grant write permission under a read-only policy. Color
controls stderr ANSI while the runner keeps stdout JSONL. Planning reads no
profile files, checks no extra directory existence, and starts no local provider.

Pure tests cover grammar, types, ordering, defaults, conflicts and native/common
parity. Real synthetic processes cover all three entry points on fresh/resumed
turns, whole path/provider arguments and rejection before spawn. The documented
plan example was exercised without launching a provider.

Checkpoint complete at approximately 08:09 PDT. `clojure -Srepro -M:test` and
`bb test` each passed **122 tests / 2,173 assertions**, zero failures and zero
errors. Focused Codex options tests passed **24 tests / 564 assertions** on both.
No live provider calls or local model setup were performed.

## Completed checkpoint — October 12, 2026, fifth interval

Added strict boolean `:approve-for-me` and `:full-auto`, bringing the Codex
provider surface to 28 options. Automatic review emits its exec parent flag
before optional resume; native expands it to automatic reviewer, on-request
approvals and workspace-write, including an explicit reviewer override on resume.
Full-auto follows the Rust/Elixir compatibility meaning: workspace-write sandbox
only, emitted once through the shared config mapping, with no deprecated flag or
approval-policy change. Compatible explicit settings and both options together
are accepted; contradictory sandbox/approval or bypass choices fail before spawn.

The library rejects contradictory explicit sandboxes rather than importing the
wrappers' silent precedence. Caller option data stays intact. False is a no-op
for both controls, and the common API and result contracts are unchanged.

Evidence: version-matched native shared option expansion and exec reviewer
propagation; the same Rust/Elixir reference revisions. The installed CLI accepted
parent automatic review plus matching config values followed by resume --help
with exit zero. One help probe reported denied PATH-alias setup but still parsed
successfully; no provider turn or review was launched.

Pure tests cover types, mapping, deduplication, native/common translation,
combination behavior and exact conflict diagnostics. Real synthetic subprocesses
exercise native/common sync/common async fresh/resume paths, as well as pre-spawn
rejection. `clojure -Srepro -M:test` and `bb test` each passed **127 tests /
2,407 assertions**, zero failures and zero errors, at approximately 08:20 PDT.
No paid provider calls were made. Docs and source bundle were refreshed.

## Completed checkpoint — October 12, 2026, sixth interval

Added `:rollout-budget` as an ordinary typed map, bringing Codex to 29 provider
options. Its required positive signed-64-bit limit, optional reminder vector and
optional finite nonnegative weights match verified native fields. Defaults are
empty reminders and weights 1.0. Unknown fields, nil, malformed values and
records fail with nested diagnostics; thresholds must be positive and below the
limit. Preserve caller data, threshold order and duplicates; weights convert to
native 64-bit floats.

The same single enabled inline TOML table is emitted on fresh/resume through
both APIs. Explicit rollout_budget feature toggles conflict because they can
replace the table. Clajent rejects this instead of copying the Rust wrapper's
silent suppression. Elixir has generic config but no typed budget builder.
Native backend units/weighted fallback and response-boundary overshoot are
documented; no hard token or price ceiling is promised.

Evidence: pinned Rust wrapper rollout_budget.rs and exec builders; native
rust-v0.162.0 feature config, resolver and accounting source. Pure tests cover
boundaries, defaults, custom numeric values, strict map shape, stable ordering,
native/common parity and conflicts. Synthetic subprocesses exercise defaults and
explicit values through native/common sync/common async fresh/resume and reject
invalid maps/toggles before spawn. Python 3.13 tomllib independently roundtripped
four generated tables, including maximum integer and extreme finite floats.

`clojure -Srepro -M:test` and `bb test` each passed **134 tests / 2,626 assertions**,
zero failures and zero errors, at approximately 08:37 PDT. The focused options
namespace passed 32 tests / 723 assertions on Babashka before integration checks.
No paid calls, real budget exhaustion or native enforcement were exercised.

## Completed checkpoint — October 12, 2026, seventh interval

Added `:config-overrides`, an ordered raw string vector, bringing Codex to 30
provider options. Entries retain their exact strings and order after typed config
on fresh/resume; leading-dash entries use an equals-form long option. Keys use a
bounded bare dotted ASCII syntax after outer whitespace comparison. Only the
first equals is inspected; native keeps responsibility for RHS TOML parsing and
literal-string fallback, including empty/multiline values.

Both wrappers expose raw entries but disagree about typed/raw precedence. Clajent
rejects duplicate and parent/child paths and overlap with common/library-owned
controls or selected typed paths/presets. Feature subtrees and the native legacy
landlock alias are included in conflict checks. Active permission settings also
conservatively own permissions. Independent siblings and raw values for unselected
typed settings remain available. These are lexical ownership rules, not native
config schema validation or a complete policy-interaction analysis.

Pure tests cover exact entry preservation, native/common parity, key/type/Unicode
boundaries, duplicate/ancestor/alias conflicts, presets and indexed diagnostics
with actual owner paths. Synthetic processes exercise native/common sync/common
async fresh/resume, literal placeholders/multiline values and rejection before
spawn. Documentation records syntax, native fallback and ownership limits.

`clojure -Srepro -M:test` and `bb test` each passed **140 tests / 2,823 assertions**,
zero failures and zero errors, at approximately 08:58 PDT. No live provider calls
or user configuration reads/mutations were made by these fixtures. The native
parser and pinned wrapper source are the mapping evidence.

## Completed checkpoint — October 12, 2026, eighth interval

Added `:fork-from`, an exact UUID selector in native flat maps/common provider
options, bringing Codex to 31 provider options. It selects the real exec fork
subcommand, conflicts with exact continuation, preserves source spelling and
keeps the prompt required. Shared UUID helpers preserve existing resume checks.
Parent settings remain before the command, shared settings after it, and source
UUID before stdin; schema and image separator handling remain intact.

Completion requires a valid observed child UUID distinct from the source ignoring
case. Missing/invalid child or source reuse becomes a protocol failure while
retaining final text, structured null, native terminal data and original failure
precedence. Returned session/thread-id always uses observed child spelling.
JSONL exposes child identity but no fork ancestry; copied-history/lineage proof
is explicitly outside these checks. Fresh/fork support new-thread worktree/source
controls; resume keeps its existing restrictions. No fork-only call was added.

Evidence: version-matched fork parser/execution and JSONL event source; Elixir
ExecFork builder, while pinned Rust fork is interactive and is not copied. An
installed help-only probe accepted parent controls plus fork/schema/image flags
with exit zero; PATH-alias setup was sandbox-denied without blocking parsing.

Pure tests cover selectors, exclusivity, common/native parity, parent placement,
case comparisons, child identity failures and failure precedence. Synthetic
processes cover native/common sync/common async fork-to-child-to-resume, structured
null, observed-ID/output preservation and rejection before spawn.
`clojure -Srepro -M:test` and `bb test` each passed **147 tests / 3,073 assertions**,
zero failures and zero errors, at approximately 09:11 PDT. No live fork or paid
provider call was made; durable child persistence and history copying are untested.

## Completed checkpoint — October 12, 2026, ninth interval

Fixed fatal-failure supervision for both runners. Stream tasks report I/O errors
when they occur, rather than only after process exit. The first error and failure
stop claim are recorded under the same lock; the existing wait loop now force-
terminates/reaps the direct child on that claim. Earlier cancellation/deadline
claims remain primary; the original error is retained under native process-error.
Unexpected supervisor errors are recorded before cleanup termination to avoid
replacement by resulting pipe errors.

Stdout parsing stops on the first fatal error. Evidence/snapshot commits use the
same failure gate, so already-buffered later frames cannot replace accepted
session/text/terminal evidence. Protocol problems detected by evidence collection
also signal failure. Callback invocation stays outside the lock and remains
synchronous; an already-running callback can outlive finalization. Forced stop,
best-effort descendant enumeration and output/file limits are unchanged.

New synthetic fixtures record their PID and can wait indefinitely after malformed
JSON or closing stdin. Tests verify prompt failure without a request timeout,
dead direct child, retained first error/session/partial text, excluded buffered
late frames, stable snapshots and rejection of later cancellation. Real broken-
pipe tests cover stdin. Controlled reader-construction I/O exceptions exercise
stdout/stderr failure notification while a gated child stays alive.

`clojure -Srepro -M:test` and `bb test` each passed **150 tests / 3,141 assertions**,
zero failures and zero errors, at approximately 09:28 PDT. ProcessHandle lookup
and direct-child liveness checks worked on both runtimes here; this does not
verify broader process-tree containment. No provider calls were made.

## Completed checkpoint — October 12, 2026, tenth interval

Implemented normal host termination with a fixed 500 ms direct-child grace,
followed by force and a further bounded 1,000 ms wait. Descendants visible at stop
are requested to terminate normally, then remaining observed descendants are
forced best effort. Normal Process.destroy is deliberately distinct from native
SIGINT/protocol interruption; it does not copy Due's SIGINT/two-second semantics.
A force outcome records the request, not proof that it caused exit. Failure to
exit remains a cleanup diagnostic with live/stop-failed facts.

Added compact process facts to snapshots/common native evidence/native facade
results: PID, lifecycle phase, last observed liveness, stop reason, exit code,
termination outcome, attempted grace and observed descendant count. Snapshot
elapsed-ms advances from invocation start until finalization, then freezes to
result duration. Stopping status appears immediately when a stop is claimed.
Snapshots do not infer active provider work or probe OS liveness on each read.

Synthetic fixtures handle SIGTERM with a gated cleanup path or ignore it. Both
providers and both cancel/deadline triggers verify cleanup/zero exit versus
forced/nonzero exit, dead direct child, stopping visibility and frozen final
process/elapsed facts. Natural completion and launch failure verify factual
absence of termination/PID respectively. Existing callback-equivalence checks
ignore PID, since it legitimately differs between invocations.

`clojure -Srepro -M:test` and `bb test` each passed **153 tests / 3,301 assertions**,
zero failures and zero errors, approximately 09:38 PDT. No live calls. These are
macOS fixture observations, not a cross-platform signal guarantee or complete
process-tree cleanup proof. Host destroy may close stdio before a cleanup handler's
output drains. Still-alive cleanup failure was not induced; observer isolation and
output/frame caps remain separate work.

## Completed checkpoint — October 12, 2026, eleventh interval

Separated callbacks from authoritative stdout parsing with one optional daemon
observer and a fixed 64-event FIFO queue. Incoming overflow drops the new observation
and increments an explicit counter; evidence parsing is unaffected. Execution/
stream draining closes the evidence commit gate before result projection. Quick
observers receive at most 100 ms of delivery grace, shortened by the remaining
deadline; stop/failure skips this grace. Observer backlog cannot time out already
completed execution. Only observer-wait time is excluded from deadline accounting;
result projection still counts, verified by a controlled delayed-projection test.
Final duration can include bounded delivery overhead.

Added observer facts to snapshots/common native evidence/native facade results:
capacity, enqueued/started/completed counts, overflow/discarded counts, closed and
in-flight flags. Closure accounts queued or dequeued-but-unadmitted events and
clears the queue. Callback admission, completion/error publication and closure
share a gate. Already-admitted arbitrary callback code may enter/finish later;
its late return/exception cannot mutate final snapshots/results/diagnostics. Final
in-flight state describes closure, not continuing liveness. Queue bounds count
events, not bytes. A blocked observer daemon may outlive its handle.

Both providers' synthetic gated flood fixtures complete all 504 native events
while the first callback stays blocked. Tests verify terminal evidence/answer,
dead child, bounded loss accounting, responsive cancellation and stable final
publication after releasing/throwing from the late callback. Quick observers
verify FIFO, early callback exception diagnostics and ordinary completion. The
previous synchronous slow-callback timeout expectation intentionally changes to
successful execution with unresolved observation. Fatal-frame callback checks
now account for explicit discarded observations, without accepting late frames.

`clojure -Srepro -M:test` and `bb test` each passed **157 tests / 3,395 assertions**,
zero failures and zero errors, approximately 09:56 PDT. No paid calls.

New user-supplied Due source-trial policy was read at
`/Users/joshrotenberg/Code/github.com/due/docs/caller-policy.md`. Future delegated
model work must use Due exclusively. Direct implementation remains allowed.
Independent cross-provider review remains pending because the prior approved
paid-call budget is exhausted; the same budget defers the first suitable A/B
trial. No Due execution findings were gathered, so no Due issue was filed or
comparison claimed. Read that policy at each task start; preserve this budget
constraint and report sanitized findings if Due is exercised later.

## Completed checkpoint — October 12, 2026, twelfth interval

Added shared internal/jsonl raw-byte stdout framing with a fixed 1 MiB payload
limit before strict JSON parsing. LF/CR/CRLF delimiters are excluded; empty/final
unterminated frames retain line-reader behavior. Rejection happens on the first
excess byte without needing a delimiter, EOF or request timeout. Error metadata
reports output-limit/frame-too-large, stdout stream, limit and first-excess byte
counts without copying an oversized payload or truncating into apparent success.
Stream failure routing preserves the output-limit cause and existing cleanup /
first-error precedence. Accepted earlier session/progress evidence remains intact.

Pure tests cover delimiters/EOF, encoded Unicode byte counts and boundaries across
the fixed 8 KiB input buffer. Both provider process fixtures exercise oversized
complete/unterminated frames with gated children, bounded error data, dead direct
child and stable final state; Unicode-containing frames exactly at and one byte
below the limit complete successfully. Stdout setup I/O injection now hooks the
byte input reader, preserving existing failure supervision coverage.

`clojure -Srepro -M:test` and `bb test` each passed **162 tests / 3,516 assertions**,
zero failures and zero errors, approximately 10:08 PDT. No paid calls. This bounds
raw frame accumulation, not aggregate volume, total parsed heap or final-message
artifacts. Fixed buffered read-ahead is separate from the payload count; reported
observed bytes are the first excess boundary, not an inferred total frame size.
UTF-8 decoding behavior is unchanged; no strict-encoding guarantee is invented.

Read the Due caller policy at task start. Direct work only; independent review and
A/B remain pending under the exhausted paid-call authorization. No Due execution
findings were gathered, no Due issue filed, no model comparison claimed.

## Completed checkpoint — October 12, 2026, thirteenth interval

Added a shared internal/artifact reader with a fixed 1 MiB raw-byte cap on Codex
final-message files. Count bytes during reading, request at most the first excess
byte and reject before assigning/decoding an oversized answer. Exact-limit files
are accepted. Output-limit/artifact-too-large carries last-message identity and
limit/first-excess counts, not file contents. Outer supervisor handling preserves
this cause, earlier stop/failure precedence and native terminal/session/partial
evidence. Owned artifacts are cleaned even on rejection.

Only regular non-symlink files are read; NOFOLLOW_LINKS guards the open after type
inspection. Missing files/directories/preexisting links provide no answer to the
existing protocol contract. File opening/reading errors carry transport kind and
artifact identity. This strengthens earlier file-link behavior without following
outside content or targets during cleanup.

Pure/file tests verify UTF-8 byte counts/newlines, post-open file growth, missing/
directory/link refusal and retained outside content. Both plain and JSON-string
files at/just below the cap complete across native/common sync/common async Codex;
oversized files fail with retained terminal/thread/partial text, no raw/truncated
answer or data, a dead direct child and removed file/owned temporary directory.
A real outside-file symlink fixture verifies read refusal and cleanup boundaries.

`clojure -Srepro -M:test` and `bb test` each passed **168 tests / 3,758 assertions**,
zero failures and zero errors, approximately 10:23 PDT. No paid calls. Streaming
counting catches file growth but does not establish an atomic content snapshot,
complete filesystem race exclusion, total parser heap or aggregate-output bounds.
Existing UTF-8 decoding and schema-contract semantics remain unchanged.

Read the Due caller policy at task start. Direct work only; independent review and
A/B remain pending under the exhausted authorization. No Due execution findings,
issue filing or comparison claimed.

## Completed checkpoint — October 12, 2026, fourteenth interval

Extracted strict single-document JSON decoding into shared internal/strict_json;
CLI event and structured-answer behavior is preserved. Added internal/codex_rpc
for app-server envelopes, keeping exec type grammar separate. Installed generated
schemas and Rust wrapper route/closure code establish version-field-free framing,
signed-i64/string IDs and i64 error codes. Preserve optional/null values, native
metadata, unknown methods and original RPC errors. Reject invalid IDs, batches,
malformed/incomplete/ambiguous envelopes explicitly rather than silently defaulting.

Added an internal per-connection router with a fixed 64-pending-request bound,
monotonic numeric ID allocation/registration before future writing and promise
correlation. Responses can arrive out of order. Server requests remain separate
from outbound waiters and are returned for explicit handling, never auto-approved.
Unknown/late/duplicate replies are returned/counted without ID reuse or history
retention. Abandonment retires a waiter without retry or remote-cancellation claim.
First closure resolves all pending promises and preserves its cause; malformed
input triggers closure. Snapshot exposes compact counters/close facts.

Synthetic in-memory newline frames cover IDs/null presence, unknown fields,
error replies, ordering and namespaces. Tests cover pending-capacity rejection,
abandon/late/duplicate behavior and explicit EOF-cause closure. Actual concurrent
registration and close-versus-response fixtures validate unique IDs and stable
single waiter resolution. These tests exercise no app-server child/handshake yet.

`clojure -Srepro -M:test` and `bb test` each passed **175 tests / 4,044 assertions**,
zero failures and zero errors, approximately 10:40 PDT. Existing CLI process tests
also pass after decoder extraction. No public transport API or provider process,
thread/turn, steer or queue action was added; no paid calls. This is an internal
Codex envelope contract, not full generic JSON-RPC compliance or verified native
service behavior. Due policy read; review/A/B pending under exhausted authorization;
no Due execution findings, issue or comparison claimed.

## Completed checkpoint — October 12, 2026, fifteenth interval

Added internal owned codex_connection stdio foundation with explicit binary/argv/
cwd, shared bounded framing/router and CLI host-stop/daemon helpers. Separate reader,
serialized writer, stderr and supervisor paths use fixed 64-entry write/message
queues. Incoming overflow closes explicitly; server requests remain caller-handled.
Requests register before queueing and return separate local-written and RPC-reply
promises. Closure clears queued writes and resolves write/reply waits, distinguishes
attempted writes with unknown effects, and reaps the direct child via done. No retry
or daemon discovery. Snapshot omits promises/raw RPC errors, bounds stderr preview
and exposes queue/close facts; queued messages remain consumable after closure.

Initialization requires clientInfo name/version and a positive bounded wait,
checks required result strings from the installed schema, then flushes initialized
before marking ready. Ready is a local sequence, not a server notification ack.
RPC errors retain code/data; timeout/error closes without claiming effects undone.
Host cleanup uses normal/forced termination, not native interrupt or tested EOF
provider-tool shutdown. No public connection/turn/control surface was introduced.

Real Python fixture peers verify handshake ordering, 16 concurrent serialized echo
requests with Unicode/newlines, interleaved notifications and string-ID approval
requests without auto-answer. EOF/malformed output, actual broken stdin, incoming
queue overflow, local close, initialization timeout/invalid inputs/RPC errors all
retain appropriate causes, resolve pending waiters and leave dead direct children.
Terminal state/snapshots remain stable in tested cases after cleanup.

`clojure -Srepro -M:test` and `bb test` each passed **181 tests / 4,147 assertions**,
zero failures and zero errors, approximately 10:57 PDT. No native app-server or paid
call, thread/turn, steer or native queue action. Outbound saturation and close/write
races remain a next gate; partial initialization schema checks are not full native
capability validation. Due policy read, review/A/B pending under exhausted budget;
no Due execution findings, issue or comparison claimed.

## Completed checkpoint — October 12, 2026, sixteenth interval

Moved caller-data request encoding outside the connection admission/close lock;
registration remains before queueing and queue admission rechecks closure. This
prevents slow encoding from blocking closure or snapshots. Serialization failures
now carry structured invalid-input/serialization; outgoing size rejection includes
wire limit/observed counts. Failed pre-write admission retires its waiter but never
reuses an allocated ID. Added snapshot queue capacities and current attempted-write
counts; one writer task plus 64 queued entries can mean 65 pending writes. Attempted
means admitted to I/O, not proof of peer receipt.

Real fixture peers pause reading after an acknowledged command. A legal large frame
blocks the writer while 64 queued notifications fill capacity. Notification and RPC
overflow reject without closing or leaking RPC pending entries. Concurrent close
resolves the admitted write as attempted/unknown and all queued writes as unattempted,
clears pending state and leaves a dead direct child with stable final snapshots.
A peer-delayed reply survives repeated timed deref waits and later resolves the same
promise, with only one request recorded (no retry/implicit abandonment).

Exact-limit encoded JSON reaches a real peer intact; oversized and unserializable
inputs send no frame and preserve connection usability. A controlled serializer
gate verifies snapshot/close responsiveness, closure before late queue admission,
no queued send, empty pending state and stable terminal facts after releasing it.
These are defined fixture gates, not proof of every OS schedule or zero remote
effects for any admitted I/O. Wire caps do not cap encoding/parser heap.

`clojure -Srepro -M:test` and `bb test` each passed **185 tests / 4,200 assertions**,
zero failures and zero errors, approximately 11:10 PDT. No native provider/process,
thread/turn, steer, native queue or paid call. Due caller policy read; direct work
only, independent review/A/B pending under exhausted authorization, no Due findings,
issue or comparison claimed.

## Completed checkpoint — October 12, 2026, seventeenth interval

Added internal/codex_thread pure params and asynchronous thread/start creation on
ready owned connections. Mapped all 15 stable generated request fields, including
simple/granular approvals, config JSON, instructions, model/provider, sandbox,
ephemeral false, legacy personality/reviewer and service/source fields. Unknown,
nil and invalid types fail before RPC admission; native config precedence/custom
string support remains native-owned. CODEX-APP-SERVER.md records exact mappings.

Creation retains separate local-write/RPC-reply/result promises. Only a matching
RPC result.thread.id with canonical hyphenated UUID syntax binds a thread reference;
preserve spelling and full native response. Each connection now has a fresh local
UUID, distinct from native thread identity. Reference includes provider/id/local
connection-id for future cross-connection checking. Thread/started notifications
have no client request correlation ID, remain caller messages and never fill in
or replace response identity. RPC/identity failure resolves failed without closing
a healthy connection; EOF resolves closed without a thread. No automatic retry.

Real synthetic peers interleave unrelated and own notifications before replies,
create two distinct IDs on one connection, preserve uppercase/native metadata,
and cover missing/named/null/numeric identity failures, raw RPC errors/null
error data, reuse after failure and EOF before reply. Pure tests cover all mapped
field shapes and pre-admission failures. No public lifecycle/control API introduced.

`clojure -Srepro -M:test` and `bb test` each passed **190 tests / 4,296 assertions**,
zero failures and zero errors, approximately 11:25 PDT. No native provider thread,
model turn or paid call. Identity acknowledgment does not prove persistence,
applied permissions, model execution, exclusive thread ownership or full response
schema validation. UUID syntax is checked, not required UUID version/ancestry.
Due policy read; review/A/B pending under exhausted authorization, no Due findings,
issue or comparison claimed.

## Completed checkpoint — October 12, 2026, eighteenth interval

Added `internal.codex-turn/start!` for one explicit text turn on a ready owned
connection/thread. Separate written/raw-ack/observed-start/result promises preserve
acknowledgment versus terminal completion. An exclusive local message consumer
prevents overlapping turns or raw readers from stealing completion evidence, and
releases before publishing a result so sequential turns work immediately.

Buffer at most 64 pre-ack frames, then filter notifications by the observed opaque
turn ID and same thread UUID. Preserve unrelated/server-request frames in a bounded
side queue with no approval fallback. Streamed final-answer items survive empty
terminal item arrays; narration/deltas remain partial evidence. Completed/failed/
interrupted/closed outcomes are distinct. Invalid evidence and explicit buffer
excess close with first cause, without retry. A settled completion lacking a final
answer fails but leaves the connection reusable. EOF/local close resolves active
waiters; post-ack EOF retains partial text.

Seven new tests / 100 assertions use actual synthetic child processes: literal
Unicode/multiline input, early events, unrelated thread/turn terminals, ack versus
completion, raw-reader/start overlap, sequential reuse, provider failure,
interruption, missing final answer, pre/post-ack EOF, local close, input rejection,
RPC/identity failures, malformed item/status and early/side buffer overflow.
`clojure -Srepro -M:test` and `bb test` each passed **197 tests / 4,396 assertions**,
zero failures and zero errors, approximately 11:42 PDT. No runtime branches.

Only text input is mapped; other turn settings, structured inputs, native
interrupt/steer, queued delivery and accounting remain future work. This adds no
public API or live provider evidence. Unknown/malformed turn-start effects are not
retried; local close means host cleanup, not confirmed native interruption.
Due caller policy read. Independent provider review/A/B remain pending because the
approved paid-call budget is exhausted; no Due execution, findings or issue claimed.

## Completed checkpoint — October 12, 2026, nineteenth interval

Added internal `codex-turn/steer!` and `interrupt!` on the active managed turn.
Use generated 0.162.0 schema fields and Rust wrapper
`8af7cfbd54d87a5812f33196ece369160caee9d2`: steer sends `expectedTurnId` plus literal
text input, interrupt sends `turnId`. Local connection/consumer/observed-turn guards
reject starting, settled and cross-connection targets. Final queue admission
rechecks lifecycle under the connection lock, serialized with observed settlement;
encoding remains outside the lock, preserving responsive close. A rejected waiter
is retired without sending or reusing its request ID.

Written/raw-reply/projected-result promises distinguish RPC acknowledgment from
model consumption or terminal interruption. Require matching steer response ID and
interrupt object response; preserve native metadata/error code/data. Native rejection
or invalid acknowledgment fails only the control, without retry, host-kill, new-turn
or queue fallback. A control admitted before settlement can still arrive late;
its native turn-ID precondition governs that race. Late replies retain their old
captured target even after the next turn starts. EOF closes pending control/turn
waiters. No automatic retry or retargeting.

Seven new tests / 161 assertions use synthetic multiplexed peers: literal wire
params, ack without completion, starting/invalid/cross-connection/settled targets,
RPC rejection, malformed responses, terminal-before-ack and next-turn reuse,
EOF, settlement during gated encoding and responsive close during encoding.
`clojure -Srepro -M:test` and `bb test` each passed **204 tests / 4,557 assertions**,
zero failures and zero errors, approximately 11:54 PDT. Shared JVM/Babashka code.

No native app-server/control/provider turn or paid call. Optional steer client
message IDs, structured inputs, turn settings, accounting and native queue delivery
remain separate work. These internal handles are not a public API/security boundary.
Due policy read; other-provider review and A/B deferred under exhausted paid-call
authorization. No Due execution findings, issue filing or comparison claimed.

## Completed checkpoint — October 12, 2026, twentieth interval

Extracted `internal.owned-stdio` from the tested Codex connection machinery, keeping
serialized bounded writes, consumer ownership, incoming queues, byte limits,
first-cause closure and process cleanup shared. Codex keeps its native RPC router,
initialization and managed controls; all existing regression checks pass unchanged.
Added `internal.claude-duplex` with explicit binary/cwd, pinned print/verbose/input-
and output-stream-json flags, optional boolean stdio permission prompting and open
stdin. Unknown options/arbitrary argv are rejected. References launch without an
initialization handshake; ready means local ownership, not native provider readiness.

Strict incoming object/type and control ID/subtype checks preserve full native
metadata, unknown event/control subtypes and absent-versus-null fields. All messages,
including permission requests and orphan responses, enter the bounded caller queue
without automatic approval/denial or blocking callback. Raw JSON-object writes return
local flush only, not turn completion or correlated response. Host close is not a
native interrupt. No public/common API changes or runtime branches.

Evidence: Rust claude-wrapper `c65e12ac14df95a0aa1b381ab8b19ecb9ef541b8`, Elixir
claude_wrapper_ex `150c1502d7533b9f314968f7d71ab22199d7a363`. Their partial-message
flags differ; this foundation pins shared mandatory flags only. The Rust reference
warns that merely adding stdio prompting does not establish print-mode permission
delivery. No live delivery claim.

Eight new tests / 150 assertions use real synthetic children: exact launch flags,
open stdin/repeated literal Unicode writes, no permission auto-response, raw orphan/
unknown messages, strict malformed envelopes, absence/null, outbound validation,
concurrent JSON lines, incoming/outgoing overflow, unterminated byte excess,
EOF/broken stdin, saturated writes and cleanup/frozen terminal state. A syntax error
in an initial test edit was repaired before validation; no unresolved failures.
`clojure -Srepro -M:test` and `bb test` each passed **212 tests / 4,707 assertions**,
zero failures and zero errors, approximately 12:11 PDT. Codex/Claude share the same
owned IO implementation; provider protocol contracts remain distinct.

No native duplex process/provider turn/permission call or paid usage. Raw foundation
does not bind sessions, enforce turn/permission ownership or correlate control
responses. Managed turns, root/child scoping, settings and native interrupt remain
next work. Due caller policy read; independent provider review/A/B pending under
exhausted paid-call authorization, with no Due execution findings/issues claimed.

## Completed checkpoint — October 12, 2026, twenty-first interval

Added `internal.claude-turn/start!` for one literal root text turn, using the Rust/
Elixir user envelope references already pinned. Exclusive consumer ownership rejects
overlap/raw reads; raw writes now recheck ownership at admission. Pre-admission queued
frames stay context/orphans, never completion. Root system/init binds a nonblank
observed session string; each terminal requires the same session explicitly. Child/
foreign records remain bounded side messages without automatic permission responses.

Written/session/result promises separate local flush, observed context and terminal
outcome; no native start ack is invented. Final text is only the terminal result;
partial narration/deltas remain separate. Provider failure/missing final text is a
settled reusable failure. Malformed identity/basic terminal shape and side overflow
close without retry. EOF/local close drains queued partial evidence, then resolves
waiters. Release ownership before publishing result; preserve the local consumed
turn-index on all outcomes, never as a native turn ID/resume token. Accounting is nil.

Remember at most 64 optional observed terminal UUIDs to sideline known replay after
sequential reuse. This does not solve general late correlation: reference envelopes
lack expected-turn identity, so a previously unseen late same-session result, untagged
replay or history expiry remains ambiguous. Do not fabricate native IDs or claim a
stronger guarantee. Raw user conversations/init drained before managed ownership are
not safely adopted. No Codex-style mid-turn append is claimed.

Seven new tests / 106 assertions cover literal input, local write/context versus
terminal, overlap/raw rejection, root/child/foreign isolation, final versus narration,
sequential reuse, known replay, pre-admission orphan, provider/missing answer failures,
identity/basic shape failures, EOF/local close, side overflow and invalid admission.
Initial test syntax errors were repaired; no unresolved failures.
`clojure -Srepro -M:test` and `bb test` each passed **219 tests / 4,813 assertions**,
zero failures and zero errors, approximately 12:27 PDT. Shared JVM/Babashka code.
No native provider/permission/model call or new paid usage. Due policy read;
other-provider review/A/B remain pending under exhausted authorization, with no
Due execution findings or publication claimed.

## Completed checkpoint — October 12, 2026, twenty-second interval

Added `internal.claude-control` and `claude-turn/interrupt!` using the pinned Rust/
Elixir control_request/request_id/request.subtype interrupt envelope. A fresh client
nonce correlates the response, not native turn identity. Require active observed
session/consumer and the exact connection; reject starting/settled/stale targets and
recheck ownership at admission after encoding. Retire a rejected waiter without
sending/retry, keeping close responsive.

The connection reader routes matching root responses even after the old turn ends.
Preserve foreign/duplicate/child responses as caller messages. Success acknowledges;
native error preserves its original JSON payload without killing/restarting the turn.
Unknown matching subtype fails that control and marks handover uncertain. Malformed
control envelopes follow existing fatal stream closure, resolving all pending waits.
Written/raw-reply/result promises remain separate from the turn's terminal result.

Managed and raw new user-message handover is blocked while an interrupt is pending,
including terminal-before-ack. Valid late success/error clears the barrier; an unknown
matching subtype keeps it blocked until explicit close/fresh ownership. No automatic
host-kill, new-turn or retry fallback. Snapshot shows compact pending/uncertainty/
unmatched/closure facts. One pending interrupt per owned connection. Acknowledgment
does not establish tool termination or cause of a racing provider error; native
cancellation-shaped terminal remains failed rather than inferred interrupted.

Eight new tests / 98 assertions cover exact wire shape, separate ack/terminal,
foreign/duplicate/child replies, terminal-before-ack handover, native JSON error,
unknown response uncertainty, EOF/malformed closure, starting/stale/cross-connection
targets, settlement during encoding and responsive local close during encoding.
`clojure -Srepro -M:test` and `bb test` each passed **227 tests / 4,911 assertions**,
zero failures and zero errors, approximately 12:41 PDT. Shared JVM/Babashka code.
No provider/model/permission/interrupt live call or paid usage. Root terminal late
ambiguity, tool cleanup, deferred permission responses and broader settings remain
unverified/separate. Due policy read; other-provider review/A/B deferred under the
exhausted paid-call authorization, without Due execution findings/publication.

## Completed checkpoint — October 12, 2026, twenty-third interval

Added `internal.claude-permission` and `claude-turn/respond-permission!` for exact
observed root can_use_tool IDs on a running owned turn. Pre-admission, child/foreign,
unknown and stale requests remain side messages without automatic policy. Map typed
allow/deny decisions to the pinned Rust/Elixir control_response envelope. Plain allow
preserves the original JSON object as updatedInput per Elixir; absent/null input needs
explicit object replacement, never an invented default. Preserve raw absence/null.
Reject unknown keys, invalid fields/types/JSON or mixed decision payloads.

Reserve one response during encoding, recheck owner/phase at admission, then mark
admitted. Duplicate/concurrent/unknown/cross-connection responses cannot send twice.
Unadmitted encoding/oversize failure restores pending only on the same active request;
terminal/close expiry cannot be undone. Same native ID with changed request closes as
protocol ambiguity; exact duplicates never overwrite/re-enable it. Bound distinct
observed IDs to 64, including admitted responses. Snapshot shows counts/closure only.
Expire outstanding IDs at root terminal and owned connection closure.

Written/result and captured request/session/local turn-index describe local flush,
not native permission acceptance or tool execution. No control acknowledgment,
automatic approval/denial or retry is invented. Reference envelopes still lack
native expected-turn correlation for previously unseen late requests; live context/
delivery remains unverified. No native provider/permission/tool or paid call.

Ten new tests / 105 assertions cover original input, absent/null/explicit replacement,
typed deny, malformed/mixed payloads, exact wire response, no automatic response,
one-time send, child/foreign/pre-admission rejection, stale/cross-connection/duplicate
IDs, changed same-ID payload, encoding/terminal/close races, explicit correction after
oversize, EOF and tracking capacity while side messages drain. Queue saturation review caught premature admitted-count publication. A post-queue
commit hook now marks admission only after a successful offer, verified with a
blocked writer/full queue. Its initial dispatch exposed an existing three-arity
test-wrapper regression; a private enqueue helper fixed it on both runtimes. Initial
test syntax and that regression are resolved; no unresolved failures. `clojure -Srepro -M:test` and `bb test`
each passed **237 tests / 5,016 assertions**, zero failures/errors, approximately
13:02 PDT. Shared JVM/Babashka code. Due policy read; review/A/B remain pending under
exhausted authorization, without Due execution findings or publication.

## Completed checkpoint — October 12, 2026, twenty-fourth interval

Added internal Codex command approval reply parity for exact observed active
thread/turn server RPC IDs. Four native string decisions (accept, acceptForSession,
decline, cancel) map to the pinned Rust response envelope. Preserve full request
params; validate selected itemId/startedAtMs/kind fields against installed schemas.
RPC IDs remain distinct from itemId/approvalId, and numeric/string IDs never coerce.
Host replies cannot settle same-ID client RPC waiters. Other methods and policy
amendment objects remain separate; no automatic policy or error fallback.

Bound tracking to 64 distinct IDs including admitted replies. Exact duplicates do
not reopen; changed same-ID params fail/close. Reserve while encoding, recheck
active ownership at admission and mark admitted only after queue insertion.
Unadmitted rejection restores only the same still-active request. Terminal/closure
expire pending and encoding IDs immediately. Written/result report local flush,
not native acceptance, session caching, tool execution or terminal interruption.

Seven new tests / 111 assertions cover identity, four decisions, direction isolation,
foreign/stale/cross-connection rejection, duplicates, malformed selected fields,
capacity, EOF and terminal/close/queue races. Focused checks and both complete suites
passed: **244 tests / 5,127 assertions each**, zero failures/errors, approximately
13:12 PDT. Initial test delimiter issue is resolved; no unresolved failures. Shared
JVM/Babashka code. No provider/tool/approval or paid calls. Due policy read; review/
A/B deferred under exhausted authorization, with no Due execution finding to publish.
Updated docs and refreshed byte/CRC-verified source bundle (68 files).

## Completed checkpoint — October 12, 2026, twenty-fifth interval

Implemented one experimental owned Codex text queue-add contract after auditing
installed 0.162.0 schemas. Explicit initialize capabilities.experimentalApi true
is required and recorded only after successful handshake; nonboolean values fail
before send. Require ready endpoint and its connection-tagged Codex thread reference,
then recheck admission after encoding. Caller provides opaque message ID and literal
text; no generated idempotency key or automatic retry. Rust generic RPC supplies
the transport guide; neither wrapper offers a typed queue helper, so this mapping
comes from installed schemas. Audit: work/codex-queue-evidence.md.

Separate written/raw-reply/result outcomes preserve captured thread/client ID and
native metadata. Selected receipt validation checks submission ID, matching caller
ID and input array, without full UserInput validation/equality or delivery/start/
persistence claims. Queue-change notifications require only threadId and remain
caller/managed-side messages. Native rejection or malformed receipt leaves a
healthy connection reusable; EOF closes it. No queue-start, steering fallback or
standalone exec routing. No paid provider/queue/tool call.

Seven new tests / 115 assertions verify opt-in and text, active-turn receipt without
completion, literal wire boundaries/metadata, invalid and native-error replies,
foreign/closed targets, wait-only timeouts, EOF, encoding/close and full writer queue
rejection without leaked RPC waiters. Both complete suites passed **251 tests /
5,242 assertions each**, zero failures/errors, approximately 13:23 PDT. No unresolved
failures. Shared JVM/Babashka implementation. Due policy read; independent review/
A/B deferred under exhausted paid-call authorization; no Due execution findings or
publication. Refreshed docs and byte/CRC-verified source bundle (70 files).

## Completed checkpoint — October 12, 2026, twenty-sixth interval

Added experimental owned queue listing using installed 0.162.0 list schemas and
the same explicit opt-in/endpoint guards. One RPC reads one page; map only nullable
opaque cursor and nullable uint32 limit, preserving omission/null, empty/whitespace
cursors and zero/full range. Invalid fields/types fail before registration. No
automatic refresh, pagination or default substitution.

Selected result checks data rows' opaque nonblank ID, string client message ID and
input array, plus optional nullable/string nextCursor. Preserve native variants,
metadata, row order/duplicate IDs and cursor absence separately from null. List
reply has no threadId; captured request thread stays bound through RPC correlation,
without notification fallback. Queue-change hints remain bounded caller/turn-side
messages. No synchronized queue mirror, start, consumption or completion is inferred.
Native errors/malformed evidence leave healthy connections reusable; EOF closes.

Six new tests / 146 assertions verify explicit paging and scalar boundaries,
raw skill input/metadata/order/duplicates, add/list visibility during active turns,
matching/foreign change hints, malformed/native-error replies, endpoint/opt-in
rejection, wait-only timeouts, EOF and close during encoding. Initial test delimiter
issue corrected; no unresolved failures. Both complete suites passed **257 tests /
5,388 assertions each**, zero failures/errors, approximately 13:37 PDT. Shared
JVM/Babashka code. No paid/native provider/queue/tool call. Due policy read;
independent review/A/B deferred under exhausted authorization, with no Due execution
findings/publication. Updated audit/docs and byte/CRC-verified source bundle (71 files).

## Completed checkpoint — October 12, 2026, twenty-seventh interval

Added explicit experimental queue/delete! following installed 0.162.0 schemas.
Use the exact opaque queuedSubmissionId plus threadId on the opted-in ready owned
endpoint/thread reference, with final admission checks after encoding. Submission
ID is distinct from caller-message/RPC IDs, without UUID parsing or coercion.
Separate written/raw-reply/result outcomes preserve captured IDs/native metadata.
Required native deleted boolean yields acknowledged plus deleted? for both true
and false. Malformed values never become false; no cause for false is invented.

Queue removal receipt stays separate from active-turn interruption, consumption,
model delivery and tool cleanup. Native errors/malformed replies leave healthy
connections reusable; EOF preserves the target with unknown effects. Waits never
retry and queue/encoding rejection retires waiters without sending. No refresh,
ID replacement, interrupt or kill fallback. Change hints remain bounded messages.
Fixtures now maintain per-thread queues for add/list/delete observations.

Seven new tests / 111 assertions cover opaque payloads, true/false receipts and
metadata, add/list/delete during an active turn without completion/interrupt,
change hints, invalid/native-error replies, opt-in/endpoint/input rejection,
wait-only timeouts, EOF, close during encoding and full writer queue rejection.
Initial test scope delimiter issue corrected; no unresolved failures. Both complete
suites passed **264 tests / 5,499 assertions each**, zero failures/errors, approximately
13:51 PDT. Shared JVM/Babashka code. No paid/native provider/queue/tool call. Due
policy read; independent review/A/B deferred under exhausted authorization, without
Due execution findings/publication. Refreshed audit/docs and byte/CRC-verified source
bundle (72 files).

## Completed checkpoint — October 12, 2026, twenty-eighth interval

Added explicit internal start-queued! using installed 0.162.0 queue-start schemas.
Preserve optional selection omission/null/exact opaque ID on the opted-in owned
endpoint. Share managed text launch's consumer lease, bounded early/side buffers,
approval tracker, controls and scoped terminal projection. Check endpoint/opt-in
before queued launch and at final admission; both methods verify the consumer lease
after encoding. Handle/result start-method/start-params retain request intent;
compact snapshots omit raw params. Reply echoes no queue/thread selection, so
consumption is not inferred. Selected observed turn ID is not full Turn validation.

Written/RPC acknowledgment/observed-start/terminal results stay separate. Early
terminal events can precede acknowledgment; scoped notification evidence still
governs completion, without reply-status fallback. Sequential queued/text reuse and
controls/approval replies operate on the same owned observed turn. Start errors and
malformed identity retain conservative close policy. No retry, implicit dequeue
recovery, exec or steer fallback; live ordering/selection remains unverified.

Nine new tests / 117 assertions verify selection, pre-ack/active exclusivity,
wait-only timeouts, controls/approvals, early terminal, sequential reuse, native
errors, bad IDs/early overflow, EOF, encoding/close and saturated writer queues.
Initial test delimiter and consumer/cleanup expectations corrected. First BB suite
passed; first JVM suite exposed one existing Claude adversarial permission fixture
race (running phase already passed before polling). Negative case now waits for
session/error evidence directly; no Claude runtime change. Both final complete
suites passed **273 tests / 5,616 assertions each**, zero failures/errors,
approximately 14:10 PDT. No unresolved failures. Shared JVM/Babashka code.

No paid/native provider/queue/tool call. Due policy read; independent review/A/B
pending under exhausted authorization, without Due execution findings/publication.
Refreshed audit/docs and byte/CRC-verified source bundle (73 files).

## Completed checkpoint — October 12, 2026, twenty-ninth interval

Added typed text replacement for one explicitly selected queued submission, following
installed 0.162.0 queue-update schemas. Preserve opaque native submission ID; send one
literal text input without a new client message ID. Use opted-in ready owned endpoint/
thread guards before registration and at final admission. Selected receipt requires
the exact target ID, string client message ID and input array, retaining raw metadata/
variants and possible differing returned text. No full UserInput/equality claim.

Update receipt is separate from active-turn steering/start, consumption/delivery and
later queue state. Native rejection or malformed reply leaves healthy connections
usable, with mutation effects potentially unknown. No automatic retry, rollback,
ID replacement or add/start/steer fallback. Change hints remain bounded messages.

Seven new tests / 128 assertions verify literal mapping, targeted replacement and
later ordered listing while a turn remains pending, retained client ID/metadata,
differing returned text, wrong ID/malformed/native errors, opt-in/endpoint/payload
rejection, wait-only timeouts, EOF, frame-size/encoding-close and full writer queue
checks without waiter leaks. Focused/full suites passed on shared JVM/Babashka code:
**280 tests / 5,744 assertions each**, zero failures/errors, approximately 14:22 PDT.
No unresolved failures. No paid/native provider/queue/tool calls. Due policy read;
independent review/A/B pending under exhausted authorization, with no Due execution
findings/publication. Updated audit/docs and byte/CRC-verified source bundle (74 files).

General state: the public common one-shot API, work prepare/check contracts, expanded
native CLI options and shared process lifecycle are implemented. Internal interactive
Claude supports owned root turns, sequential reuse, interrupt and typed tool permission
responses. Codex supports owned threads/turns, steer/interrupt, command approvals and
experimental queue add/list/update/delete/start. New interactive behavior is fixture-
validated, not live provider evidence; the prior three live calls cover the earlier
one-shot/continuation baseline. Interactive unification/hardening remains next phase.
Remaining native coverage includes queue reorder, broader turn settings/inputs and
approval methods, Claude mid-turn append/steer evidence and known late-session ambiguity.
Full process-tree containment is unsupported/unverified. Application work awaits direction.

## Completed checkpoint — October 12, 2026, thirtieth interval

Added explicit queue/reorder! following installed 0.162.0 schemas. Preserve an
ordered vector of opaque nonblank IDs (including empty/duplicate vectors permitted
by shape); emit threadId/queuedSubmissionIds without deduplication, filling or
refresh. Native completeness/staleness/validity remains server-owned. Use the same
opt-in/endpoint and post-encoding admission checks. Object reply yields acknowledged
with captured vector/thread/native metadata, not observed order. Read later order
explicitly through list; change hints stay bounded side messages.

No automatic queue mirror, list, steering/start/delivery claim, retry, rollback or
fallback. Native errors/malformed replies leave healthy connections reusable;
remote mutation can remain unknown after invalid reply/EOF. Fixture-only complete-
permutation rule exercises success/rejection without becoming a wrapper/native rule.
All six installed queue methods now have internal mappings for the supported text
input subset; structured inputs and native validation remain separate work.

Seven new tests / 115 assertions cover order/empty/duplicates/type boundaries,
independent later listing retaining contents/client IDs during a pending active
turn, change hints, object/metadata and malformed/native replies, duplicate wire
preservation, guards, wait-only timeouts, EOF, size/encoding-close/backpressure
without waiter leaks. Focused and both full suites passed on shared JVM/Babashka
code: **287 tests / 5,859 assertions each**, zero failures/errors, approximately
14:37 PDT. No unresolved failures. No paid/native provider/queue/tool call. Due
policy read; independent review/A/B deferred under exhausted authorization, without
Due execution findings/publication. Updated audit/docs and byte/CRC-verified bundle
(75 files).

## Completed checkpoint — October 12, 2026, thirty-first interval

Audited pinned Rust/Elixir duplex sends: both reject a second active user prompt,
without native expected-turn correlation. These paths expose interrupt/tool
permission response, not typed steer/queue or another runtime settings control.
This establishes a reference/current-path boundary, not impossibility for every
Claude transport. Keep overlap/raw-write and unsettled-control handover guards;
no Codex semantics, guessed envelope or queued delivery fallback. Source evidence:
work/claude-midturn-evidence.md. Known late same-session ambiguity is unchanged.

The planned additional-runtime-control fallback had no support in the pinned
references. Changed this interval's implementation to a bounded source-supported
duplex launch subset: model, system prompt and appended system prompt. Rust shares
these spawn fields with QueryCommand; Elixir duplex reuses Query.spawn_args. Reuse
print prompt validation/emission with top-level error paths; model is nonblank/no
NUL/not-leading-dash. Preserve explicit empty prompts and mandatory transport flags,
emit settings before optional stdio permission flag. Spawn settings persist locally
across sequential inputs, without proving native adoption or runtime mutation.

Four new tests / 61 assertions verify absent/empty/literal/attached values, invalid
and unsupported keys before launch, exact fixture argv, two managed turns and busy
active start/raw user/raw steer without writes or retargeting. Focused and both
complete suites passed on shared JVM/Babashka code: **291 tests / 5,920 assertions
each**, zero failures/errors, approximately 14:53 PDT. No unresolved failures.
No paid/native provider/model/control/tool call. Due policy read; independent review/
A/B deferred under exhausted authorization, without Due execution findings or
publication. Refreshed docs/audit and byte/CRC-verified source bundle (76 files).

## Completed checkpoint — October 12, 2026, thirty-second interval

Added Claude duplex tools, allowed-tools, disallowed-tools and permission-mode
launch settings using print validation/emission with top-level paths. Both pinned
wrappers expose these spawn fields; installed help confirms current six mode strings
and empty --tools value. Keep omission/native defaults and explicit tools [] distinct;
empty pattern vectors omit flags. Preserve literal native patterns and fixed
stream-json flags. Stdio permission exposure remains an independent boolean flag.
Legacy default alias/empty-list omission are not blindly copied over the print
contract. Source notes: work/claude-midturn-evidence.md.

Availability, permission filters/mode and stdio exposure remain native selections,
without invented conflicts, policy engine, auto-responses or enforcement/tool-effect
claims. Raw permission tool/bypass/transport overrides remain unsupported in this
subset. No runtime mutation or steering/queue capability added.

Four new tests / 92 assertions cover six modes, scalar/vector/omission/empty rules,
invalid-before-launch and legacy/unknown modes, exact fixture argv, independent stdio
exposure, sequential permissions/control outcomes and pre-admission ID rejection.
Initial test selected startup permission instead of active request; library rejection
was correct. Test now selects active ID and explicitly checks startup is unowned;
no runtime repair. Focused 8 tests / 153 assertions passed. Both complete suites:
**295 tests / 6,012 assertions each**, zero failures/errors, approximately 15:07 PDT.
No unresolved failures. Shared JVM/Babashka code; no paid/native provider/model/tool/
control call. Due policy read; review/A/B deferred under exhausted authorization,
with no Due execution findings/publication. Refreshed docs/audit and byte/CRC-verified
source bundle (76 files).

## Completed checkpoint — October 12, 2026, thirty-third interval

Added duplex max-turns, max-budget-usd and legacy max-thinking-tokens launch fields
through shared print numeric validation/emission and top-level error paths. Rust
guides turn/spend flags; Elixir reused spawn args plus earlier installed-parser audit
guide legacy thinking (no typed Rust legacy builder invented). Preserve absent
native defaults, explicit thinking zero, strict JS-safe counter integers and finite
positive JSON spend amounts, rejecting overflow/underflow and other invalid types.
Do not copy Rust's narrower u32 counter into the existing print contract.

Requested limits stay separate from Clajent managed prompt count, host timeout,
observed accounting and verified native enforcement. No host budget tracker/spend
guarantee, local decrement, stop/retry or runtime mutation. Preserve provider-shaped
cap error subtype/errors without timeout/cancellation relabeling or invented usage/
cost. Native scope/thinking precedence/enforcement remains unverified.

Four new tests / 107 assertions verify numeric boundaries/JSON decimal emission,
invalid-before-launch, exact argv, sequential managed reuse/nil accounting and cap
terminals with explicit next-turn handling. Initial fixture error-string expectation
corrected; no runtime repair. Focused 12 tests / 260 assertions passed. Both complete
suites passed on shared JVM/Babashka code: **299 tests / 6,119 assertions each**,
zero failures/errors, approximately 15:22 PDT. No unresolved failures. No paid/native
provider/model/tool/control call. Due policy read; review/A/B deferred under exhausted
authorization, without Due execution findings/publication. Refreshed docs/audit and
byte/CRC-verified source bundle (76 files).

## Completed checkpoint — October 12, 2026, thirty-fourth interval

Added duplex effort/fallback-model launch fields through shared print validation/
emission and top-level error paths. Pinned Rust/Elixir builders/shared spawn args
and installed help guide the five effort strings and opaque scalar fallback model
(including native comma-separated sequence). Preserve absence/literal strings and
attached leading-dash data without transport override or array/alias coercion.
Native capability, overload handling, chosen model and primary retry remain native-owned.
No local retry/fallback process, guessed legacy-budget conflict or runtime mutation.

Four new tests / 72 assertions verify enums and omission/literal/attached values,
shared order, invalid-before-launch, exact fixture argv, sequential managed inputs,
absent fabricated model/effort/accounting and native failure without an extra local
prompt. Focused 16 tests / 332 assertions and both complete suites passed on shared
JVM/Babashka code: **303 tests / 6,191 assertions each**, zero failures/errors,
approximately 15:36 PDT. No unresolved failures. Forwarding/lifecycle evidence only,
not native model/effort adoption or overload recovery. No paid/native provider/model/
tool/control call. Due policy read; review/A/B deferred under exhausted authorization,
without Due execution findings/publication. Refreshed docs/audit and byte/CRC-verified
source bundle (76 files).

## Native review follow-up — October 12, 2026

After the user's explicit native-subagent override, a read-only native reviewer
examined the current Claude duplex launch allowlist/argv, shared print validators
and launch tests. No actionable findings. The reviewer reported 33 additional
synthetic numeric cases on each runtime, including BigInt counters, integral
decimals, Float/subnormal values and overflow/underflow boundaries, with identical
argv or top-level invalid-input errors. These are targeted review probes, not
additional suite tests; the last full suite remains 303 tests / 6,191 assertions.

Caller inspection agrees that shared validation precedes process creation and
preserves model/option intent separately from native observation. No implementation
change or broad retest was needed. This was same-model review, not other-provider
review or live provider evidence. No Due execution, nested delegation, publication
or paid/native CLI/model probe. Budgeted live validation still needs new approval;
Due no longer holds up this independent review path.

## Completed checkpoint — October 12, 2026, thirty-fifth interval

Added duplex add-dir, mcp-config and strict-mcp-config through shared print
validation/emission with top-level paths before process launch. Both clean pinned
Rust/Elixir sources guide repeatable string flags and strict selection; the existing
print API supplies vector JSON-object serialization. Preserve literal paths/config
strings, order/duplicates and attached leading-dash data. Empty vectors omit, [{}]
emits an explicit JSON object, and strict true can stand alone; false/absence omit.
No local file reads, path resolution, MCP schema validation/server startup, effective
inventory/access-policy inference or transport override.

Four new tests / 126 assertions verify scalar/vector/JSON forms, omission/strictness,
invalid-before-launch, exact real synthetic child argv and two sequential managed
inputs without fabricated config observations/accounting. An initial JSON round-trip
test used the flag's index instead of its value (one JVM test error); fixed only the
test index. Focused Babashka 20 tests / 458 assertions passed. Final complete suites
`clojure -Srepro -M:test` and `bb test` both passed: **307 tests / 6,317 assertions
each**, zero failures/errors, approximately 15:51 PDT. No unresolved failures.
Native MCP loading, directory access and strict configuration enforcement remain
unverified; this is forwarding/lifecycle evidence. No paid/native CLI/model/tool/MCP
probe or Due execution/publication. Due policy read; live/A/B validation remains
budget-constrained. A read-only native same-model reviewer found no actionable issues in the mappings
and final four tests; caller source inspection agrees. The reviewer ran no probes;
this is not other-provider or live enforcement evidence. Refreshed docs/audit and
byte/CRC-verified source bundle (76 files).

## Completed checkpoint — October 12, 2026, thirty-sixth interval

Added duplex settings and setting-sources through shared print validation/emission
with top-level error paths before process creation. Clean pinned Rust/Elixir references
preserve explicit empty source strings and file/JSON settings; existing print API
adds JSON objects and source vectors. Opaque settings strings remain literal, with
attached leading-dash values and no local reads/parsing/schema validation. Source
entries are exact user/project/local strings; preserve order/duplicates, rejecting
whitespace/aliases rather than trimming. []/empty source string emits an explicit
empty scalar, distinct from omission. No implied hermetic/strict/bare flags or
inferred effective configuration, native loading/isolation guarantee or mutation.

Four new tests / 138 assertions verify omission/empty/object/literal/attached forms,
exact enum errors and top-level paths before child launch, independent real child
argv, JSON round-trip and sequential managed inputs with observed session/text and
nil accounting. Focused Babashka 24 tests / 596 assertions passed; both final full
suites `clojure -Srepro -M:test` and `bb test` passed **311 tests / 6,455 assertions
each**, zero failures/errors, approximately 16:05 PDT. No unresolved failures.
Native settings loading/precedence/isolation remains unverified; fixture evidence only.
Read-only native same-model review found no actionable issues and caller inspection
agrees; reviewer ran no extra probes. This is not other-provider/live evidence.
Due policy read; no Due execution/publication, live CLI/model/config probe or A/B.
Other-provider/live validation stays budget-constrained; native fallback keeps review
moving. Refreshed docs/audit and byte/CRC-verified source bundle (76 files).

## Completed checkpoint — October 12, 2026, thirty-seventh interval

Added duplex hermetic and exclude-dynamic-system-prompt-sections through shared
print validation/expansion. true/full chooses empty sources; project chooses user;
both enable strict MCP/exclusion. Matching explicit fields coalesce, false adds no
preset, contradictions and replacement-system-prompt exclusion fail before launch.
Preserve top-level single-field paths and root [] conflict path with keys/reason.
Audited clean pinned Rust/Elixir precedence differs: Rust later source setter can
override, Elixir explicit sources always win. Keep the existing stricter Clajent
print contract for consistent runner behavior rather than silently overriding.
No bare/hermetic CLI flag, auth selection, prompt transformation or inferred seal.

Four new tests / 130 assertions verify expansion, explicit agreement/contradiction,
unknown/type errors before launch, actual fixture argv, standalone exclusion/false
semantics, compatible appended prompts and literal sequential managed inputs for
both scopes with observed session/text and nil accounting. Updated old unsupported
hermetic expectation to unsupported hermetic-scope alias. Focused Babashka passed
28 tests / 726 assertions. Both full suites `clojure -Srepro -M:test` and `bb test`
passed **315 tests / 6,585 assertions each**, zero failures/errors, approximately
16:20 PDT. No unresolved failures. Native settings/source isolation, prompt relocation
and auth effects remain unverified. Read-only native same-model review found no
actionable issues; caller inspection agrees. Reviewer ran no extra probes; not
other-provider/live proof. Due policy read; no Due execution/publication, A/B or
extra paid/live CLI/model/config probe. Refreshed docs/audit and byte/CRC-verified
source bundle (76 files).

## Completed checkpoint — October 12, 2026, thirty-eighth interval

Added duplex agent, agents and agents-json through shared print validators/emitter.
Both clean pinned Rust/Elixir references expose string selection/definition builders;
installed help allows JSON-or-file definitions in print mode. Clojure object encoding
reuses the existing API. Preserve opaque nonblank/NUL-free names/strings, literal
values and attached leading dashes. Reject both definition aliases together, even
identical values, before launch with root [] conflict path and keys/reason. No local
name/file lookup, native schema validation, host delegation or persona adoption
inference. Unknown names absent from definitions remain native-owned selection intent.

Four new tests / 151 assertions verify alias/object/string forms, JSON round-trip,
wrong shapes/conflicts before child creation, exact real fixture argv, unresolved
names, preset combinations and two sequential literal managed inputs per alias,
with observed session/text and nil accounting. Initial focused load failed because
an extra parenthesis closed doseq before its second assertion; corrected test only.
Focused Babashka passed 32 tests / 877 assertions. Both final full suites
`clojure -Srepro -M:test` and `bb test` passed **319 tests / 6,736 assertions each**,
zero failures/errors, around 16:36 PDT. No unresolved failures. Native persona
selection/definition loading/execution remains unverified; the pinned Rust older-CLI
unknown-name caveat is not installed-version evidence. Read-only native same-model
review found no actionable issues; caller inspection agrees. Reviewer ran no probes;
not other-provider/live proof. Due policy read; no Due execution/publication, A/B or
extra live CLI/model/agent probe. Refreshed docs/audit and byte/CRC-verified source
bundle (76 files).

## Completed checkpoint — October 12, 2026, thirty-ninth interval

Added duplex system-prompt-file and append-system-prompt-file through shared print
string validation/emission with top-level errors. Elixir typed builders/reused spawn
args and existing installed CLI 2.1.296 hidden-declaration audit guide flags; pinned
Rust duplex/shared spawn has no typed file builders, so no Rust parity is claimed.
Preserve literal nonblank/NUL-free paths, attached leading-dash data and inline/file
combinations without local reads, path/existence checks or user-prompt injection.
Replacement file conflicts with exclusion/hermetic expansion before launch via root
[] keys/reason; appended file plus preset remains supported. Updated old documented
unsupported-file boundary. Public one-shot APIs remain unchanged.

Four new tests / 119 assertions verify path shapes, inline/file combinations,
invalid paths/conflicts before child creation, actual fixture argv and sequential
literal inputs in combined prompt and appended-file/hermetic cases with observed
session/text and nil accounting. Focused Babashka passed 36 tests / 996 assertions.
Both full suites `clojure -Srepro -M:test` and `bb test` passed **323 tests / 6,855
assertions each**, zero failures/errors, around 16:51 PDT. No unresolved failures.
Native file loading/composition/prompt adoption remains unverified; forwarding and
lifecycle evidence only. Read-only native same-model review found no actionable issues;
caller source inspection agrees. Reviewer ran no probes; not other-provider/live
proof. Due policy read; no Due execution/publication, A/B or extra live CLI/model/
prompt-file/config probe. Refreshed docs/audit and byte/CRC-verified source bundle
(76 files).

## Completed checkpoint — October 12, 2026, fortieth interval

Added duplex append-subagent-system-prompt and append-subagent-system-prompt-file
through shared print validation/emission. Neither clean pinned Rust/Elixir source
has typed setters; existing installed CLI 2.1.296 hidden-declaration audit guides
print-only flags/mutual exclusion, without wrapper parity or native adoption claim.
Inline text allows explicit empty/blank without NUL; file requires nonblank/NUL-free
literal path. Both together conflict before launch via root [] keys/reason, even
empty/matching values. Preserve attached leading dashes and root/agent/preset
combinations. No local file read, user-input injection, environment-setting API,
host worker creation or inferred child execution/effective subagent prompt.

Four new tests / 116 assertions verify empty/literal/attached values and shared
order, wrong types/inline-file conflicts before child launch, actual fixture argv
and two sequential literal root inputs per variant with observed session/text and
nil accounting. Focused Babashka passed 40 tests / 1,112 assertions. Both full suites
`clojure -Srepro -M:test` and `bb test` passed **327 tests / 6,971 assertions each**,
zero failures/errors, around 17:06 PDT. No unresolved failures. Native subagent
prompt/feature-switch/file/child effects remain unverified; fixture/source evidence
only. Read-only native same-model review found no actionable issues; caller inspection
agrees. Reviewer ran no probes; not other-provider/live proof. Due policy read;
no Due execution/publication, A/B or extra live CLI/model/subagent/prompt-file probe.
Cross-provider/live comparison remains authorization-constrained. Refreshed docs/audit
and byte/CRC-verified source bundle (76 files).

## Completed checkpoint — October 12, 2026, forty-first interval

Added duplex system-prompt-snapshot/no-session-persistence via shared print validation/
emission. Both clean pinned wrappers guide persistence; no typed snapshot setters
in audited files, so installed help/audit supplies on/off mapping and feature-dependent
recording limits. Preserve absent defaults, boolean false omission/true flag and
strict string enums with top-level errors before launch. Do not invent on+no-history
conflicts, local prompt cache/transcript deletion, session re-identification or
persistent/resumable metadata. Observed session IDs remain current-conversation evidence.

Four new tests / 106 assertions verify exact argv, wrong types/unknown strings before
launch, actual omitted/default/combined child argv, sequential observed session and
turn indices with literal prompts and nil accounting. Focused Babashka passed
44 tests / 1,218 assertions. Both fresh full suites `clojure -Srepro -M:test` and
`bb test` passed **331 tests / 7,077 assertions each**, zero failures/errors, around
17:22 PDT. No unresolved suite failures. Native recording/disk history/resume effects
remain unverified; forwarding and current-process lifecycle evidence only.

New workspace nREPL64642 (Clojure1.12.5) verified five pure shared print-option cases.
Duplex require then failed on older loaded process daemon! private metadata, despite
current source declaring it public; subsequent duplex form could not compile. Left
persistent namespace state intact, without full reload/live-var mutation. This REPL
duplex-load probe remains unresolved; it is not passing REPL lifecycle evidence.
Fresh-process JVM/Babashka checks passed independently. Native same-model static
review found no actionable source/test issues; caller inspection agrees, reviewer
ran no probes and did not independently investigate REPL state. Not other-provider/
live proof. Due policy read; no Due execution/publication, A/B or extra paid/live
CLI/model/persistence probe. Refreshed docs/audit and byte/CRC-verified source bundle
(76 files).

## Completed checkpoint — October 12, 2026, forty-second interval

Added duplex files/plugin-dirs/plugin-urls/betas through shared print validation/
emission. Clean pinned wrappers map resource/plugin/beta fields, while Elixir beta
lists use one variadic flag and retained Clajent print vectors use repeated flags;
no identical-argv or effective-header equivalence claim. Installed help and read-only
constant excerpts from resolved executable 2.1.296 confirm file/beta variadic syntax,
not parser accumulation or native effects. Preserve literal order/duplicates, scalar
beta convenience, empty-vector omission and attached leading dashes; reject wrong
API shapes before launch with top-level paths. No local resource/URL/path/header
validation, reads/downloads/plugin loading/auth mutation or inventory inference.

Four new tests / 152 assertions verify exact argv, unresolved native values,
duplicates/empty vectors/leading values, invalid-before-process, actual child argv
and sequential literal inputs/session/text with nil accounting. Focused Babashka
passed 48 tests / 1,370 assertions. Both fresh full suites `clojure -Srepro -M:test`
and `bb test` passed **335 tests / 7,229 assertions each**, zero failures/errors,
around 17:37 PDT. No unresolved suite failures. Native downloads/plugin startup/
beta headers remain unverified; forwarding/lifecycle only. Five pure shared-option
assertions passed in existing nREPL64642 outside suite count; no duplex reload retry
or process-namespace mutation. Prior stale REPL duplex load remains unresolved.

Native same-model static review found no actionable issues; caller inspection
agrees, reviewer ran no probes. Not other-provider/live proof. Due policy read;
no Due execution/publication, A/B or extra paid/live CLI/model/download/plugin/beta
probe. Cross-provider/live comparison remains authorization-constrained. Refreshed
docs/audit and byte/CRC-verified source bundle (76 files).

## Completed checkpoint — October 12, 2026, forty-third interval

Added duplex debug/debug-filter/debug-file through shared print validation/emission.
Both clean pinned wrappers map filter/file spawn fields; installed help and existing
print contract guide bare boolean convenience without invented wrapper setter parity.
True emits bare debug unless filter replaces it; false/absence omits bare, standalone
filter/file express enabling intent. Explicit false plus filter/file conflicts before
launch/root [] keys/reason; invalid fields identify top-level paths. Preserve literals/
attached leading dashes without local grammar/path checks, log-file writes/reads,
configuration mutation or effective-debug inference. Owned capture bounds unchanged.

Four new tests / 118 assertions verify exact argv, invalid/conflicting-before-launch,
actual child flags and absent requested log files, sequential literal root inputs/
session/text/nil accounting, 512-char preview/16384-char retained stderr tails and
stopped-child state. Fixture adds optional startup stderr_text (default unchanged)
for independent burst evidence. Focused Babashka passed 52 tests / 1,488 assertions.
Both fresh full suites `clojure -Srepro -M:test` and `bb test` passed **339 tests /
7,347 assertions each**, zero failures/errors, around 17:53 PDT. No unresolved suite
failures. Native logging/routing/filter/file effects remain unverified. Six pure
shared-options assertions passed in nREPL64642 outside suite count; prior stale
REPL duplex process metadata remains unresolved and untouched.

Native same-model static review found no actionable issues; caller inspection
agrees, reviewer ran no probes. Not other-provider/live proof. Due policy read;
no Due execution/publication, A/B or extra paid/live CLI/model/debug probe.
Cross-provider/live comparison remains authorization-constrained. Refreshed docs/
audit and byte/CRC-verified source bundle (76 files).

## Completed checkpoint — October 12, 2026, forty-fourth interval

Added duplex include-partial-messages/include-hook-events/forward-subagent-text
through shared print boolean validation/emission, preserving existing default/base
and true-only flags without transport duplication. Audited partial default differs:
Elixir removes the query option then pins the flag in duplex; Rust comments ownership
but audited build/shared/automatic global paths do not emit it. Preserve Clajent's
omission default and document explicit choice as an extension. Typed hook mappings
exist in both wrappers; forwarding uses installed-help/print contract evidence.

Four new tests / 126 assertions verify every boolean combination, exact real child
argv, invalid-before-launch and side/root semantics. Fixture adds optional per-turn
extra_events (default unchanged), supplying hook/opaque metadata and parent-tagged
user/delta under both false and true flags. Exact frames stay side messages, child/
foreign results cannot complete the gated root, root partial remains intact and root
terminal alone completes. Later no-hook case does not fabricate delivery from flags;
sequential reuse and literal root inputs retained. Initial fixture patch context
mismatch was corrected before applying edits; no runtime/test failure. Focused
Babashka passed 56 tests / 1,614 assertions. Both fresh full suites
`clojure -Srepro -M:test` and `bb test` passed **343 tests / 7,473 assertions each**,
zero failures/errors, around 18:10 PDT. No unresolved suite failures. Native event
emission/child execution remains unverified; forwarding/observation/fixture lifecycle
only. Five pure shared REPL assertions passed outside suite count; stale duplex
process metadata remains unresolved and untouched.

Native same-model static review found no actionable issues; caller inspection
agrees, reviewer ran no probes. Not other-provider/live proof. Due policy read;
no Due execution/publication, A/B or extra live CLI/model/hook/partial/subagent probe.
Cross-provider/live comparison remains authorization-constrained. Refreshed docs/
audit and byte/CRC-verified source bundle (76 files).

## Completed checkpoint — October 12, 2026, forty-fifth interval

Resolved observed workspace REPL duplex loading. Inspection found older private
daemon! with compatible promise return, private one-argument terminate!, missing
cleanup constants and existing required imports. Source now explicitly sets helper
visibility public and retains the legacy cleanup arity via no-op diagnostics.
Evaluated only four current helper/constant forms in the existing process namespace,
guarding handle-marker and snapshot/cancel roots; no process-namespace reset or
process/start! reload. Current owned-stdio/duplex/turn then loaded successfully.

A gated synthetic public handle created before refresh remained inspectable and
cancelled idempotently afterward. Marker/snapshot/cancel roots preserved. New duplex
completed two literal fixture turns, indices0/1 and observed session, then closed/
reaped child. Independent PID checks found both children stopped; disposable files
cleaned. Older loaded common snapshot format was not migrated (no process map);
this is bounded helper/duplex compatibility, not general hot-reload/API migration.

Three new tests / 17 assertions cover daemon values/errors, actual source helper
redefinition from stale private metadata in an isolated namespace, and real child
cleanup through both arities. Initial BB test wrongly expected qualified private
eval rejection; SCI allows it, so adjusted precondition and applied static review's
post-refresh metadata coverage suggestion. Focused BB 6 tests / 39 assertions passed
before final extra assertion. Early full suites passed 346 / 7,489; repeated after
coverage change: final `clojure -Srepro -M:test` and `bb test` each **346 tests /
7,490 assertions**, zero failures/errors, around 18:35 PDT. No unresolved suite or
observed duplex-load failures. Source review found no defect; coverage finding fixed,
caller independently verified effects. Same-model static review, not other-provider/
live validation. Due policy read; no Due execution/publication, A/B, new server or
extra paid/live CLI/model probe. Refreshed docs/evidence and byte/CRC-verified source
bundle (76 files).

## Completed checkpoint — October 12, 2026, forty-sixth interval

Added duplex restricted, safe-mode, disable-slash-commands, dangerously-skip-permissions
and allow-dangerously-skip-permissions through shared print boolean validation/emission.
True emits a native flag; false/absence omits it. Existing restricted plus active skip
or bypassPermissions conflicts retain root [] path, three diagnostic keys and reason.
Allow-bypass remains distinct from enabling bypass: restricted plus allow-bypass forwards
without a new host conflict. No host policy engine, auto-answer, env/auth/config mutation
or assumed native restriction/skill enforcement. Bare/auth/session/transport fields
remain separate. Both clean pinned wrappers guide the three common builders/emission;
restricted/allow-bypass have installed-help/print evidence without typed wrapper parity.

Four new tests / 177 assertions replace one obsolete unsupported-skip assertion (net
176 added assertions). Cover exact shared order and booleans, malformed/conflicting
settings before process creation, actual argv under omission/false/independent intents,
and controlled permissions under both restricted and active-bypass launches. Synthetic
requests stay pending until exact explicit allow/deny replies; original input preserved,
repeated reply rejected, writes do not settle root. Root terminal alone permits a second
literal turn with observed session/index; child stopped on closure and accounting nil.
Fixtures emit requests independently of argv, proving host behavior rather than native
policy/skill/bypass effectiveness. No fixture protocol changes.

Initial focused BB failed two text assertions: controlled fixture emits Controlled final
answer, not ordinary Final managed answer. Corrected test expectation; focused BB then
60 tests / 1,790 assertions passed. Existing JVM REPL reloaded duplex and confirmed pure
argv/conflict behavior. Test-namespace load unavailable because server classpath lacks
test; no classpath/process-namespace reset attempted. Fresh full `clojure -Srepro -M:test`
and `bb test` each passed **350 tests / 7,666 assertions**, zero failures/errors. No
unresolved suite failure. Caller directly inspected mappings and contracts; independent
other-provider review/A/B pending because live-call authorization is exhausted. Due
policy read; no delegated model work, Due execution/reporting, extra live CLI/model call
or publication. Updated canonical docs/audit and byte/CRC-verified source bundle.

## Completed checkpoint — October 12, 2026, forty-seventh interval

Added duplex advisor/autocompact using the shared print validator/emitter. Neither
clean pinned wrapper has typed setters for this pair; installed2.1.296 cached help/
read-only binary declaration and prior parser audit support explicit print extensions.
Advisor is an opaque nonblank no-NUL model string, leading-dash values attached.
Autocompact preserves integers100k–1M, auto, and suffix strings/case/units; print API
keeps stricter explicit-unit input, rejecting native numeric strings/shorthand rather
than adding new normalization. Absence preserves defaults; errors have top-level paths.
No local compaction, token estimate, advisor execution/compatibility check, retry,
window enforcement, session mutation or effective settings/accounting inference.

Four tests / 147 assertions check exact shared order/literal units/boundaries, malformed
settings before launch, actual argv under omission/single/pair settings and sequential
root reuse. Scripted compact_boundary system data retained exactly as side observation;
only root terminal completes. Later turn with no compact frame fabricates no event,
despite requested settings. Literal prompts/session/index/root text retained, usage/
cost nil, child stopped on closure. No fixture protocol changes. Remaining19print
fields classified in the duplex reference: permission handler2, identityselectors4,
label/workspace2, auth-sensitive bare1, communication2, Chrome1, transport/replay5,
terminal2. Rust explicitly omits brief/from-pr/suggestions/replay; Elixir forwards
its query subset, so no wholesale enablement or invented cross-wrapper parity.

Focused BB64tests/1937assertions passed, zero failures/errors. Existing JVM nREPL64642
reloaded duplex (not process namespace) and confirmed four exact argv and three invalid
window cases. No test-path/server change. Final `clojure -Srepro -M:test` and `bb test`
each passed **354 tests / 7,813 assertions**, zero failures/errors. No unresolved
suite failure. Caller directly reviewed scope/contract/source mappings;
other-provider review/A/B pending under exhausted live-call authorization. Due policy
read; no delegation, Due execution/reporting/publication or extra live advisor/model/
compaction probe. Canonical docs/audit and source bundle refreshed after verification.

## Completed checkpoint — October 12, 2026, forty-eighth interval

Added duplex name/worktree using shared print validation/emission. Both clean pinned
wrappers expose name and unnamed/named worktree builders and shared spawn emission;
cached installed2.1.296 help supports forms. Name opaque nonblank no-NUL string;
worktree false/absence omitted, true bare, string named with attached leading-dash
values. Literal whitespace/Unicode/path-like/shell-looking text preserved, descriptor
order unchanged. No local Git/workspace creation, path lookup/normalization, label-to-ID
selection, caller cwd/config mutation or invented independent-option conflicts.
Native workspace/label effects are unverified; requested worktree name is not a path
observation, and name is not session identity. Other lifecycle/auth/terminal fields
remain separate. Current remaining print descriptors17; ownership inventory updated.

Four tests / 157 assertions cover pure shared order/omission/literal forms, invalid-
before-launch, exact actual argv/initial cwd and sequential root identity/text/cleanup.
Synthetic peer now records cwd.txt using Path.cwd independently of argv; compare
canonical explicit ProcessBuilder cwd. No fixture Git or requested worktree created.
Scripted workspace metadata with differing label/path stays exact raw side observation,
not effective result settings; later no-metadata turn does not fabricate delivery.
Literal prompts/session/indices retained, accounting nil, child stopped on closure.
Fixture syntax and allowlist/emitter parity checked; no root/transport behavior change.

Focused BB68tests/2094assertions passed, zero failures/errors. Existing JVM nREPL64642
reloaded duplex only and passed five argv/four invalid-value cases; no process/test-
path/server reset. Final `clojure -Srepro -M:test` and `bb test` each passed
**358 tests / 7,970 assertions**, zero failures/errors. No unresolved suite failure.
Caller direct
source/contract inspection; other-provider review/A/B pending under exhausted live-
call authorization. Due policy read; no delegation, Due execution/reporting/publication,
extra live provider/model/Git/worktree/label call. Canonical docs/audit and source bundle
refreshed after verification. No claimed native workspace creation/auth/effects proof.

## Completed checkpoint — October 12, 2026, forty-ninth checkpoint

User steering added Git and a Spec/Malli decision. Verified empty private remote,
committed/pushed tested baseline15345a4 to main, then created native-runner-stabilization.
Excluded local caches/nREPL port and fixed three EOF whitespace warnings only.
Milestone grouping, checkpoint commits/branch pushes and green merge/main pushes
are recorded above and persisted in the existing heartbeat. No public publication.

Added explicit duplex bare boolean via shared print validation/emission. True flag,
false/absence omission; hermetic/safe-mode never imply bare. No auth read/change,
env override or inferred minimal/native auth effect. Two new tests/53 assertions
cover omission/invalid/preset independence, exact argv, cwd, sequential roots/cleanup.
Updated two obsolete unsupported-bare cases to a genuinely unknown bare-mode key.
Initial focused test caught the second old case; its child exited on stdin closure
when BB ended, verified no matching synthetic process remained. Final focused BB
70tests/2147assertions passed. Existing JVM REPL checked explicit/preset/nil cases.

Adopted Malli as the pilot direction for future unified data shapes; retain Spec-
compatible work checker functions and explicit provider semantic/state validation.
Optional0.20.1 example uses closed input/output schemas, compiled explainer adapted
to bounded plain problem data, and string-keyed generated JSON Schema. No core Malli
dependency or production validator migration. Both JVM :contracts and BB contracts:test
passed2tests/21assertions. First BB -Sdeps/-cp invocation missed the library; dynamic
dep loading then hit sandbox cache write permissions. Authorized cache access resolved
it; the final documented BB task passes. These were harness/tooling failures, not
Malli or runner defects. Decision/adoption gates/sources in DATA-CONTRACTS.md.

Full JVM/Babashka suites each360tests/8023assertions, zero failures/errors; optional
pilot counts are separate. Caller direct review; other-provider review/A/B pending
under exhausted live-call authorization. Due policy read; no delegation, Due execution/
reporting or extra provider/model/auth probe. Source docs/bundle updated; this verified
checkpoint is committed/pushed on the milestone branch after final diff inspection.

## Completed checkpoint — October 12, 2026, fiftieth checkpoint

User granted standing live runner testing authorization and noted Actions hours are
exhausted this month. Local JVM/Babashka checks are the merge gate; no configured
Actions workflow added or remote checks fabricated. Updated existing heartbeat for
approximately hourly useful two-provider live batches, alternating runtimes/checking
last batch, and bounded relevant checks before merges/after transport changes. The
old three-call cap is superseded for tests, not unrelated delegated model work.

Added optional :live JVM alias / bb test:live task, exact CLAJENT_LIVE_TESTS=1 gate,
strict optional single-provider selection and a guard on direct helper invocation.
Default suite cannot run paid tests even with flag set. One fresh print/exec turn each
asks for fixed structured marker in empty disposable cwd; bounded90s timeout, provider
no-edit controls, explicit cleanup/no automatic retry. Seven live assertions cover
completion, marker, observed session, exit0, callback event, stopped child, empty cwd.
Failing native results now retain ignored local diagnostics; no raw log publication.
Cleanup does not follow symlinks; synthetic regression proves external files survive.

Initial JVM Claude passed (2,618ms), Codex provider-exit1 (5,176ms), three live assertion
failures. Initial projection omitted diagnostics: cause remains unknown. Added local
failure retention before separate BB baseline; BB Claude2,374ms and Codex6,246ms passed
all14assertions. Added explicit selector and deliberately ran Codex-only JVM diagnostic
check (6,451ms), passing all7assertions. Five total fresh calls, no auto retry or hidden
extra continuation. All children stopped/cwd empty. This does not prove the initial
intermittent failure fixed. Exact curated batch evidence/versions/limits in LIVE-TESTS.
Last batch reference2026-10-13T02:43Z (October12 19:43PDT); unchanged periodic smoke
not due before approximately03:43Z. Claude reported total0.00083246USD; Codex cost unknown.

Initial no-opt-in JVM/BB runners skipped without calls. Final focused harness4tests/
36assertions passed, plus pure JVM REPL gate/plan checks. Final local JVM/BB suites
each364tests/8059assertions, zero failures/errors; optional paid suite counts are separate. No production
runner changes. Direct caller work, no Due execution/reporting/delegation or public
publication. Work/docs/bundle and verified checkpoint saved on active milestone branch.

## Completed checkpoint — October 12, 2026, fifty-first checkpoint

Added duplex fresh session-id through shared print UUID validation/emission, guided
by both clean pinned wrapper builders/shared emission and cached native help. String
case preserved; nil, names, padded/compact/braced/URN/object values rejected before
spawn with top-level path. No UUID version/history lookup/native duplicate check.
Explicit caller target stored separately; default sessions still accept non-UUID
observations. First root init compares case-insensitively before binding, retaining
native spelling. Mismatch fails with expected/observed originals, closes/reaps child,
never binds/fabricates requested context or retries. Existing exact changed-init rule
retains precedence; matching provider failures preserve original projection/reuse.

Four tests / 150 assertions plus one updated obsolete unknown-selector case. Verify
exact actual argv, UUID boundaries, both case directions, sequential literal inputs,
observed references and no session_id injection in user envelope. Child init retains
raw side frame and cannot bind/rescue missing root identity. Missing/invalid/mismatch
cases resolve waits, close/reap and reject later admission; provider failure and changed
init covered. Inspection follows write admission/root-frame consumption: mismatch
can follow prompt delivery, even queued startup init. No early-no-effects, handshake,
persistence or stronger late-terminal correlation claim.

First focused BB74/2283 passed, extended child coverage then final74/2297 passed.
Existing JVM nREPL64642 reloaded duplex/turn only; uppercase/omission/invalid argv
cases passed, no process-namespace reset. Final `clojure -Srepro -M:test` and `bb test`
each **368 tests / 8,209 assertions**, zero failures/errors.
Source allowlist/emitter parity and remaining15fields checked. No observed test failure.
Caller direct source/contract review; no Due execution/delegation/reporting or independent
other-provider review claimed. Optional Malli unchanged. No paid calls this interval;
last batch02:43Z just completed; initial Codex failure remains unclassified.

Milestone grouping clarified: bare/fresh identity and opt-in smoke foundation close
a small first group; broader continuation/fork belongs to the following group. Next
managed smoke must verify actual native behavior before closing this milestone.
Verified checkpoint/docs/bundle saved on native-runner-stabilization and pushed.

## Completed checkpoint — October 12, 2026, fifty-second checkpoint

Added separate :live-managed / bb test:live:managed gate, helper guards and optional
single-provider selection. At most two Claude sequential turns and one Codex managed
turn with literal marker, disposable no-edit cwd, existing auth and no retry. Claude
requests fresh UUID/tools[]/dontAsk/safe/strictMCP; Codex owned app-server stdio uses
read-only/never/ephemeral and disabled multi-agent/web search.90s turn waits,10s init/
thread waits; drain bounded side observations, retain ignored local failure traces,
explicit connection cleanup and symlink-safe fixture deletion. No production API change.

Native JVM group **2tests/29assertions passed**: three completed generations. Claude
session2fc73067-6460-4691-845e-1834ec4c89ad matched request across indices0/1, root marker
and event-count2 each. Codex init/thread/started ack separate from completed root;
thread01a1333a-2540-7232-8b47-f511d758e307, turn01a1333a-27d8-7372-b7d7-3ce249f64bf6,
marker/scoped count15. Both closed/reaped, cwd empty. Managed accounting unknown.
No retries. Last paid batch reference03:10Z /20:10PDT; unchanged hourly work not due
until approximately04:10Z. Prior one-shot Codex failure still unexplained.

Three synthetic tests/22assertions cover gate/plans, real fixture children/sequential
and init/ack/root distinction, timeout/cleanup/local diagnostic retention. Initial
extra timeout test missed io alias, corrected import; first REPL helper load found
stale live-support missing delete-tree!, corrected by loading current helper files.
No process namespace reset/provider calls in REPL; pure gate/plans then passed.
Early full suites370/8226 passed; final371/8231 on both JVM/Babashka, zero failures/
errors. No remaining local failure. Live group native only JVM; BB fixture parity,
not live managed proof. Broader controls/queue/permission/parameter effectiveness and
descendant cleanup remain unverified. Due policy read; caller direct review, no Due
execution/delegation/reporting or independent other-provider review claimed.

Small first milestone is complete under local merge gate plus scoped native smoke.
Checkpoint committed/pushed, then merge commit/main push and new continuation/control
branch after clean status/remote inspection. Docs/ZIP refreshed; no public publication
or Actions usage. Merge does not claim all native functionality stable.

## Completed checkpoint — October 12, 2026, fifty-third checkpoint

On native-continuation-controls (base/main merge2681804), added exact duplex resume
UUID selection. Both clean pinned wrappers provide resume setters/shared emission;
cached native help allows wider picker forms but Clajent accepts only canonical UUID
strings preserving case. Factored the existing print UUID check into shared internal
validate-session-id!, leaving print behavior unchanged. Resume validates before spawn,
emits after model/before shared settings, and passes request-level session context to
shared combination validation. Diagnostic session key maps to top-level resume; fresh
ID plus resume conflicts even if equal. Fork/latest/PR/raw selectors remain unsupported.

Resume uses the separate requested-session-id target slot. Root identity must match
case-insensitively; native spelling/default IDs/strict changed init preserved. Missing/
mismatched context closes/reaps without substitution/retry. Literal sequential input
has no injected session ID or resumed/history/durable/fork metadata. No local history
lookup/name selection/availability check; no guessed conflict with no-session-persistence.
Matching ID is identity evidence, not loaded-history/durability/fallback-effects proof.
As before, inspection follows write admission and can follow prompt delivery.

Three tests /108assertions replace one obsolete unknown-selector assertion (net107).
Unsupported-name test fixtures now use unknown resume-selector so no accidental launch.
Cover exact actual argv/order, UUID boundaries, shared conflict and false/true persistence
intent, sequential literal inputs/case-preserved references, missing/mismatch/changed
init and stopped-child rejection of later admission. Focused BB77/2404 passed; no test
failure. Existing JVM nREPL options/duplex/turn reload and uppercase/name/conflict cases
passed without process namespace reset. Final `clojure -Srepro -M:test` and `bb test`
each **374 tests / 8,338 assertions**, zero failures/errors.
Caller direct source/contract/allowlist review; no Due delegation/execution/reporting/
independent review claimed. No paid calls this interval; last managed03:10Z just completed.
Native resume/history loading remains unverified; earlier Codex failure unclassified.
Optional Malli/live groups unchanged. Docs/ZIP and verified checkpoint branch refreshed.

## Completed checkpoint — October 12, 2026, fifty-fourth checkpoint

Added separately gated Claude close/resume integration group with two bounded turns.
Fresh UUID, persistence enabled, one random synthetic token in the first prompt only;
close/reap first child before starting exact resume on a separate owned connection in
the same disposable cwd. Check native identity and token equality independently.
First-turn/cleanup failure prevents resume; wrong recall fails even with matching ID.
90s waits,5s cleanup, no retry, same tools[]/dontAsk/safe/strict MCP/no-edit controls.
Raw failures remain ignored local diagnostics; no manual history/auth reads. The toy
session intentionally persists through native history; the harness deletes its cwd,
not native history. Managed usage/cost remain unknown.

Four harness tests/28assertions pass on JVM/Babashka; default suites each
**378 tests / 8,366 assertions**, zero failures/errors. Both opt-out entrypoints skip
without launch. Existing JVM nREPL loaded helper files and verified pure persistence/
resume plans without process namespace reset. Caller direct review, no delegation.

Explicitly requested BB live run at2026-10-13T03:35Z passed **1 test /18assertions**,
two model turns, no retry: session86139b80-f03e-4c46-84e2-08ef5cf6d73b, distinct child
PIDs71446/71899, each local turn-index0/event-count2, identity and exact recall passed,
both closed/stopped, cwd empty. This establishes immediate close/resume toy history
recall on BB with Claude2.1.296/requested haiku; not generalized persistence/durability
or JVM native continuation proof. Earlier Codex native failure remains unclassified.
Docs/source bundle refreshed; commit/push on native-continuation-controls.

## Completed checkpoint — October 12, 2026, fifty-fifth checkpoint

Continued native controls with a separate opt-in Claude interrupt/settlement/reuse
probe (at most two turns). Admit interrupt after observed session/root partial text
while result remains pending; early completion fails not-exercised, not a skip/success.
Await local flush and correlated acknowledgment separately; require scoped root terminal
before a new marker turn. Preserve original terminal status/subtype/is_error, never
relabel it or infer tool termination. Reuse checks marker/same identity/index1. Owned
connection cleanup is bounded; failures retain raw diagnostics only in ignored work.
90s active/terminal/reuse waits,10s control wait,5s cleanup; no retry/no tool calls.
Existing managed bounded side-draining wait is shared as a documented harness helper.

Four additional harness tests/30assertions pass on JVM/BB: active partial admission,
ack-only timeout prevents reuse, terminal error then reuse, early completion fail,
gating and cleanup. Final default `clojure -Srepro -M:test`/`bb test` each
**382 tests / 8,396 assertions**, zero failures/errors. Both opt-out control entrypoints
skip; existing JVM nREPL helper load and disabled gate passed, no process reload.
Caller direct review; no delegated/Due execution/other-provider review claimed.

Targeted BB live probe at2026-10-13T03:40Z passed **1 test /14assertions**, two turns
without retry. Session2dd6ed64-c6d1-4493-983d-54f169d14fd9, control request
f639dae2-6c5d-4476-b853-14776a2de429: observed active partial, written, acknowledged,
root terminal failed/error_during_execution/is_error=true, then completed marker at
index1/same session. Child closed/stopped, cwd empty. Usage/cost/observed model unknown;
requested haiku, installed Claude2.1.296. This validates this BB Claude control subset,
not tool termination, permissions, steering, descendants or JVM native controls.
Four total Claude model turns this work batch (recall2,control2); no retries.
Prior initial JVM Codex one-shot failure remains unexplained. Most recent paid03:40Z;
no unchanged repeat before approximately04:40Z. New relevant transport probes separate.

These coherent Claude continuation/control checkpoints close native-continuation-controls:
commit/push, green merge commit into main/main push, then new native-codex-controls
branch for the next bounded group. Local checks are the merge gate; no Actions usage.
Docs/source bundle refreshed, with limits explicit. Keep broader native work ahead of
unified interface promotion. Current scope adds test harnesses, not a new public facade.

## Completed checkpoint — October 12, 2026, fifty-sixth checkpoint

Active branch native-codex-controls, base/main merge3c8fa96 (same tested tree as
Claude checkpointede11b5); main and both milestone branches saved on private origin.
Added separate exact-opt-in Codex steer/reuse probe: at most two turn/start requests
and one steering input. One owned stdio connection, ephemeral read-only/never thread,
disabled web/multi_agent/low effort, no-edit/tool/network/delegation toy prompts.
A steering input may cause extra model generation; request counts are not billed-call
ceilings. Await observed active turn/root partial, then literal random marker supplied
only in steering input. Require written/acknowledged captured turn, scoped completed
terminal and exact steered marker before same-thread/distinct-turn marker reuse.
Early completion fails not-exercised; receipts/wrong answers fail without reuse/retry.
90s active/terminal/reuse,10s setup/start/control,5s cleanup, local-only diagnostics.
Shortened generation prompt to800 lines because Rust reference documents input delivery
at an item boundary. Rust8af7cfb and Elixir5a886b5 clean pinned references inspected;
Rust contains typed app-server steering, Elixir scan exposes no corresponding path.
No delegation/Due execution or independent other-provider review claimed.

Six synthetic tests/46assertions cover gate/plans, active target/literal input, effects/
reuse, wrong answer after ack, ack-only timeout, RPC rejection and early completion.
Fixture controlled final text/complete-after-ack extensions preserve existing defaults.
Initial JVM full388/8442 passed; BB full had one EOFException in prior Claude resume
rejection test: stopped peer may leave empty/truncated input log, but an upper-bound
assertion tried decoding JSON. Final diff inspection found the first edit matched the analogous fresh-ID assertion,
while the failing resume assertion still parsed JSON. Corrected both upper-bound
assertions to count physical records;
no delivery/parsing guarantee is inferred from such a partial log. Renamed test helper
that shadowed clojure.core/methods. Final `clojure -Srepro -M:test` and `bb test` each
**388 tests / 8,442 assertions**, zero failures/errors. Both disabled entrypoints skip.
Existing JVM nREPL loaded harness/pure disabled gate/prompt with no process reload.

One new targeted JVM native invocation at2026-10-13T03:52Z passed **1test/19assertions**:
thread01a13363-7c09-7071-9fa8-4ed470fae2a6,
steered turn01a13363-7e20-7923-bacf-d25a104abdac, request3 written/acknowledged/matching;
active partial, root completed/scoped/exact random marker; reused turn
01a13363-9662-7b21-90ea-ca9eae2477d6 completed same-thread/fixed marker. Child closed/
stopped, cwd empty. Exactly two turn starts plus one steering input; no retry.
Native model/usage/cost remain unprojected/unknown. Codex installed reference0.162.0.
This validates this JVM text-steering/reuse subset, not BB native controls, interrupt,
approvals, queue consumption, full parameter effectiveness or descendants. Earlier
initial JVM Codex one-shot failure remains unexplained; current success does not fix it.
Most recent paid03:52Z; no unchanged repeat before approximately04:52Z. New relevant
transport probes remain separate. Local checks gate; no Actions usage. Docs/ZIP and
verified checkpointd815196 saved on private origin; the fixture assertion follow-up
also committed/pushed without rewriting history. Keep branch active for next chunk.

## Completed checkpoint — October 12, 2026, fifty-seventh checkpoint

Added separately gated owned Codex interrupt/settlement/reuse probe: at most two
turn/start requests. Shared bounded promise/observed-active-partial waits and800-line
toy prompt with steering harness; no production API change. Owned ephemeral read-only/
never thread, disabled web/multi_agent/low effort, existing authentication, no tools/
files/network/delegation inputs. Typed interrupt captures threadId/turnId, local flush
and correlated RPC ack remain separate. Response does not echo turn ID; retained target
is local correlation, not invented native echo. Require projected/native interrupted
AND matching scoped root terminal before same-thread/distinct-turn marker reuse.
Completed/failed terminals after ack fail; early completion is not-exercised. No retry,
queue/start fallback or host close relabeled native interruption.90s active/terminal/
reuse,10s setup/start/control,5s cleanup. Failed probes preserve active snapshot/original
settled result when available and stopped-child stderr under ignored local diagnostics.
Rust pinned8af7cfb turn_interrupt reference requires explicit IDs and documents native
interrupted status; existing Elixir5a886b5 reference has no app-server guide. Caller
direct implementation/review; no Due delegation/execution/independent model review.

Seven new tests/56assertions: gate, active target/wire, interrupted/reuse, completed/
failed false-positive rejection, ack-only timeout, RPC rejection/no fallback, early
completion with retained original result, wrong reuse marker and child cleanup. Fixture
terminal_status override leaves prior default semantics intact. Focused BB control
harnesses13tests/102assertions passed. Final `clojure -Srepro -M:test` and `bb test`
each **395 tests / 8,498 assertions**, zero failures/errors. Both disabled entrypoints
skip; existing JVM nREPL helper load/gate passed without process reload. No failure
observed this interval; the prior Claude fixture log correction remains green.

One new targeted BB native invocation at2026-10-13T04:05Z passed **1test/18assertions**:
thread01a1336f-4423-76c1-99c3-100aabd5cb1e,
interrupted turn01a1336f-4659-70f0-8ca1-fc04f75a327c, request3 written/acknowledged/
captured-target-matched; active partial and matching root native/projected interrupted.
Reuse turn01a1336f-52c3-7270-84b0-4a88c68963c4 completed on same thread/exact marker.
Child closed/stopped, cwd empty. Two turn starts, no retry; native model/usage/cost
unprojected/unknown, installed Codex reference0.162.0. This validates this BB text
interrupt/reuse subset. JVM native interrupt, BB native steer, approvals, queues,
full parameter effectiveness and descendants remain separate. Prior initial JVM Codex
one-shot failure remains unclassified; current success does not explain it. Most recent
paid04:05Z; no unchanged repeat before approximately05:05Z. New relevant probes separate.

Together with JVM steer/effect/reuse this closes the coherent native-codex-controls
milestone: checkpoint/private push, local-green merge commit/main push, then active
next branch native-codex-queues. Merge tree must match tested checkpoint tree. No Actions
usage; local checks remain the merge gate. Docs/source bundle refreshed; shared public
JVM/BB API preserved, unified facade not promoted yet. Remaining runtime coverage and
experimental boundaries are explicit rather than implied by a milestone merge.

## Completed checkpoint — October 12, 2026, fifty-eighth checkpoint

On native-codex-queues (base/main29237d9; prior control checkpoint3f0e336), added a
separate exact-opt-in idle queue-consumption probe. One fresh owned thread/submission,
explicit experimentalApi=true, receipt plus complete one-page exact ID/caller/text
listing before one selected queued start, then scoped completed exact marker and fresh
empty listing. Local writes, receipt, observed start, completion and queue removal
are separate checks. Stage-specific failures stop without selection/ordinary turn/steer
fallback/retry.10s RPC/setup/start,90s root,5s cleanup; no edits/tools/network/delegation
inputs, read-only/never and disabled web/multi_agent/low effort. Raw failures local-only.
No fixture transport change. Schemas supply experimental endpoints, pinned Rust generic
transport lacks typed queue helpers and Elixir lacks app-server guide; no delegated/
Due execution/other-provider review. Optional Malli/public API unchanged.

Initial seven fixtures56assertions/default402/8554 each passed; disabled runners skip.
JVM native04:20Z failed at add after successful initialization/fresh ephemeral thread:
RPC-32600 explicitly says ephemeral thread does not support queued submissions. No
listing/explicit start followed; closed child/empty cwd. Live1test/20assertions,
13failures/0errors; raw evidence ignored codex-queue-c92d6f37-cd44-4620-9727-d7001ab92171.edn.
Native thread01a1337d-8514-7603-b2a9-41c96d28fa90. Investigated before changing plan.

Changed only this group's fresh thread to explicit ephemeral=false (toy native history
may persist; no manual history/auth reads/deletion). Fixture-tested actual wire and
preserved other group settings. Also fixed report client-ID match to inspect native
queuedSubmission echo, not captured intent that had misleadingly reported true on the
RPC rejection. One deliberate new JVM invocation04:25Z then accepted native queue
receipt (ID01a13381-f6e7-7812-91b8-7d75e9a3ccbb, matching caller echo), but first listed
page was empty/count0/nextCursor nil. Thread01a13381-f4fc-7be3-a56c-85f2981fec7b.
Probe failed acceptance queue-before, before any explicit queued-start request;
1test/21assertions,10failures/0errors. Child stopped/empty cwd. Local raw file
codex-queue-d5ce4f32-9c8b-44be-a7eb-56e85267d95d.edn retained. Receipt has only id/input/
clientUserMessageId, no status/state explaining disappearance. Automatic consumption
is a hypothesis, not proof. Model activity/usage/cost unknown; no delivery/completion
claim and no more live calls this interval. Two native invocations, no automatic retry.

The first harness drained raw notifications without retaining them; this limits the
original failure traces, so original unsolicited starts/completions cannot be recovered
from those files. Changed bounded drain to preserve notifications in local trace and
fixture-tested queue-change retention. No native run used the final recorder yet.
Seven final harness tests/61assertions; final JVM/BB default each
**402 tests / 8,559 assertions**, zero failures/errors. Existing JVM nREPL helper load,
disabled gate/experimental flag and new persistence intent verified without process
reload. Paid native group remains failing/unverified despite green synthetic suite.
Most recent native04:25Z; no unchanged repeat before approximately05:25Z. Earlier initial
one-shot Codex failure also remains unclassified. No Actions usage; local source/docs/
ZIP and checkpoint committed/pushed, keep queue milestone unmerged pending validation.

## Completed checkpoint — October 12, 2026, fifty-ninth checkpoint

Investigated queue receipt/empty listing before another native run. Official OpenAI
app-server docs fetched: general notification/terminal lifecycle, no thread/queue
experimental details. Installed codex-cli0.162.0 confirmed (read-only version emitted
nonfatal PATH-alias permission warning). Guessed old processor paths returned404;
release source index confirmed tag exists and handler moved to request_processors/
thread_queue_processor.rs. Version-aligned ref rust-v0.162.0, tree
c1382380de69521303b416720a52f42d51af6248. Handler rejects ephemeral threads; queue service
ext/queue/src/service.rs enqueue wakes a loaded idle thread, idle lifecycle dispatch
starts queued input, deletes it on successful start. Source supports the prior empty
listing explanation, without reconstructing earlier dropped native events. Explicit
selected start operates on remaining queued input/idle state; it is not required for
idle automatic dispatch. Source also excludes interrupted-idle dispatch, guiding next
bounded mid-turn/interrupt/selected-start probe. Read-only upstream source scratch stays
ignored; no Due delegation, model comparison or independent provider review claimed.

Added separate automatic observation group, leaving prior failed selected-start group
unchanged. One fresh owned non-ephemeral thread/sole queued marker, local message lease
claimed before enqueue, preexisting-turn guard, preserve pre-ack starts/completions,
bind only matching-thread observed turn/started; require same-turn final agent answer,
completed root terminal/exact random marker then complete empty queue page. No explicit
turn/start, queue/start, replacement or steer. No invented submission-to-turn native
echo/general adoption API.90s/2048frames observation,10s RPC,5s cleanup. Raw trace always
retained locally even on success; toy native history may persist, no history/auth reads.
Fixture automatic modes preserve existing defaults. Four tests/28assertions cover gate,
start/final/empty queue without start RPC, wrong marker, terminal before start, foreign
thread and receipt-only timeout, retained evidence/stopped child. Initial patch context
mismatch repaired before tests; no test failures. Final JVM/BB each
**406 tests / 8,587 assertions**, zero failures/errors. Both disabled entrypoints skip;
existing JVM nREPL helper load/disabled gate passed without process reload.

One new purposeful BB diagnostic at2026-10-13T04:44Z passed **1test/12assertions**:
thread01a13392-ce66-7f72-8719-f46a2f1e1950,
receipt01a13392-d0dc-7401-9025-1f32314ed076,
unsolicited turn01a13392-d0e1-7e81-8994-7dfe807cebcc, matching completed/exact marker,
post-completion empty queue, stopped child/empty cwd. One queue/add, no explicit start/
replacement/steer, no retry. Raw trace local ignored
codex-queue-observe-dbf55667-78f7-4dab-9120-ce086de1fd92.edn. Model/usage/cost unprojected.
This verifies this BB fresh idle automatic queue-consumption subset. Older explicit-idle
probe remains failed because its pre-start listing assumption does not hold here;
not weakened into success/skip. Prior ephemeral limitation remains, and earlier one-shot
Codex failure is unexplained. JVM automatic parity, mid-turn queue/selected start,
mutations/approvals/descendants remain separate. Last native04:44Z; no unchanged repeat
before05:44Z. Docs/ZIP/checkpoint private commit/push, keep queue milestone active/unmerged.

## Completed checkpoint — October 12, 2026, sixtieth checkpoint

On native-codex-queues (prior checkpointfe6c7e8), added separate exact-gated mid-turn
queue/interrupt/selected-start harness. Require active observed partial and complete
exact-ID/caller/text queue page before interruption; acknowledgment and matching native
interrupted root terminal are separate. Require same pending item afterward before
explicit ID selection, distinct scoped completed marker then empty queue. At most two
starts, one enqueue and one interrupt, bounded waits/cleanup, no early-completion success,
replacement/steer fallback or retry. Fresh owned non-ephemeral read-only/never toy thread,
no tools/files/network/delegation, disabled web/multi_agent/low effort. Native toy history
may persist; existing auth only, no manual history/auth reads. Available bounded side
observations/native RPC/terminal evidence retained locally even on success, not a full
wire capture. Internal/public shared JVM/BB API and optional Malli pilot unchanged.

Existing fixture modes suffice, four tests/65assertions; rejected add/missing active or
post-interrupt input/wrong root status/ack-only timeout/wrong marker/early completion
never cause replacement or retry. Default JVM/BB each **410 tests / 8,652 assertions**,
zero failures/errors. Disabled live entrypoints skip; existing JVM nREPL load/disabled
gate checked without process namespace reload. Test helper renamed to avoid core methods
shadow warning; strengthened terminal-retention assertion, focused BB passed/final JVM
suite passed. Direct caller implementation/review; no Due/model comparison/provider
independent review claimed.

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

Verified checkpoint/private push, coherent native queue subset merge commit/main push,
then active native-queue-mutations branch. Tested tree must equal merge tree. No Actions,
raw trace staging, public publication or separate chats. Docs/source ZIP refreshed.

## Completed checkpoint — October 12, 2026, sixty-first checkpoint

On native-queue-mutations/base51563f0, added separately gated interrupted-thread queue
mutation probe. Observe active partial/correlated interrupt/matching interrupted native
terminal before adding three inputs. Require exact complete initial listing, replacement
receipt plus fresh content listing, reorder acknowledgment plus fresh order/content,
three true delete receipts then empty complete page. Claim message lease after root
settlement; watch bounded available notifications while waiting RPC promises and reject
unexpected owned starts/turn IDs.2048 observation guard/10s RPC/90s active/root/200ms final
window/5s cleanup. No selected start, retry, queued-delivery/permanent inactivity claim.
Fresh owned non-ephemeral read-only/never no-edit/no-tool thread, web/multi_agent disabled,
requested low effort, existing auth. Native toy history may persist, no manual history/
auth reads. Raw available RPC/side/native terminal evidence local-only even on success.
Public/shared JVM/BB API and optional Malli pilot unchanged; direct caller work.

Existing fixture modes suffice, four tests/54assertions cover gates/sequence/effects,
wrong interrupted root, rejected mutations, missing fresh listing effects, false delete
and unsolicited start/no fallback. Initial focused fixtures passed; corrected an overly
strict one-add count to actual three-input bound because notifications can race RPC
replies before detection. No observed failures. Default JVM/BB each **414 tests / 8,706
assertions**, zero failures/errors. Final focused JVM/BB4/54 pass; disabled live entrypoints
skip, existing JVM nREPL helper load/disabled gate verified without process reload.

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

Verified checkpoint/private push, coherent mutation subset merge commit/main push, then
active native-queue-selection branch. Tested merge tree equals checkpoint tree. Source
bundle/reference refreshed; raw traces excluded, clean checkout. No independent model
review or Due reporting/A-B outcome invented for direct caller work.

## Completed checkpoint — October 12, 2026, sixty-second checkpoint

On native-queue-selection/baseed2dd01, added separately gated two-item non-head selected
consumption plus automatic remaining turn. Fresh owned non-ephemeral read-only/never
no-tool/no-edit thread, active partial/correlated native interruption/matching terminal,
two exact listed random-marker inputs and explicit second-ID selection. Require scoped
completed second marker, sole distinct matching-thread automatic start/final first
marker/completed root then empty complete queue. Retain pre-ack/managed side observations
while waiting selected start/root, replay after ID is known, drain final side queue before
connection lease claim. Missing/foreign starts cannot establish completion. Two explicit
starts/two submissions/one interrupt/three expected roots, bounded waits/2048 observations/
cleanup, no substitution/fallback/retry/general public adoption API. Toy native history
may persist; existing auth only/no manual history or auth reads. Shared API/Malli unchanged.

Opt-in fixture auto_tail setting preserves defaults and covers events before/after selected
acknowledgment. Initial helper parse failed for one missing close delimiter; repaired
before any execution/native call. Focused BB4/60 passed, default JVM/BB each **418 tests /
8,766 assertions**, zero failures/errors. Tests cover exact second ID/both markers, side
handover/pre-ack retention, wrong answers/remaining interrupted terminal/extra turn/leftover
input/missing or foreign start timeout. Python fixture compile/both disabled runners and
existing JVM nREPL helper load/gate passed without process namespace reload.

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

Verified checkpoint/private push, coherent selection subset merge commit/main push, then
active native-turn-options branch. Merge tree equals tested checkpoint tree. Source bundle/
reference refreshed, clean checkout/raw traces excluded. No Due finding/report or A/B
outcome invented for direct caller work.

## Completed checkpoint — October 12, 2026, sixty-third checkpoint

On native-turn-options/basefecc8e4, added pure managed turn/start params and optional
closed four-argument start! options model/effort/summary, preserving three-argument call.
Version-aligned0.162.0 schema permits nullable string model, nullable nonempty model-
advertised effort and nullable auto/concise/detailed/none summary. Preserve explicit nil
(JSON null) versus omission and exact empty model/whitespace/future effort strings;
NUL-free text boundary is a local guard, not a native schema claim. Reject map records,
unknown/owned threadId/input/string alias keys and wrong values before lease/RPC/worker,
with indexed errors/no original value. Exact start-params retain requested intent on
success/failure; no observed setting/model/adoption or sticky reset inference. Native
availability remains server-owned; no fallback/retry, queued/steer option expansion,
core/public API or Malli dependency change.

Read pinned Rust8af7cfb app-server TurnStartParams: typed model/effort, sticky documentation
and raw extra mapping; summary has no typed setter. Elixir5a886b5 exec model/config
builder has no app-server counterpart. References clean/unchanged, no reference tests
or provider calls. Corrected a guessed Elixir commands/exec path using rg --files.
Reference Rust AGENTS read; its repo-specific Rust push requirements do not apply to
Clajent or read-only source inspection. Due caller policy read; direct caller work,
no delegated/model comparison or independent provider review claimed.

Five focused BB fixtures/94assertions initially passed: pure presence/domains, no invalid
lease/RPC/worker admission, real exact wire/captured intent/nulls/legacy/sequential reuse,
invalid ready-peer writes, exclusivity and RPC rejection without retry. First full JVM/BB
423tests/8860assertions each had7failures/0errors: three older early-completion fixtures
save original three-arity start! inside a three-arity Var wrapper; new legacy arity had
called global start! at arity4, causing ArityException instead of starting a fixture turn.
Kept those meaningful fixtures unchanged. Legacy arity now calls pure mapping/launch
directly, preserving saved-function wrappers. Full repaired JVM/BB each **423 tests / 8,860 assertions**, zero failures/errors.
Existing JVM nREPL narrow turn namespace refresh/pure mapping passed without process
namespace reload or live calls. No new paid batch; latest remains05:27Z.

Verified checkpoint/private push on native-turn-options; keep this milestone branch
active while filling remaining stable turn fields, no main merge yet. Docs/reference/
source ZIP refreshed, raw live traces excluded. Native parameter effectiveness, remaining
runtime parity, approvals and descendants remain separate.

## Completed checkpoint — October 12, 2026, sixty-fourth checkpoint

On native-turn-options/priorfaeca16, added :output-schema managed turn option mapped
explicitly to outputSchema. Reuse internal.data/json-data? before lease/RPC/worker;
retain omission, explicit null, false/true, nested string-keyed JSON/vectors/finite numbers
and raw extension data exactly, without loading files/coercion/defaults/schema compilation
or semantic/provider acceptance claim. Non-JSON objects/functions/records/sets/lists/
ratios/nonfinite floats/keyword-keyed objects fail with bounded indexed errors/no value.
Preserve previous model/effort/summary and legacy wrappers, exact start-params and raw
text results; output schema request does not locally validate an answer. Core/public API,
Malli pilot and transport/lifecycle guards unchanged.

Inspected version-aligned0.162.0 outputSchema JSON Value definition, pinned Rust8af7cfb
serde_json::Value setter and Elixir5a886b5 --output-schema file-path setter. No reference
changes, provider calls or automatic native feature inference. Due caller policy read;
direct caller implementation/review, no delegation/model comparison/provider-independent
review claimed. Native effects remain a later bounded structured-answer validation probe.

Five new BB focused tests/73assertions pass: literal domain/presence/native field name,
invalid pre-admission values, real schema/false/null/legacy/combined wire and sequential
reuse, request-valid versus plain fixture answer, exact1MiB outgoing request/oversize
lease+RPC release/reuse, close/snapshot during schema encoding/no turn write/stopped child.
Updated former unsupported-schema test to reject keyword-keyed schema now the field is
supported. No observed failures. Full JVM/BB each **428 tests / 8,933 assertions**, zero
failures/errors. Existing JVM nREPL narrow turn refresh/false-schema+null-model mapping
passed without process namespace reload. No paid run; latest remains05:27Z.

Verified checkpoint/private push on active native-turn-options; keep milestone open for
remaining stable fields, no main merge. Docs/reference/source ZIP refreshed, ignored raw
traces excluded. Earlier native failure records and runtime/approval/descendant limits
remain explicit; mapping fixtures do not establish native structured-answer enforcement.

## Completed checkpoint — October 12, 2026, sixty-fifth checkpoint

On native-turn-options/priordbbe15d, added nullable :cwd/:service-tier/:service-tier-for-turn
managed turn options with explicit native names cwd/serviceTier/serviceTierForTurn.
Preserve missing/null/empty/exact NUL-free strings, relative paths and future tier values
without normalization/local availability validation. Both tier fields remain distinct;
0.162.0 schema describes cwd/serviceTier as sticky, serviceTierForTurn as start-only/
inherited on omission-null without changing thread tier or a turn being steered. No
injected reset on subsequent omission, precedence/adoption/latency/cost claims, path
resolution/creation or ProcessBuilder cwd change. Reuse model nullable text validation;
core/public API/Malli and all lifecycle/ownership limits remain unchanged.

Read pinned Rust8af7cfb cwd setter/raw extras, Elixir5a886b5 exec --cd versus Config
working_dir process launch, version-aligned field descriptions. No reference edits,
provider execution or Due delegation/model comparison/independent model review. Due
caller policy read. Initial guessed stdio paths absent; rg located owned_stdio.clj.

Three focused BB tests/96assertions pass: exact domains/native names/null/absence,
invalid values/aliases before lease/RPC/worker, real combined schema/model/tier requests,
sequential omitted/null/legacy calls without local resets and unchanged child actual
cwd/PID. Added explicit synthetic fixture/cwd diagnostic; not a native method or native
workspace adoption claim. Default peer behavior unchanged. Full JVM/BB each **431 tests /
9,029 assertions**, zero failures/errors; Python fixture compile and existing JVM nREPL
narrow turn refresh/pure relative cwd/null sticky/default per-turn mapping pass without
process namespace reload. No observed failures or paid calls; latest native remains05:27Z.

Verified checkpoint/private push on active native-turn-options; keep milestone open
pending remaining stable fields, no main merge. Docs/reference/source ZIP refreshed,
raw traces excluded. Native parameter effectiveness and earlier runtime/approval/
descendant/failure limits remain explicit.

## Completed checkpoint — October 12, 2026, sixty-sixth checkpoint

On native-turn-options/prior006cc26, added nullable :approval-policy/:approvals-reviewer
turn mappings to approvalPolicy/approvalsReviewer. Exact absent/null/named/granular policy
flags and compatibility reviewer spelling preserved without coercion/defaults. Extracted
existing thread predicate verbatim into internal.codex-policy, with shared reviewer set
looked up by both validators; accepted thread domain/error paths and explicit nil rejection
unchanged, while turn nil is valid. Settings retain requested sticky intent, not native
routing/grants/local approval authority or a response. Core/public/Malli and existing
pending-request/identity/expiry/control state machine unchanged.

Read native0.162.0 nullable AskForApproval/ApprovalsReviewer descriptions, pinned Rust
approval_policy setter/raw extras and Elixir exec config mapping. Supported granular
subset retains required booleans sandbox_approval/rules/mcp_elicitations and optional
request_permissions/skill_approval, absent optional flags/explicit false; nested nil and
unknown flags rejected by unchanged client predicate. Reviewer user/auto_review/
guardian_subagent stays exact. No reference/provider/auto-review/delegation execution.
Due caller policy read; direct caller review, no A/B or independent provider review claim.

Four focused BB tests/85assertions passed: shared thread-turn domains/nullability,
invalid indexed pre-admission cases/aliases, real flags/reviewer/null/legacy/schema wire,
setting intent versus explicit command-response and pending terminal expiry. Synthetic
never/auto_review fixture deliberately still requests approval; no local automatic reply
is synthesized, only explicit scoped decline sent, remaining request expires after root
terminal. This does not establish native auto-review behavior. Full JVM/BB each
**435 tests / 9,114 assertions**, zero failures/errors; no observed failures. Existing
JVM nREPL narrow policy/thread/turn refresh and pure mappings passed without process
namespace reload. No new paid calls; latest native remains05:27Z.

Verified checkpoint/private push on active native-turn-options; milestone open/no main
merge. Docs/reference/source ZIP refreshed, raw traces excluded. Earlier native limits/
failure records and actual parameter effectiveness remain explicit.

## Completed checkpoint — October 12, 2026, sixty-seventh checkpoint

On native-turn-options/prior60ba946, added nullable :permissions and :sandbox-policy
turn mappings. Version-aligned0.162.0 turn handler checks both Rust Option fields
is_some: local conflict requires both non-null, including empty profile selection;
null/omission remains exact. Supported tagged JSON maps readOnly/dangerFullAccess/
externalSandbox/workspaceWrite retain optional omission/false/empty roots with no
coercion/defaults. Named profiles are NUL-free literal strings without local lookup;
writableRoots are vectors of lexical host-absolute NUL-free strings, without path
normalization/existence checks/creation or permission-grant inference. Closed policy
subset rejects malformed/unknown fields/records; not an upstream extension prohibition.
Shared policy namespace now hosts sandbox predicate; existing thread approval/sandbox
contracts, public core and Malli unchanged.

Read pinned Rust8af7cfb turn generic extras, Elixir5a886b5 CLI sandbox distinction and
native release-tag turn source/schema. Source fetched only into ignored work scratch;
reference checkouts unchanged. Due caller policy read; direct caller implementation/
review, no Due delegation/findings/A/B/provider-independent review claimed. No paid,
model/tool/auto-review execution. Latest native batch remains05:27Z.

Initial focused test load found one missing closing test delimiter; corrected before
execution. Five focused BB tests/99assertions pass: supported exact variants/null/conflict,
invalid pre-admission values/aliases, actual child wire/current-option/legacy reuse,
oversize policy/no write/lease+RPC release/reuse, responsive snapshot/close during encoding/
no write/stopped child. Existing JVM nREPL narrow policy/turn refresh and pure sandbox/
null profile mapping passed without process namespace reload. Full JVM/BB each
**440 tests / 9,213 assertions**, zero failures/errors. No runtime test failures.

Verified checkpoint/private push on active native-turn-options; milestone open/no main
merge. Docs/reference/source ZIP refreshed with raw traces excluded. Mapping does not
establish native permission effects; previous failure records/runtime/approval/descendant
limits remain explicit.

## Completed checkpoint — October 13, 2026, sixty-eighth checkpoint

On native-turn-options/prior63809de, added nullable :disabled-plugin-ids mapping to
native disabledPluginIds. Vector/string/NUL validation occurs before turn lease/RPC/
worker; exact empty strings/order/duplicates/whitespace/null/absence/[] preserved.
No lookup/loading/deduplication/default insertion or actual disabled-plugin claim.
Native0.162.0 schema describes omission/null as preserving thread list and [] clearing;
release-tag handler passes Option<Vec<String>> into thread settings preview/start.
Pinned Rust8af7cfb uses generic param extras; Elixir5a886b5 --disable feature flags are
not thread plugin IDs. Reference repos unchanged; no plugin/provider/model/tool run.
Core/public/Malli unchanged. Due caller policy read; direct caller work, no delegated
review/A/B or Due finding claimed; independent provider review remains unclaimed.

Audited all27 turn/start fields:12 optional settings mapped,2 API-owned input/identity,
13 remaining fields grouped by structured context/metadata/environment/collaboration/
lineage/tool-output/authorized program/deprecated semantics. These stay locally rejected
pending distinct typed contracts; no generic escape hatch or native effectiveness claim.

Five focused BB tests/55assertions passed with no failures: exact nullable vector domain,
malformed/indexed rejection before admission, actual synthetic wire/combined current
options/legacy sequential selection/omission/[]/null, oversized list/no write/lease+RPC
release/reuse, responsive snapshot/close during encoding/no write/stopped child. Existing
JVM nREPL narrow turn refresh and duplicate/empty/omission mapping assertions passed
without process namespace reload. Full JVM/BB each **445 tests / 9,268 assertions**,
zero failures/errors. No paid calls; latest native
batch remains2026-10-13T05:27Z. Prior runtime/approval/descendant/native failure limits
remain unchanged. Local tests remain merge gate because Actions hours exhausted.

Verified checkpoint/private push on native-turn-options, milestone open/no main merge.
Work log/validation/reference/source ZIP refreshed, ignored raw traces excluded.

## Completed checkpoint — October 13, 2026, sixty-ninth checkpoint

On native-turn-options/prior19cba0c, added nullable :runtime-workspace-roots mapping
with a shared internal.codex-path lexical absolute-root/vector authority. Sandbox
writableRoots uses the extracted predicate unchanged; turn nil valid while nested
sandbox writableRoots nil remains invalid. Exact absence/null/[]/duplicate/absolute
strings forwarded without normalization/existence checks/creation or workspace/access
adoption inference. Runtime roots and sandbox roots remain independent. Native0.162.0
build_environment_override accepts cwd+roots, uses fallback roots for default environments,
and lets explicit environment requests own their roots. No invented cwd conflict,
local injected roots/resets or ProcessBuilder cwd change. Current field audit updated
to13 optional mappings,2 owned,12 pending contracts out of27native fields.

Read native release-tag schema/handler and pinned Rust8af7cfb generic extras versus
Elixir5a886b5 exec --add-dir boundary; reference repos unchanged. Due caller policy read;
direct caller review, no delegation/A-B/independent provider review claimed. No paid/
model/tool/filesystem/provider activity from mapping, latest native batch still05:27Z.

Five new focused BB tests/81assertions plus existing sandbox5tests/99assertions pass:
shared domain/nested-null compatibility, invalid pre-admission paths/containers/aliases,
real combined wire/distinct sandbox roots/legacy/sequential omission/[]/null/unchanged
child cwd, oversize/no-write/lease+RPC release/reuse, responsive snapshot/close during
encoding/no-write/stopped child. Existing JVM nREPL narrow path/policy/turn refresh and
pure mapping/domain assertions pass without process reload. Full JVM/BB each
**450 tests / 9,349 assertions**, zero failures/errors.
No observed failures. Existing native effectiveness/runtime/approval/descendant/failure
limits unchanged; local tests remain merge gate because Actions quota exhausted.

Verified checkpoint/private push on native-turn-options; no main merge, milestone open.
Docs/reference/source bundle updated with ignored raw traces excluded.

## Completed checkpoint — October 13, 2026, seventieth checkpoint

On native-turn-options/prior0bc7b9f, added nullable :client-user-message-id/:turn-trigger
mapping to clientUserMessageId/turnTrigger using existing exact NUL-free string domain.
Preserve absence/null/empty/non-UUID/whitespace/future text without generated IDs,
coercion/trimming/enumeration or native metadata adoption claims. Native0.162.0 handler
places caller ID in TurnInput::UserInput client_id and trigger in TurnStartOptions;
schema describes trigger as source classification for starts, ignored on steering.
Separate steer/queue APIs unchanged. Caller metadata does not replace observed thread/
turn identity, create lineage, suppress replay locally or authorize delegation.
Audit now15 optional mappings/2owned/10pending out of27 fields. Core/public/Malli unchanged.

Read schema/release-tag handler and pinned Rust8af7cfb generic extras/Elixir5a886b5
exec telemetry boundary; no reference edits. Due caller policy read; direct caller
implementation/review, no Due finding/delegation/A-B/independent provider review claimed.
No paid/model/tool/provider metadata-effect probe; latest native remains05:27Z.

Five focused BB tests/73assertions passed: exact text/presence/domain, invalid pre-admission
values/aliases, actual combined/current/legacy empty/null/omission wire, observed IDs
independent of caller turn-99, unrelated terminal filtering/foreign connection rejection
without write, oversized metadata/no-write/lease+RPC release/reuse and responsive
snapshot/close during encoding/no-write/stopped child. Existing JVM nREPL narrow turn
refresh and pure literal non-UUID/null-trigger assertions passed without process reload.
Full JVM/BB each **455 tests / 9,422 assertions**, zero failures/errors.
No observed failures. Existing native effectiveness/runtime/
approval/descendant and earlier failure limitations remain explicit.

Verified checkpoint/private push on native-turn-options; no main merge/milestone open.
Docs/validation/reference/source ZIP refreshed, raw traces excluded.

## Completed checkpoint — October 13, 2026, seventy-first checkpoint

On native-turn-options/prior7324963, added nullable :additional-context ->
additionalContext supported plain string-keyed map of exact plain kind/value entries.
Kinds untrusted/application and literal string values/source IDs preserved, including
empty strings/escaped NUL/newlines/empty map/null/absence. Reject malformed/records/
missing/unknown entry keys before lease/RPC/worker as a closed client-supported subset,
not native extension prohibition. No file loading/default kind/root prompt injection/
local trust/permission/delegation-authority inference. Read0.162.0 mapper: omitted/null
unwrap to empty map internally, key/value/kind copied into core ordered collection;
local request presence retained without imitating native internal defaults. Existing
owned/root identity and separate steer/queue APIs unchanged. Audit16optional mappings/
2owned/9pending out of27. Core/public/thread/Malli unchanged.

Read pinned Rust8af7cfb generic extra setter/Elixir5a886b5 --add-dir transport distinction,
native schema/release-tag map_additional_context. Reference repos unchanged. Due caller
policy read; direct caller implementation/review, no Due finding/delegation/A-B or
independent provider review claimed. No paid/model/tool/native context-effect run;
latest native batch remains05:27Z.

Five focused BBtests/62assertions pass: typed domains/absence/null/empty/literal strings,
malformed pre-admission rejection, actual combined/current/legacy context wire separate
from root prompt, oversize/no-write/lease+RPC release/reuse, responsive snapshot/close
while encoding/no-write/stopped child. Native-shaped plain fixture answer is not context
adoption proof. Existing JVM nREPL narrow turn refresh/pure literal context+unchanged
input assertions passed without process namespace reload. Full JVM/BB each
**460 tests / 9,484 assertions**, zero failures/errors.
No observed failures. Earlier native runtime/parameter/approval/descendant/failure
limitations unchanged; Actions quota exhausted/local checks remain merge gate.

Verified checkpoint/private push on native-turn-options; no main merge/milestone open.
Docs/validation/reference/source ZIP refreshed with ignored raw traces excluded.

## Completed checkpoint — October 13, 2026, seventy-second checkpoint

On native-turn-options/prioraf5b3d3, added nullable :responsesapi-client-metadata ->
responsesapiClientMetadata plain string-map mapping with shared internal.codex-metadata.
Read0.162.0 responses_metadata.rs/turn_metadata.rs/client.rs from public release-tag
into ignored scratch and resolved36 exact reserved keys including five header constants.
Local validator rejects all36 before admission, rather than mimicking native silent
filtering. Additional2local specialized exclusions misalignment_override/parent_response_id
have reviewed-block/Guardian behavior; these are not native reserved keys and their
dedicated contracts remain unsupported. Ordinary empty/case/Unicode/NUL/newline string
keys/values and nil/{}/absence preserved without flattening/coercion/defaults. Audit's
17optional mappings/2owned/8pending out of27. Core/public/thread/Malli unchanged.

Source distinction: config validate_extra_metadata enforces ASCII/count/key/value limits
and tolerates3legacy reserved config keys; app-server filter_extra_metadata only removes
all reserved keys. Do not copy config-only16/64/128limits onto this field. Native config
precedence/execution model-effort enrichment can overwrite ordinary extras; no requested
metadata adoption/accounting claim. Native flattens extras into x-codex-turn-metadata
JSON string, local turn wire stays nested/exact and is not native HTTP/ws capture.
Pinned Rust8af7cfb generic extras/Elixir5a886b5 telemetry boundary inspected, references
unchanged. Due caller policy read; direct caller work/no delegation/A-B/independent
provider review/Due finding claimed. No paid/model/tool/reviewer/Guardian run; latest
native remains05:27Z. Source fetches are read-only, not provider activity.

Five focused BBtests/96assertions pass: literal map/config-limit separation, malformed
values/aliases/36reserved+2specialized pre-admission rejection, exact combined/current/
legacy nested wire/no flattening/unchanged prompt, oversize/no-write/lease+RPC release/
reuse and responsive encoding-close/no-write/stopped child. Existing JVM nREPL narrow
metadata/turn refresh and reserved/specialized rejection/literal pure mapping assertions
pass without process namespace reload. Full JVM/BB each **465 tests / 9,580 assertions**,
zero failures/errors. No observed failures.
Prior native runtime/parameter/approval/descendant/failure limits unchanged.

Verified checkpoint/private push on native-turn-options; milestone open/no main merge.
Docs/validation/reference/source ZIP refreshed, raw traces/source scratch excluded.

## Completed checkpoint — October 13, 2026, seventy-third checkpoint

On native-turn-options/priorb061265, added nullable :collaboration-mode mapping of
supported exact mode/settings JSON object. plan/default modes; required settings.model
NUL-free string including empty, optional nullable model-advertised nonempty reasoning_effort,
optional nullable literal developer_instructions string. Preserve absent/null/empty/
future effort/JSON instruction literals without coercion/defaults/prompt injection.
Reject records/missing/unknown/malformed fields before admission as client subset, not
universal upstream extension ban. Both top-level model/effort and nested settings remain
exact in wire; native precedence/normalization not simulated. Audit18optional/2owned/
7pending out of27. Core/public/thread/Malli and separate steer/queue unchanged.

Read0.162.0 schema/normalize_collaboration_mode and fetched public release-tag core
world-state collaboration source into ignored scratch. Handler fills absent/null
instructions when a nonempty built-in preset exists; explicit empty is not filled by
that normalizer. Core may select model-catalog instructions; no claim that explicit
empty/custom instruction determines final native prompt. Schema's mode precedence is
native setting intent, not observed adoption/delegation authority. Rust8af7cfb generic
extras/Elixir5a886b5 --model boundary inspected, reference repos unchanged. Due caller
policy read; direct caller review/no delegation/A-B/independent provider review/Due
finding claimed. No paid/model/tool/native mode probe; latest batch remains05:27Z.

Five focused BBtests/76assertions pass: typed plan/default/string/null/presence domains,
malformed pre-admission values/aliases, actual combined/current+legacy wire/distinct
model-effort fields/unchanged prompt/no optional instruction injection, oversize/no-write/
lease+RPC release/reuse and responsive encoding-close/no-write/stopped child. Existing
JVM nREPL narrow turn refresh/pure nested null+top-model mapping assertions passed
without process reload. Full JVM/BB each **470 tests / 9,656 assertions**, zero failures/
errors. No observed failures. Prior native/runtime/
parameter/approval/descendant/failure limitations remain explicit.

Verified checkpoint/private push on native-turn-options; milestone open/no main merge.
Docs/validation/reference/source ZIP refreshed with raw/source scratch excluded.

## Completed checkpoint — October 13, 2026, seventy-fourth checkpoint

On native-turn-options/priorfae9e62, added nullable :environments typed vector mapping.
Supported plain entries require native environmentId/cwd strings with optional nullable
runtimeWorkspaceRoots vector. NUL-free raw ID/path strings preserved exactly, including
foreign/empty/relative text, entry order/root duplicates/null/[]/absence; no host path
parsing/lookup/normalization/default insertion/cwd mutation. Duplicate environment IDs
rejected before admission from native validation evidence; unknown IDs/path acceptance/
cwd byte limits remain server-owned. Closed plain entry subset rejects records/missing/
unknown/malformed fields; no universal native extension ban. Audit19optional/2owned/
6pending out of27. Core/public/thread/Malli and controls/separate steer/queue unchanged.

Read0.162.0 request_processors.rs resolve_turn_environment_requests, core environment
selection validator and LegacyAppPathString source: raw string deserialization, then
absolute POSIX/Windows conversion, interpreted root dedup, missing/null roots defaultcwd,
known-ID/duplicate/byte validation. Relative/empty local path intent may fail native
resolution; synthetic raw acceptance is not native path validity. Explicit environment
lists own roots, first selection/order matters per schema, [] distinct from absence;
top-level cwd affects native fallback and runtime roots are compatibility inputs for
default environments. Read pinned Rust8af7cfb extras/Elixir5a886b5 exec cwd/add-dir boundary;
refs unchanged. Sources fetched only into ignored scratch. Due caller policy read;
direct caller review/no delegated model/A-B/independent review/Due finding claim. No
paid/model/tool/native environment/remote execution; latest batch remains05:27Z.

Initial focused run had1error because copied alias test treated valid :environments
keyword as unsupported and reached its intentionally nil connection. Corrected test
aliases without changing production mapping. Final focused BB5tests/70assertions pass:
raw path/ID domains, malformed/duplicate-ID pre-admission errors, actual foreign path/
root duplicates/order/combined settings/current+legacy/empty/null/omission nested wire,
unchanged input/child cwd, oversize no-write/lease+RPC release/reuse and responsive
encoding-close/no-write/stopped child. Existing JVM nREPL narrow turn refresh/pure Windows
vector/root presence assertions passed without process reload. Full JVM/BB each
**475 tests / 9,726 assertions**, zero failures/errors.
No unresolved failures. Prior native/runtime/parameter/approval/descendant/failure
limitations unchanged; Actions quota exhausted/local checks remain merge gate.

Verified checkpoint/private push on native-turn-options, milestone open/no main merge.
Docs/validation/reference/source ZIP refreshed, raw/source scratch excluded.

## Completed checkpoint — October 13, 2026, seventy-fifth checkpoint

On native-turn-options/prior3b4f75e, added nullable :parent-turn-id/:root-turn-id mapping
using exact existing NUL-free string boundary, including empty/whitespace/non-UUID.
Preserve omission/null/independent fields without deriving IDs/pairing/ancestry lookup.
Source0.162.0 handler passes into on_start; metadata setters ignore blank values and
store nonblank text, schema start-only descriptions retain own-root fallback/leave-user-
direct-parent-unset intent. Native ThreadSpawn/Review admission paths can use parent
presence, with separate client host gates. Requested attribution is not verified
ancestry and does not grant local delegation authority or bypass caller policy.
Completion continues matching actual acknowledged ID plus owned thread/connection.
Audit21optional/2owned/4pending out of27; core/public/thread/Malli/controls unchanged.

Read pinned Rust8af7cfb extras/Elixir5a886b5 exec boundary, native schema/start-only
protocol/core turn-input/metadata setter source. Public release-tag turn-input sources
fetched into ignored scratch; refs unchanged. Due caller policy read; direct caller
work/no delegation/A-B/independent review/Due finding claim. No paid/native lineage/
model/tool/delegation execution; latest batch remains05:27Z.

Added optional synthetic case root_turn_id to normal acknowledgment/terminal, preserving
default frames. Six focused BBtests/79assertions and Python fixture compile pass:
exact field domains/presence/independent pairing, invalid pre-admission errors/aliases,
actual combined/current+legacy/null/empty/omission wire, distinct provider-root versus
requested other-turn, actual turn identity/unrelated terminal filtering/foreign ownership
no-write, oversized attribution/lease+RPC release/reuse and responsive encoding-close/
no-write/stopped child. No normalized verified ancestry fields synthesized; raw root
terminal retained. Synthetic root is configured evidence, not provider echo/delivery
proof. Existing JVM nREPL narrow turn refresh/pure parent+null-root assertions passed
without process reload. Full JVM/BB each **481 tests / 9,805 assertions**, zero failures/
errors. No observed failures. Prior native runtime/
parameter/approval/descendant/failure limits remain explicit.

Verified checkpoint/private push on native-turn-options; milestone open/no main merge.
Docs/validation/reference/source ZIP refreshed with ignored raw/source traces excluded.

## Completed checkpoint — October 13, 2026, seventy-sixth checkpoint

On native-turn-options/priordd37539, added nullable :personality/:multi-agent-mode
compatibility mappings. Shared policy/personalities exact none/friendly/pragmatic set
retains thread domain/errors/nil rejection while turn nil is valid. MultiAgentMode
supports declared explicitRequestOnly/proactive strings or exact plain custom:string
object; literal custom empty/NUL/newline text preserved, malformed/records/unknown
keys rejected before admission. No effort-ultra translation/default/instruction injection/
local permission or worker launch. Audit23optional/2owned/2pending out of27; core/public/
Malli and thread accepted shapes/controls/separate steer/queue unchanged.

Read0.162.0 handler/schema/core config types/thread and step settings. multi_agent_mode
is not consumed by turn handler; personality does pass through and persist as setting
intent, while schema disclaims friendly/pragmatic style selection/existing-instruction
rewrites. Do not label personality universally ignored. Core legacy wire none alias
maps empty custom, but declared API schema omits it; local subset rejects alias without
translation. Read pinned Rust8af7cfb extras/Elixir5a886b5 no-counterpart guide; reference
repos unchanged. Public source fetches only ignored scratch. Due caller policy read;
direct caller review/no delegated models/A-B/independent provider review/Due finding
claimed. No paid/native style/model/delegation probe; latest batch remains05:27Z.

Five focused BBtests/83assertions pass: supported domains/thread personality nil contract,
malformed pre-admission fields/aliases, exact combined/current+legacy/null/omission wire,
proactive without inferred effort/instructions/unchanged prompt, oversize custom/no-write/
lease+RPC release/reuse and responsive encoding-close/no-write/stopped child. Existing
JVM nREPL narrow policy/thread/turn refresh and pure shared personality/null/proactive/
no-effort assertions passed without process reload. Full JVM/BB each **486 tests /
9,888 assertions**, zero failures/errors. No observed failures. Previous native runtime/parameter/approval/descendant/failure limits remain.

Verified checkpoint/private push on native-turn-options; milestone open/no main merge.
Docs/validation/reference/source ZIP refreshed, raw/source scratch excluded.

## Completed checkpoint — October 13, 2026, seventy-seventh checkpoint

On native-turn-options/prior1bf307d, added nullable :cyber-access-program mapping with
exact standard/daybreakBlue/daybreakRed strings/null/omission. No alias/default/model/
feature/auth changes or program/access adoption inference. Read0.162.0 v2 enum conversion
into core enum, on_start/NewTurnContextOptions path and backend provider/auth feature
handling. Selection may be ignored/forwarded/rejected under native provider/auth policy;
entitlement/model constraints are server-owned. Sources public release-tag/ignored
scratch; pinned Rust8af7cfb generic extras/Elixir5a886b5 no counterpart inspected, refs
unchanged. Due caller policy read; direct caller review/no delegation/A-B/independent
provider review/Due finding claimed. No paid/program/model/tool/access activity; latest
native batch remains05:27Z.

Final27-field text audit:24 optional mappings,2 owned threadId/input fields,1 alternate
input boundary. Native non-null toolOutput conflicts with nonempty input; name must
be nonempty, converted into named FunctionCallOutput with unset id/call_id. This is
alternate client input, not correlated pending-call acknowledgment. Keep text API
unsupported aliases/null rather than adding injection or pretending callback ownership.
Remote image validation/text limits and future owned named-input/content/state contract
remain separate. Core/public/thread/Malli and approval/queue/control contracts unchanged.

Source audit also identified native experimental annotations across prior turn mappings.
Connection already has explicit experimental capability, but mapping fixtures do not
prove native gate behavior, and mapper never auto-enables it. Next hardening must inspect
ExperimentalApi feature-detection generation and add source-aligned pre-admission checks;
do not claim default initialization supports experimental settings. Program fixtures
explicitly initialize experimental endpoint and retain that fact.

Six focused BBtests/64assertions pass enums/null/presence/malformed pre-admission values,
explicit experimental initialize/exact combined current+legacy wire/unchanged sandbox+
approval settings, toolOutput unsupported aliases/null/non-null before admission,
combined large-schema oversize release/reuse and encoding-close/no-write/stopped child.
Existing JVM nREPL narrow turn refresh/pure enum/null assertions passed without process
reload. Full JVM/BB each **492 tests / 9,952 assertions**, zero failures/errors.
No observed failures. Earlier native runtime/parameter/
approval/descendant and original failure limitations remain explicit.

Verified checkpoint/private push on native-turn-options, milestone open/no main merge.
Docs/validation/reference/source ZIP refreshed, ignored raw/source traces excluded.

## Completed checkpoint — October 13, 2026, seventy-eighth checkpoint

On native-turn-options/prior0fdb9b7, added internal.codex-experimental source-aligned
first-feature detection and managed text preflight/write-admission checks. Read0.162.0
ExperimentalApi trait/derive/official gate tests: Option::Some counts even empty map/
vector/string, None/null stable, nested granular variant always experimental regardless
flag values. Detection follows declaration order for8 direct markers plus granular,
does not scan literal schemas and leaves stable/null/legacy fields unchanged. Missing/
false opt-in fails before lease/RPC/write/worker with bounded indexed feature error;
ready/closed checks explicit, captured feature rechecked under lock at send admission.
No auto-enable/reinitialize/retry/fallback. Pure params remain capability-independent;
queue/raw/thread contracts/public core/Malli unchanged.

Added explicit create-experimental! synthetic helper, changed only experimental option
fixtures to opt in. Default helper/stable cases keep prior initialization. Initial new
test load had an extra closing delimiter, corrected before execution. Focused BB6tests/
94assertions pass including native-order/empty/null/nested markers, three non-opted cap
shapes/no side effects/peer reuse, stable/null/legacy, true opt-in, closed readiness and
synthetic capability revocation during encoding/no write/RPC abandon/lease release/
stable reuse. Initial full JVM/BB each498tests/10033assertions had1error from named-
permissions sandbox fixture not yet opted in; corrected that fixture setup without
weakening guard. Its focused5tests/99assertions pass. Final full JVM/BB each
**498 tests / 10,046 assertions**, zero failures/errors.

Existing JVM nREPL narrow experimental/turn refresh and empty-versus-null pure assertions
pass without process namespace reload. Public release-tag source read only into ignored
scratch. Due caller policy read; direct caller review/no delegation/A-B/independent
provider review/Due finding claim. No paid/provider/model/program/tool run, latest
native05:27Z. Normal initialize has immutable opt-in lifecycle; direct state mutation
is test-only race evidence, not supported live capability update. Previous native
runtime/parameter/approval/descendant/failure limitations remain explicit.

Verified checkpoint/private push on native-turn-options; milestone open/no main merge.
Docs/validation/reference/source ZIP refreshed with raw/source scratch excluded.

## Completed checkpoint — October 13, 2026, seventy-ninth checkpoint

On native-turn-options/priorfa815e7, added separately gated managed structured-answer
support/runner and five default synthetic harness tests. One owned ephemeral fresh
thread/one explicit turn, no retry/steer/queue/replacement; random marker and integer7
outputSchema independently checked from the whole scoped final JSON answer. Matching
native acknowledged turn/thread/completed terminal, close/stopped child and empty cwd
required. Generic output-schema mapping remains literal, not automatic validation.
Retain requested start/thread settings, bounded side observations and managed final
projection locally on success/failure. Observed native thread settings are distinct
from effective generation model/usage/accounting, which remain unknown.

Read0.162.0 features/config source. Disable shell_tool/multi_agent/apps/web search,
request read-only/never/user and no-tool/no-file/no-network/no-delegation input. No single
all-tools-off turn control exists; MCP availability is not audited and requested controls
do not prove universal tool absence. Fail observed request/non-answer action frames or
terminal tool items; detection cannot undo actions. No program/reviewer/delegation work.
2048 retained records,10s setup/start,90s root/5s cleanup bounds. No public/core/thread/
Malli API changes. Fixture optional action_type setting leaves defaults unchanged.

Initial focused BB5tests/60assertions had4failures: one-character PushbackReader buffer
was too small for the BB JSON shim, and managed side frames use keyword :params/:type
rather than raw string keys. Corrected buffer/key access while preserving strict
contract; focused BB5/60 passed. Full JVM/BB each503tests/10106assertions initially passed.
Both disabled live entrypoints skip; Python compile and existing JVM nREPL helper load/
exact JSON/trailing-document assertions passed without process namespace reload.

One purposeful authorized BB native invocation at2026-10-13T10:20Z passed1test/12assertions:
owned thread01a134c6-961c-76a3-b9f2-b3aeaefd5865, matching completed turn
01a134c6-9836-7943-9a52-5c2c957a760e; exact random marker/integer7 JSON answer, requested
schema retained, no observed action items, stopped child/empty disposable cwd.44 retained
records in ignored work/live-runs/codex-structured-52e1459c-8baf-496d-a985-c7174f7f4299.edn.
Raw creation reply reports thread model gpt-6-astra; curated observed-thread-settings
projection added afterward with one extra fixture assertion, without another paid call.
That reports server thread settings, not effective generation-model identity. Usage/
cost unknown. codex --version0.162.0 exit0 emitted PATH-alias permission warning; no
retry/escalation to change aliases. Raw observations are not full wire capture; no native
proof for every parameter, JVM structured parity, approvals or descendants is implied.

The added projection assertion initially assumed an empty synthetic thread reply; both
full suites503/10107 had1failure. Corrected the expectation to the fixture's existing
reported model/provider/approval/sandbox map, without changing production or native
acceptance. Final full JVM/BB each **503 tests / 10,107 assertions**, zero failures/errors.
Due caller policy read; direct caller implementation. Independent provider review/A-B/
Due execution not performed or claimed. No Due finding invented from native evidence.
Local checks are the merge gate, Actions quota unchanged. Checkpoint609a2b9 privately pushed; native-turn-options merged with --no-ff as4207b99
and private main pushed. Merged tree exactly matches the tested checkpoint. Active
next branch native-runtime-parity is created/tracked/pushed from4207b99. Earlier failed idle-selected assumption and unexplained initial
one-shot Codex failure remain documented, not relabeled success. Docs/source bundle
refreshed; raw/source scratch excluded.

## Completed checkpoint — October 13, 2026, eightieth checkpoint

On native-runtime-parity/prior703c30c, hardened Codex steer live evidence before the
BB counterpart. Save available stages/managed side observations on success as well as
failure; retain requested thread settings and separately reported native thread settings.
Preserve start/active/control/terminal/reuse acknowledgments separately, explicit reuse
ack-ID match/native completed status, and catch snapshots/settled results on early
failure.2048 observation guard/10s setup/control/90s active-root-reuse/5s cleanup bounds;
no retry, new-turn steering fallback or third start. Shared await-active! drains before
its snapshot as before, so the recording is not full wire capture. Public runner/core/
thread/Malli/process API unchanged.

Baseline BB steer6tests/46assertions and JVM full503/10107 passed. New test source first
had one missing closing delimiter, repaired before execution/native calls. Expanded
BB steer7tests/64assertions passed success evidence/requested-versus-observed config/
exact reuse IDs plus wrong/failed reuse/no third start; full JVM/BB504/10125 passed.
Both disabled steer entrypoints skip. Existing JVM nREPL helper reload/gate/marker checks
passed without process namespace reload. Version0.162.0 exit0 again warned PATH-alias
creation denied; no alias mutation or retry.

One purposeful BB native batch at2026-10-13T10:32Z passed1test/22assertions. Owned thread
01a134d1-ab23-7081-afdb-ba72fbab886f, active partial on turn
01a134d1-ad24-7810-8a3a-74e7ecf0fc18, steer request3 written/native acknowledged/matching
expected ID. Matching root completed with exact newly supplied random marker; distinct
reuse01a134d1-c683-7812-99d2-50470f865c75 start acknowledgment/final completed marker on
same thread. Child closed/stopped, cwd empty. Two explicit starts/one steering input;
input can cause additional model generation, so this is not a billed-call ceiling.
Raw25 available records stay ignored at
work/live-runs/codex-steer-fea3d382-051a-4e6a-b798-53ebadd2d526.edn, never stage/upload.
Reports thread model gpt-6-astra/provider openai/low effort/never/readOnly networkAccess
false/default tier, but inherited approvalsReviewer auto_review. No request frame was
retained; incomplete wire/active-phase draining prevents a reviewer-execution claim.
Effective generation model/usage/cost unknown. This establishes BB steer/effect/reuse
parity with the prior JVM subset, not tool/approval/descendant/full-setting effects.

After the paid run, added steer thread-options factory pinning reviewer user for future
runs and a fixture-only plan assertion; no paid repetition/native reviewer validation
claim. Final JVM/BB each **504 tests / 10,126 assertions**, zero failures/errors. Narrow
JVM nREPL pin assertion passed without provider launch. Added NATIVE-COVERAGE.md matrix
for verified runtime subsets and open boundaries. Due caller policy read; direct caller
work, no delegation/A-B/independent provider review or invented Due findings. Latest
native10:32Z; no unchanged steer repeat before about11:32Z (structured10:20Z before11:20Z).
Private checkpoint push on native-runtime-parity; milestone remains open for core parity
checks. Local checks gate merges, no Actions usage. Earlier native failures unchanged.
Docs/reference/source bundle refreshed, raw/source scratch excluded.

## Completed checkpoint — October 13, 2026, eighty-first checkpoint

On native-runtime-parity/priorde447a6, hardened the existing Codex interrupt live
harness with success/failure stage retention, bounded after-control side observations,
requested/reported thread settings and explicit reviewer-user factory. Reuse now has
its own start acknowledgment/native completed status and exact ack/result ID checks;
catch tracks the currently active reuse operation. No root reuse after acknowledgment
alone, completed/failed terminal, early completion, RPC rejection, timeout or recorder
overflow; no fallback/retry/third start. Shared active wait/public/core/thread/process/
Malli APIs unchanged. Available trace guard2048 plus bounded failure summaries,10s setup/
control/start,90s active-root-reuse,5s cleanup. Active-phase draining/managed projection
remain partial observation, not full wire capture or tool/descendant interruption proof.

Expanded synthetic10tests/76assertions passed gate/reviewer plan, success requested/
reported config and stage retention, acknowledged interrupted versus completed/failed
roots, exact reuse acknowledgment/completion, failed reuse/no third start and injected
observation overflow with bounded2050-record failure artifact/stopped child. Final JVM/
BB each **507 tests / 10,146 assertions**, zero failures/errors. No initial failures.
Both disabled entrypoints skip. Existing JVM nREPL narrow helper load/reviewer pin/gate
assertions passed without process namespace reload. Read-only version0.162.0 exit0
emitted existing PATH-alias permission warning; no alias mutation or retry.

One purposeful authorized JVM native batch at2026-10-13T10:45Z passed1test/22assertions:
owned thread01a134de-4819-7911-9427-be6bf2102ac1, active partial on
turn01a134de-49e5-7153-b249-eb6310b2b668, interrupt request3 written/correlated acknowledged,
matching projected/native interrupted terminal. Same-thread distinct reuse
01a134de-5aaf-7600-8bb9-cabc2a197667 acknowledged then matching completed exact marker.
Child closed/stopped, disposable cwd empty. Two explicit starts/one interrupt, no retry.
Raw19 available records local ignored
work/live-runs/codex-interrupt-b42ea0d9-d716-405c-bb74-34e9654843d6.edn, never stage/upload.
Thread reply reports gpt-6-astra/openai/low/never/user/readOnly networkAccess false/default
tier. Reviewer user is requested and reported, not a test of reviewer execution or
permission grants. No retained request frame; incomplete capture prevents global tool/
reviewer inactivity claims. Effective generation model/usage/cost unknown. Closes JVM
text interruption/reuse parity with prior BB subset, not native tool/descendant effects.

Due caller policy read; direct caller work, no Due delegation/A-B/independent provider
review or invented Due finding. Native coverage matrix updated. Verified checkpoint/
private push on native-runtime-parity, milestone remains open for JVM Claude continuation/
control counterparts. Local checks gate merges, Actions quota unchanged. Original failed
idle-selected queue assumption and unexplained initial one-shot Codex failure remain
explicit. Latest native10:45Z, no unchanged interrupt repeat before about11:45Z; prior
steer10:32Z and structured10:20Z retain their own windows. Docs/reference/source bundle
refreshed, raw/source scratch excluded.

## Completed checkpoint — October 13, 2026, eighty-second checkpoint

On native-runtime-parity/prior88d4fa0, hardened Claude continuation live evidence and
acceptance. Save success/failure per-child open/result/close stages, requested settings/
actual prompt, bounded side frames and exposed root init/terminal metadata. Child-index
is local trace annotation, not a native turn ID. Require root success type/subtype/error
facts as well as exact token/session ID/cleanup before resume; overall completion also
requires matching observed session and distinct positive integer child PIDs. Launch
errors are captured with not-opened cleanup fact, and no resume follows launch, result,
identity, token, cleanup or observation-limit failure. No retry/fallback/third child.
2048 guarded observations plus bounded failure/closure summaries,90s root/5s cleanup;
managed projection is not a full wire recording or descendant/durable-history proof.
Public/core/process/session APIs and optional Malli unchanged.

Expanded BB7tests/51assertions and intermediate full JVM/BB510/10169 passed stage
retention, exact session/PIDs, launch failure/no resume, identical reported PID rejection
and overflow/stopped first child. Added explicit fixture init/result metadata extension
(defaults unchanged) to distinguish requested-model from reported-model/usage/cost.
First focused BB8/56 had1failure because expectation used Double0.125 while existing
strict JSON decoder returns BigDecimal0.125M. Corrected only expected literal; no
coercion/parser change. Final focused BB8/56 and full JVM/BB each **511 tests / 10,174
assertions**, zero failures/errors. Python compile/disabled entrypoints/existing JVM
nREPL narrow helper/gate/prompt-separation assertions pass without process reload.
Read-only Claude version2.1.296 exit0. One ad-hoc trace inspection passed a string to
re-find; corrected to a compiled regex without provider activity.

One purposeful authorized JVM native batch at2026-10-13T11:03Z passed1test/21assertions:
requested/observed session1bcb0f06-e0ad-4983-9a6a-fcdb824376ef on both children,
PIDs33596/34027, turn-index0/event-count2 each, root successes/exact random token recall.
Recorded second prompt omits first token; first child closed/stopped before resume;
both children closed/stopped, cwd empty. Two turns/no retry. Raw10 available records
local ignored work/live-runs/claude-continuation-26e76e55-909a-46a3-99f8-344e71be9703.edn,
never stage/upload. Requested haiku; init reports claude-haiku-5-5/dontAsk/2.1.296 on both.
Raw terminal usage/modelUsage/total_cost_usd retained with exact numeric types. Reported
cost fields0.00049565 then0.00064546; resumed modelUsage shows aggregate4 input/86 output
while resumed usage is2 input/43 output. Do not sum counters/costs across resume or claim
invoice/billing equivalence; effective generation identity/normalized usage remain
unknown. Native toy history intentionally persists; no manual history/auth reads or
deletes. This closes immediate JVM recall parity with BB, not broad durability/permissions/
queue/steer/descendant behavior.

Due caller policy read/direct caller work; no delegation/A-B/independent provider review
or invented Due finding. Coverage matrix updated. Verified checkpoint/private push on
native-runtime-parity; milestone remains open for JVM Claude interrupt/settlement/reuse.
Local checks gate merge, no Actions quota usage. Original idle-selected failure and
unexplained initial one-shot Codex failure unchanged. Latest native11:03Z, no unchanged
continuation repeat before about12:03Z; prior native group windows remain separate.
Docs/reference/source bundle refreshed; raw/source scratch excluded.

## Completed checkpoint — October 13, 2026, eighty-third checkpoint

On native-runtime-parity/prior358cae5, hardened Claude control acceptance and retained
success/failure evidence. The older harness admitted any scoped terminal after an ack;
now require written/correlated captured session/connection/local-index acknowledgment,
then scoped root failed/error_during_execution/is_error=true with no child marker before
reuse. Natural success and other native error subtypes cannot pass this bounded probe.
Reuse requires native root success/exact marker/same observed session+connection/next
local index. Claude has no Codex-style interrupted status/expected-turn ID; local index
is managed evidence, not native echo or general causal interruption proof. Save opened/
active/written/ack/terminal/reuse/closed stages and available side frames, requested
settings/exposed init/raw terminal metadata; current-operation catch snapshots cover early
failures. Launch failure and2048-record overflow (plus bounded failure/closure summaries)
prevent reuse. No retry/fallback/third turn. Existing90s active-root-reuse/10s control/
5s cleanup, haiku/safe/dontAsk/tools[]/strict-MCP/budget settings unchanged. Public/core/
process/session APIs and optional Malli unchanged.

Expanded BB6tests/59assertions and intermediate full JVM/BB513/10203 passed. Added launch
failure and wrong reuse marker/no third turn cases; final BB8tests/70assertions and
full JVM/BB each **515 tests / 10,214 assertions**, zero failures/errors. No initial
failures. Fixture optional controlled_terminal extension preserves default behavior.
Python compile/disabled entrypoints/existing JVM nREPL narrow helper/gate checks passed
without process namespace reload. Read-only Claude version2.1.296 exit0.

One purposeful authorized JVM native batch at2026-10-13T11:19Z passed1test/22assertions:
observed requested session6bf703db-7729-4b1d-8cfc-9479332cf215, connection
f85a6248-5e73-4e43-9b7b-115e87e7b0ae/PID59957, active partial at local index0,
control50a46fb6-bc6c-44ab-842f-51fb6959ade0 written/acknowledged/captured target matched.
Matching root failed/error_during_execution/is_error=true, then exact completed marker
at index1 on same connection/session. Child closed/stopped, cwd empty; two turns/one
interrupt/no retry. Raw17 available records local ignored
work/live-runs/claude-control-8407a33e-5409-4ce5-8d97-659deb27e055.edn, never stage/upload.
Requested haiku; init reports claude-haiku-5-5/dontAsk/version2.1.296. Error diagnostic
is opaque ([ede_diagnostic] result_type=user/last_content_type=n/a/stop_reason=null),
not a dedicated native interruption-cause code. Controlled ordering/settlement/reuse
passed; do not relabel raw failed status to interrupted. Interrupted root reports zero
usage/cost despite observed partial, so no free-generation/billing completeness claim.
Reuse reported total_cost_usd0.0001396 and raw usage/modelUsage retained separately;
effective generation identity/normalized usage/invoice accounting remain unknown.

Core scoped native text-control/recall baseline now has JVM/BB evidence; remaining queue
runtime/full parameter effects/native approvals/descendants/structured-JVM/toolOutput
limits remain explicit in coverage matrix. Due policy read/direct caller work; no Due
delegation/A-B/independent provider review or invented finding. Local checks gate merge,
Actions quota unchanged. Checkpointb08d643 privately pushed; native-runtime-parity merged with --no-ff as
e4d8872 and private main pushed. Merged tree exactly matches the tested checkpoint.
Active next unified-session-contracts branch created/tracked/pushed frome4d8872. Earlier failed
idle-selected queue assumption and unexplained initial one-shot Codex failure retained.
Latest native11:19Z; no unchanged Claude control repeat before about12:19Z or recall
before12:03Z. Docs/reference/source bundle refreshed; raw/source scratch excluded.

## Checkpoint — October 13, 2026, eighty-fourth checkpoint

On unified-session-contracts/prior0bd0e36, added internal.session-request pure opening
envelope/plan. Closed plain request requires provider keyword and lexical absolute
NUL-free/nonblank cwd; optional plain provider-options rejects explicit nil/records.
Retain exact request/presence/false/literal native config, no filesystem existence/read/
normalization/creation/binary lookup/provider launch/worker/write. Native option stage
is explicit: Claude spawn via existing duplex/argv authority, Codex thread/start via
existing thread/params. Common cwd owns process and Codex thread cwd; provider-options
binary/cwd/argv overrides reject. Pinned process command uses provider-named binaries;
no model/policy/persistence/experimental defaults or native capability-adoption claim.
Status planned contains no session/connection/ready fact. Current public core one-shot/
host cancel/native controls unchanged; no common opener yet.

Envelope descriptors provide shared predicates/optional Malli schema data. Default
planner validation and optional compiled Malli shape/explainer match; native semantics
stay in existing typed authorities, no new production dependency/parallel native rules.
Errors prefix bounded indexed paths and omit native values/bulk keys/exception payload;
huge unknown key maps to unknown-key. Four new default tests43assertions cover domains/
omission/exact native plans/literal extensions/bounded errors and valid+invalid plans
under explicit launch/write/RPC/worker assertion guards. Final JVM/BB each **519 tests /
10,257 assertions**, zero failures/errors. Optional Malli both runtimes **3 tests /
63 assertions**, separate from default counts, proves envelope shape/explainer parity
and leaves invalid native options to their authority. Existing JVM nREPL narrow planner
reload/exact request/false/no-session assertions passed without process reload. No
initial failures, paid calls, CLI probes or provider/config/auth/file reads by the plan.

Read Due request/contracts/schema source at clean commit
76d33d410319d860425a2dd3609863a4ba5ca565 (source dirty status empty at start/end). Referenced
closed shapes, null-versus-omission and shape/semantic/offline contract boundaries; did
not copy partial overlays/relative cwd/defaults/effort enum/native_args. Due caller policy
read; direct caller source inspection/implementation, no Due runtime/worker/A-B/independent
review/interoperability finding claim or public issue from an unperformed trial. Added
UNIFIED-SESSIONS.md scope/reference. Verified checkpoint/private push, milestone open;
local checks gate merges/Actions quota unchanged. Last paid native remains11:19Z.
Earlier native coverage/failures/limits stay explicit. Docs/source bundle refreshed,
raw/source scratch excluded.

## Checkpoint — October 13, 2026, eighty-fifth checkpoint

On unified-session-contracts/prior2067859, extracted internal.codex-initialize pure
input authority. Native initialize! calls it before phase mutation/RPC/write; original
accepted map/record/extension domains, bounded integer wait and exact error messages/data
remain unchanged. ClientInfo name/version are strings including empty/NUL; capabilities
may be absent/null/map; exact experimentalApi false/true accepted, explicit nil rejected.
Unknown extensions remain opaque and are not JSON encodability/server acceptance proof.

Pure session-request now accepts optional closed initialization {:params ... :timeout-ms ...}
for Codex; params is a plain map, wait1..Integer/MAX_VALUE. Common outer records/nil/unknown
keys reject with bounded paths. Claude rejects Codex intent without ignoring it. Successful
plan retains exact request/params/null/false/extensions/wait and stage initialize, absence
inserts nothing. No negotiated capabilities/ready/session fact, launch/state mutation/RPC/
write/worker/encoding/provider activity. Existing core/native semantic/state checks unchanged.
Shape descriptors supply optional nested Malli schema; native semantics stay in shared
authority, no parallel native validator/dependency/export promise. Direct native root records
remain accepted while common outer params records reject as an explicit common boundary.

Five new default tests177assertions: pure direct domains/error identity; watched fake-state
zero mutations/no RPC/write/close; invalid inputs on four actual owned synthetic peers leave
snapshot unchanged and seen.jsonl absent, followed by valid exact handshake and capability flag;
common exact plans/bounded errors/unsupported provider/no effects. Focused BB9tests220assertions
pass. Initial focused test load had one extra delimiter, fixed before tests ran. Final JVM/BB
each **524 tests / 10,434 assertions**, zero failures/errors. Optional Malli both **3 tests /
89 assertions**, separate counts, passes expanded nested shape/explainer parity. Existing
JVM nREPL narrow initialize/connection/session reload and pure exact-request/false/no-ready
assertions pass without process namespace reload. No paid calls/native CLI probes.

Due caller policy read; direct caller implementation, no Due worker/runtime/A-B/independent
provider review or invented Due finding; independent review remains unperformed. Previous
clean76d33d410319d860425a2dd3609863a4ba5ca565 source reference unchanged. Local checks gate
checkpoint; Actions quota unchanged. Verified checkpoint/private push, milestone stays open.
Last native batch remains11:19Z, prior coverage/failures unchanged. Docs and source bundle
refreshed; raw traces/source scratch excluded.

## Checkpoint — October 13, 2026, eighty-sixth checkpoint

On unified-session-contracts/priorb7c31d7, added optional top-level common-owned binary
and Codex thread-timeout-ms to the pure opening envelope. Binary is one exact nonblank
NUL-free string; relative/absolute/home-like/spaced command text remains literal without
lookup/normalization/expansion/tokenization/launch. Omission still uses provider name;
explicit nil/false/blank/NUL reject. Existing pinned argv/native params and provider-options
binary/cwd/argv ownership rules unchanged.

Thread wait uses bounded1..Integer/MAX_VALUE integer domain, preserves exact numeric data,
and sits beside thread-start params as timeout-ms, never inside RPC params. It is separate
from initialization wait, optional for partial plan, rejected for Claude. Native thread/start
still has distinct write/reply/result promises and no new native waiting/retry. A timeout
would limit local waiting, not prove no remote effect/cancellation. New pure open-plan checks
complete Codex initialization and thread wait before future opening; partial plan compatibility
unchanged. No executable availability/ready/session/capability fact or hidden setup default.
No actual opener/resource/encoding/filesystem admission/state mutation/provider activity yet.

Three new default tests113assertions cover literal binaries/owned argv/domain errors,
independent exact waits/min/max/omissions/complete versus partial setup/Claude rejection and
no launch/RPC/write/worker/mutation/file-read guards. Focused BB9tests217assertions passes.
Final JVM/BB each **527 tests / 10,547 assertions**, zero failures/errors. Optional Malli
both **3 tests / 121 assertions**, separate counts; expanded descriptor-derived shape/
explainer parity retains provider/completeness semantic checks in planner. Existing JVM
nREPL narrow planner reload/pure exact binary/wait/no-ready assertions pass without process
reload. No initial failures or paid/native CLI probes. Inspected stdio launch admission
and native thread projection/promises read-only; direct transports/public core unchanged.

Due caller policy read/direct caller implementation; no Due runtime/delegation/A-B/independent
provider review or empirical findings claimed, review remains unperformed. Prior pinned
clean source reference unchanged. Local checks gate checkpoint; Actions quota unchanged.
Verified checkpoint/private push, milestone open. Last paid native remains11:19Z; earlier
coverage/failures preserved. Docs/source bundle refreshed, raw scratch excluded.

## Checkpoint — October 13, 2026, eighty-seventh checkpoint

On unified-session-contracts/priora26f0a3, added internal.session/open! and close! over
owned Claude/Codex transports. Pure complete opening intent and required explicit bounded
cleanup wait validate before launch. Claude returns local process state only without
adopting session init/answering controls. Codex executes exact handshake then one thread/start
and bounded projected-result wait; no turn/tool response/retry. Success returns opaque
OwnedSession resource plus scoped opening-facts: provider/transport and bounded connection
ID/PID/phase/alive/exit data, plus Codex initialization completed/created actual thread and
connection owner. These are setup observations, not perpetual liveness/provider-ready/
setting-adoption/turn-completion/persistence facts. Public core/native APIs unchanged.

Setup failures return failed stage and sanitized kind/reason/bounded signed32 RPC code;
no raw message/data/stderr/request/handle leaks. Owned connection is closed and cleanup
settlement awaited with explicit budget. Repeatable close returns closed only for settled
stopped direct child; timeout/incomplete/failed explicit. Before ownership, known native
input/launch refusal reports not-started; unexpected failure reports unavailable rather
than asserting absence of process effects. Remote init/thread effects may survive wait/
closure; host termination is distinct from native interrupt and descendant cleanup proof.
One fixture-only hang thread-case was added after unrelated notification, preserving all
existing cases and demonstrating that notification/ack-only observations cannot create a
common session without matching RPC thread result.

Seven new default tests157assertions pass: real provider opening/exact argv-init-thread
frames/no turn writes/repeatable stopped child; preflight invalid/incomplete/no launch;
missing executable/no owned PID/path leakage; init rejection/hang, thread RPC rejection/
invalid UUID/missing ID/hang/EOF all stop child without retry; serialization failure reaps
without write; withheld cleanup promise cannot claim closed despite separate actual native
supervisor settlement; huge native exception/resource payload redaction/unavailable cleanup.
Focused BB7tests157assertions passed, then repeated after improving unknown pre-ownership
failure to unavailable. No initial failures. Final JVM/BB each **534 tests / 10,704 assertions**,
zero failures/errors. Optional Malli both **3 tests / 121 assertions**, unchanged separate
counts. Python compile and existing JVM nREPL narrow common namespace load/no-launch invalid
intent/cleanup/wrong-handle checks passed without process reload; no real provider there.

Due policy read/direct caller implementation, no Due runtime/worker/A-B/independent review
or empirical findings claimed; independent review unperformed. Previous pinned source
reference unchanged. No paid/provider CLI calls; latest native remains11:19Z. Local checks
gate checkpoint, Actions quota unchanged; verified checkpoint/private push, milestone open.
Docs/source bundle updated with raw scratch excluded. Earlier native failures/limits preserved.

## Checkpoint — October 13, 2026, eighty-eighth checkpoint

On unified-session-contracts/prior159128e, added internal.session/snapshot over opaque
owned handles. Reads bounded managed connection state and identity under native lock;
no polling/draining/frame send/worker/state mutation. Connection facts now include explicit
closed? admission and nullable sanitized close-error alongside phase/alive/exit-code,
including opening/cleanup projections. Close causes retain only shared whitelisted
classification/signed32 RPC code, no raw native error payload/stderr.
Requested Claude UUID remains exact separate data or nil, never supplies observed ID. Codex
known thread identity comes from acknowledged thread/start and owner; Claude remains unknown
until existing managed-turn init binding, then exact native ID/owner/source managed-init.
After closure identity stays historical observation, not remote liveness/persistence/ancestry.
No global turn ID/capability/grant/provider-ready or settings-adoption facts invented.

Shared observation bound1024UTF-16 code units does not change native ID domains: longer
native Claude ID still completes a synthetic managed turn; shared snapshot withholds it with
explicit reason/length, no truncated prefix identity. Invalid identity text likewise withheld.
Snapshots omit request/config/prompt/stderr/raw resources. Wrong handle types reject before
native read. New internal.session-data owns closed plain connection/opening/snapshot/cleanup
shapes, shared predicates/optional Malli schema/nil-pass first bounded problem checker.
Runtime projection validates these shapes; native state/provider/correlation/ownership semantics
remain in native authorities, no new core Malli dependency/duplicate native state validator.
Common whitelisted error enums moved to shared fact authority; raw native shapes unchanged.

Six new default tests initially156assertions: shape tables/records/nil/unknown fields/bounds/
plain diagnostics; actual provider known/unknown identity and no consuming/write/requests;
explicit locked closing then stopped/stable closed snapshot and unchanged opening facts;
requested uppercase UUID versus bound lowercase native session; native2048-character ID
completion versus common withheld; wrong handles before native read. Initial namespace load
caught extra delimiter in withheld-shape, corrected before tests. Focused BB13tests313assertions
passed; first full BB540/10860 passed, JVM540/10860 had1failure due asynchronous startup
notification changing queued message count between whole native snapshot comparisons. Test
now compares stable connection fields and permits only increasing unread count, retains
no-send/no-consume guards and actual managed-binding evidence. No production rule weakened.
After that fix both full suites540/10862 and focused BB13/315 passed. Added sanitized
close causes to connection facts and repeated relevant checks after this projection change.
Final focused BB13tests317assertions and final JVM/BB each **540 tests / 10,864 assertions**
pass, zero failures/errors. Optional Malli both **4 tests / 238 assertions**, separate counts,
compiled fact-shape/explainer parity across valid/invalid tagged cases. Existing JVM nREPL
narrow fact/common reload and pure checker/shape/wrong-handle assertions pass without process
reload or provider resources. No paid/native CLI calls or real model turns.

Due policy read/direct caller work; no Due runtime/worker/A-B/independent review or empirical
findings claimed; independent review unperformed. Previous pinned source reference unchanged.
Local checks gate checkpoint; Actions quota unchanged; verified checkpoint/private push,
milestone open. Latest paid native remains11:19Z, earlier failures/coverage limits preserved.
Docs/source bundle refreshed excluding raw scratch.

## Checkpoint — October 13, 2026, eighty-ninth checkpoint

On unified-session-contracts/prior0c4eb22, added pure internal.turn-request envelope/native
mapping plus session/turn-plan using opaque owned context. Closed plain request requires
exact nonblank NUL-free prompt, optional plain provider-options; nil/records/unknown top-level
identity/raw input reject. Claude has no per-turn option container, explicit empty map also
rejects; native text-turn intent retains exact prompt without copied envelope machinery.
Codex reuses existing24-field params with actual owned thread ID, exact null/false/JSON/data/
conflicts/omission; no defaults/capability enablement/setting-adoption/delegation claim.
Returned planned request/provider/transport/connection/native options contains no created
turn/global/session identity, acknowledgment/delivery/completion fact.

Extracted pure current-message-consumer guard from stdio claim, owned-thread guard from
Codex launch into thread authority, experimental-state guard into existing experimental
module, and Claude pending raw-write guard into native turn authority. Native callers use
same checks/errors at their existing admission/write points; stable experimental requests
retain no-op gate, queue branch/legacy saved3-arity starter path unchanged. Common planning
uses these plus existing read-only control handover under connection lock. Typed mapping
runs outside lock; plan takes no message lease/registers no RPC/writes no input/creates no
worker/increments no local turn index/adopts no queued init. Current state observation is
not a reservation; eventual native execution must revalidate. Bounded native errors prefix
provider-options/session, replace opaque/oversized keys, omit values/payloads and cap feature
marker length. Public one-shot/native transport contracts unchanged.

Six new tests116assertions pass: envelope/plain/nil/identity ownership, both actual synthetic
owned plans under no-lease/RPC/write/worker/start/frame-consumption assertions, unchanged
native state/consumer/Claude index-ID/no inputs; exact stable and all nine experimental
empty-value/null cases both opt-ins; bounded unknown keys; extracted native domains/messages/
error data including record threads/no-op stable gate; foreign ownership/consumer/poller/
closed/raw-write/control-uncertainty rejection; wrong handles before read/shape. Test record
renamed NativeThread before JVM checks to avoid Java Thread name collision; no failed tests.
Focused BB6tests116assertions; final JVM/BB each **546 tests / 10,980 assertions**, zero
failures/errors. Optional Malli both **5 tests / 300 assertions**, separate counts, compiled
common turn shape/explainer parity leaves native/provider semantics outside shape. Existing
JVM nREPL narrow stdio/connection/thread/experimental/native-turn/turn-request/common reload
and pure false/null/exact prompt/guard/no-handle assertions pass without process reload or
provider resources. No initial failures/paid/native CLI calls/real model turns.

Due policy read/direct caller work; no Due runtime/worker/A-B/independent review or empirical
finding claimed, review unperformed. Prior pinned clean source reference unchanged. Local
checks gate checkpoint; Actions quota unchanged; verified checkpoint/private push, milestone
open. Latest paid native remains11:19Z; prior failures/coverage limits preserved. Docs/source
bundle refreshed excluding raw scratch.

## Checkpoint — October 13, 2026, ninetieth checkpoint

On unified-session-contracts/priorc030bac, added session/start-turn! plus opaque OwnedTurn
and provider-scoped turn-signals. Preflight uses owned turn-plan, then exactly one native
starter rechecks actual admission. Claude uses native2-arity, Codex legacy3-arity for absent
options/4-arity for explicit map; no defaults/coercion/wire escape hatch/queue-steer fallback.
Native original promises remain under explicit native view: both written/result; Claude
session-context (not start ack); Codex start-ack and observed-turn (not completion). No
new projection worker/universal acknowledgment/generated ID/implicit timeout/retry/termination.
Raw native values/evidence remain explicitly native, normalized result/event/control contracts
still separate. Public core/native starters unchanged.

Synchronous native known input/state failures get bounded existing paths/classification;
serialization/write-too-large reasons retained without values. Unexpected native exception
gets sanitized kind/transport/turn-start stage/native-effects unknown, no raw message/payload/
request/handle and no automatic session close/restart. Caller retains owned session. Native
failed admission can advance local bookkeeping; Claude local index not rolled back/invented
as provider identity. Native byte-bound rejection sends no input/releases lease and permits
explicit different caller reuse, no auto retry. Shared error whitelist adds turn-start.

Seven new tests146assertions pass: exact actual literal frames/params/original promise identity/
provider-specific signal keys and pending root despite context/start; scoped completed roots
against unrelated/child terminals; same context distinct native turn/local-index reuse and
native2/3/4 arities; overlap/closed no extra input; native failed root stays failed then reuse;
actual closure and experimental-cache fault after preflight reject before write/lease/RPC;
wrong handle/request/operation no native start; unexpected huge native exception redaction/
unknown effects/one call; oversized frame no write/stream release/different explicit reuse
with unchanged native local-index semantics. Fault injection is test-only, no public capability
update API or permanent-inactivity proof. Focused BB initially6/125, final7tests146assertions.
Final JVM/BB each **553 tests / 11,126 assertions**, zero failures/errors. Optional Malli
both **5 tests / 300 assertions** unchanged separate counts. Existing JVM nREPL narrow
fact/request/common reload/wrong-handle-operation preflight pass without process reload or
provider resources. No initial failures/paid/native CLI calls/real model turns.

Due policy read/direct caller work; no Due runtime/worker/A-B/independent review/empirical
finding claim; review unperformed. Prior pinned source reference unchanged. Local checks
gate checkpoint; Actions quota unchanged; verified checkpoint/private push, milestone open.
Latest paid native remains11:19Z; previous failures/limits retained. Docs/source bundle
refreshed with raw scratch excluded.

## Checkpoint — October 13, 2026, ninety-first checkpoint

On unified-session-contracts/prior2e1bd92, added internal session/await-turn and shared
session-data/turn-result descriptors/checker/optional schema. Only the original operation's
native root result promise is awaited with explicit integer1..Integer/MAX_VALUE budget.
Expired local wait returns pending/wait-status expired, not failure/cancel/completion;
no worker/lease/RPC/write/retry/termination/automatic session close. Repeated waits retain
same terminal data even after next-turn reuse; native operation arities/signals unchanged.

Completed root alone supplies exact string answer (including literal whitespace/NUL/empty
shape domain), with nullable error required nil. Failed/interrupted/closed roots have nil
answer and separate partial/error text. Native missing-final-answer remains failed; child/
foreign/narration evidence is not promoted. Sanitized provider/transport/protocol/RPC errors
retain whitelisted classifications/reasons/signed32 code, never native payload/message/resources.
Unknown cause falls back turn-result. Malformed native result throws bounded contract error,
not fabricated completion. Raw terminal/evidence/usage/cost/settings remain accessible only
via explicitly native turn-signals result; no normalization/summing/effective identity claim.
Answer/partial strings retain native transport bounds and exact data; only diagnostics and
identity observations receive common bounds, not an invented small answer limit.

Terminal identity comes from that native result only, never mutable session/next turn or
requested IDs. Claude observed session/source managed-init plus local-turn-index is distinct
from Codex observed thread/source thread-start and actual native-turn-id/source start-ack.
Unknown/oversized IDs remain unknown/withheld using1024UTF-16-code-unit rule, no truncation/
UUID constraint on native turn text/global ID fabrication. Shapes are closed plain maps;
Malli/checker parity is shape proof, native authorities retain temporal/ownership/correlation.

Six new fixture tests130assertions pass: gated context/start receipts and repeated pending
waits without new starts/write/RPC/leases/workers; scoped success/sequential reuse/stable old
identities; failures/missing final/interrupted/EOF/preack closure retain partial and no answer;
exact literal answer/2048-character Claude ID withholding without changing native acceptance;
wrong handles/budgets; huge error redaction/RPC code/unknown identity/malformed result bounds.
Additional16 shape cases cover completed/other/pending domains, malformed/records/raw-extra
rejection and native turn ID bounds, compiled optional parity. Two unmatched test delimiters
fixed before execution. Initial focused BB6tests106assertions had2failures/1error because
broad no-effects fixture intercepted the already-running native worker's next-message reads;
replaced with no-new-effects guard preserving native reads (production unchanged). Final
focused BB6/130 and full JVM/BB each **559 tests / 11,312 assertions** pass, zero failures/errors.
Optional Malli both **5 tests / 364 assertions**, separate counts. Existing JVM nREPL narrow
fact/common reload/pending shape/wrong operation assertions pass without process reload/resources.
No paid/native CLI/provider activity. Due policy read/direct caller work; no Due runtime/
worker/A-B/independent review or empirical finding claim; review unperformed. Prior clean
pinned source reference unchanged. Local checks gate verified checkpoint/private push;
Actions quota unchanged/milestone open. Latest paid batch remains11:19Z/prior failures and
coverage limits preserved. Source bundle150files refreshed, raw scratch excluded.

## Checkpoint — October 13, 2026, ninety-second checkpoint

On unified-session-contracts/prior4db7fac, added session/interrupt! over original OwnedTurn
and OwnedControl/control-signals. Exactly one native interrupt receives the turn's original
operation and owned connection; native active-state/ownership/correlation and write-admission
checks remain authoritative. No caller IDs/universal ack/host kill/automatic retry/fallback/
implicit waiting or termination. The opaque internal control retains original provider-native
written/raw reply/projected acknowledgment promises; no copied promises/common projection
worker. None is the root result; await-turn remains separate scoped terminal proof. Native
Claude session/local index versus Codex actual turn ID/receipt shapes stay explicit.

Known native invalid-input/busy errors receive bounded turn-prefixed paths/classifications,
including turn-not-active/wrong-connection/local-close, no raw payloads. Unexpected native
failure uses whitelisted classification/transport/interrupt stage/native-effects unknown,
omits message/request/resources and never automatically closes/restarts the owned session.
This unknown-effects classification does not assert a control was absent. Raw failed/closed
control receipts remain in native views, no root failure/completion substitution. Early
completed/preack-starting/settled old turn rejects without new control input. Native temporal
semantics are preserved: Claude pending/uncertain control blocks managed handover; Codex can
retain a late scoped reply independently after root settlement and later turn reuse.

Seven fixture tests151assertions cover observed active partial/actual connection+operation
identity/native invocation once/original promises/exact wire IDs/scoped acknowledgment versus
pending root; native settlement then explicit reuse; terminal-before-ack and provider-specific
handover/late original identity; rejected/invalid replies with current root still pending,
Claude unknown response keeps unsafe reuse blocked; early-completed/closed/preack targets no
write; EOF closes receipt/root/stopped child; settlement during encoding rechecks before queue
admission/no wire control; wrong resources/huge native exception sanitized/no retry/automatic
close. Two surplus test delimiters fixed before execution. Initial BB7tests103assertions
had0failures/5errors because helper expected Claude-only controlled-ready sentinel for Codex;
corrected helper to provider-specific readiness and actual running partial state, production
unchanged. Final focused BB7/151, full JVM/BB each **566 tests / 11,463 assertions** pass,
zero failures/errors. Optional Malli both **5 tests / 364 assertions**, separate unchanged
shape counts; no raw-control handle schema invented. Existing JVM nREPL narrow request/fact/
common reload/wrong turn-control preflight assertions pass without process reload/resources.
No paid/native CLI/provider activity. Due policy read/direct work, no Due runtime/worker/A-B/
independent review/empirical finding claimed; review unperformed. Prior pinned clean source
reference unchanged. Local checks gate verified checkpoint/private push; Actions quota unchanged,
milestone open/public core/native controls unchanged. Latest paid batch remains11:19Z; prior
limits/failures preserved. Source bundle151files refreshed, raw scratch excluded.

## Checkpoint — October 13, 2026, ninety-third checkpoint

On unified-session-contracts/priorc21f80f, added session/await-control with explicit bounded
local wait on original native projected acknowledgment only, plus closed plain control-receipt
spec/checker/optional Malli schema. Written/raw reply/root result never satisfy it. Acknowledged/
failed/closed or pending/wait-status expired are control outcomes, not root completion/
interruption causality/permission grants. Original native signals remain available; no worker/
mutation/retry/termination. Native request IDs retain exact string/signed64 integer observation
domains; unknown/oversized/invalid IDs explicitly withheld, no UUID/coercion/global identity.
Claude session/index comes from receipt; Codex thread from original native operation's immutable
creation observation and turn from receipt, never current/next-turn state. Whitelisted errors
retain known native reasons/signed32 code, omit raw payload/resources. Malformed receipt throws
bounded contract error rather than fabricated acknowledgment. Shapes are not temporal proof.

Four additional control tests73assertions and12 shape cases cover late scope/reuse, request
type/bounds, ack-only/root completion cannot satisfy pending receipt, invalid budgets/handles,
failed/closed distinct from root, malformed data/huge error sanitization. Focused BB11tests224
assertions pass. New common live harness and separately selected entrypoints use common open/
start/await-turn/snapshot/close; native starter wrapper captures diagnostics only without bypass.
Exact live gate before resources/two fresh roots max default/no retry/90s root/10s setup/5s
cleanup/2048 recorder guard/disposable no-edit prompts. Native side action detection is bounded
available evidence, cannot undo actions or prove universal inactivity. Three synthetic tests47
assertions verify gate, scoped success/child cleanup/one input and marker/action/timeout failures
without retry. One surplus test delimiter fixed before execution; no executed test failures.
Full JVM/BB each **573 tests / 11,622 assertions** pass, zero failures/errors. Optional Malli
both **5 tests / 410 assertions**, separate counts. Both disabled live entrypoints skip. Existing
JVM nREPL narrow fact/common reload/pending receipt shape/wrong control assertions pass without
process reload/resources. No synthetic behavior changes required after the live batch.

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

Due policy read/direct caller work; no Due runtime/worker/A-B/independent review or empirical
finding claim; review unperformed. Native tests are scoped runner tests, not delegation.
Prior native failures/remaining matrix limits retained. Local green checks gate verified
checkpoint/private push and coherent internal opening-turn-result-control milestone merge to
main/private push. Public one-shot/native APIs unchanged; event/capability/public promotion
work remains separate. Next milestone branch unified-session-events. Source bundle154files
refreshed with raw scratch excluded; Actions quota unchanged.

### Milestone merge and next branch handoff

Verified checkpoint0f55ac0 privately pushed; coherent internal managed-session contract
milestone merged with merge commit5e61463 and main pushed. Merge tree exactly matches the
tested milestone tree (git diff unified-session-contracts HEAD exit0), so no unchanged broad
or paid suite repeated. Active next branch unified-session-events from5e61463; no public API
promotion/new application work. The next bounded side-observation slice above is unchanged.

A private origin fetch failed with bad object refs/remotes/origin/unified-session-contracts 2.
A duplicate local remote-tracking ref file exists; it is preserved without deletion/repair or
claim about its cause. Direct git ls-remote verified remote main still exactlye4d8872 before
merge; specific branch/main pushes succeeded. This metadata fetch failure remains unresolved
and separate from code/native test failures. Do not silently remove user/local metadata; use
specific verified remote state until a bounded repair is scoped. Local working files are clean
at saved checkpoints. Latest paid common batch13:54Z unchanged; no retry.

## Checkpoint — October 13, 2026, ninety-fourth checkpoint

On unified-session-events/priorb72a8b5, added internal session/next-observation! for one
selected native turn side-queue poll with explicit integer0..Integer/MAX_VALUE budget. Zero
is nonblocking; positive waits are local queue waits, no provider turn timeout/termination.
Observed/empty envelope includes provider/transport/original owner connection/source managed-side;
observed carries exact original raw frame under native/frame. Empty only means no returned
observation, not completed root/closed stream/exhausted future events. Owning connection
identifies the queue, not the native ancestry/identity of every frame; child/foreign/unrelated
frames stay side evidence. No universal type/token stream/root-result/ack/capability/grant is
synthesized. Polling consumes one queue entry at most, no replay/callback/worker/new lease/RPC/
write and no root/control promise consumption. Closed/old turn queues remain readable without
stealing the current turn's connection message lease; concurrent callers consume shared queue,
not independent subscriptions. Timed poll is not a closure wakeup/sentinel contract.

Shared session-data side-observation descriptors/checker/runtime validation/optional Malli
shape keep closed common wrapper/native container with open exact frame data. Existing internal
edn-data? authority excludes nested runtime resources/records/functions; no duplicate native
frame type/protocol validator or portable JSON claim. Native payload/queue bounds remain in
native transport. Original64-entry side queue overflow still fails/stops the native turn;
shared errors now retain turn-message-overflow/pre-ack-overflow rather than generic fallback.
Buffered observations remain drainable, with no invented reliable-delivery/drop count claim.
Malformed raw-frame boundary throws bounded contract errors after polling, no automatic replay.
Unexpected poll exception reports sanitized classification/stage/observation-effects unknown,
no raw message/resource; interrupted local poll restores caller thread flag and reports local
observation-interrupted, not provider root cancellation/host termination.

Six new tests117assertions cover exact one-provider poll/original operation+frame pointer/FIFO/
queue decrement/no new effects; foreign/child data versus successful root; old queue during
current active reuse/after close without lease theft/root mutation; deferred permission/approval
request literal false/null/Unicode observed without response/grant/pending-state change; actual
64-entry overflow preserves failed/capacity reason and retained buffer; invalid handles/budgets
no poll; raw future-field/domain preservation/resource rejection/large exception redaction/local
thread flag. Initial focused BB6/117 had1failure because flag assertion occurred after earlier
clojure.test reporting; captured flag immediately after poll, test-only correction/production
unchanged. Final BB6/117 and combined observation/facts8tests382assertions pass. Fourteen added
shape cases cover open-native/closed wrapper/source/owner/status/record-resource boundaries.
Full JVM/BB each **579 tests / 11,797 assertions** pass, zero failures/errors. Optional Malli
both **5 tests / 472 assertions**, separate counts. Existing JVM nREPL narrow fact/common reload/
poll domain/wrong turn/empty shape/resource rejection assertions pass without process reload/
resources. No paid/native CLI/provider calls or existing live harness rewrites this interval.

Due policy read/direct work, no Due runtime/worker/A-B/independent review or empirical finding
claim; review unperformed. Latest paid common batch13:54Z unchanged; no unchanged repeat before
14:54Z. Existing native coverage/prior failures remain explicit. Local checks gate verified
checkpoint/private push; milestone remains open/public core/native transports unchanged.
Duplicate local remote-tracking ref/fetch failure remains preserved/unresolved; specific pushes
are used, no metadata deletion/repair. Docs/source bundle155files refreshed excluding raw scratch;
Actions quota unchanged. Application work still awaits later direction.

## Checkpoint — October 13, 2026, ninety-fifth checkpoint

On unified-session-events/priord9f3b6d, migrated common live diagnostics to session/
next-observation! and removed native starter capture/direct next-message! dependencies.
Common open/start/await-turn/snapshot/close plus explicit native result signals remain
unchanged. Each drain polls at most64 common side observations, stopping on empty only for
that local drain; root wait continues independently. Trace retains common header separately
from exact native-frame, owner is queue scope rather than asserted native ancestry. Existing
raw action checks reject requests/tool items/tool-use content without translating unknown
literal future envelopes into activity. Invalid observation outcome explicitly fails.
Terminal acceptance/marker/scoped native success/cleanup/live gate/settings/bounded waits/
no retry/two roots max remain unchanged. No production session/native API or shape changes.

Root failures now expose their already-sanitized common error in curated smoke report,
including native side overflow capacity/reason; not a silent generic failure. Recorder keeps
2048 normal records plus at most failure-classification and missing-root availability records
(2050 cap in fixture), raw diagnostics ignored locally. After failure/cleanup, available
native root is retained if realized; otherwise explicit native-result-status pending. Stopped
child alone does not prove managed promise already settled. No wait/retry/forced fabricated
terminal for that inspection and no duplicate raw result when it was already retained.
Failure exception summary contains class/kind/reason, not arbitrary exception payloads.

Original smoke fixtures3tests47assertions pass after migration. Four new tests50assertions
cover unwrapped native starter Vars/common polling/header-owner/native raw/root evidence/one
input; deferred native Claude/Codex requests rejected/unknown literal data retained; gated
record flood reaches cap and fails with cleanup/no retry; deterministic native64-entry side
overflow through common reporter preserves capacity reason/retained observations/one input.
First expanded BB7/97 had4failures: result-availability assertion assumed child-stop implied
promise settlement, and flood used fast completed root that finished before recorder cap.
Recorded pending explicitly/captured available-only semantics and kept flood root gated;
no acceptance checks weakened into skip/success. Final focused BB7tests97assertions and
full JVM/BB each **583 tests / 11,847 assertions** pass, zero failures/errors. Optional Malli
both **5 tests / 472 assertions**, separate unchanged counts. Both disabled common live
entrypoints skip. Initial JVM nREPL require lacked test namespaces on classpath; explicitly
loaded four test support files in order and checked gate/no native aliases in one do block,
passed without process namespace reload/resources. No paid/native CLI/provider calls.

Prior13:54Z BB common batch remains old native diagnostic-capture evidence, not proof of
new common observation-path native adoption. No unchanged common repeat before14:54Z; JVM
common/native control receipt counterparts separate. Due policy read/direct caller work,
no runtime/worker/A-B/independent review or empirical finding claimed; review unperformed.
Public API/native transport unchanged, observation milestone open. Local checks gate verified
checkpoint/private push; duplicate local remote ref/fetch issue still preserved/unresolved,
specific pushes work. Native limits/prior failures retained, docs/source bundle155files refreshed,
raw scratch excluded and Actions quota unchanged. App work awaits user's later direction.

## Checkpoint — October 13, 2026, ninety-sixth checkpoint

On unified-session-events/prior1201dfe, added read-only common turn-snapshot over original
OwnedTurn/native operation under native connection lock. Bounded local native phase/240-unit
partial text-preview/event-count/result-promise-realized flag remain distinct observations;
phase/preview never supplies completed answer/ack/causality/grant. Current owned connection
PID/liveness/closure facts are separate from historical original turn identity. Claude session
comes from original operation state, with local index; Codex original immutable thread ref plus
observed native turn ID. Unknown/1024-unit withheld identities preserved, no requested/newer
ID fill. Callback tracker counts/closed status expose permission or command-approval scope,
no IDs/request payloads/authorization. Errors bounded/whitelisted, unknown extras/resources
omitted; malformed preview/domain rejects with bounded contract path rather than truncation.
No queues/promise consumption/worker/writes/RPC/permission reply/new admission validator.
Shared closed descriptors/checker/optional Malli shape retain native state authority.

Six new tests123assertions cover running preview/zero effects/FIFO untouched/owner unchanged;
explicit reuse and historical identity/closure; genuine native result-delivery hold demonstrates
completed phase with result-realized false and pending root, not manufactured completion;
preack starting unknown native turn ID; failed/interrupted/EOF closed states; actual callback
counts without revealing/answering IDs; oversized native accepted session withheld; huge error/
unknown field/preview redaction and invalid handles. Twenty shape cases prove phase/result
independence and closed/bounded plain shape parity, not provider-phase semantic proof. Focused
BB6/123 and combined state/facts8tests455assertions pass. Full JVM/BB each **589 tests /
12,037 assertions** pass, zero failures/errors. Optional Malli both **5 tests / 550 assertions**,
separate counts. Disabled common live entrypoints skip. Existing JVM nREPL narrow fact/common
reload/invalid turn/counter/missing shape checks pass without process reload/resources. No
initial executed check failures. Common smoke now records terminal turn snapshot and asserts
completed phase/result-realized only after actual awaited successful root (two added assertions
per provider); no native trace/acceptance weakening or extra turn.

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

Due policy read/direct work; no Due runtime/worker/A-B/independent review/empirical finding
claim, review unperformed. Local checks gate checkpoint/private push and coherent read-only
observation/visibility milestone merge/main push; public core/native APIs unchanged. Next
branch unified-session-capabilities. Native prior failures/limitations retained, duplicate
local tracking-ref/fetch issue remains preserved/unresolved; direct remote SHA validation/
specific pushes used, no metadata deletion. Docs/source bundle156files refreshed excluding
raw scratch; Actions quota unchanged. Application work awaits later user direction.

### Observation milestone merge and capability handoff

Checkpoint3bbd0d9 privately pushed; observation/visibility milestone merged as89fb954 and
main pushed. Merge tree exactly matches the locally checked and live-JVM tested milestone
(git diff unified-session-events HEAD exit0); no unchanged suite/native pair repeated.
Active next branch unified-session-capabilities from89fb954, capability slice below unchanged.
Direct remote main SHA verified before merge; duplicate invalid tracking-ref file remains
preserved/unrepaired, no fetch attempted. Latest paid batch14:38Z/new JVM pair two roots;
Claude post-root cleanup exit137 retained without graceful-termination claim. Public/core
and native API scopes remain distinct; no application or unrelated delegation work.

## Checkpoint — October 13, 2026, ninety-seventh checkpoint

On unified-session-capabilities/base89fb954, added internal session-capabilities descriptor and
session/capabilities. Static immutable provider selection needs no native state read/lock, binary/
config/credential lookup, lease/message poll/RPC/write/worker or experimental capability mutation.
Works identically for owned closed sessions; implementation is not current admission, provider
entitlement/model support, readiness/grant/delegation authorization or terminal proof.

Common functions explicitly implemented; Codex steering/command approval and experimental queue
operations are native-only, queue source0.162.0/exact initialization opt-in explicit. Claude tool
permission reply native-only, per-turn options container unsupported. Unsupported client native
interfaces do not claim universal provider inability. Root stream/serialized refs/automatic turn
adoption/alternate toolOutput remain unexposed; native text option validation and opt-in unchanged.
One recursive closed-literal descriptor authority generates checker/optional Malli shape with
provider-specific exact leaves; diagnostics bounded paths/reasons without offending values.

Three new default tests53assertions/fifteen shape cases cover provider distinctions, modified or
extra fact rejection, unreadable native resources and denied snapshot/admission, invalid handle,
real synthetic before/after stopped owned child and both Codex opt-in states. FocusedBB3/53,
full JVM/BB each592tests/12090assertions and optional Malli each6tests/595assertions pass. Narrow
existing JVM nREPL data/capability/common reload/pure descriptor/gate/wrong handle checks pass
without process namespace reload/resources. No executed test failures. Initial patch context
mismatch made no changes; corrected edit applied. No paid/provider CLI probe or live repeat.

Due caller policy read/direct work, no runtime/worker/A-B/independent review or empirical finding
claim; review unperformed. Latest native14:38Z JVM pair/basic roots+observation+snapshot remains
separate from common live control-receipt proof and BB13:54Z old diagnostics. Prior unexplained
one-shot failure/incorrect idle-selected assumption and coverage limits retained. Duplicate local
tracking-ref/fetch issue preserved/unrepaired; specific private push only, no metadata deletion.
Checkpoint committed/pushed on active milestone branch; main remains89fb954, public core/native
APIs unchanged. Source bundle158files/docs refreshed, raw work excluded. Actions quota unchanged.

## Checkpoint — October 13, 2026, ninety-eighth checkpoint

On unified-session-capabilities/base89fb954, promoted thin public clajent.session facade over
the tested owned common/native path. Fourteen documented functions preserve fixed arities/
exact arguments/errors/resource-return/native promise identities, explicit wait/cleanup budgets
and owned opaque resources. Pure opening plan permits partial review, open! validates complete
Codex initialization/thread wait. No automatic turn/retry/fallback/timeout kill/generated identity/
normalized accounting or new worker. Static capability marker intentionally public, pure plan
added; native-only steer/queues/callback replies and unexposed references/root streams untouched.
Public one-shot core unchanged. Common smoke now imports public namespace; earlier14:38Z native
pair remains underlying internal-path evidence, not a new public batch.

Four new default tests154assertions: exact public exports/arities/delegation and errors; partial
literal plan/incomplete wait-setup no launch and invalid no writes; real synthetic public active
turn/partial/pending/one interrupt/correlated receipt distinctly pending root/explicit native root
failure or interrupted settlement/sequential exact-marker reuse/snapshots/side poll/repeated close/
closed admission; both existing one-shot native doubles still complete. FocusedBB4/154/full JVM
and BB each596tests/12244assertions pass, optional Malli each6tests/595assertions separate. Disabled
common entrypoints skip, existing JVM nREPL narrow capability/public reload/pure plan/export/wrong
handle checks pass without process reload/resources. No executed failures. Two wrong exploratory
fixture path reads corrected with rg inventory, no provider effect. No CLI/paid probe or repeat.

Due policy read/direct work, no worker/runtime/A-B/independent review or empirical claim; review
unperformed and comparison deferred without a delegated task. Direct contract/diff inspection and
local checks gate milestone, not an independent review pass. Sandbox GitHub DNS lookup failed;
read-only direct remote main verification succeeded with authorized network escalation. Duplicate
local tracking-ref still preserved/unrepaired; no fetch/metadata removal. Checkpoint committed/
pushed; coherent capability/public facade milestone no-ff merged/main pushed, identical tested
tree checked. Next branch unified-session-live-controls. Bundle160files/raw excluded/docs current.
Actions quota unchanged/local tests merge gate. Latest14:38Z JVM native roots/obs/snapshot and
BB13:54Z old diagnostics retain exact scope and prior native failures/limits. No application work.

Git handoff: public checkpointd526e60 pushed; capability/public milestone merged into main
with no-ff commit4f97ba0 and pushed. Main merge tree is identical to verified d526e60, checked
with git diff --exit-code, no redundant broad/paid repeat. New active branch
unified-session-live-controls/base4f97ba0 contains this documentation-only handoff.

## Checkpoint — October 13, 2026, ninety-ninth checkpoint

On unified-session-live-controls/base4f97ba0, added separately gated public native interrupt
harness and runner/tasks. One selected provider, exact opt-in, two start attempts/one interrupt
attempt ceiling/no retry or fallback. Public lifecycle/control calls only; original native
signals diagnostic. Scoped active partial/pending root -> written/correlated exact request
receipt -> independently matching native settlement -> explicit same-connection distinct observed
marker reuse. Claude session/local index/root error differs from Codex turn ID/interrupted status.
2048 normal trace guard plus two bounded summaries/raw ignored; action detector covers tool/
request evidence, not all native config/hooks/MCP activity or complete wire/descendant proof.

Six fixtures169assertions and full JVM/BB each602tests12413assertions pass; optional Malli each
6tests595assertions unchanged separate. Initial missing condition delimiter repaired before run;
first5/139 had4failures from trace-cap fixture reaching active partial before overflow; test-only
preview suppression corrected setup, no production acceptance weakening. Final5/139 then6/169
pass. Python compile/disabled entrypoints pass. First narrow JVM nREPL load hit stale harness
internal/public alias; removed that alias/private metadata only and loaded pure helper checks,
selection/factory/gate pass without process reload/resources.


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

Due policy read/direct work, no runtime/worker/A-B/independent review or empirical finding;
review unperformed, comparison deferred without delegated task. Native configured hook evidence
belongs to provider layer, not a Due issue. Verified checkpoint committed/pushed on active branch;
main4f97ba0 unchanged, milestone open for Claude public counterpart. Duplicate local tracking-ref
fetch failure still preserved/unrepaired, no metadata removal. Bundle163files/raw excluded/docs
current; local checks merge gate while Actions quota exhausted. No app work.

## Checkpoint — October 13, 2026, hundredth checkpoint

On unified-session-live-controls/base4f97ba0, added curated matching-native init/per-terminal raw
accounting diagnostics and explicit managed-tool-and-request-evidence detection scope. No native
admission/shared production API/Malli/acceptance changes; absent/null/empty/zero retained, no
requested/foreign/child fill or model adoption/cost summing. Two new fixtures16assertions verify
pure filtering and actual synthetic Claude raw init/metadata with normalized fields unknown.
Initial surplus test delimiter fixed before run. First focused8/185 had1 existing callback-race
assertion failure; corrected test to allow0..1 admitted interrupt while still requiring action
failure/no reuse. Detector unchanged; callback may arrive after snapshot/control admission and
cannot undo send. Final focused8/185/JVM-BB each604tests12429assertions pass, optional Malli
6tests595assertions separate, disabled entrypoints/narrow existing JVM nREPL pure reload/gate
checks pass without process reload/resources.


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

Due caller policy read/direct work, no runtime/worker/A-B/independent review/empirical findings;
review unperformed/comparison deferred without delegated task. Local diff/contract review plus
shared checks and both scoped BB native control groups gate coherent milestone, not independent
review or universal coverage. Verified checkpoint committed/private push; milestone no-ff merged/
main pushed/identical tested tree checked. Next active unified-session-control-parity. Main prior
4f97ba0 verified against actual private remote without fetch. Duplicate local tracking-ref issue
preserved/unrepaired; specific pushes used, no metadata deletion. Bundle163files/raw excluded/
docs current; Actions quota unchanged/local tests merge gate. Native prior idle-assumption failure/
unexplained one-shot failure and broader coverage limits retained. No app work/unrelated delegation.

Git handoff: checkpoint8ba1697 pushed, scoped BB public-control milestone merged into main
as no-ff commitf23a9ca and pushed. Main merge tree matches the tested checkpoint exactly via
git diff --exit-code; no duplicate broad or paid run. Active next branch
unified-session-control-parity/basef23a9ca holds this documentation-only handoff.

## Checkpoint — October 13, 2026, one hundred and first checkpoint

On unified-session-control-parity/basef23a9ca/starting3b0315e, reviewed and verified one new
public-control runtime gap without code/API/acceptance changes. Focused shared harness JVM and
BB each8tests185assertions pass. Initial JVM -M:test -e invocation mistakenly used alias main
opts and ran full604tests12429assertions instead of focus; all passed/no provider calls. Corrected
focused JVM uses explicit src/test -Sdeps/-M -e, also8/185 passed. Extra broad JVM check recorded,
not repeated on BB/optional suite. Prior full shared604/12429/optional6/595 baseline retained.
No process namespace reload/resources or hidden native retry; source/transport guards unchanged.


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

Due policy read/direct work/no runtime/worker/A-B/independent review or empirical Due findings;
review unperformed/comparison deferred without delegation. Native observations are provider-layer,
not Due findings. Verified documentation/evidence checkpoint committed/private push, active parity
milestone open for Claude JVM counterpart; mainf23a9ca unchanged. Local ref/fetch issue preserved/
unrepaired/no metadata removal. Source bundle163files/raw excluded/docs current, Actions quota
unchanged/local tests merge gate; prior incorrect idle-selected assumption/unexplained one-shot
failure and full parameter/approval/descendant/toolOutput limits retained. No app/delegation work.

## Checkpoint — October 13, 2026, one hundred and second checkpoint

On unified-session-control-parity/basef23a9ca/starting91cf23f, closed remaining scoped public
control runtime gap with one selected JVM Claude batch. No production/test code/acceptance or
API/dependency changes. Focused shared public harness JVM/BB each8tests185assertions pass;
prior full604tests12429assertions/optional6tests595assertions baseline retained without broad/
optional repeat. Correct JVM focused invocation/no process namespace reload/resource changes.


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

Due policy read/direct work/no runtime/worker/A-B/independent review or empirical Due findings;
review unperformed/comparison deferred without delegation. Local contract/diff review/shared
checks and four scoped native control groups gate completed parity milestone, not independent
review/full coverage. Verified evidence checkpoint committed/private push, no-ff parity milestone
merge/main push/identical code tree check. Private mainf23a9ca verified read-only before merge,
local duplicate ref/fetch issue preserved/unrepaired/no metadata deletion. Next active branch
unified-session-work-contracts for one pure library contract boundary, no application work.
Source bundle163files/raw excluded/docs current. Actions quota unchanged/local merge gate.
Prior failed idle-selected assumption/unexplained one-shot failure and broader native limits intact.

Git handoff: parity checkpoint30b84ed pushed, no-ff milestone merge3d8cc26/main push
confirmed. Merge tree exactly matches checkpoint; src/test/deps/bb code tree also unchanged
from priorf23a9ca baseline, verified by git diff --exit-code. No redundant broad/paid run.
Active unified-session-work-contracts/base3d8cc26 contains this documentation-only handoff.

## Historical checkpoint — October 13, 2026, one hundred and third checkpoint

On unified-session-work-contracts/base3d8cc26/startingb7d5a53, added work/check-session for
text results using existing work checker engine and shared closed turn-result shape. Original
result/input/identity and exact :answer whitespace/NUL/JSON-looking string retained, separate
local accepted/rejected/error/not-evaluated report. No native result rewrite or parsed/coerced
text/default identity/permission inference. Noncompleted/pending skip callbacks; receipts/
snapshots/records/resources/malformed values reject before checker, shape itself not native
proof. Completed structured output schema presence (nil/false included) explicitly unsupported;
noncompleted remains not-evaluated. Caller checker functions ordinary host code, not a sandbox/
automatically pure; adapter performs no provider I/O/wait/poll/worker/turn/control.

Private check-value shares output-then-acceptance/nil-pass/error behavior and defers value-key
lookup until completion/no-checks/structured-presence gates to preserve legacy work/check
ordering/domain/errors/context/explicit structured nil. Existing prepare/core/session/native
APIs unchanged. Six new tests134assertions: exact result/input/value context, partial-not-answer,
not-evaluated/no-checks/schema presence, false/empty rejection/short circuit/errors/malformed or
infinite checker returns, legacy report equality, Spec-alpha, bounded malformed/record/resource/
receipt/opaque-key errors, actual public synthetic success/native failure on both providers.
Focused BB6/134/full JVM-BB each610tests12563assertions/optional Malli6tests595assertions pass,
zero failures/errors/no initial failures. Existing JVM nREPL narrow work reload/exact references/
pending skip assertions pass without process namespace reload/resources. No paid/CLI probe.

Due request/contracts source read at clean76d33d410319d860425a2dd3609863a4ba5ca565 start/end,
closed/presence/offline patterns referenced, no overlays/defaults/native_args adoption. Policy
read/direct caller work/no runtime/worker/A-B/independent review or empirical findings; review
unperformed/comparison deferred without delegation. Verified checkpoint committed/private push,
active work-contract milestone open for text preparation; main3d8cc26 unchanged. Bundle164files/
raw excluded/docs current; local ref/fetch issue preserved/unrepaired/no metadata deletion.
Latest paid16:08Z JVM Claude group/windows unchanged; native broader limits/prior failures and
Actions quota/local merge gate intact. No future application work or unrelated delegation.

## Historical checkpoint — October 13, 2026, one hundred and fourth checkpoint

Pure managed text preparation implemented as work/prepare-session with exact request and separate
local work-id. Shared turn-request descriptor validation for closed options before host callbacks;
existing definition/input/render helpers reused. Provider-native validation/admission stays owned
session authority, work-id not request metadata/native ID. Absent/empty/nullfalse/native options and
literal prompt kept exactly; native output-schema/work json-schema presence rejects before callbacks.
No defaults/lookup/JSONparse/native launch/send/wait/worker or production dependency. Callback host
functions are not automatically pure/sandboxed. Legacy work.prepare/check/check-session unchanged.

Four new fixtures106assertions; first focused10/238 had1error/1failure from wrong null-schema legacy
expectation and native plan key, corrected tests only. Final focused10/240/full JVM-BB each614/12669/
optionalMalli6/595 pass zero failures/errors. Existing nREPL narrow work/turn-request reload/exact
prompt/native container/local provenance passes without process reload/resources. No paid/CLI probes.
Policy read/direct caller work, no Due runtime/worker/A-B/review/empirical findings; review unperformed.
Checkpoint committed/private push, main3d8cc26 unchanged/work milestone open. Docs/bundle164files
refreshed/raw excluded; duplicate local ref/fetch remains preserved/unrepaired/specific push works.
Latest paid16:08Z prior scoped public control baseline/windows/broader limits/failures unchanged.

## Current checkpoint — October 13, 2026, one hundred and fifth checkpoint

Runnable managed text-work example added: require and -main only prepare/print, explicit caller
owned lifecycle/root wait/cleanup in exact opt-in REPL forms. Three composition tests125assertions
cover both actual synthetic public transports: native success/local output or acceptance rejection,
accepted exact text/original input-result-historical identity, failed root skip and pending wait
skip then explicit same-turn await. No resubmit/kill/rewrite; exact outbound prompt and count per
explicit start, stopped child separate. First focused13/365 had1failure from wrong Claude content
shape; corrected fixture string path only, final13/365 passes. Full JVM-BB each617/12794 pass;
optional6/595 previous unchanged baseline/no shape change/redundant repeat. Both pure CLI entrypoints
and narrow existing JVM nREPL example load/preparation assertions pass without process reload.
No paid/CLI-provider calls/new API/dependency/schema parsing/defaults. Due policy read/direct work;
no runtime/worker/A-B/independent review/empirical findings, review unperformed. Local contract/diff/
composition checks gate coherent milestone, not independent provider review/full capability proof.
Remote main3d8cc26 verified directly, existing malformed duplicate ref/fetch preserved/unrepaired.
Checkpoint/private push then no-ff coherent text-work merge/main push/identical tested tree;
structured-contract milestone next. Bundle165files/raw excluded; paid16:08Z/prior failures retained.

## Retained CLI turn events — October 15, 2026

Branch native-turn-events from main e9ea524, PR joshrotenberg/clajent#1 (draft). Consumer:
babagent `bba agent run --events`, which needs a turn's tool calls in its result (a Codex turn
told to spawn a generated agent left no evidence of what it called). New execution option
`:retain-events N` (integer 1..10000) on plan/start!/run! and the native facades. Codex retains
`item.completed` and `error`; Claude retains `assistant` and `user`, including parent-tagged
child records. Retained events are the native string-keyed maps with strings over 4096 chars cut
(not inside a surrogate pair); the first N are kept. Results gain `:native :events` and
`:native :event-retention {:limit :retained :dropped :truncated :string-limit}`, also on the
projection-failure fallback; without the option neither key appears. Plans are unchanged.
Evidence/request/process tests added; the fixture gains `extra_events`. BB and JVM each
625/12836 pass. No provider calls. Due policy read; direct caller work; independent review
not performed. App-server and duplex sessions are out of scope.

## Next bounded checkpoint

Begin separately typed structured-work intent with source/authority audit and one pure supported
staging slice, before any native sends or generic answer extraction. Read existing one-shot schema
root validation, actual Claude duplex launch/result structured_output support and Codex managed
outputSchema/raw final-answer boundaries using pinned sources. Distinguish provider schema stage
(opening versus turn), output presence/null/false/boolean-object/native JSON domain, and explicit
unsupported provider paths; do not pretend text prepare-session supports either schema alias.
Choose a minimal named closed intent descriptor shared with optional Malli if useful, reusing
existing JSON/native authorities, no new production dependency/parallel schema validator. Preserve
text APIs/legacy one-shot/owned provider and identity/experimental gates; planning is not completion,
effective schema adoption or local schema validation. No automatic JSON-looking text parse, prompt
instructions/defaults/coercion/IO/launch/worker/turn/control/retry or paid call needed for pure slice.
Actual extraction/checking require explicit format and original scoped completed root, separately
verified before integration/live probe; whole-document/trailing-data/structured_output distinctions
must be designed, not guessed. Fixture-check pure literal schema values/presence/ownership/errors/
unsupported/no-effects JVM/BB. Broader native limits, raw privacy, last paid windows, Due-only
delegation/pending review, known Git issue/local merge gate remain; app work awaits direction.

## Ordered backlog

1. Latest/all selection, review and fork-only lifecycle calls remain separate
   contracts; the exact UUID prompt-bearing fork path is implemented.
2. Revisit broader config syntax only with concrete demand; the current raw
   surface and ownership restrictions are documented, not silently bypassed.
3. Fatal stream failures now stop/reap the owned direct child; expand lifecycle
   coverage as graceful stop, visibility and observers are implemented.
4. Graceful stop/escalation and factual process visibility are implemented;
   complete process-group containment remains unverified and unsupported.
5. Bounded callback observation with explicit loss and stable closure is implemented.
   Stdout frames and Codex answer artifacts are byte-bounded before decoding.
6. Internal app-server stdio, outbound gates, owned thread creation, one managed
   text turn, steer/interrupt and explicit command approval replies are implemented with fixtures. Experimental owned text queue-add,
   listing, replacement, deletion, reordering and managed queued-turn start are implemented with fixtures.
   Native delivery and extra typed turn settings remain separate work.
7. Claude duplex connection/root turns and sequential reuse are implemented,
   with correlated interrupt, guarded handover, typed deferred permissions and
   model/system-prompt/tool/permission/budget/effort/directory/MCP/settings/hermetic/agent/prompt-file/subagent-prompt/snapshot/persistence/resource/plugin/beta/debug/event/safety/skill/advisor/compaction/name/worktree/fresh-ID launch options. Audited active sends reject overlap; broader
   native steering/queue evidence and late same-session correlation remain limits.
8. Queue contracts and native endpoint ownership. `codex queue` exists, but that
   does not establish delivery to a standalone running exec process. Owned experimental text queue-add now has BB idle automatic consumption and JVM sole-item mid-turn selected consumption evidence. Keep queue
   acknowledgment, steering, turn start and completion distinct.
9. Due-informed unified contract checks after native behavior is stable.

Supporting scratch inventories: `work/codex-rust-inventory.md`,
`work/codex-elixir-inventory.md`, `work/runner-lifecycle-audit.md`.
Reasoning/search source findings: `work/codex-reasoning-search-evidence.md`;
independent string probe: `work/codex-config-string-probe.json`.
Parent exec control source findings: `work/codex-exec-controls-evidence.md`.
Approval source findings: `work/codex-approval-controls-evidence.md`.
Budget source findings: `work/codex-budget-evidence.md`;
independent TOML probe: `work/codex-budget-toml-probe.json`.
Raw config source findings: `work/codex-config-evidence.md`.
Fork source findings: `work/codex-fork-evidence.md`.
Claude mid-turn source findings: `work/claude-midturn-evidence.md`.
Queue transport source findings: `work/codex-queue-evidence.md`.
Generated native schemas are under `work/codex-app-server-schema*`. These are
read-only discovery evidence, not observed live behavior.

## Carry-forward rules

Choose one bounded item, keep its tests meaningful, update this log with exact
outcomes and the next item, and refresh the user-facing source bundle/reference
when it changes. Do not repeat passing broad tests without a new change or
unresolved concern. Keep original source/reference repositories read-only.

## Toolkit extraction checkpoint — October 20, 2026

Independent `agent-work-toolkit` worktree based on main `e9ea524`. User direction:
make Clajent the general-purpose library home for Babagent tools, keeping BBA CLI,
configuration layers and task dispatch in Babagent. This is an additive library
slice; no primary checkout, running dashboard, existing wrapper or Babagent/vendor
change. Preserve the separately active library/dashboard worktrees and their next
checkpoints above. No merge/restart is part of this change.

Done: adapted Babagent `45adae3` Git/GitHub implementations and behavior tests into
`clajent.git`, `clajent.gh`, and a small shared stdlib command boundary. Explicit
absolute cwd; optional gh binary/environment; native auth/config retained. NUL
Git framing fixes display-quoted/tab/newline/Unicode path handling, including
renames and binary numstats. History is eager and NUL-framed. GitHub JSON preserves
string keys, pagination is an explicit projection, check summaries preserve
native arrays/exit/stderr, unknown buckets stay unknown, auth/API errors throw.
No BBA error flags, hidden storage, task context, new dependency or model call.

Verification: initial focused BB 14 tests/75 assertions passed; added explicit
environment validation, native exit retention and multi-commit history checks.
Final full `bb test` and `clojure -Srepro -M:test` each passed 631 tests/12873
assertions, zero failures/errors. New tests contribute 14/79. Actual temporary
Git repositories and synthetic Python gh fixture only; no live agent/GitHub call.
Babashka 1.13.226/JVM Clojure 1.12.5. Local diff/contract review; no independent
model review or A/B trial because the user requested skipping Due for this chat.
No empirical Due findings to report. README/product/toolkit/portability references
updated; no tracked source-bundle generator exists in this checkout.

Decisions: reusable library behavior first; ordinary Clojure remains the workflow
language. Original four uncommitted run/task prototype files moved intact into
ignored `work/agent-work-prototype/`, outside the source API. New helpers collect
stdout/stderr synchronously without a new timeout/output bound; launch exceptions
remain host I/O errors. These limits are documented, not process-service claims.

Next: extract atomic run records with explicit storage location, then scoped
context/briefs, process ownership and native recall with their tests. Port named
agent/fan-out helpers only with deliberate policy/result boundaries. Consumer
migration, task recovery, scheduling and persistent services remain separate.
Blockers: no implementation blocker; independent model review remains unperformed.

Representative library use:

```clojure
(require '[clajent.git :as git] '[clajent.gh :as gh])
(git/status "/absolute/repository")
(gh/pr-checks 42 {:cwd "/absolute/repository" :repo "owner/repository"})
```

## Task/scheduling checkpoint — October 20, 2026

On `agent-work-toolkit` after Git/GitHub extraction `bde6405`. User clarified that
reusable task execution and scheduling also belong in Clajent; BBA CLI task
dispatch remains outside. No primary/dashboard/Babagent change or merge/restart.

Done: `clajent.run`, `clajent.task`, `clajent.schedule` with shared internal
helpers and no new dependency. Nested named tasks, stable caller paths/fresh
attempt IDs, bounded ordered map with joined errors, original derefable run,
cooperative cancellation/hooks, explicit gates, cursor events and optional EDN
journals/artifacts. `task/agent!` composes existing common turns and cancellation
without changing native results or inventing an acceptance verdict. Process-local
one-shot/interval scheduler has passive registration, injected clock, serialized
ticks, overlap suppression, missed-occurrence coalescing, failure pause/explicit
resume and optional owned timer. Closing admission is distinct from cancellation.

Verification: 28 new tests/152 assertions. Initial BB smoke found invalid atom
metadata construction; scheduler now uses the already portable opaque-promise
pattern. Fixed one test delimiter before focused checks. Focused BB 22/133 then
27/149 passed; first full JVM/BB each 658/13022 passed. A final stale-child
cancellation-hook guard/regression was then added. Final full `bb test` and
`clojure -Srepro -M:test` each passed 659/13025, zero failures/errors. Both
`bb -m clajent.workflow` and JVM counterpart completed the three-issue fixture
with twelve nested tasks. Tests used local synthetic providers, no paid/live
model or GitHub request. No independent model review/A-B: user requested skipping
Due for this chat; no empirical Due runtime findings. Local contract/diff review.

Decisions/limits: host functions require cooperative cancellation; unjoined host
work is reported unknown rather than successful. Task/provider/local-acceptance
outcomes stay separate. Journal failure always settles the original handle;
records are evidence, without fsync transactions/replay guarantees. Scheduling
is process-local and has no cron/time-zone or restart restoration implementation.
Runtime retention has no eviction policy yet. README/product/API/portability
references and public test runner updated. The original prototype archive remains
ignored; hardened source is now the public library.

Next: explicit-location atomic run/context storage and bounded process helpers;
then checkpoint reconciliation and scheduler restoration before a persistent
service. BBA/dashboard migration remains separate. Blockers: none for this slice;
independent model review remains unperformed.

```clojure
(def scheduler (schedule/create {:handlers {:issues workflow/batch}}))
(schedule/add! scheduler {:id :hourly :task :issues :input workflow/issues
                         :at-ms (System/currentTimeMillis) :every-ms 3600000})
(schedule/tick! scheduler)
(run/await (schedule/run-handle scheduler :hourly) 1000)
(schedule/close! scheduler {:cancel? true})
```

## Dogfooding/skills plan — October 20, 2026

User direction: build toolkit pieces with Clajent as much as possible, preserve
all attempts as code/evidence/learning material, and plan namespace-aligned EDN
skills. Created issues #10/#11 and extended roadmap #2 and follow-up acceptance
criteria. Separate planning branch stacked on the task/scheduler candidate;
existing implementation branches, primary checkout and runtime remain unchanged.

Done: `dogfood/` working loop, empty attempts directory with retention guidance,
unfilled EDN manifest, proposed `clajent.task` skill data and `docs/SKILLS.md`.
Keep exact scripts, inputs/skill hashes, requested/observed settings and distinct
host/provider/acceptance/integration outcomes. Retain raw local evidence in an
ignored per-attempt directory; commit selected scripts and sanitized findings.
Reviewed findings may improve versioned skills, with provenance to prior attempts.

Verification: BB and JVM Clojure each read both EDN templates as single plain-data
values and verified the task operation exports, example vars/files and provenance
source references. Markdown references, raw-directory ignore behavior and whitespace
were checked. No runtime source changed, so the broad suites were not repeated.
No actual product attempt, new provider call, skills runtime or recovery feature
is claimed. No delegated review was run in this planning slice.

Next: integrate/validate foundation PRs #3/#4, then save the first bounded #5
workflow and attempt before execution. Bootstrap with existing APIs, record gaps,
and repeat with new history/skills/process capabilities as they land. Skills
implementation is a separate PR and does not block the initial attempt.

## History slice and preserved dogfooding — October 20, 2026

On `agent-work-history` from planning commit `a3ca625`, stacked after PR #12.
User explicitly requested Clajent to build #5 and save workflows/attempts/lessons.
Foundation PRs #3/#4/#12 remain drafts; no main merge or running app restart.

Done: passive explicit `clajent.history/store`, terminal agent/run adapters,
versioned immutable envelopes, atomic no-replace hard-link publication, strict
bounded UTF-8/EDN exact reads and an example with a distinct namespace/path.
No new dependency, global location, automatic recording, query or replay API.

Dogfooding: ordinary Clajent run/task workflows drove two real Codex turns
(implementation/repair), two read-only Claude reviews, caller integration and
independent BB/JVM reproductions. Eight directories retain exact workflow copies,
input/library/skill hashes, native outcomes, caller checks and selected lessons.
Full results/prompts/journals stay local under ignored raw directories; selected
manifests/receipts/scripts are committed. Later attempts imported earlier real
agent/workflow results through the new history API and read them back unchanged.
New namespace-aligned history skill was selected in final review; v1 is retained
unchanged and v2 incorporates the reviewed documentation lessons.

Findings: initial example resource path shadowed the library under JVM aliases;
caller integration renamed it and preserved the failure. Both first broad suites
passed 673/13189, then independent review found accepted printable values that
could not persist unchanged. Caller BB/JVM workflows confirmed Instant, malformed
keyword and Float failures with a Date control. A bounded repair now strict-decodes
and compares before any filesystem creation. Failed records remain evidence.

Final verification: focused history BB/JVM each 16 tests/184 assertions; caller
full `bb test` and `clojure -Srepro -M:test` each **675 tests/13209 assertions**,
zero failures/errors. Both normal example commands and two-process no-overwrite
check passed. Exact runtime-file hashes remained unchanged through final review
approval. Two low documentation findings clarified CharacterCodingException and
Clojure equality versus JVM classes/order; runtime code was not changed afterward.
Native CLI versions: Codex 0.163.0, Claude 2.1.305. No provider A/B comparison or
Due run/report occurred; these were explicitly requested Clajent product calls.

Next: #5 remains open for bounded deterministic history queries. Tighten bootstrap
manifest/file/command helpers through the future history/process/skills APIs as
they land; requiring a workflow file stays passive. The raw callback log is a
bounded-observer view, not a claimed complete token transcript. No implementation
blocker remains for this slice; combined remote-main integration is still separate.

## Bounded history queries — October 20, 2026

On `agent-work-history-queries` from history commit `a4f80db`, stacked on PR #13.
User requested finishing #5 through Clajent while reusing the history skill and
prior lessons and preserving workflows/attempts. No primary checkout, dashboard,
Babagent, merge or runtime restart is part of this work.

Done: `history/query` returns eager summaries, deterministic recorded-instant
descending/UUID ascending ordering, AND filters (kind/status/provider/native
session/inclusive time), EDN keyset cursors and actual scan counts. A complete
direct-directory scan is bounded by entry and aggregate source-byte budgets;
every canonical candidate is validated even outside filters. Budget exhaustion,
invalid names and corrupt/unsupported/missing candidates fail explicitly without
partial pages. Exact lookup still supplies full original results. All options
are validated before filesystem access; absent/unresolvable roots stay passive.

Dogfooding: saved public run/task workflows drove three real Codex implementation/
repair turns and two independent read-only Claude reviews. Fourteen new attempts
retain exact scripts, selected inputs and namespace skills, caller checks,
rejected candidates, reproductions and lessons; all raw native/failed evidence
remains local and ignored. This brings issue #5 to 22 preserved attempts. Skill
v2 plus prior round-trip lessons guided the first query work; v3 guided review/
repair and v4 captures subsequent verified lessons. Original v1/v2/v3 definitions
remain unchanged. File/command/manifest operations and explicit skill selection/
rendering remain documented bootstrap gaps, not a new orchestration runtime.

Findings: the caller's initial lexical-root-normalization requirement changed
symlink/`..` filesystem meaning; independent BB/JVM probes demonstrated exact-read
success with an empty query. A bounded repair binds the exact root string instead.
The first caller broad checks passed 688/13400, then independent review found a
JVM StackOverflowError identity gap, dangling-root inconsistency and case-variant
filename omission. Isolated BB/JVM processes reproduced them. A direct case-only
Files.move was a no-op on this filesystem; a corrected two-step rename confirmed
the actual directory spelling and query omission. Another repair now wraps that
specific error, aligns unresolved roots with exact-read absence, and rejects
UUID-shaped case variants deterministically before reads. Original probes stay
available; BB's nested-EDN behavior differs from JVM and is recorded separately.

Final caller checks: `bb test` and `clojure -Srepro -M:test` each **692 tests /
13437 assertions**, zero failures/errors. Focused history: 33/412. Both example
commands and the two-process collision/publication check passed. Source, tests,
docs, example, skill and verification-workflow hashes stayed unchanged through
those checks. Expanded actual-history acceptance imported 20 workflows/eight
agent results, preserved 28 records unchanged, traversed ten pages (824531 source
bytes), verified filters/byte boundaries/all-entry bounds/nonmatching corruption,
resumed the same cursor in fresh BB/JVM processes and checked publication ahead
of a cursor. Acceptance workflows also archived their own terminal results.

Decisions: each page intentionally performs a bounded full scan with no index or
snapshot; newly published records ahead of a cursor require a fresh query. Cursors
bind exact root/per-record limit/canonical filters; page size and budgets may change.
No new dependency, hidden state location, automatic recording, retention, replay,
live-process attachment or scheduler restoration. Native calls were explicitly
requested Clajent product work, not a Due/A-B trial; no Due findings are implied.

Final independent re-review approved with two low follow-ups: clarified that
exact lookup follows filesystem case rules while query rejects noncanonical
entry spelling; kept the actual deep-nesting test portable instead of pinning a
JVM-stack-dependent parser outcome. Injected overflow coverage and isolated BB/JVM
receipts already establish the specific wrapping and observed runtime difference.
Only documentation changed afterward; tested runtime/test/example/guidance/workflow
files remain unchanged.

This candidate completes #5 for review; combined-main integration remains
separate. Next: scoped context/briefs (#6), bounded
process helpers (#7), native recall (#8), recovery (#9) and skills runtime (#11)
remain later slices. Provider/host completion, local acceptance and integration
remain distinct outcomes.

```clojure
(def filters {:provider :codex :limit 10 :max-entries 1000
              :max-scan-bytes 16777216})
(def page (history/query store filters))
(when-let [cursor (:next-cursor page)]
  (history/query store (assoc filters :cursor cursor)))
```

## Library-first cadence and parked apps — October 20, 2026

Josh requested a 45-minute one-issue cadence, review/merge of our PR stack, apps
preserved off main and continued Clajent dogfooding with all attempts/skills.
The new clajent-45-minute-issue-cadence heartbeat is ACTIVE in the current chat;
older paused automations were left alone. The durable queue is ISSUE-CADENCE.edn:
first app isolation (#15), then #3/#4/#12/#13/#14, then #6/#7/#8/#11/#9 with
actual dependencies. Forty-five minutes is a checkpoint target, not a deadline.

The old shared Git repository failed normal fetch on malformed duplicate refs.
Created the clean clajent-mainline clone from remote main bf50bc1, preserving
retained-turn-events #1. No old checkout, untracked file, raw trial or app runtime
was changed. Preserved remote apps-paused1456e8c (later dashboard8709 merged with
bf50bc1), apps-main-snapshotbf50bc1 and the unaccepted RecentWork candidate5bea876
on apps-paused-recent-work. The latter still has its known rendering defect and
is not accepted or deployed by preservation.

Saved Clajent run/task/Git workflows checked exact tree identities before removing
71 tracked app files and exactly three dashboard aliases. Other bb data and root
src/test/examples/deps.edn are unchanged. Updated current product/development/
agent guidance and provided exact return paths; historical logs remain evidence.
Both caller-owned root suites passed625tests/12836assertions, zero failures/errors,
on actual remote main. Subsequent edits are guidance and retained trial helpers;
portable source/test/example/dependency and bb behavior remain unchanged.

Dogfooding uses the explicitly loaded toolkit driver30903a2 until its stack lands,
not a claim those APIs are already on main. Eight attempts preserve exact scripts,
public selected facts and local raw native/failed evidence. Reviews exposed an
incomplete diff context (untracked new files), stale paths, and real helper failure-
labeling/provenance gaps. New staged reviews include the complete deliverable.
Follow-up checks record all exact commits, merge parents, main ancestry, literal
app tree IDs and unchanged non-app library content. A read-only injected mismatch
produced a failed root/checks-failed manifest and saved history, verifying the
failure path without Git mutation. Original attempts remain unchanged.

Git namespace skillv1 records preservation/fetch observations; v2 adds actual
status use and the untracked-diff lesson; v3 cites the exact status workflow and
correct failure/provenance patterns. Prior selected versions are archived. Manual
branch push, file operations, manifests and skill rendering remain explicit
bootstrap steps. No Due trial or provider A/B comparison occurred in this explicitly
requested Clajent product work.

Acceptance re-review approved. The remaining low notes were independently
assessed: Git failure propagation is explicit in the loaded library source;
actual parent order/status are in retained receipts; the negative probe now links
its public helper snapshot and selected predecessor. Public README commands are
checkout-neutral. No library/runtime behavior changed after the passing suites.
Next: merge app isolation after artifact checks, then start PR #3 on the next interval. Reconcile each PR with current app-free main,
retain independent review/check evidence and merge commits; never blindly merge
old app trees or restart the primary app. No automatic replay or force push.

## PR #3 reconciliation and review gate — October 20, 2026

Reconciled clean remote main12936c4 (app parking #16 complete) with the existing
Git/GitHub PR headbde6405. The saved Clajent run/task/Git attempt001 retained the
native merge conflict as needs-resolution, not acceptance. Caller resolved only
PRODUCT.md and WORK-LOG.md conflicts, retained useful toolkit docs and current
library-first direction, and committed the no-ff reconciliation as0a312ab with
parents [bde6405,12936c4]. No apps/dashboard aliases were restored; retained-turn-
events #1 remains. Old app checkouts/runtime and malformed refs are untouched.

Attempt002 ran both complete target suites through Clajent task/map!: each passed
639tests/12915assertions, zero failures/errors. Tracked src/test/examples/dependency/
task files were unchanged across checks. The pinned external driver30903a2 is
explicit, since run/task/history have not landed on main. The workflow also used
gh/pr-view, gh/pr-checks and explicit GET gh/api: remote head0a312ab matched, PR was
mergeable, native checks reported none and check-runs was empty. No hosted CI pass
is claimed. The terminal root was published/read back through Clajent history.

Prepared a read-only tools-disabled Claude review with Git skillv3 and explicitly
selected prior lessons (015/005,015/008,003/001,003/002). Automatic approval review
rejected the outer command before launch: the 169141-character private source/
test/workflow/lesson bundle needs explicit payload/destination authorization.
Question pending in this chat. Attempt003 records the denial with exact proposed
inputs local/ignored; no provider result, verdict or journal exists. No alternate
route or automatic retry occurred. PR #3 stays draft and is not merged.

Git skillv3 remains unchanged; new gh skillv1 records the observed native key/
exit/no-checks contracts with exact source and receipt provenance. Original app
and issue5 attempts are untouched. Local raw inputs/results stay ignored. Manual
file/manifest preparation and Git push remain explicit bootstrap gaps. Due policy
read; no Due worker, provider launch, A/B trial or empirical Due finding here.

Latest nREPL discussion supports a possible optional live workspace over ordinary
library functions. No nREPL server, daemon, frontend or new backlog item was built.
Next interval: continue PR #3's independent review gate once explicit review
authorization is available, using a fresh attempt/current source context; then
address findings and merge only after checks/review. PR #4 remains next in order.

## PR #3 authorized review and verified fixes — October 21, 2026

Human explicitly approved sending the private PR #3 review bundle to Claude.
Fresh attempt004 ran through the saved Clajent run/task/agent workflow with Git
skillv3 and selected prior lessons. Tools were disabled; native initialization
reported claude-opus-5-5[1m], no model/effort override. The completed root/history
and 114 observer events are retained. Reviewer requested changes, not approval.

Caller checked all twelve findings. Git2.39 source already supports rev-parse
--end-of-options, so keep the revision safeguard; actual hostGit2.54.0/gh2.102.0
recorded. Reproduced optional index refresh writes, config-hidden status data and
missing canonical cwd/parsed body on the check-error path. Attempt005 retained
the original implementation failing five assertions in16tests/91assertions.

Repaired higher-level readers to disable optional locks and force normal status
untracked/rename behavior; raw Git escape hatch unchanged. Check errors now keep
cwd/body. Added exit0 pending/fail cases, documented skipping-only non-failure,
UTF-8-only byte paths, native Git environment selection, comma-label semantics,
and gh2.48+ pagination. Confirmed native JSON exporter returns before table-mode
exit calculation; synthetic exits1/8 are defensive fixtures. Confirmed the old
agent runner is tracked on main. No wrapper, app or existing runtime changed.

Attempt006 ran fresh sequential full suites: BB1.13.226 and JVM Clojure1.12.5 each
passed641tests/12927assertions, zero failures/errors. Child runtime/command IDs
and distinct UTC timestamps/durations are retained. Original002 raw journal has
separate task IDs/argv and close but distinct timestamps consistent with equal
rounded durations; precise cause unknown, no relabeling/performance comparison.
Candidate source/test/dependency/task hashes are unchanged after the new checks.

Prepared acceptance review007 with repaired source and all findings/receipts.
Automatic approval review rejected it before launch: the revised199346-character
private bundle was outside its interpretation of the earlier snapshot approval.
New human authorization question covers that bundle and optionally the bounded
existing PR stack's read-only Claude review revisions. No alternate route or
retry. 007 is a local denial record with no provider result/verdict/journal.
PR #3 remains draft/unmerged; queued PR #4 still follows after this gate.

All seven PR3 attempts and previous app/history evidence are retained. Original
denials/failures/reviews remain intact; selected manifests distinguish caller
disposition from provider completion and integration. Gitv3/ghv1 remain unchanged.
Due policy read; explicit Clajent product flow only, no Due worker/A-B trial or
empirical Due finding. Next: after revised-payload approval, use a fresh attempt
and the prepared bundle, complete acceptance, address any findings, then merge.

## PR #3 final acceptance — October 21, 2026

Josh explicitly authorized all Claude sends for this session; DEVELOPMENT.md
records the quote and current chat identity for subsequent heartbeat runs.
Fresh acceptance 008 approved b9c6055 with seven low notes. Caller retained the
review and source/receipt correspondence, then made bounded configuration/output
follow-ups: root-relative rename-aware diff, UTF-8 log output, and explicit
post-launch pagination output errors with actual command facts. Raw -F typing,
placeholder and file-read semantics are documented; the example now uses exit 0.

Attempt 009 retained 19 tests / 103 assertions with ten failures before those
fixes. Commit 11dfedc was pushed before final verification 010: both BB 1.13.226
and JVM Clojure 1.12.5 passed 644 tests / 12,939 assertions, zero failures/errors.
Each child has independent runtime/command/timing evidence. The same exact remote
head was mergeable with no reported checks; no hosted test pass is claimed.
All 155 tested blobs match 11dfedc, and code fingerprints remain unchanged.

Final review 011 approved the source. Its six low notes are explicitly handled:
three remaining GitHub output-normalization limits documented/backlogged for the
adapter follow-up to #7; fresh final-head path-set/content/tree binding without
overwriting earlier evidence; exact preparation wrapper/builder retained with
source/check/driver guards for future use; and future verifier metadata separates
verification from pending caller acceptance. Existing manifests/skills unchanged
except explicit model-review acceptance curation with original backups retained.
No library source/test/dependency change follows final checks or approval.

All eleven PR3 attempts, including two host denials and both regression failures,
remain linked with exact workflows and local ignored raw evidence. No Due worker,
A/B comparison, unrelated delegation, application restart or old-ref repair.
Ready to merge PR #3 only after fresh final-head/base/check observations and exact
source binding. Then resolve fresh queue state and take PR #4 next interval; the
queue's historical first entry is not a reason to replay an already merged PR.

## Continuous PR stack integration — October 21, 2026

Josh requested integration through the existing PR stack without interval delays.
PR #3 merged as5a58337. PR #4 reconciled main through no-ff c724402, preserving
app parking, Git/GitHub repairs and native retained events. All attempts are under
dogfood/attempts/004. First full suites672/13091 passed; a JVM example invocation
missed :repl and failed correctly. Fresh003 used the documented command and passed.
Claude review004 requested changes: journal I/O could prevent cancellation hooks
and partially cancel a scheduler; cleanup could overwrite primary outcomes.
Caller reproduced thirteen failures in005, then repaired the control/cleanup paths,
retained cancellation errors per run and cleared stale launch/timer errors.
New full suites006 each passed678tests/13122assertions, zero failures/errors; both
examples passed. Native mergeability is CLEAN/MERGEABLE; no hosted checks exist.
External toolkit driver30903a2 remains explicitly pinned. Final review pending.
Original old app checkouts/runtime, malformed refs and paused trials untouched.
No Due delegation/A-B trial occurred within this explicit Clajent product scope.

Final independent review007 approved with five low notes. Caller documented the
transient persistence/diagnostic limits for recovery #9, corrected the old toolbox
scheduler wording, retained all seven attempts and accepted the unchanged tested
source. Next: fresh final-head/tree/remote gates, merge #4, then immediately #12,
#13 and #14 per Josh's explicit continuous-integration instruction.

## PR #12 integration review — October 21, 2026

PR #4 merged74ad17f with exact accepted tree/parents and clean main. Reconciled
#12 through saved001, preserving historical logs and app-free source. Review003
found overlooked stale prose and provenance wording: skillv3 now separates
observed API usage from guidance verification; v1/v2 remain unchanged archives.
Caller retained rejected checker revision004 and fixed the stray binding. Fresh
005 passes both runtimes with assertions disabled, checks all example sections
and original v1 bytes, and confirms the skills runtime remains planned. A premature
preparation was rejected before model launch; final settled evidence is retained.
No runtime source/test/example/dependency change from accepted main74ad17f.
Final review pending; continue immediately to #13/#14 after admission and merge.

Final review 012/006 approved. Caller clarified provenance semantics and improved
archive verification without changing skillv3 or production source. Fresh007 checks
passed both runtimes on committed425bcdb, including current/archived byte identities
and tracked workflow sources. Evidence checker is run only after attempts settle.
All seven attempts retained; final merge gates bind source to current accepted
main and reviewed docs to the pushed head. Continue #13 immediately after merge.

## PR #13 combined-main verification — October 21, 2026

PR #12 merged8e9c47a with exact tree/parents verified. Reconciled immutable history
against this main without reverting Git/GH fixes, cancellation repairs, app parking
or retained native events. Eight original005 attempt records remain unchanged;
1,929,330 bytes of ignored raw evidence copied into this clean checkout for local
validation, originals untouched. New001 retained conflicts;002 selected history
skillv2 and original lessons. Both full suites passed694tests/13306assertions,
zero failures/errors; both history examples passed on target source.
External driver30903a2 remains explicit. Current source/skill archives are pinned;
independent combined-candidate review is next, then merge and immediately #14.

Independent combined review013/003 approved. Caller documented low cleanup/error,
permission and validation-cost limits without changing the tested history source.
Actual macOS probe published/read a synthetic run and observed owner read/write
only; exact probe and receipt retained. Both-runtime evidence checks validate the
original raw copies, 44 cumulative attempt pins, skill archives and journals.
Ready for exact final-head/remote gates and merge; immediately continue #14.

## PR #14 full-stack candidate — October 21, 2026

PR #13 merged1b72695 with exact accepted tree/parents verified. Reconciled query
completion against this main, preserving all prior repairs, parked apps and native
retained events. All22 original005 records are unchanged from30903a2; all raw
evidence is preserved here and in the original checkout, with eight existing
copies verified and fourteen new raw directories copied without overwriting.
New002 passed both full target suites711/13534 and both examples. Caller retained
a prelaunch bootstrap-copy compile error in003, then004 reused actual current
target history/run/task APIs:28 records/ten pages, fresh BB/JVM cursor readers,
exact byte/entry budgets, nonmatching corruption and publication-ahead behavior.
Its own completed root/history also round-tripped. Namespace history skillv4 and
selected prior lessons/context are pinned; no provider was invoked for reuse.
Final independent review is next. After merge, verify GitHub closure/tree/queue
before #6; choose the integrated driver explicitly rather than silently changing
older bootstrap source identities. Original apps/runtime/refs/trials untouched.

Final combined review014/005 approved the query library. Caller corrected the
reuse helper's silent missing-envelope fallback and charset handling;006 again
queried28 real records/ten pages on current source, with15 original envelopes and
five newly constructed envelopes only for manifests with no declared history ID.
A synthetic missing declared ID failed explicitly without creating storage.
No library/test/example/dependency change follows the711/13534 passing suites.
All six integration attempts and22 original005 attempts remain. Final source/tree/
remote gates precede merge; upon confirmed #14 merge the existing PR stack is
complete and #5 closes. The next bounded library issue is #6, then #7/#8/#11/#9
with actual dependencies. Reconcile the explicit #14 merge witness from GitHub
before starting that queue; no new app/service/frontend or original trial replay.

## Issue #6 scoped context and immutable briefs — October 21, 2026

The existing stack is merged through7799fea; #5 is closed. Draft PR #17 adds
caller-owned exact-scope observations, bounded word/phrase queries and explicitly
versioned immutable briefs. No wrapper/history source or app runtime changes.
The proposed Codex implementation worker was denied before launch by automatic
host review (Due-exclusive delegation/provider-specific authorization). Retained
001 records that denial; caller implemented directly without another worker.

002 preserves the first test draft's syntax failure. Fresh003 on committed
d7a4287 passed BB1.13.226 and JVM Clojure1.12.5:726tests/13660assertions each,
zero failures/errors, plus both context examples. Exact target fingerprints and
separate command/runtime/timing receipts are retained. 004 then used ordinary
Clajent run/task/context/history to preserve a selected prior lesson, publish
brief1 and brief2, and reopen exact1 in fresh BB/JVM processes. Original input
text/hash correspondence and the workflow's terminal history roundtrip passed.

Context namespace skillv1 captures those observed patterns; historyv4 and all
earlier guidance/evidence remain unchanged. The review preparer now explicitly
selects the integrated driver revision and a pinned exact brief, validating both
file hash and stored scope/version before supplying historical source data.
Independent tools-disabled Claude review remains pending under Josh's explicit
all-sends authorization. Provider completion will not establish acceptance.
Original old checkouts/runtime, malformed refs and exhausted trial are untouched.

Independent005 requested changes; its medium scope-layout collision matched the
caller probe. 006 retained11 failing assertions before repair. Kind directories
now use @records/@briefs outside the scope alphabet, so either publication order
preserves exact scope isolation. Phrases stay within fields and quotes delimit
beside words; brief corruption/nonregular/size and primary/cleanup-error tests
now cover the shared read/publication branches. Docs, UTF-8 evidence reads and
the version2 journal task were corrected; original attempt copies remain intact.

Fresh007 passed730tests/13697assertions on both runtimes and both examples. It
truthfully records dirty source at ab1a470: a preceding README formatting gate
prevented the intended commit. An extra trailing delimiter in the one-off caller
launcher then produced outer exit1 after the workflow had completed; actual
root/check/history effects were inspected and never replayed. Commit bd11708
contains the unchanged tested source. Acceptance now requires a clean source
diff, identical actual hashes and a separately named tested-candidate commit;
final admission still compares full source path/blob/mode sets.

Fresh008 used repaired source to preserve original lesson provenance and reopen
exact brief1 after journaled publication of2 in fresh BB/JVM processes. Context
skillv1 is archived byte-for-byte; v2 captures the verified repairs and explicitly
marks the local-evidence workflow's raw-input requirement. Final Claude review
is pending. Sanitized outer-host policy friction, with no Due execution/A-B
claim, is recorded at due#11 comment6316037034; no private source/logs uploaded.

Final009 approved the library. Caller addressed its low notes: precise brief
corruption kinds, UTF-8 final-gate reads, clean untracked-source/path-set guards
and prose wrapping. The review's suggestion that fingerprints might include
untracked files was not supported by the actual git-ls-files implementation;
the guard still prevents uncommitted inputs from affecting execution. No library
source changed after approval. Fresh010 on committed887a8bc passed730/13697 in
each runtime and both examples, with outer exit0 and unchanged fingerprints.
Actual accept! rejected a controlled untracked source file without creating a
binding or changing the review manifest, then the caller removed that exact file.
The subsequent real acceptance binds169files to887a8bc and approved009.
All ten attempts, skillv1 archive/currentv2, explicit brief/context and original
failures remain. Next: exact final-head/tree/current remote gates, merge17 and
verify its actual tree/parents before advancing the finite queue to issue7.

PR #17 merged as `44c86d1274423ffdf6f8c5ff7d8a25600bdc9342` at 12:57:15Z;
issue #6 closed. Fresh remote observations verify parents `7799fea`/`ec3aff8` and
the entire merged tree equals admitted `ec3aff8`, with 169 tested source/test/
example/config paths, blobs and modes bound to `887a8bc`. No hosted checks were
reported. Current main
advanced by fast-forward to that verified merge. All three parked-app snapshot
refs remain unchanged, and no old checkout/runtime/trial/ref was modified.

The post-merge queue/witness checkpoint is committed separately on the new
bounded-process-tools branch for the next bounded issue; it changes only docs
and selected integration receipts, not library code. Issue #7 is queued, not yet
implemented. Remaining finite queue: #7, #8, #11, #9; #10 remains the method.
Both-runtime evidence validation passed 74 attempt pins, 14 skill definitions and
74 journals before
the witness; original failed/denied/partial attempts and local raw state remain.

## Issue #7 bounded direct-child processes — October 21, 2026

Fresh remote main remains `44c86d1`, #6 closed and no open PRs at task start.
The clean owned bounded-process-tools branch starts from its prior checkpoint.
Latest human direction treats a work program as an implementation that can mix
computation, tools and child work. This slice supplies ordinary process/task
operations; no recursive worker delegation or new orchestration mechanism.

Caller implements `clajent.proc` and explicit `task/process!`, reusing the audited
daemon helper while leaving provider handles and descendant termination policies
unchanged. Passive plan, literal argv/cwd/environment overlay, async ownership,
byte-prefix capture with continued draining, snapshots, bounded waits, first-stop
deadlines/cancel, one direct-child termination sequence and cleanup facts are
covered. Babagent proc was inspected; its app registry/defaults/PID reattachment
are outside this slice. Git/GitHub migration remains a separate follow-up.

Saved process_checks now runs its own checks through public task/process! rather
than synchronous host shell/sh; file recording, skill rendering and unbounded
Git/GitHub adapters remain explicit gaps. First001 retained BB/JVM exit1 and
partial output, two wrong cancellation assertions and a fixture arity error.
Existing task cancellation preserves results under error body-value; caller
corrected expectations without changing that contract. Fresh002 passed12tests/
112assertions on both runtimes. Output floods, Unicode cuts, ignored graceful
termination, pipe-holding descendants, cleanup failure, hook removal, prelaunch
stops and no automatic second kill sequence are verified. The fixture caller
explicitly cleans its own synthetic descendant/native handle. No provider ran.

Taskv3/contextv2 and selected006 lessons are pinned in both attempts. New process
guidance will follow verified usage. Final candidate adds a synthetic ordinary
prepare/execute/accept example, docs, fixture release acknowledgment, frozen
duration/elapsed equality and full-suite discovery. Next: fresh committed full
verification through this boundary, independent authorized Claude review, exact
acceptance/remote gates. Original malformed refs, app checkouts/runtime and old
exhausted/paused trial remain untouched; no denied implementation worker replay.

Draft PR #18 is open/attached. Fresh003 on committed `9d229ef` passed742tests/
13809assertions on BB1.13.226 and JVM Clojure1.12.5, zero failures/errors, plus
both synthetic examples. All four checks ran via task/process! with exit0,
untruncated EOF capture and completed cleanup; source fingerprints unchanged.
The workflow's terminal history round-tripped. Process skillv1/taskv4 capture
observed bounded-check/cancellation patterns with exact source hashes; archived
taskv3 bytes remain unchanged. Evidence checker passes77attempts/15skill files/
77journals. Independent tools-disabled Claude review004 is the next gate, using
these source/receipts and explicit prior lessons. No A/B or Due runtime claim;
the denied implementation route stays untouched and direct caller work continues.

Independent004 requested changes. Both-runtime005 reproduced six failing
assertions for lost concurrent execution errors, non-Exception false success and
missing launch admission. Caller retained execution-error independently of stop
intent, caught supervisor Throwable, and atomically recorded launch admission
without blocking stop requests on native launch. Docs describe admitted-launch
races without claiming native effects were prevented. Fresh006 on committed
`7a2ae9c` passed745tests/13825assertions in each runtime, zero failures/errors,
plus both examples, through task/process! with untruncated EOF and completed
cleanup. Source fingerprints and terminal history roundtrip remain verified.
Process skillv1 is archived unchanged; v2 captures verified repairs. Taskv4 stays
unchanged. Final independent review007 is next; no acceptance/integration claim.

Review007 approved those repairs with low findings. Caller deferred acceptance
because a cleanup Throwable could bypass settlement and reader Throwables lost
attribution. Both-runtime008 retained seven failures across17tests/136assertions.
Added an outer no-thread/no-native-retry settlement fallback that seals capture,
preserves primary intent/error/output/native observations and leaves unknown facts
nil. Unrenderable text is explicit capture-error/nil, not fabricated empty output.
Reader workers catch Throwable and post-launch status/phase share the stop lock.
Fresh009 passed18tests/141assertions in BB/JVM. New full010 and review011 follow;
the same bounded issue continues past its target checkpoint without another item,
worker deadline, automatic retry or claim that provider approval was acceptance.

Fresh010 on committed `723bbff` passed748tests/13838assertions in both runtimes,
zero failures/errors, plus both examples, through bounded task/process! checks
with complete untruncated capture and cleanup. Exact fingerprints and terminal
history roundtrip are retained. Processv2 archive preserves earlier selected
guidance; v3 promotes verified settlement/attribution patterns. Taskv4 unchanged.
Independent011 reviews this source; do not integrate based on older007 approval.

Review011 approved guarded source with bounded low findings. Caller adds cheap
await identity polling, Throwable-consistent signals, guarded message conversion,
atomic collection admission and reader error/seal ordering. Fallback reads the
first execution error only after both captures seal. The added live-child test
covers stop intent, retained execution error, live/stop-failed facts and unknown
pending counts. Two test drafts012/013 failed before executing; parinfer guessed
invalid map boundaries and was rejected/restored from the caller's saved draft.
Valid014 reproduced seven failures/one error across22tests/161assertions per
runtime. Those are distinct from the load failures, all retained. A JVM-only
native Throwable proxy probe tests a getMessage failure without launching a child.
Next: committed full015 plus that probe, then final review016/current gates.

Fresh015 on committed `a02561c` passed752tests/13858assertions in BB1.13.226
and JVM Clojure1.12.5, zero failures/errors, both examples and the native JVM
throwable formatting probe. All five commands used task/process!, preserving
bounded untruncated capture, exit0 and completed cleanup; source hashes unchanged
and terminal history round-tripped. Process skillv3 is archived unchanged and v4
captures verified collection/signal/await/seal patterns. Final016 reviews this
source. Do not use older approval or green tests to admit a different candidate.

Final016 approved. Caller accepted173source/test/example/config files after
comparing the actual tested a02561c path/blob/mode tree with the current commit
and verifying source hashes/clean protected paths. The additional binding receipt
retains the actual verification commit alongside the acceptance commit. Two low
latency/exceptional-close refinements use the reviewer's documentation alternatives;
PROCESSES.md makes snapshot lock cost and skipped closing explicit. No library,
test, example or dependency source changed after015. Both-runtime evidence checks
pass90attempt pins/18skill definitions/90journals; all16issue7 attempts remain.
Next: fresh remote main/head/reviews/checks/full-source gates, merge18, verify
actual parents/whole tree and #7 closure, then queue #8 without starting it here.

PR #18 merged as `4e3d8960579104a4a0c898de8820632dc36d5257` at 14:27:51Z;
issue #7 closed. Fresh fetch verified parents `44c86d1`/`0a781b2` and the entire
merged tree equals admitted `0a781b2`. All 173 protected source/test/example/config
paths, blobs and modes match actual tested `a02561c`. No hosted checks reported.
All three app snapshot refs remain unchanged; no old checkout/runtime, malformed
ref or paused/exhausted trial was modified. All 16 attempts remain; both-runtime
evidence validation passed 90 attempt pins, 18 skill files and 90 journals.

The integration checkout advanced main to that merge, then seeded the owned
native-session-recall branch with only post-merge docs/receipts. #8 is queued,
not implemented here. Remaining finite queue: #8, #11, #9; #10 remains the method.
New attempts explicitly select current integrated driver/source and prior lessons;
do not replay accepted process attempts or reopen the parked application scope.

#8 began from verified main4e3d896 on native-session-recall. Caller implemented
plain JSONL recall directly, adapting Babagent's provider projections while
removing implicit homes, cache writes and rg/zstd launch. The bounded first slice
adds passive explicit directory/file roots, native metadata/lineage, exact lookup,
item-based transcript windows and literal search with source coordinates. Partial
scan/error/change diagnostics stay visible; compressed files are unsupported with
an explicit diagnostic. #8 stays open for optional bounded decompression later.

001 retained both-runtime test-draft load failures before assertions. 002 ran
14tests/85assertions each with six failures; repaired parent symlink reads,
identity/conflict/content diagnostics, unobserved identity absence and Unicode
clipping. Added byte-after-I/O-failure accounting and changing-file probes. 003
passed16tests/96assertions on both runtimes, no failures/errors. Existing process
and context guidance/prior lessons were explicitly pinned. New recall skillv1
records verified focused patterns without changing earlier selected versions.

Source committede55c558; new bounded_checks workflow supplies issue/goal as data
and uses ordinary run/task/process/history. Full actual-source verification, a
saved real selected-native recall proof and independent Claude review precede
acceptance/integration. No provider implementation retry, Due/native collaboration
worker, recursive delegation, archive write or old app/runtime change occurred.

004 full suites passed768tests/13954assertions each, but both examples failed
because the new example used a keyword run name. Acceptance withheld and attempt
retained. Caller fixed the string name and tested the actual example. 005BB and
006JVM then each queried one explicitly selected prior native Claude archive;
1entry/1file/681914bytes/27records yielded the same observed ID and line6/item0.
The excerpt independently matched the original JSON user-message string. Source,
query and snippet hashes agree across runtimes; archive/candidate stayed unchanged.
Only sanitized hashes/counts/booleans are public, full raw material local/ignored.

Fresh007 on committed1e55895 passed769tests/13957assertions in BB/JVM, zero
failures/errors, and both examples through task/process!, with untruncated capture
and completed cleanup. Terminal history round-tripped and source hashes match.
First plain-JSONL PR will remain explicitly partial for #8; independent current
Claude review is next. No stronger native resumability/projection or compression
claim is made. No Due run/A-B/model ranking, denied-worker retry or app mutation.

008 independent Claude review requested five changes: hidden child exact-ID
lookup, unsupported explicit file-root false emptiness, overlapping roots,
expanded Unicode indices and silently changing lineage. Caller reproduced nine
failures in22tests/109assertions per runtime (009), then repaired all five.
010 passed22tests/110assertions each. Retained the failed follow-up test draft;
load-only caller parentheses/bracket typos are separate from actual regressions.
Native proofs011BB/012JVM on committed0f3c58b again verified the same selected
original archive/ID/excerpt, unchanged candidate/native content and exact terminal
history. Recallv1 is archived unchanged; v2 captures these verified repair patterns.
Fresh full013 and independent014 are required; earlier approvals/greens cannot
admit this changed source. #8 remains open for its bounded compression follow-up.

Fresh013 on committed8fe8bde passed774tests/13968assertions each in BB/JVM,
zero failures/errors, plus both examples. All commands again used task/process!
with untruncated EOF/completed cleanup, unchanged source hashes and exact terminal
history publication. Recallv2/processv4/contextv2 and010/011 lessons were selected.
PR19 remains draft awaiting independent014 on this actual repaired source. The
first008 changes-requested result and all failures/raw evidence remain preserved;
no prior provider completion or earlier green suite implies current acceptance.

014 requested changes for contextual Greek case conversion plus two lows. Caller
reproduced the Greek substring/sigma misses and missing-provider-root exact lookup
in015:25tests/114assertions, three failures/zero errors each. The alleged NUL bug
is disproved: existing t/text! rejects NUL before native Path construction; its
new pre-repair test passes both runtimes. Retain the review and that disposition.
Caller implemented per-code-point simple Unicode upper-then-lower folding, keeps
source-index mapping and rejects exact lookup without selected provider coverage.
016 passed25tests/114assertions per runtime. Fresh017BB/018JVM on18c68cf again
matched the original selected native archive/ID/excerpt. Recallv2 is archived;
v3 records the verified context-free pattern and independent finding validation.
Continue this same PR beyond its target checkpoint through full019/final020;
no new issue, arbitrary worker deadline or automatic provider/mutation retry.

Fresh019 on committed69c240e passed777tests/13972assertions in both runtimes,
zero failures/errors, plus both examples through task/process!, with unchanged
source, untruncated EOF, completed cleanup and exact terminal history. Native
017/018 correspond to this protected tree and original evidence. Processv4,
contextv2/recallv3 and explicit016/017 lessons are pinned. Final020 independently
reviews the current documented simple-fold contract; no earlier green or review
verdict admits this changed candidate. Continue same PR, #8 remains partial.

020 Claude approved the actual019 source. Caller accepted179 protected files
with an explicit actual-test69c240e path/blob/mode binding; no library/test/example/
dependency changes followed019. Three lows remain explicitly accepted limits for
this first slice: absolute-path Claude sidecar classification under unrelated
subagents ancestors, nested non-text diagnostic gaps and an unforced fold-width
fallback branch. RECALL.md documents applicable layout/projection limits; #8 stays
open and its next slice retains all three plus optional bounded decompression.
No assertion that these were repaired/tested is made. All20attempts remain, and
both-runtime evidence checks pass110attempt pins/21skill definitions/110journals.
Next fresh remote/head/review/check/source gates precede PR19 integration.

PR19 merged as d9c5190cf64b9fc51ae84b317e458a6c552306b3 at15:34:43Z.
Fresh fetch verified parents4e3d896/4ab459f and the entire merge tree equals the
admitted head. All179protected paths/blobs/modes match actual tested69c240e;
no hosted checks were reported. All three parked app refs remain unchanged, and
#8 is confirmed open. Retained20attempts, original raw evidence and recallv1/v2
archives remain intact; both-runtime evidence checks passed110pins/21skills/
110journals. Provider approval, caller acceptance and integration have separate
receipts. Native proofs matched the original selected record without modification.

Main advanced to that verified merge and seeded native-recall-followups with only
this post-merge witness/queue checkpoint. The next bounded item is still #8:
optional bounded decompression and the retained layout/projection/coverage lows,
explicitly selecting020review/019verification lessons. No next-slice source was
implemented here. Then #11 and #9, with #10 the ongoing retention method. No app,
old checkout/runtime, malformed ref, exhausted trial or unrelated automation was
modified, and no accepted/unknown attempt was replayed.


## October21 issue8 completion slice in progress

021 reproduced the remaining classification/nested findings and proposed :zstd
API rejection on both runtimes (35tests/138assertions, six failures/six errors).
Caller implemented opt-in fixed-argv zstd through clajent.proc, admitted compressed
source-size accounting, reserved/refunded retained expanded-prefix budgets,
command/deadline/memory caps and typed failure/encoding/cleanup diagnostics.
Expanded bytes observed may exceed retained bytes; trusted path races/native I/O
are not a hard bound. No archive/cache mutation occurs in the recall API.

Claude child markers now refine identity relative to the chosen root or native
agentId/isSidechain metadata; nested nontext parts contribute unknown counts.
Per-code-point width guarding replaces the unexercised coordinate fallback,
with expansion/contraction forced in tests.022 passes39tests/188assertions on each
runtime with unchanged protected source, untruncated EOF/completed cleanup and
exact terminal history. The Python decoder is explicitly synthetic. Next actual
zstd proofs reuse one explicitly selected prior native Claude archive and an
invented Codex record before full checks and authorized independent review.
No delegated implementation retry, recursive worker, app or original archive
mutation; existing selected skills/lessons and failed attempts remain intact.

023 actual zstd rejected -M64 with exit11/zero expanded bytes. Caller diagnosis
verified explicit -M64MiB yields681914bytes; fixture now checks exact defaultargv.
024 focused passes39tests/188assertions each. Committed842dd07 then passed025BB
and026JVM real-zstd/native proofs:85436 admitted compressed bytes →681914expanded/
27records, same native ID/line6/item0/excerpt hash as the plain original. Invented
Codex165→225bytes/two records also matches. Actual truncated frame and retained
prefix budget diagnosed, original/full trial archives/candidate unchanged, exact
terminal history.023 failure is retained; no earlier green hid the nativeflagbug.
Recallv3 is archived unchanged; v4 records these verified usage/repair lessons.
Next fresh full027 and independent028 precede source/remote admission for #8.

Fresh027 on committedc18ee88 passed791tests/14046assertions each in BB/JVM,
zero failures/errors, and both examples through task/process!, with unchanged
protected source, untruncated EOF/completed cleanup, runtime identity and exact
terminal history. Recallv4/procv4/contextv2 and024/025 lessons are pinned. New
completion PR and independent028 on this actual tree are next; #8 stays open
until final source/remote gates and merge. Earlier failed023 remains retained.

028 independent Claude review requested changes: inline child records could
silently reclassify root content, and the memory maximum was unsupported; four
other lows covered capture limits, tied labels, empty items and missing tests.
Caller native diagnosis disproved4095as sufficient (2049/4095parameter errors,
4096overflow); select verified practical1024MiB cap.029/029a retain caller draft
syntax/escaped-Unicode errors separately;029b reproduced11failures/zero errors
in46tests/216assertions each.030 passed46tests/216assertions each after repairs.
Root content survives mixed child records with incomplete skip diagnostics;
unknown-only parts add no offsets, tie labels prefer file caps, custom argv and
unknown/throw cleanup paths are covered. UTF8 loss still visibly discards the
entire capture, now documented/tested even after a valid prior line. Fresh native
proofs/full suites and independent re-review are required; PR20 remains draft.

031/032 actualzstd proofs on9857583 passed1/128/1024MiB and all earlier native/
Codex/prefix/corrupt-frame checks, with original/candidate unchanged. Caller then
caught an introduced empty-array regression:030a had47tests/219assertions, two
failures/zero errors each.030b passes47/219each after making supported empty vectors
explicit omissions with no error. This final source needs fresh033/034 native
proofs/full035/independent036; no older receipt admits changed source.

033BB/034JVM on finalbdde60d again prove realzstd1/128/1024/default64MiB, exact
native ID/line6/item0/original/query/excerpt hashes and both providers' projection,
expanded-prefix and actual corrupt-frame diagnostics, unchanged original/full
trial archives/candidate and exact terminal history. Recallv4 remains archived;
v5 records verified mixed-root, practical memory, omission and loss-limit patterns.
Fresh full035 then independent036 are next, with no protected changes permitted
between verification and admission. #8/PR20 remain open/draft pending those gates.

Final035 on committed35a43a5 passes799tests/14077assertions each in BB/JVM,
zero failures/errors, plus both examples through saved task/process! commands,
with unchanged protected tree, untruncated EOF/completed cleanup, runtime IDs and
exact terminal history. Recallv5/procv4/contextv2 and030b/033 lessons are pinned.
Independent036 on this actual tree is next; no earlier green/review admits it.

036 independently approved035 and left four lows. Caller bounded final polish:
037 reproduced only two diagnostic-set failures in48tests/236assertions each;
noisy stderr, dash-leading filename and classification-order probes already passed.
038 passes48/236each after separating absent capture from observed encoding/length
errors and preventing absent capture native success. RECALL.md explicitly records
first-marker-before-supported-root and later-unmarked-child attribution limits;
no claim that all mixed layouts are split/recognized. Skillv5 is unchanged and
selected with036/033 lessons. Final039/040 codec proofs, full041 and independent042
must bind this changed source before merging PR20. No earlier green admits it.

039BB/040JVM on0d0823f repeat actualzstd/native evidence successfully at64/1/128/
1024MiB with original-record/candidate/archive/history invariants. Full041 and
independent042 are the next required gates for this final diagnostic-only change. Recallv5 stays
unchanged; final lessons are explicitly selected, never silently edited guidance.

Admission041 on committed4682a64 passes800tests/14094assertions each in BB/JVM,
zero failures/errors, both examples, unchanged protected source, untruncated EOF/
completed cleanup, runtime/command IDs and exact terminal history. Recallv5/
procv4/contextv2 and038/039 lessons are selected. Independent042 now reviews this
actual tree; no protected changes may follow these gates without new evidence.

042 independently approved041's actual source. Caller accepted181 protected files
and explicit actual-test4682a64 path/blob/mode binding; no protected changes followed
041. Two lows are accepted/documented limits: markers on any Claude record type
can refine before supported root content, and a dash-leading basename passed as
an absolute path proves basename/space handling plus exact argv, not the separator's
protective necessity. RECALL.md clarifies the former per the review; neither is
claimed a fixed native-format defect. All46attempts and raw local material remain.
Fresh remote/main/head/threads/check gates and merge remain pending. Skillv5 and
selected earlier versions are unchanged, no old approval admits altered source.

Both-runtime evidence validation passes136attempt pins/23skill definitions/136
contiguous journals. All46issue8attempts are settled and retained; raw files stay
local/ignored. The accepted181-path protected tree still equals actual4682a64.


PR20 merged as c1259d374de91abb3688c615a8eaec6c2a034574 at16:41:41Z;
issue8 is verified CLOSED at16:41:42Z. Fresh fetch verifies parentsd9c5190/acaaba2
and the entire merge tree equals that admitted head. All181 protected paths/blobs/
modes equal actual tested4682a64; original apps remain absent and all three parked
snapshot refs are unchanged. Independent042 approval, caller acceptance, final
head admission and postmerge integration have separate retained receipts.

All46issue8attempts remain, including failures/drafts/changes-requested reviews;
raw prompts/results/native frames/transcripts stay local/ignored. Both-runtime
checks passed800tests/14094assertions each, both examples; evidence validation
passes136pins/23skills/136journals. Real039/040 proofs match the original selected
native archive/record at1/64/128/1024MiB and diagnose prefix/corrupt-frame limits.
Recallv5 and selected earlier v1–v4 remain unchanged. No hosted checks were reported.

Main advanced to verifiedc1259d3, then seeded namespace-skills-runtime with only
this postmerge witness/queue checkpoint. Next is #11, then #9; neither implementation
started here. #10 remains the retention method. Heartbeat stays active for that
finite queue; no extra work/service/frontend/framework was added. Original app/
primary checkouts/runtime, malformed refs, paused/exhausted trial and unrelated
older automations remain untouched. No accepted/unknown attempt was replayed.

## October21 issue11 runtime started

Fresh remote main remains c1259d3; clean owned namespace-skills-runtime contains
only the prior postmerge checkpoint and no in-flight command/worker/candidate.
Issue11 acceptance and prior042/041/038 lessons are selected. Pin the first
runtime contract in SKILLS.md before implementation: standalone bounded strict
read/validate, explicit catalog/ns/op selection and whole-skill budgeted rendering.
The design/catalog mismatch is observed: saved operation keys are keywords, though
the proposal says symbols. Preserve old versions and expose explicit warning-bearing
legacy conversion; new run/task seeds use canonical symbols. No implicit loading,
permission grants, var invocation, latest selection or provider-native adapter.
Caller implements directly, retaining saved Clajent attempts and independent
Claude review; no denied implementation replay/native workers/recursive work.

Issue11 focused001 records the absent proposed API;002 passes8tests/70assertions,
003passes11/81,004passes12/84 (a suspected parser portability gap was disproved),
005passes13/87 each on BB/JVM. Strict scalar roundtrip/caller-print bindings,
unknown nil revisions, source changes/ancestor links and budget/pin tests pass.
Actual catalog exploration distinguishes keyword-keyed guides from already-symbol
namespaced task keys. Taskv4/Gitv3 bytes are archived unchanged; taskv5 updates
source/usage provenance, Gitv4 supplies missing empty invariant vectors, runv1
records observed APIs. All eight current entries load with explicit legacy flags;
older incomplete Git archives remain invalid under the strict schema, not edited.

New saved consumer workflow uses public read/select/render with exact raw/canonical
hashes and rendered-context pinning. An opt-in existing agent workflow now uses
that runtime for future explicit review guidance; old manual workflows/copies
remain unchanged. Next committed-source006BB/007JVM reuse proofs, full008 and
independent009 precede admission. No worker/Due/provider has run in this slice yet.

006BB/007JVM on1d12169 replace manual guidance operations with public skills
read/select/render. Both agree on the entire sanitized receipt, selected runv1/
taskv5 identity/canonical hashes and3238-character context SHA33638762..., exact/
one-character-short whole-block budgets, eight explicit catalog entries and
unchanged source/history. Caller tightens select to require prior canonicalization
through read/validate, where legacy warnings are visible; no silent warning loss.
008passes14tests/90assertions each. Fresh009/010 on committed final source precede
full011/independent012. No model or Due work has run in issue11 yet.

009BB/010JVM on finala5ec91b again agree on all runtime reuse receipt fields and
3238-character context SHA33638762..., exact/short budgets, explicit catalog
coverage and unchanged source/history. This repeated verified use grounds skillsv1;
its source/usage provenance does not claim these prior attempts consumed that later
guide. Independent review explicitly selects/runtime-renders it, replacing the
manual-guidance bootstrap for that new attempt. Full011/independent012 are next.

Full011 on committedef53360 passes814tests/14184assertions each in BB/JVM,
zero failures/errors, plus both seed-reference/archived-byte helpers and both
skills examples, through task/process! with runtime IDs, untruncated EOF/completed
cleanup, unchanged protected source and exact terminal history. Taskv5/contextv2/
procv4 and008/009 lessons are pinned;009/010 reuse proofs correspond to this tree.
Independent012 explicitly runtime-renders skillsv1 for its own input. New PR stays
draft until that independent result, caller acceptance and fresh source/remote gates.

Independent012 approved the supplied actual tree, with four lows and no high/medium
findings. Its real Claude request used public skills read/select/render with
skillsv1, 3324 characters and SHAafbed4c2..., not manually rendered guidance. Caller
verified the retained context/selection and committed a separate guidance-binding
for canonical hash/operations without changing the originally executed workflow.
Future agent manifests now include canonical pins as well as raw/rendered hashes.

Supplemental013 closes the four lows through process-owned BB/JVM checks: exact/
one-over10000nodes/262144characters/128collection/4096index bounds, conservative
reader-token behavior, exact archivedGitv3 bytes/currentGit+skills seed validation,
and actual012 guidance pin fields. All four commands pass, EOF/cleanup complete,
protected source unchanged and terminal history exact. Docs clarify conservative
preflight (including the permitted #{/#: syntax). No library source changed after
full011; no additional model call or broad-test replay was needed for these
metadata/helper refinements. All13issue11attempts and raw local inputs remain.

Both-runtime evidence validation passes149attempt pins/27skill definitions/149
contiguous journals. Caller accepted184protected paths with an explicit actual-test
ef53360 path/blob/mode binding. Review approval, caller acceptance, fresh remote
admission and integration remain separate receipts. PR21 is pending final remote/
head/thread/check gates and merge; next bounded item is #9 after admission.


PR21 merged as15881a9873bd94302a638297678f2d6c2aae0337 at17:31:06Z;
#11 is verifiedCLOSED at17:31:07Z. Fresh fetch confirms parentsc1259d3/c1e6d13,
the entire merge tree equals admittedc1e6d13, and all184 protected paths/blobs/modes
equal actualtested ef53360. No apps returned; all three parked snapshot refs are
unchanged. Final admission, actual verification binding, caller acceptance,
independent review and postmerge witness are retained separately.

All13issue11attempts and149cumulative attempt pins/journals remain, including the
pre-API failure and disproved parser suspicion; raw prompts/results/native state
stay local/ignored. Full checks passed814tests/14184assertions each BB/JVM, both
examples/seed helpers; supplemental boundary/helper checks passed both runtimes.
Actual009/010 runtime reuse and012 runtime-guided Claude review remain pinned.

Main advanced to verified15881a9, then seeded recovery-reconciliation with only
this docs/receipt checkpoint. #9 passive restore/reconciliation is the sole remaining
finite-queue item; its implementation has not started. #10 stays the retention
method. The heartbeat remains active. Original apps/runtime, malformed shared refs,
paused/exhausted trial and unrelated automations remain untouched.

## October21 issue9 passive recovery started

Fresh main15881a9 and no open PR/in-flight attempt; owned recovery-reconciliation
contains only the previous postmerge checkpoint. Issue9 is the final finite queue
item. Pinned RECOVERY.md specifies bounded immutable checkpoint storage, pure
explicit-result reconciliation and all-paused restore; explicit missed policy/
unknown acknowledgement gates future admission. Existing single-owner scheduler
semantics remain. No app/runtime restart or original trial replay is in scope.
Caller implements directly, dogfooding through saved public run/task/process APIs
and runtime-selected namespace guidance, followed by independent Claude review.
No native worker or delegated implementation retry. A/B considered/deferred for
this deterministic controlled restart contract and explicit Clajent product scope;
no comparison or model ranking is claimed. No nREPL server was available; no
existing runtime is restarted to provide one. Actual cross-process fixtures and
source/dirty/skill/lesson pins are required before acceptance.

Issue9 focused001 retained a noncompiling caller test draft;002 ran22tests/140
assertions each with1failure/3errors from a source-metadata list fixture and
cascading absent file checks. Plain list construction fixed the fixture without
weakening metadata rejection. Caller separately preserved a prior same-run
journal-error when supplied terminal evidence lacks it. Focused003passes24/168;
005passes25/175 each including exact/one-over data/definition/depth bounds.

004's child fixture failed before scheduler effects because self-PID lookup was
unavailable in BB; it remains a failed attempt. Native process receipts provide
portable PID/exit evidence. Real006BB/007JVM then verified old-owner exit, paused
fresh-owner restore and unknown preservation with zero restored launches.008BB/
009JVM extend that proof with actually published/read immutable terminal history,
selected by exact latest UUID and validated name/input. All child EOF/cleanup and
root history checks pass; original apps/providers remain untouched.

All four restart proofs consume public runtime-selected guidance with11284
characters/hash a06a462a...; raw/canonical/operation pins are matched by namespace.
Schedulev1 is derived from this repeated observed API use and sourcee5dd122; it
does not claim those earlier attempts selected a guide published later. Final
review will explicitly consume that guide through public skills APIs. Full010
and independent011 review are next before caller acceptance/admission.

010 full passes826tests/14291assertions each BB/JVM and both examples on e59fe18,
but is not accepted: caller independently proved two missed contract cases.
011regressions reproduce2failures/178assertions each: pure reconcile indirectly
read the wall clock, and checkpoint sort keys depended on print-readably. Caller
removed envelope construction from validation and uses structural identity keys.
012focused passes27tests/178assertions each on fixed75edf87. schedulev1 is archived
unchanged; v2 records verified lessons without retroactive selection claims.

Final013BB/014JVM on8b5e92e repeat controlled actual owner exit and explicit history
selection using repaired source. All before/after/unknown/no-launch/source/history
checks pass. They explicitly consume schedulev2 with17434characters/hashc54619e5...
and exact raw/canonical/operation pins; older guide versions/attempts remain.
Current full015 and independent016 review must pass before acceptance; no old
010/earlier green result admits these changed source paths.

Final015 on committed6c4cc8c passes828tests/14294assertions each BB/JVM, zero
failures/errors, and both recovery examples through current public process/task
APIs. Actual runtime/command IDs, untruncated EOF/completed cleanup, unchanged
protected tree and exact terminal history are retained. Final013/014 restart
proofs use this same source. Independent016 selects schedulev2 through the actual
skills runtime; draft PR remains unaccepted until review and current remote gates.

Independent016 requested changes: one medium availability finding plus eight lows.
017reproduces1failure/3errors across31tests/186assertions each. Captured diagnostic
data could block a whole checkpoint; checkpoint-only class/message summaries now
bound text and explicitly omit data/mark loss, preserving full original results.
Evidence projects consumed fields; new owned launch supersedes live recovery;
tick shares structural order; pending nodes count before push. Input compatibility,
latest-run-only lineage, native recurrence and unmeasured complexity claims are
honestly bounded in docs and the per-finding disposition. No rejected review is
accepted retroactively.018focused passes31tests/195assertions each.

Schedulev3 preserves selectedv1/v2 unchanged.019BB/020JVM on22f4553 repeat actual
owner exit with both completed and failed immutable history. Full failed history
retains10001 exception data entries, while restored checkpoint/evidence safely
summarizes them; paused/unknown/no-start/source/history/EOF/cleanup facts pass.
These trials explicitly consume v3. Current full021 and revised independent022
must pass before caller acceptance and fresh remote admission.

Current021 on81bfa90 passes833tests/14316assertions each BB/JVM, zero failures/
errors, plus both examples, runtime/command identities, untruncated EOF/completed
cleanup, unchanged protected source and exact terminal history. Final019/020
owner-exit proofs bind this source and full/bounded failure history. Revised022
will consume schedulev3 through the actual skills runtime; all prior selected
versions, rejected review and failures remain. No earlier approval accepts this
changed tree; PR22 stays draft pending revised review/admission.

Revised022 could not obtain a review: native Claude weekly/seven_day limit returned
429 usage_limit_reached, overage org-disabled. Clajent correctly reports provider
failed despite native result subtype success/is_error=true; host completion and
exact terminal history do not turn that into provider success or approval. Native
reports zero usage/cost; no verdict exists. Configured init modelopus5.5[1m] is
known, review effort unknown. Real guidancev3 was read/selected/rendered at6865
characters with all hashes pinned. Raw native messages and full input stay local.

Native reset1792638000 is October21 8pm America/Los_Angeles /2026-10-22T03:00:00Z.
No further provider attempt before that timestamp, no account/overage/permission
change or alternate delegation mechanism. After reset reconcile current main/head/
protected source and allocate fresh023; never replay022. This is native capacity,
not automatic approval review rejection, a Due defect or permission needed from
Josh. His session-wide Claude authorization persists.

Current021 remains green at833tests/14316assertions each BB/JVM, both examples.
All187 protected paths/blobs/modes still equal actualtested81bfa90. Separate pending
candidate-tree-binding records that equality WITHOUT accepting review/admitting a
merge. Both-runtime evidence checks pass171attempt pins/30skill definitions/171
contiguous journals. All22issue9attempts, failures/rejections and selectedv1/v2/v3
skills remain. Fresh remote main15881a9 and all three parked app refs are unchanged.

PR22 stays draft, #9 stays open, finite queue remains[#9], heartbeat stays active.
Until the reported reset there is no new provider work to dispatch; stay quiet on
unchanged checkpoints. Reconcile this same item later without parallel mutations
or inventing more scope. Original apps/runtime, malformed shared refs, historical
raw evidence, paused/exhausted trial and unrelated automations remain untouched.


## October 26: first planned executable delivery round

Human resumed the cadence and requested longer programs, several sequential
agents per run, and explicit evidence for coverage/order, completion, restart
friction, quality and steering. Current clean source/remote main15881a9 and
PR22head9ae2f87 were reconciled; all parked app refs remain unchanged. No pending
worker is being replayed. Due is disabled by newer human instructions; current
AGENTS/development guidance now reflects that. Original historical trials remain.

Caller authored a finite three-round plan before model execution. First ordinary
program uses three distinct Claude/Sonnet roles via saved Clajent workflows,
explicit tools-disabled permissions, source/program/guidance pins and immutable
per-stage receipts. It stops after the procedure audit and resumes in another
controller process; unknown attempts block replay. The source reviewer and
evidence critic follow, then caller disposition/admission/merge remain explicit.
No review or acceptance has yet occurred in this round. Existing021 only applies
while actual protected source remains identical; both BB/JVM passive-load checks
passed for the new program. clj-kondo was not installed and was not run.

Preparation friction retained here: two patch applications failed atomically on
unmatched context before the successful edit; no repository mutation or provider
call occurred in either failed application. The new agent runner now accepts
explicit optional model/host deadline, retaining requested versus observed values.

First executable parent023 stopped before its successful boundary: procedure
agent024 requested changes (5medium/6low), actualSonnet5.5,149336ms and reported
$0.3833689. Its eleven per-finding caller dispositions separate actual input,
reconciliation and measurement gaps from overstated CI/permission requirements.
No source/evidence reviewer launched and no product acceptance occurred. Native
controllerPID45045 exited1; original program, inputs, guard fixtures and failure
remain. Parent status lag was noticed by caller before the review arrived.

Revision2 records all supplied inputs/HEAD, explicit caller authorization
provenance, findings dispositions, active phase and reference-only reuse. Read-only
inspection classifies incomplete stages; explicit adoption binds an already
completed matching child without relaunch. Fresh-controller proof uses actual
public process receipts after both invocations. Manual delivery obligations have
an explicit caller ledger, including mark-ready. Final admission compares live
remote main, inspects paginated check runs and distinguishes acknowledged absent
CI from green CI. Actual tested-tree comparison now lives in accept! itself.
An initial pagination adaptation incorrectly assumed gh/api returned pages; source
inspection caught its existing combined-map return before execution and corrected
it. This caller error is retained as harness-authoring friction, not a product bug.

Allocate fresh027 parent and028procedure/029source/030evidence agents; never replay
023/024. Product source still matches021; revised helper checks and independent
review must cover the new program before proceeding. This is already unfavorable
evidence about the cost/completeness of a larger caller-authored harness, alongside
a useful early audit stop. No causal superiority claim follows.

Second procedure agent028 also requested changes (7medium/5low). It found a real
mark-ready/admission ordering contradiction and the prototype's misclassification
of awaiting caller judgment as host failure. Caller rejected a conditional claim
about missing RECOVERY.md pinning (the actual022 config already includes it) and
accounted for025/026 as never launched. The disposition preserves each assessment.
Both023/027 remain failed; no source/evidence reviewer or product merge occurred.

Actual steering: stop growing the failed prototype into a recovery framework.
Use a smaller saved caller_delivery script chain031 for actual source029 and
independent evidence030, with caller decisions between scripts. Bind019/020 and
021 to the exact187-path/mode tree before reuse. Explicit pre-ready and final
admission gates repair ordering. Record actual caller stages and controller
receipts; never relabel old failures as successful continuation. A first caller-
script draft had an extra closing delimiter, caught on both runtimes before any
provider launch; keep that draft locally and count its repair as authoring cost.

Source029 completed normally and requested changes (1medium/4low).032 reproduces
7failures/226assertions on both runtimes before repair. Confirmed CR comment
terminator mismatch violates pre-parse depth admission; marker-only diagnostics
invent omitted data and non-text fields lose information silently. Caller fixes
these, translates reader stack exhaustion, removes dead private enable code and
extends the actual restart fixture's interception through resume/skip/final tick.

033 passes JVM35/226 but BB has2fault-injection failures: its native image cannot
reflectively construct StackOverflowError. Retain this fixture failure.034 passes
35tests/224assertions BB and35/226JVM, with real5000-depth LF/CR/CRLF rejection
before any EDN-reader admission on both. Only the artificial constructor injection
is JVM-only. Exact031/029 source result, dispositions and costs remain;030 never
launched. Earlier021/019/020 no longer admit changed source. New035/036 actual
restart proofs,037full and039source/040evidence review on038 script chain are next.
No earlier review is retroactively accepted. Round2 now has a concrete analogous
skills-reader boundary to investigate, not a speculative feature.

035BB/036JVM actual updated owner-exit proofs pass on21ea345, with the start
interceptor enclosing the entire restore/resume/skip window and exact fixture
copies retained.037 full on that committed source passes836tests/14340assertions
BB and836/14342JVM plus both examples; all process IDs, runtime/command IDs,
untruncated EOF/completed cleanup, unchanged protected source and exact terminal
history are verified. Only the artificial stack-error constructor injection is
JVM-only; real depth/reader-admission cases run on both runtimes.

Caller preparation/summary expressions had two late delimiter errors; prepared
inputs were inspected rather than replayed, and pure summary had no effects.
Saved passive preparation/summary files replace these inline forms. Retain these
as authoring friction.038 caller-steered delivery selects037 and035/036 explicitly,
then039 source and040 evidence roles.031 remains completed/source-changes-requested,
030 was never launched, and no prior review is accepted retroactively.

Source039 returned changes-requested (1medium/4low), completed Sonnet5.5,277977ms,reported$0.8966618;040 never launched.041 reproduces11failures each BB37/252,JVM37/254. Repair narrows the private codec's reader syntax before EDN admission: reject recursive metadata/discard/custom tags; direct UUID/date strings, numeric literals and namespace headers; correct character/token/comment termination and matched bracket stack. Nil diagnostics no longer invent loss.042 passes37/252BB,37/254JVM. Prior037/035/036 no longer admit this changed source.

Review preparation now persists exact verification/tested-commit/tree/fingerprint and supplied-file bindings through the agent manifest to acceptance/admission. Release helper checks typed complete Checks/legacy-status responses and keeps head-bound no-CI acknowledgement ignored. Both-runtime helper shape fixtures pass13malformed/pending rejections and2valid empty responses; binding-tamper checks require the fresh full verification. Two patch applications failed atomically on mismatched context before successful edit, retained as caller authoring friction. Original039 remains rejected, not retroactively approved.

043BB/044JVM controlled owner-exit proofs and045full pass on actualc4d989f. Full838tests14368assertionsBB and838/14370JVM, both examples, completed cleanup/untruncated EOF, runtime/command identities and unchanged187 protected paths verified. Supplemental actual binding/CI-response fixtures pass in both runtimes (6tamper/13shape rejections). A passive summary draft had an extra delimiter and failed before invocation; original retained locally, corrected summary ran once. Review bundle selects a bounded exact latest WORK-LOG excerpt rather than its368k-character historical body; full current-file hash remains pinned. Source047 and evidence048 are planned, not launched at this checkpoint.

047 source review failed before inference because the caller launched Claude inside the sandbox (native keychain unavailable). Read-only auth status confirms loggedIn=false there and true with existing claude.ai host login. No settings/credentials changed; zero tokens/reportedcost0, no verdict.046 native controllerPID35592/start23:22:24.681Z/exit1 is reconciled to child failure,048 never launched. Fresh049 parent with050source/051evidence will use normal host execution permissions. Protected source/045/043/044 still match exactly. This is an actual caller intervention and continuation cost; no source approval claimed.

## October 26 round 1 integrated: PR22 / issue9

PR22 merged as b60c04985681f1a8e95f4f5b133dff5bf1169167, parent main 15881a9 and admitted head a8c688a. Issue #9 is closed. The merge tree matches admitted head a8c688a. The 187 protected paths match actual tested commit c4d989f; 045 passes 838 tests and 14, 368 assertions on BB, and 838 tests and 14, 370 assertions on JVM plus both examples. 043/044 owner-exit proofs and 054 exact-helper/guard witnesses pass. Independent source 050 and evidence 051 approve with five lows each, caller dispositions retained. Source 050 reviewed CI helpers; 051 did not, and 054 binds the exercised bytes to 050. No remote CI is configured; acknowledged absence is separate from green. Parked refs and original app/runtime preserved.

049 script-chain source/evidence phases use distinct exited native controllers with caller judgment between them. Original 023/027 procedure programs remain failed, 029/039 remain changes-requested, 047 retains its sandbox-auth failure, 030/040/048 never launched. 052 witness shadows binding; 053 passes BB but mishandles JVM's wrapped expected exception; both remain failed. 054 fixes the fixture without source changes. Exact reviewed ledger bytes are archived; retrospective timestamps and advancing manifests are distinguished from immutable inputs. Seven unique Claude calls report about $4.52 and 1, 383, 254 ms; caller time/model cost are not captured. The $4.52 covers those seven round calls and excludes separate checkpoint-publication reviews 055 and 056; their accounting is retained in those attempts.

Actual final delivery also had friction: invalid relative cwd prevented no-CI acknowledgement, and pre-ready rejected its absence. GitHub mark-ready returned a server error. Caller prematurely invoked the final read-only gate; it rejected draft, so this is an ordering lapse despite safe rejection. Fresh read confirmed no mutation, then new mark-ready/final gate/merge passed. A postmerge summary draft failed passive analysis before invocation; retained. These are adverse evidence, not erased by integration. No matched baseline, cheaper implementation-worker parity or causal superiority is established.

Round 1 is complete as caller-steered delivery; the prototype success claim is not revived. Queue now contains finite experiment rounds 2/3, automation stays active. Next reproduce the namespace-skills CR boundary with a smaller predeclared multi-role procedure; publish new versioned schedule guidance from actual evidence, preserving selected v3. Do not invent services/frontends/frameworks. Pause only after all three rounds. Integration, accounting, actual ledger and lessons live under 049; raw failures/commands stay ignored locally.

## Round 2: pinned reader baseline before implementation

Main019de8d reconciled clean; no owned workers running and no open PRs. Owned branch skills-reader-boundary starts the bounded procedure in dogfood/plans/reader-boundary.edn. Initial001 and fresh pinned003 reproduce CR-hidden depth/metadata and recursive namespace-prefix admission before EDN parsing on BB/JVM. Sentinels count admissions without inducing overflow. LF/CRLF depth rejects, valid comment forms retain meaning. Both baselines remain red.001 fixture pin timing was after execution and is labeled;003 asserts exact committed fixture hash before load.

002 independently verifies policy/unknown acknowledgement persists through pause/re-resume before launch, with zero guarded starts; one owned pure launch supersedes flags. Archive exact v3 and publish schedule v4 from actual043/044/045/054 and002 evidence; no past selected bytes changed.003's extra v4 read/select/render checks pass on both runtimes with identical7176-character/hash context. This is external validation, not a rewrite of v4 or evidence that earlier attempts selected it.

Saved ordinary phases will run sequential requirements004, proposal005 and final reviewer009 through public Clajent. Proposal is tools-disabled data; caller applies tests/source and owns acceptance. Full source/tests/docs, procedure and explicit prior lessons are bounded/pinned; native host permissions, absolute cwd, assertions and controller receipts are explicit. Nothing is implemented yet. Root caught and renamed a local name binding before launch; no worker was invoked for that authoring correction.

Round2 requirements004 approves bounded criteria; explicit catalog010 records31files (28accepted/3pre-existing invalid) with matching BB/JVM outcomes. Auditor adds compatibility and test-safety obligations and catches lesson/doc-slice mismatches; corrected before proposal005.005 returns exact edits as data, no effects. Caller confirms six whitespace forms already work in both runtimes and preserves them rather than narrowing syntax.

006 red run is partial:16tests195assertions20failures each, but new tests inherited a pre-existing nested-deftest placement. Caller moves only new helper/tests top-level and adds registration assertions. Fresh011 is valid registered red proof:17tests277assertions27failures0errors both runtimes. Applying source/docs then gives007 green17/277 both, plus reader/guidance probes and exact31-file compatibility; all8commands have complete cleanup/EOF. Source changes stay private preflight/helper, existing limits/schema/public APIs/canonical hashing untouched. Original worker edits and caller-applied patch are separate. A passive check-preparer draft missed a closing parenthesis, caught/repaired before use and retained.

PR24 remains draft before actual full008 and final009. Current plan points round3 at the real old nested-test registration gap; it is not repaired silently in round2. No implementation-worker parity or causal advantage claimed: caller made compatibility and test-placement corrections.

Round2 is reviewed-ready for PR24, not yet integrated at this checkpoint. Actual008 on117b9d4 passes841tests/14555assertionsBB and841/14557JVM, seeds/examples and complete EOF/cleanup/history. Independent009 approves with6lows;013 binds exact product blobs/scope, direct3new tests187assertions and7extra sentinel probes. The inherited2assertion JVM difference is synthetic stack-error injection, and base045 protected tree equals main019de8d. No changed source reuses old green tests. Source-only changes remain private preflight/helper. Nonblocking blank EOF line is retained, not a claimed clean diff-check.

Three actual sequential Claude roles and their costs are in round2 accounting.edn; caller cost and a matched baseline are absent. Plans/gates helped, but caller corrections preserved prior whitespace compatibility and exposed a partial red run/new-test registration problem. Existing old nested-deftest declarations are a real bounded round3 assignment. This is not autonomous implementation-worker parity or causal superiority.

Next verify live PR24 head/base/CI/threads, mark ready after pre-ready gate, then final gate/merge/postmerge. Keep this premerge checkpoint honest. Publish actual merge receipt in PR24 comments and raw local evidence; advance durable round3 state in its next reviewed PR, avoiding a self-referential checkpoint PR chain. Automation stays active.


## Round 3 reviewed-ready: registration and targeted selection

Round2 PR24 merge5219264 and its publication receipt reconciled the committed
premerge counters before new work. Branch skills-test-registration/draftPR26
addresses real issue25. Fresh001 finds17 source tests but12 load-time registered
on BB/JVM; default namespace runs still execute17/277. Fresh007 independently
shows the missing five targeted vars execute0, and registry snapshot12/227. Do not
claim earlier default suites skipped those assertions. Both negative roots remain
failed as expected; raw facts/fixtures and selected prior lessons are retained.

Local bundle preparations008/009 rejected the60000char cap before any provider.
Requirements002 requests changes;9 findings are explicitly dispositioned with
normal classpath structural guard, precise counts, commit/base identity gates and
honest same-process repeatability. Reviewer draft-first wording was advice, not a
verified standing instruction. Proposal003 returns3 exact edits and caller applies
unchanged: relocate one closer, add guard.004 passes8 native checks:18 registered,
namespace18/280, targeted5/50, guard mutation rejections and immutable scope proof.
Candidate58f48dc is committed before full005.

Actual005 passes842tests14558assertionsBB and842/14560JVM plus seeds/examples,
registration and scope checks:10 commands, complete EOF/cleanup/history. Only target
test differs among187 protected paths; library/examples/deps/skills unchanged.
Prior117b9d4 tree equals base5219264 for count comparison, while changed candidate
has fresh full verification. Delta+1test/+3assertions is exactly guard.006 approves
with1medium/5low evidence/limit findings;010 binds exact tested/reviewed/working
bytes, actual name sets/hashes and observed fresh cwd/assertions. Historical native
assertion-flag observation gap and local guard syntax limits remain explicit.
A caller measurement draft failed parsing before writing;011 retains it, corrected
aggregation reused24 existing command receipts without rerunning checks.

Three sequential native Claude roles report about$0.733 and341184ms; caller time
and cost absent. There is no matched baseline, causal superiority or worker-parity
claim. Code gates aid explicit ordering and reuse, but planning/evidence still need
review and caller judgment. Source review accepted all187 paths. Live PR26 gates,
merge and postmerge verification remain pending at this checkpoint; then close25
and pause THIS finite heartbeat. Final publication receipt goes in PR26 comments
and ignored raw; no recursive checkpoint PR. No additional work queue is created.
