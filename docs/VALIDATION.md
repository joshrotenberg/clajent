# Validation record

Initial JVM version validated locally on October 11, 2026 (America/Los_Angeles), with JDK 21,
Clojure 1.12.5, data.json 2.5.1, Claude Code 2.1.296, and Codex 0.162.0.
No repository/package was published. No login, user configuration, or MCP
configuration was changed. Work remained in this workspace and disposable
fixture directories; native CLIs used their usual session state.

## Automated behavior tests

```sh
clojure -Srepro -M:test
```

Initial result: **52 tests, 626 assertions, zero failures, zero errors**.

The suite uses invented JSON events and an explicitly labeled Python CLI
double. It tests actual process spawning, cwd/stdin/argv, four provider/resume
cases, session and output isolation, terminal answer versus narration, failures,
unknown events, accounting, exact JSON decoding, null/absence, wait-only timed
deref, cancellation, timeout, callback failures, stream draining, native facade
evidence, cleanup, EDN round trips, and local work checks.

Independent review prompted additional regressions for deadlines during stream
draining, caller values that equal artifact placeholders, symlink-safe cleanup,
standalone native error payloads, early Claude session IDs, assertion-based
checkers, raw JSON control characters, and large/precise JSON numbers.

## Installed CLI mapping evidence

Installed help was inspected before implementing mappings. The evidence remains
locally in `work/cli-help-*.txt` and `work/cli-help-observations.edn`; these scratch
captures are not included in the source bundle. Current help confirms Codex
resume supports model, schema, output-last-message, config arguments and stdin.
Resume lacks a sandbox flag, so both modes pass sandbox/approval as native config.
Claude's hidden max-turns flag was additionally found in the installed binary.
No unrecognized options are silently dropped.

The [official noninteractive Codex documentation](https://learn.chatgpt.com/docs/non-interactive-mode)
was checked as supporting material. Installed CLI evidence governs the exact POC
allowlist. A plan is not a capability/authentication probe.

## Bounded live calls

After explicit user approval, exactly three real calls ran in
`work/live-fixture`, a newly initialized disposable Git directory:

| Call | Duration | Exit | Execution | Local contract |
| --- | ---: | ---: | --- | --- |
| Claude fresh structured review | 5,951 ms | 0 | completed | accepted |
| Codex fresh structured review | 10,576 ms | 0 | completed | accepted |
| Codex explicit continuation | 5,281 ms | 0 | completed | not applied; new text task |

Both fresh calls assessed `fixture-001`, the fixed percentage-arithmetic diff in
the REPL example. Both returned the requested revision and a findings array
identifying the removed division by 100. The output checker verified exact object
shape; acceptance verified revision correspondence. These checks do not measure
review quality or establish general correctness.

Claude session: `71e76676-d717-428f-8dea-361223fbad7e`.
Codex session, identical on fresh and continuation:
`01a12e2c-e4e5-7a03-bca8-0aaa301662c1`.

The literal continuation returned:

> The diff subtracts the raw percentage instead of dividing it by 100 first, so a price of 100 with a 20% discount becomes -1900 instead of 80.

Claude ran with `:tools []`, `dontAsk`, and max-turns 3; Codex ran with read-only
sandbox and never approval. All calls had 120-second invocation deadlines. The
observed Claude tool activity was its `StructuredOutput` formatting tool; Codex
emitted no tool activity. The disposable repository remained clean. No calls were
retried and no extra live turns were used after these three.

The normalized event/native evidence captures, plans, results and separate reports
remain under `work/live-evidence/`. A curated machine-readable record is included
as `docs/LIVE-EVIDENCE.edn`; full startup events and stderr are not bundled. Final
parser changes were verified by replaying the recorded native payloads through
the final parser (7 Claude events, 5 Codex fresh events, 5 continuation events),
with unchanged successful output/session and passing fresh contracts. These are
replays of recorded decoded payloads, not claims of additional live runs or exact
raw-byte captures.

Claude reported approximately USD 0.64284 in its terminal cost field. Codex
reported no cost, retained as nil. These are provider reports, not a bill or
Clajent price estimate. Native startup context can be substantial even for tiny
prompts, since the CLIs still use their existing configuration.

## Practical limits and next experiment

This demonstrates local CLI execution and explicit Codex continuation, not a
live Claude continuation (which is covered only by fixtures). It does not
validate every model/schema, every provider permission policy, Windows,
durable recovery or process-group containment. Callbacks must return promptly;
an indefinitely blocked callback may leave a daemon thread alive after a terminal
handle result. Cancellation and deadlines have documented best-effort cleanup.

No independent general JSON Schema validation is performed. The next bounded
experiment is to use the same REPL composition on a second fixed diff and add a
caller-owned acceptance function checking an independently observed fact. Keep
the experiment small before adding lifecycle or orchestration machinery.

## Portability and workbench update

The same implementation now runs under JVM Clojure and Babashka. Final commands:

```sh
clojure -Srepro -M:test
bb test
```

Each passed **62 tests, 697 assertions, zero failures/errors**. Tested with JVM
Clojure 1.12.5/JDK 21 and Babashka 1.13.225; data.json is now 2.5.2 in both.
Tests cover actual fixture processes and async lifecycle behavior in addition
to pure parsing/planning/contracts. See PORTABILITY.md for the custom-handle
constraint and shared promise solution.

`bb review:context` and `bb review:plans` were executed against a disposable
two-commit Git repository. The output pinned revision
`1624a026221dda5343c86cb72635b0804e67f14e`. Tests also changed HEAD and working
files after saving context and verified unchanged reused requests/plans.

A separate worker used `bb tasks` to discover `review:fixture`, then invoked
`review:collect` in another process. Both synthetic executions completed and
both local reports accepted; recollected findings were byte-identical. This
found and fixed a real Babashka task alias-resolution issue before delivery.
Artifacts are explicitly labeled synthetic, and review quality is not verified.

Direct-child cancellation passed. A descendant-enumeration probe was denied by
the local execution sandbox (`Operation not permitted (sysctl failed)`), so
broader process-tree cleanup remains best effort and unverified. No new live
provider calls or nREPL/MCP server configuration were performed.


## Expanded Claude runner

Claude print-mode options were expanded using Rust `claude-wrapper`
`c65e12ac14df95a0aa1b381ab8b19ecb9ef541b8`, Elixir `claude_wrapper_ex`
`150c1502d7533b9f314968f7d71ab22199d7a363`, and the installed Claude 2.1.296
help and executable option declarations. See [CLAUDE-OPTIONS.md](CLAUDE-OPTIONS.md)
for the complete parameter reference and explicit transport boundaries.

The added tests cover argument preservation and JSON encoding, strict types and
conflicts, native/common parity, explicit session forks, presets, boolean false
forms, and rejection before spawning. CLI integer counters cannot exceed the
JavaScript safe-integer range. Repeated variadic flags and attached values
(`--flag=-value`) were checked against the installed argument parser's code.
PR-linked `:from-pr` selection is rejected: the current native print path skips
that interactive lookup, so forwarding the flag could silently start a fresh turn.
IDE auto-connect also only reaches the interactive path, so `:ide true` is rejected.
Explicit Chrome integration does reach shared startup before the print path; its
flag remains supported, without a live integration claim.

Synthetic stream tests verify that child-agent events cannot replace root session,
progress, or completion evidence, and that each new root partial message resets
its text buffer. Current help promises forwarded assistant/user records; defensive
child init/result/failure fixtures are invented cases, not claimed CLI captures.

New options have no additional live provider evidence. Tests launch the same
Python CLI double, and no authentication, user settings, or real projects were
changed. The earlier three approved provider calls remain the only live calls.

Final expansion verification: `clojure -Srepro -M:test` and `bb test` each passed
**82 tests / 1,101 assertions**, with zero failures and zero errors.


## Codex parameter checkpoint — October 12, 2026

Added 15 options alongside the existing sandbox/approval controls, using both
wrapper inventories, Codex 0.162.0 help, and matching upstream source. Native
worktree/source restrictions are explicit validation errors. Image paths reject
commas and use an end-of-options separator before session/stdin arguments.
Native/common fresh/resume process fixtures confirm preserved argv and observed
results; no new live calls or native integration invocations were made.

`clojure -Srepro -M:test` and `bb test` each passed **94 tests / 1,396 assertions**,
zero failures and zero errors. See CODEX-OPTIONS.md for the bounded supported
set and WORK-LOG.md for the continuation-identity checkpoint and lifecycle backlog.

## Codex exact continuation checkpoint — October 12, 2026

Native `:resume` and common `:session :id` now require a hyphenated UUID string.
This excludes native name lookup, which can silently start a new thread when no
matching name exists in Codex 0.162.0. The version-matched upstream source is
linked in CODEX-OPTIONS.md. UUID comparison ignores case without changing either
the request argv or observed ID.

An otherwise successful resumed invocation fails with a protocol error if its
reported identity is absent or differs from the request. Final text and native
terminal evidence survive; existing provider, protocol, transport and decoding
failures retain precedence with identity diagnostics alongside them. This
verifies terminal evidence, not cancellation before native effects or successful
lookup of a real saved session.

Pure tests exercise strict selector boundaries, matching and missing identities,
and failure precedence. Synthetic subprocess fixtures exercise native, common
synchronous and common asynchronous execution, including rejected names before
spawn, fresh-to-resume ID reuse, case preservation and final snapshots. The
toolbox's synthetic Codex session also uses a UUID. No new provider calls were
made and no native saved sessions were created or modified.

`clojure -Srepro -M:test` and `bb test` each passed **105 tests / 1,724 assertions**,
zero failures and zero errors. Independent code review found no actionable
defects in the strict request boundary or completion projection. See WORK-LOG.md
for the next bounded parameter chunk and outstanding lifecycle work.

## Codex reasoning/search checkpoint — October 12, 2026

Added `:reasoning-effort`, `:reasoning-summary`, `:verbosity` and `:web-search`
through verified string-valued native config keys on fresh and resumed turns.
The Rust/Elixir wrappers guide search/config mappings; the version-matched
Codex 0.162.0 protocol, config and session source establishes custom effort,
the closed enums, and resumed-turn propagation. Source links and native
capability/resolution limits are recorded in CODEX-OPTIONS.md.

Pure tests cover ordering, omission, native/common parity, every closed enum,
custom effort strings, invalid types, unsupported aliases, TOML escapes and
isolated UTF-16 surrogates. Actual synthetic processes exercise all four options
through native, common synchronous and common asynchronous paths on fresh and
resumed turns, with invalid settings rejected before spawning. A separate Python
3.13 `tomllib` check decoded 37 generated arguments back to exactly the original
strings, including accepted ASCII controls, DEL, quotes, slashes and Unicode.

`clojure -Srepro -M:test` and `bb test` each passed **113 tests / 1,966 assertions**,
zero failures and zero errors. The focused options namespace passed **17 tests /
432 assertions** on both runtimes. Independent review found no actionable
defects in config encoding or native/common process parity.

These checks verify construction and fixture transport, not model support or
effective live behavior. Native resolution can normalize effort, suppress
unsupported summary/verbosity fields, and promote cached search to live under
full-access permissions. No new provider calls were made; the original three
approved live calls remain the only live validation.

## Codex parent exec controls checkpoint — October 12, 2026

Added profile, OSS/local-provider selection, extra directories and color on both
fresh and resumed turns. Their flags belong to the exec parent, so the planner
places them before `resume`. The installed CLI accepted a combined help-only
probe with exit zero; this tested parsing without runtime provider/config setup.
Version-matched source separately traces profile loader overrides, model/provider
selection and workspace roots through resumed configuration. Source references
and differences from the Rust/Elixir resume builders are in CODEX-OPTIONS.md.

Pure tests exercise native profile grammar, custom provider IDs, omission/false
defaults, every color value, repeated paths with commas, leading dashes and
Unicode, data-only validation, exact parent ordering and both ignored-setting
conflicts. Synthetic subprocess tests exercise native, common synchronous and
common asynchronous calls on fresh/resumed turns, preserving cwd, stdin and
observed identity. Invalid combinations are rejected before spawning. The
documentation's plan-only example also passed without launching a provider.

`clojure -Srepro -M:test` and `bb test` each passed **122 tests / 2,173 assertions**,
zero failures and zero errors. Focused Codex options tests passed **24 tests /
564 assertions** on each runtime. Existing plans without the new options retain
their prior argument order.

No profile file, model service or extra directory was accessed by the fixtures.
No live turn, OSS readiness check, provider startup, model download or user
configuration mutation was performed. Tests establish argument construction and
fixture transport, not effective native model availability or permission grants.

## Codex approval controls checkpoint — October 12, 2026

Added automatic approval review and sandbox-only full-auto compatibility on fresh
and resumed turns. Version-matched native source confirms parent flag expansion
and explicit reviewer propagation on resume; Rust and Elixir provide the full-auto
compatibility mapping. The installed parser accepted a matching parent/config
resume help probe with exit zero. This is parsing evidence, not an executed review.

Pure tests cover booleans, no-op false, sandbox-only mapping, one emitted config
value, native/common translation and explicit conflicts. Synthetic subprocesses
cover the separate options and compatible combination through native/common sync/
common async fresh/resume paths, with contradictions rejected before spawning.

`clojure -Srepro -M:test` and `bb test` each passed **127 tests / 2,407 assertions**,
zero failures and zero errors. No live provider call, approval decision or native
reviewer behavior was exercised. The original three-call authorization remains
exhausted; these changes establish fixture transport and construction behavior.

## Codex rollout-budget checkpoint — October 12, 2026

Added a typed rollout-budget map using the Rust builder and version-matched native
feature/config/accounting source. Fresh and resumed native/common calls emit the
same single inline TOML table. Validation rejects malformed nested values and
rollout-budget feature toggles that could replace the table. Caller threshold
order and duplicates survive; weights convert to finite native 64-bit floats.

Pure tests cover map shape, defaults, signed-64-bit limits, reminder constraints,
nonfinite/negative weights, native/common parity and conflicts. Synthetic processes
cover defaults and explicit values through all three facades on fresh/resume,
plus rejection before launch. Independent Python 3.13 tomllib decoded four tables
with integer/float boundary values back to the expected values.

`clojure -Srepro -M:test` and `bb test` each passed **134 tests / 2,626 assertions**,
zero failures and zero errors. No live provider budget or enforcement was tested.
The documented accounting units and response-boundary overshoot are source
findings; they do not establish a hard token or cost ceiling in this environment.

## Codex ordered config checkpoint — October 12, 2026

Added ordered raw config entries with bare dotted keys. Native source establishes
first-equals splitting, trimming, TOML value parsing, literal fallback and the
legacy landlock alias. Both wrappers retain raw entry vectors but use different
precedence, so Clajent rejects overlaps rather than silently selecting a winner.

Pure tests cover literal order/data preservation, key/vector/Unicode errors,
duplicate/ancestor/alias conflicts and typed/common/preset/feature ownership.
Synthetic processes preserve all entries through native/common sync/common async
fresh/resume calls, including equals, multiline text, Unicode and placeholders.
Ownership conflicts fail before spawn. Diagnostics include indexed paths, keys
and concrete owner paths where applicable.

`clojure -Srepro -M:test` and `bb test` each passed **140 tests / 2,823 assertions**,
zero failures and zero errors. No live provider or native config schema validation
was performed. This verifies construction, lexical conflicts and fixture transport;
native remains responsible for interpreting values and resolving effective config.

## Codex explicit fork checkpoint — October 12, 2026

Added exact UUID fork selection as provider-specific `:fork-from`, preserving
common session continuation semantics. Version-matched native code uses exec fork
and reports the child thread ID in JSONL; ancestry fields are absent. The installed
help parser accepted parent/fork/schema/image placement with exit zero. This is
parser/source evidence, not a live fork or history-copy observation.

Pure tests exercise UUID types/spellings, selector conflicts, parent/shared/schema/
image planning, child identity checks and error precedence. Synthetic processes
exercise all three facades from fork to observed child to exact resume, including
structured null. Missing/invalid child identity or reuse of source fails without
replacing observed evidence; invalid selectors fail before process launch.

`clojure -Srepro -M:test` and `bb test` each passed **147 tests / 3,073 assertions**,
zero failures and zero errors. No paid calls or real saved sessions were created,
forked or resumed. Child UUID validation establishes identity shape/distinction,
not ancestry, copied history, durable persistence or cancellation before effects.

## Fatal stream failure supervision — October 12, 2026

Failure reporting now wakes the supervisor through an atomic first-error/stop
claim. Parsing and evidence commits stop at that failure gate, and the supervisor
force-stops/waits for its owned direct child. The original cause survives later
pipe/drain failures under native process-error; earlier stop requests keep precedence.

For both providers, actual Python fixtures emit valid session/progress followed
by malformed JSON plus buffered late frames and then wait forever. Without an
invocation timeout, handles fail within the test's bounded wait, retain accepted
evidence, exclude later output and report a dead direct child by ProcessHandle.
Separate fixtures close stdin while waiting, producing real broken-pipe failures.
Injected reader-construction IOExceptions cover stdout/stderr notification while
gated children are alive. Final snapshots/results remain stable in these cases.

`clojure -Srepro -M:test` and `bb test` each passed **150 tests / 3,141 assertions**,
zero failures and zero errors. This verifies direct-child reaping and tested
failure paths, not arbitrary callback termination, all possible I/O faults,
graceful native interruption or complete process-tree cleanup. No live calls.

## Host termination and process visibility — October 12, 2026

The shared supervisor now requests normal host termination with Process.destroy,
allows 500 ms for the direct child to exit, then requests forced termination and
waits at most a further 1,000 ms. Fixed host policy is distinct from provider
SIGINT/protocol interruption; the Due reference uses SIGINT and a different grace.

Both provider fixtures install SIGTERM handlers before becoming ready. Handled
termination records the signal, waits on a cleanup gate, records cleanup complete
and exits zero. Tests observe stopping/PID/elapsed/stop reason while the handler
waits, then verify normal-exit-after-terminate, dead direct child and frozen final
facts. Separate fixtures ignore SIGTERM and require escalation: cancellation and
deadline each retain their primary status, report forced outcome and nonzero exit,
and leave no live direct child. Natural completion has no termination marker;
failed launch exposes no invented PID. Existing malformed/IO failure checks pass
with the new stop policy; callback projection comparisons exclude per-run PID.

`clojure -Srepro -M:test` and `bb test` each passed **153 tests / 3,301 assertions**,
zero failures and zero errors, approximately 09:38 PDT. No live provider calls.
The fixture observes SIGTERM on this macOS environment, not all platforms. The
still-alive cleanup-failure branch is reported honestly but not induced here.
Descendant enumeration remains best effort and locally restricted; counts are
observations rather than containment proof. Host termination may close streams
before cleanup output drains, so file side effects and exit code establish fixture
cleanup. Arbitrary blocked callbacks remain separate work.

## Bounded callback observation — October 12, 2026

Callbacks now run independently from authoritative stdout parsing through a fixed
64-entry FIFO queue. Incoming overflow and closure discards are explicit observer
facts. Execution/stream draining closes evidence before optional observer grace;
backlog alone cannot convert completed execution into a deadline failure. The
closure lock prevents later admission or publication of callback results/errors.
Only observer wait time is excluded from deadline accounting; a controlled delayed
result projection still triggers a deadline after evidence closure.
Already-admitted callback code can enter or finish later and remains irrevocable.

For each provider, the first callback waits on a test promise while a gated Python
fixture floods 500 events and completes. All 504 native events and terminal answer
are collected with a dead direct child. The closed observer retains one admitted,
unresolved callback, 64 discarded entries and explicit overflow; counters account
for every fixture event. Releasing that callback and throwing after closure changes
neither final snapshot nor result and starts no queued callback. Separate gated
fixtures verify cancellation while observation is blocked. Quick callbacks deliver
four events FIFO, preserving an early thrown callback as a diagnostic without
changing completion. The old synchronous slow-callback test now expects successful
execution with unresolved observation, rather than a callback-induced timeout.

`clojure -Srepro -M:test` and `bb test` each passed **157 tests / 3,395 assertions**,
zero failures and zero errors, approximately 09:56 PDT. No paid provider calls.
Queue capacity bounds event count, not payload bytes; frame/artifact limits remain
pending. One blocked observer thread may outlive its handle. Counter state is frozen
at closure and does not claim later callback liveness or success. The Due caller
policy was read; budget constraints defer cross-provider review and A/B comparison,
so neither is claimed as passed. No Due execution findings were gathered this batch.

## Bounded stdout framing — October 12, 2026

A shared raw-byte reader replaces unbounded line-seq/BufferedReader framing for
stdout. It rejects the first payload byte beyond 1 MiB before parsing, including
when the child supplies no delimiter and waits forever. Errors retain limit/
first-excess counts, stdout identity and output-limit/frame-too-large classification,
not the oversized payload. Session/progress evidence and first-cause precedence
remain under the same supervisor gate.

Pure framing checks cover empty frames, EOF, CR/LF/CRLF, repeated delimiters,
UTF-8 byte counts and multibyte/CRLF boundaries across the fixed 8 KiB buffer.
Real fixtures cover both providers with oversized complete and unterminated
frames, no request timeout, retained initial session/narration, no terminal,
bounded error data, dead direct child and stable final snapshots. Boundary fixtures
emit valid Unicode-containing JSON frames one byte below and exactly at 1 MiB,
then complete successfully. Injected stdout setup I/O failure coverage now hooks
the byte input reader; stderr remains on its character reader.

`clojure -Srepro -M:test` and `bb test` each passed **162 tests / 3,516 assertions**,
zero failures and zero errors, approximately 10:08 PDT. No paid calls. This bounds
raw frame accumulation, not total decoded/parser memory, aggregate output volume
or Codex final-message artifact size. UTF-8 replacement behavior is unchanged;
no stricter encoding claim was added. Due policy was reread; independent review
and A/B remain deferred under the exhausted paid-call authorization. No Due
execution findings were gathered or published.

## Bounded Codex final-message reads — October 12, 2026

A shared artifact reader replaces unbounded final-message slurp with a fixed
1 MiB raw-byte cap enforced during reading. Files exactly at the cap are accepted;
the first excess byte raises output-limit/artifact-too-large with artifact identity
and counts, without assigning a truncated answer or decoding oversized structured
output. File I/O failures carry artifact identity. Regular-file inspection and
NOFOLLOW_LINKS opening refuse symlink traversal; owned-path cleanup remains intact.

Pure/file checks cover Unicode raw-byte boundaries, newline preservation, a file
grown after opening, missing/directory/link refusal and outside target preservation.
Process fixtures cover native, common synchronous and asynchronous Codex calls:
plain and JSON-string answers at/just below the cap complete, over-limit files fail
with retained turn.completed/thread identity/partial narration and zero exit code.
Oversized bytes appear in neither last-message nor structured data. Output file
and owned temporary directory are gone afterward. An answer-file link to an outside
regular file is not read and cleanup leaves the outside content unchanged.

`clojure -Srepro -M:test` and `bb test` each passed **168 tests / 3,758 assertions**,
zero failures and zero errors, approximately 10:23 PDT. No paid calls. This is a
streaming read cap, not an atomic file snapshot, comprehensive filesystem-race
exclusion, parser heap ceiling or aggregate output budget. UTF-8 and schema/decode
semantics remain unchanged. Due caller policy was reread; independent review and
A/B remain pending under the exhausted authorization. No Due execution findings
were gathered or published.

## Codex app-server envelope and router foundation — October 12, 2026

Read the installed 0.162.0 generated RequestId/JSONRPC envelope/error schemas and
Rust wrapper app_server route/closure code. Codex omits a required jsonrpc field;
IDs are strings or signed i64 and RPC error codes are i64. The router deliberately
rejects malformed/ambiguous fields instead of copying the reference's error-field
defaults or silent malformed-ID drops. Shared strict JSON decoding was extracted
without changing existing CLI/schema parsing semantics.

In-memory synthetic JSONL frames exercise out-of-order replies, absent/null fields,
unknown notifications/metadata, numeric and string server-request IDs, same-number
inbound/outbound request namespaces, string/numeric mismatch and raw RPC errors.
Invalid JSON/envelopes close all pending waiters with a retained first cause.
Abandoned, duplicate and late responses cannot rebind later numeric IDs; a full
64-entry pending table rejects another registration without changing state. Explicit
EOF-cause closure resolves every promise. Concurrent registration produces unique
IDs, and repeated close-versus-response races preserve one stable waiter result.

`clojure -Srepro -M:test` and `bb test` each passed **175 tests / 4,044 assertions**,
zero failures and zero errors, approximately 10:40 PDT. Existing real synthetic
CLI process tests pass with the shared decoder. No actual app-server process,
initialization, EOF detection, writer failure, thread/turn, steer, queue or paid
provider call was exercised. This is internal foundation evidence, not native
service behavior or complete generic JSON-RPC compliance. Due policy was reread;
review/A/B remain pending under exhausted authorization. No Due findings published.

## Owned Codex stdio connection — October 12, 2026

Added internal codex_connection with explicit binary/argv/cwd, bounded framing and
64-entry write/message queues, router correlation and independent stream/supervisor
threads. Shared CLI process host-stop/daemon helpers are reused. Local writes and
RPC replies have separate promises; closure retains its first cause and resolves
queued/attempted writes and pending replies, with direct-child cleanup via done.
Incoming overflow is explicit connection failure. Server requests are exposed,
not auto-approved. Initialize reply is checked before initialized flush/ready phase.

Actual Python fixture peers verify initialize/initialized order and client params,
16 concurrent complete JSON-line echo requests (Unicode/newline/literal shell text),
interleaved notifications and string-ID approval requests without an automatic
reply. EOF/malformed streams close pending waiters, retain causes/stderr as relevant,
reject later writes and leave dead direct children. Broken stdin creates an actual
pipe failure with attempted-write and closed-reply evidence. Notification flood
fills exactly 64 retained messages then closes explicitly. Hanging initialization
is timed out once, with no initialized/retry; invalid local inputs send nothing,
and native-shaped RPC errors retain their code and explicit null data. Local close
resolves pending requests and freezes terminal state/compact snapshots.

`clojure -Srepro -M:test` and `bb test` each passed **181 tests / 4,147 assertions**,
zero failures and zero errors, approximately 10:57 PDT. No native app-server,
thread/turn, tool, steer, queue or paid provider call ran. Ready describes local
flush after a valid initialize reply, not server notification acknowledgment.
Host shutdown is normal/forced termination, not verified stdin-EOF native cleanup.
Snapshot queue counts remain caller-consumption facts. Outbound saturation and
close/write races need additional tests before turn support. Due policy reread;
review/A/B pending under exhausted authorization, no Due findings published.

## Outbound connection lifecycle gates — October 12, 2026

Request encoding previously held the connection admission/close lock. It now runs
outside that lock after registration, with a fresh closure check at queue admission.
Unsupported serialization returns structured invalid-input/serialization; oversized
encoded frames report a bounded limit/observed count. Rejected requests retire their
waiter without sending or reusing its consumed ID. Snapshot adds queue capacities
and pending/attempted write counts (64 queued plus one writer task can total 65).

Actual Python fixture peers pause stdin consumption after an acknowledged command.
A one-million-character legal request blocks the writer; 64 following notifications
fill its queue. Notification and RPC queue overflow reject without closing or
leaking another RPC waiter. Local close remains responsive, resolves the admitted
write as attempted/unknown and all queued writes as unattempted, clears pending
state and reaps the child. The peer records no queued commands in this fixture;
that is not a general claim of zero bytes/effects for attempted writes.

A delayed peer reply survives two expired timed derefs and later resolves the same
promise with exactly one peer-observed request. Exact 1 MiB encoded JSON reaches the
peer intact; oversized and unserializable values send nothing and leave the ready
connection usable. A controlled encoder gate verifies snapshot/close responsiveness
while encoding is blocked, no post-close queue admission, empty pending state,
dead child and stable terminal snapshots after releasing the late encoder.

`clojure -Srepro -M:test` and `bb test` each passed **185 tests / 4,200 assertions**,
zero failures and zero errors, approximately 11:10 PDT. No paid/native provider call,
thread/turn, steer or native queue operation. Attempted denotes I/O admission, not
proven receipt; total encoding/parser heap is not capped by wire-frame bounds.
Fixture gates do not prove all OS scheduling/interleaving cases or native shutdown
behavior. Due policy read; review/A/B pending under exhausted authorization, no Due
execution findings published.

## Owned app-server thread creation — October 12, 2026

Read installed stable ThreadStartParams/Response/ThreadStartedNotification schemas
and Rust thread_start mapping. Added pure mapping for all 15 stable request fields,
including boolean omission/false, granular approvals and string-keyed JSON config.
Require an initialized ready connection and project the matching RPC reply through
one result promise. A valid observed UUID creates a reference tagged with a fresh
local connection UUID; no native notification supplies fallback identity.

Pure checks cover field mapping, invalid/unknown/nil inputs, granular shape and
rejection before RPC admission. Real fixture peers interleave unrelated and own
thread/started notifications before replies. Two creations on one connection keep
separate observed IDs (including uppercase spelling), requested params and full
native reported settings/metadata. Missing/non-UUID/null/numeric identities and
RPC errors produce failed results without a thread ref, while echo proves the
connection remains usable; null RPC error data stays present. EOF before the reply
resolves the creation operation closed without borrowing a notification's ID.

`clojure -Srepro -M:test` and `bb test` each passed **190 tests / 4,296 assertions**,
zero failures and zero errors, approximately 11:25 PDT. No native app-server thread,
model turn or paid call was performed. Created acknowledges identity in an RPC
reply, not persistence, applied policy, model execution, exclusive native ownership
or full ThreadStartResponse schema validation. Config precedence/custom-string
support remains native-owned. Due policy reread; review/A/B pending under exhausted
authorization, no Due execution findings published.


## Managed app-server text turn — October 12, 2026

Synthetic app-server fixtures now emit narration/deltas before the start reply,
foreign thread/turn completion events, final-answer items with empty terminal
items, gated completion, native-shaped failure/interruption, EOF, malformed
evidence and paced buffer floods. Seven tests / 100 assertions verify literal
input, separate write/ack/start/result promises, strict observed identity,
exclusive local consumer ownership, sequential turn reuse and no implicit retry.
Narration cannot become a completed final answer. Terminal native items/errors and
partial evidence remain inspectable; EOF after acknowledgment retains partial text.
Local close resolves the active turn and reaps the direct fixture process; it is
not evidence of native protocol interruption. Both bounded buffers fail explicitly
and close on excess; queued server requests are never automatically approved.

`clojure -Srepro -M:test` and `bb test` each passed **197 tests / 4,396 assertions**,
zero failures and zero errors, approximately 11:42 PDT. No native provider turn or
paid call. Settings/structured turn inputs, usage/cost, native steer/interrupt,
queue delivery and full response schema validation remain future work. Due review
and A/B are pending under the exhausted provider budget, without execution findings.


## Active-turn Codex control — October 12, 2026

Generated 0.162.0 TurnSteerParams/Response and TurnInterruptParams/Response plus
Rust app-server wrapper `8af7cfbd54d87a5812f33196ece369160caee9d2` guide the wire
mapping. Actual synthetic peers now multiplex active turns and RPC controls.
Seven tests / 161 assertions verify literal text/expected turn input, interrupt
turn ID, acknowledgment before terminal outcome, lifecycle/cross-connection rejection,
native error code/data, invalid control responses, late acknowledgment after a new
turn starts, EOF, settlement during encoding and responsive host close during encoding.

A matching steer ID or interrupt object response resolves acknowledged without
settling the managed turn. Only its scoped terminal event resolves completion or
interruption. Rejection/malformed control response does not kill/restart the turn
or retry. Final queue admission rejects a target that settled during encoding;
no control frame is sent and the registered waiter is retired. Encoding remains
outside the closure lock. Admitted controls can still race later native settlement;
that remote precondition outcome is not inferred locally. Late replies remain
bound to their captured old turn. No queued/new-turn or host-kill fallback.

`clojure -Srepro -M:test` and `bb test` each passed **204 tests / 4,557 assertions**,
zero failures and zero errors, approximately 11:54 PDT. No provider app-server
process, steer/interrupt, model turn or paid call. Native behavior and other-provider
Due review/A/B remain pending under exhausted authorization. Optional steer message
IDs, structured inputs, broader turn settings and queue delivery are not claimed.


## Claude duplex connection and shared owned stdio — October 12, 2026

Rust/Elixir duplex launch/user/control envelope references guide a separate internal
connection. It pins shared mandatory stream-json flags, keeps stdin open and exposes
strictly parsed native events/control requests/responses in a bounded queue. Unknown
subtypes/metadata and absence/null stay intact. Permission requests produce no
automatic response; raw control responses are not correlated yet. Local ready is
process ownership, not provider readiness/session identity or permission delivery.

Eight new tests / 150 assertions use actual synthetic processes for launch/input,
open stdin/repeated writes, orphan/unknown/control frames, malformed JSON/recognized
control shapes, byte/message excess, outbound rejection, concurrent writes,
EOF/broken stdin, saturated writers, close/cleanup and stable terminal evidence.
The common owned-stdio extraction preserves existing Codex regression behavior.
An initial test syntax error was fixed; all final checks pass.

`clojure -Srepro -M:test` and `bb test` each passed **212 tests / 4,707 assertions**,
zero failures and zero errors, approximately 12:11 PDT. No native Claude/Codex
process, model/permission turn or new paid call. Raw writes do not validate turn/
permission ownership or imply completion. Native duplex delivery, observed session
identity, root/child scoping, managed result projection, correlated interrupt and
spawn settings remain later work. Due review/A/B remain pending under exhausted
paid-call authorization, without execution findings or issue publication.


## Managed Claude duplex root turn — October 12, 2026

Seven new tests / 106 assertions use synthetic peers for literal user envelopes,
exclusive consumer/raw-write guards, local write/context versus terminal completion,
root init/session matching, child/foreign isolation, final-answer versus narration,
sequential reuse, known terminal UUID replay and pre-admission orphan handling.
They also check provider/missing final text failures, malformed identity/basic shape,
EOF/local close, side excess and invalid admission. Initial syntax errors were fixed.

`clojure -Srepro -M:test` and `bb test` each passed **219 tests / 4,813 assertions**,
zero failures and zero errors, approximately 12:27 PDT. Terminal outcomes retain
native evidence; accounting stays nil. Root init/session is observed context, not
native start acknowledgment. Local turn-index is not native correlation. At most
64 optional terminal UUIDs are remembered; previously unseen late same-session
results, absent UUIDs or history expiry remain ambiguous under the reference
protocol. Raw conversations are not safely adopted. No provider/model/permission
call, native interrupt, queue delivery or new paid usage. Due review/A/B remain
pending under exhausted authorization without execution findings/publication.


## Correlated Claude native-shaped interrupt — October 12, 2026

Eight new tests / 98 assertions exercise synthetic multiplexed peers: exact reference
control envelope, separate write/reply/result versus terminal, native JSON error,
foreign/duplicate/child response isolation, terminal-before-ack and blocked managed/raw
handover, uncertainty after unknown matching subtype, EOF/malformed closure,
starting/stale/cross-connection targets and settlement/close during gated encoding.
Late response routing remains at the connection reader, so it can settle after the
old turn releases consumption. Rejected admission sends nothing and retires the waiter.

`clojure -Srepro -M:test` and `bb test` each passed **227 tests / 4,911 assertions**,
zero failures and zero errors, approximately 12:41 PDT. No paid/native provider or
interrupt call. Ack is not cancellation cause, tool termination or delayed-effect
completion; native error_during_execution stays failed with raw terminal evidence.
Unknown matching subtype leaves reuse blocked without host-kill/retry fallback.
Malformed envelopes retain existing fatal stream cleanup. Deferred permission
responses, broader settings and live behavior remain pending; Due review/A/B are
not claimed under the exhausted paid-call authorization.


## Deferred Claude permission responses — October 12, 2026

Ten new tests / 105 assertions validate typed allow/deny, original input preservation,
absence/null versus explicit replacement, exact response envelope, local flush without
terminal completion, one-time IDs and no automatic response. Synthetic peers cover
child/foreign/pre-admission/unknown/duplicate/stale/cross-connection rejection, changed
same-ID requests, terminal/close during encoding, explicit correction after oversize,
EOF and the 64-distinct-ID limit while side messages actively drain. Initial test
syntax was repaired before final verification. A final saturation case verifies
queue rejection restores pending without counting admission; the post-queue hook
and private dispatch helper resolve a transient existing-wrapper arity regression.

`clojure -Srepro -M:test` and `bb test` each passed **237 tests / 5,016 assertions**,
zero failures/errors, approximately 13:02 PDT. Native tool execution, permission
acceptance, live delivery and unseen late request-to-turn association are not proven.
Written is local flush only; admitted writes are never automatically retried and
expired requests are never resurrected. No provider/tool/permission or new paid call.
Due review/A/B remain deferred under exhausted authorization, with no findings claimed.

## Codex command approval response checkpoint — October 12, 2026

Added exact owned commandExecution/requestApproval observation and four typed
native string decisions, using installed 0.162.0 CommandExecutionRequestApproval
request/response schemas and Rust wrapper app_server.rs at
8af7cfbd54d87a5812f33196ece369160caee9d2. RPC IDs, item IDs and optional approval IDs
remain distinct. Retain raw optional metadata; validate selected required fields
and command/writeStdin kind. Policy amendment objects and other methods remain
unimplemented. The Elixir wrapper has no app-server transport guide for this path.

Seven new tests / 111 assertions cover four wire decisions, numeric/string IDs,
client/server direction isolation, foreign/unknown/stale/cross-connection rejection,
exact duplicate and changed-ID handling, selected malformed fields, negative IDs,
64-ID capacity while side messages drain, EOF after a reply, terminal/close during
encoding, and full writer queue rejection without premature admission or stale
resurrection. Focused checks passed; a test delimiter error was corrected before
full verification. No unresolved failures.

`clojure -Srepro -M:test` and `bb test` each passed **244 tests / 5,127 assertions**,
zero failures/errors, approximately 13:12 PDT. Local flushed replies do not prove
native approval policy, session caching, command effects or cancellation. No paid
provider/tool/approval call ran. Due policy read; independent review/A/B remain
pending under exhausted live authorization, with no Due execution finding to report.

## Codex experimental queue-add checkpoint — October 12, 2026

Audited installed 0.162.0 experimental queue-add request/response, initialize
capability and queue-change schemas. The stable request export omits queue-add.
Rust wrapper 8af7cfbd54d87a5812f33196ece369160caee9d2 provides generic owned RPC and
handshake sequencing but no typed queue or experimental opt-in helper; Elixir
5a886b560cc0509294d179562ec31b5516ca2e7d has no app-server/queue implementation.
The installed schema supplies the method mapping; no wrapper parity is invented.
Scratch evidence: work/codex-queue-evidence.md.

Added shared internal queue/add! with a text-only payload, caller-supplied opaque
message ID and same-endpoint thread reference. Explicit experimentalApi true is
latched after initialization; malformed opt-in fails before handshake. Selected
receipt checks preserve native metadata, matching caller ID and opaque submission
ID, without complete input schema validation, equality, idempotency, persistence,
turn start or model delivery claims. Queue-change notifications remain messages;
the generated notification requires only threadId. No queue-start fallback.

Seven new tests / 115 assertions cover typed literal text, omitted/false/invalid
opt-in, active-turn receipt without completion, preserved metadata and wire shape,
malformed/native error replies, foreign/closed targets, wait-only timeouts without
retry, EOF, responsive close during encoding and saturated writer queue rejection
without RPC leakage. Python fixture syntax also checked. Both complete suites:
`clojure -Srepro -M:test` and `bb test` each passed **251 tests / 5,242 assertions**,
zero failures/errors, approximately 13:23 PDT. No unresolved failures. No live
queue/provider/tool or paid calls. Due policy read; independent review/A/B deferred
under exhausted authorization, with no Due execution finding to report.

## Codex experimental queue listing checkpoint — October 12, 2026

Installed 0.162.0 ThreadQueueListParams/Response schemas guide typed nullable opaque
cursor and uint32 limit, including zero/full range. Preserve absent/default keys,
explicit null and empty/whitespace cursor. Response requires data and declares an
optional nullable nextCursor; do not invent a null when absent. Same Rust generic
RPC/Elixir lack-of-queue-helper reference limits apply (see preceding checkpoint).

Added one-page internal queue/list! on the ready opted-in endpoint/thread reference.
Selected row validation preserves all raw input variants, metadata, order and
duplicate IDs. RPC retains the captured requested thread; response has no threadId
for an independent scope check. Matching/foreign change hints remain side messages,
not fallback identities/data. No automatic refresh, pagination, queue mirror or
turn-start/delivery claim. Healthy connections survive invalid receipts/native
errors. Full UserInput validation remains later contract work.

Six new tests / 146 assertions cover pagination/default/null/type/boundaries,
explicit pages, cursor absence/null/empty, raw skill input/metadata/duplicates,
add-then-list visibility while a managed turn remains pending, matching/foreign
change hints, selected invalid fields/native errors, opt-in/endpoint guards,
wait-only timeouts, EOF and responsive closure during encoding. A test delimiter
error was corrected before focused/full verification; no unresolved failures.
Python fixture syntax checked. `clojure -Srepro -M:test` and `bb test` each passed
**257 tests / 5,388 assertions**, zero failures/errors, approximately 13:37 PDT.
No native queue/provider/tool or paid calls. Due policy read; independent review/A/B
remain deferred under exhausted authorization, with no Due execution finding.

## Codex experimental queue deletion checkpoint — October 12, 2026

Installed 0.162.0 ThreadQueueDeleteParams/Response schemas require threadId,
queuedSubmissionId and a boolean deleted reply. Opaque submission ID is distinct
from caller message/RPC IDs. Same Rust generic RPC/Elixir queue-reference limits
apply; no typed wrapper guide or live deletion evidence is invented.

Added internal queue/delete! on the ready opted-in endpoint/thread reference.
Separate written/raw-reply/result outcomes retain exact captured target and native
metadata. Both native true/false yield acknowledged plus deleted?; malformed values
never default to false. Native false has no assigned reason. Removal receipt does
not prove interruption, nonconsumption, tool cleanup or delivery. No retry, refresh,
replacement ID, interrupt or kill fallback. Change hints remain side messages.

Seven new tests / 111 assertions cover opaque wire boundaries, add/list/delete
visibility while a managed turn remains pending, true/false receipts, metadata,
matching/foreign change hints, invalid/native-error responses, opt-in/endpoint/input
guards, wait-only timeouts, EOF, encoding/close races and a saturated writer queue
without waiter leakage. The fixture now tracks queues per thread. A test scope
delimiter issue was corrected before focused/full verification; no unresolved
failures. Python fixture syntax checked. `clojure -Srepro -M:test` and `bb test`
each passed **264 tests / 5,499 assertions**, zero failures/errors, approximately
13:51 PDT. No native queue/provider/tool or paid calls. Due policy read; independent
review/A/B deferred under exhausted authorization, with no Due execution finding.

## Codex managed queued-turn start checkpoint — October 12, 2026

Installed 0.162.0 ThreadQueueStartParams requires threadId with optional nullable
queuedSubmissionId. Response requires Turn; its status enum allows inProgress or
terminal statuses but supplies no queued-submission/thread echo. Preserve selection
as intent, without inferring consumption or completion from reply status/items.
Same generic Rust/Elixir reference limits apply; native event sequencing is unverified.

Explicit internal codex-turn/start-queued! shares the text launch consumer, bounded
early/side events, approval tracker, controls and terminal projection. Check queued
opt-in/endpoint before launch and again at admission. Both launch methods verify
the consumer lease after encoding. Handles/results retain start-method/start-params;
snapshots stay compact. Selected reply turn-ID binding remains separate from scoped
terminal completion, not full Turn schema validation. Start RPC errors and malformed
identity retain the existing conservative connection-close policy; no retry/fallback.

Nine new tests / 117 assertions cover explicit/default/null selection, active/pre-ack
exclusivity and wait-only timeouts, queued controls/approval replies, early terminal
before ack, sequential queued/text reuse, native rejection, bad IDs, bounded early
events, EOF, close during encoding and saturated writer queues without leaked RPC/
consumer leases. Initial test delimiter and bookkeeping/cleanup expectations were
corrected before final checks; released consumer keeps a map with nil owner and
cleanup passes through closing before done.

First full Babashka run passed 273 tests / 5,616 assertions. First JVM full run had
one error in an existing Claude negative permission fixture (5,614 assertions): the
peer closed before its helper observed transient running. That case now waits for
session and failure evidence directly, without a Claude runtime change. After the
fix, `clojure -Srepro -M:test` and `bb test` each passed **273 tests / 5,616 assertions**,
zero failures/errors, approximately 14:10 PDT. No unresolved failures. Python fixture
syntax checked. No paid/native provider/queue/tool calls. Due policy read; independent
review/A/B remain pending under exhausted authorization, with no Due execution finding.

## Codex experimental queued-text replacement checkpoint — October 12, 2026

Installed 0.162.0 ThreadQueueUpdateParams/Response require threadId, queuedSubmissionId,
input and a returned queuedSubmission. No new client message ID is provided in this
request. Same generic Rust/Elixir reference limitations apply. Added shared text-only
internal queue/update!, with opt-in and same-endpoint/admission guards.

Selected receipt checks require exact target ID, string clientUserMessageId and an
input array, retaining raw variants/metadata without equality/normalization claims.
Receipt remains separate from active steering, start, consumption/delivery and later
queue state. Native rejection/invalid reply preserves a healthy connection; remote
mutation effects can remain unknown. No automatic retry, rollback or add/start/steer
fallback. Change hints remain caller/turn-side evidence.

Seven new tests / 128 assertions cover literal payloads, targeted update/order/later
listing during a pending active turn, retained client ID/metadata, differing returned
text, identity mismatch/invalid/native errors, opt-in/endpoint/payload guards, wait-only
timeouts, EOF, oversized frames, responsive close during encoding and full writer
queue rejection without leaked waiters. Python fixture syntax checked. Focused and
both complete suites passed: `clojure -Srepro -M:test` and `bb test` each ran
**280 tests / 5,744 assertions**, zero failures/errors, approximately 14:22 PDT.
No unresolved failures. No paid/native provider/queue/tool calls. Due policy read;
independent review/A/B remain deferred under exhausted authorization, without Due
execution findings to report.

## Codex experimental queue reorder checkpoint — October 12, 2026

Installed 0.162.0 ThreadQueueReorderParams requires threadId/queuedSubmissionIds,
an array of strings, with no minItems/uniqueItems declaration. Response is an
object without required fields/order echo. Preserve the caller vector as intent,
including empty/duplicates, without silently changing it or inferring completeness.
Same generic Rust/Elixir reference limits apply; native validity remains unverified.

Added shared internal queue/reorder! with the same opt-in/endpoint/admission guards.
Object reply yields acknowledgment, preserving vector/thread/native metadata;
listed order remains separate. No auto-list, queue mirror, steering/start/delivery
claim, retry, rollback or fallback. Native errors/malformed replies preserve healthy
connections; mutation effects can remain unknown on invalid reply/EOF.

Seven new tests / 115 assertions cover vector order/empty/duplicates/types, a later
independent listing with retained contents/client IDs during a pending active turn,
change hints, object/metadata replies, malformed/native errors, rejected duplicate
wire preservation, endpoint/opt-in guards, wait-only timeouts, EOF, size limits,
encoding-close and writer saturation without waiter leaks. Fixture complete-permutation
validation is explicitly synthetic, not a native or Clojure restriction. Python
fixture syntax checked. Focused/full suites passed: `clojure -Srepro -M:test` and
`bb test` each ran **287 tests / 5,859 assertions**, zero failures/errors,
approximately 14:37 PDT. No unresolved failures. No paid/native provider/queue/tool
call. Due policy read; independent review/A/B deferred under exhausted authorization,
with no Due execution findings to report.

## Claude mid-turn audit and duplex launch settings checkpoint — October 12, 2026

Confirmed Rust claude-wrapper c65e12ac14df95a0aa1b381ab8b19ecb9ef541b8 and Elixir
claude_wrapper_ex 150c1502d7533b9f314968f7d71ab22199d7a363 references. Both duplex
send handlers reject a second prompt while a turn is pending, without a native
expected-turn selector. These paths expose interrupt/tool permission responses,
not typed steering/queue/additional runtime settings controls. Reference/current
implementation limitation only; no general claim about every Claude transport.
Scratch evidence: work/claude-midturn-evidence.md.

An additional typed runtime control could not be supported by the pinned sources.
Instead added the bounded source-supported model/system/append-system launch subset,
matching Rust DuplexOptions shared spawn fields and Elixir Query.spawn_args reuse.
Prompt validation/scalar argv emission reuse the print implementation; model uses
common nonblank/no-NUL/not-leading-dash restrictions. Preserve explicit empty prompts,
fixed stream-json transport, opt-in stdio permission flag and top-level error paths.
This is local settings forwarding, not mid-turn mutation/native model/prompt adoption.

Four new tests / 61 assertions cover absent/empty/literal/attached argv values,
wrong type/NUL/leading model dash and unsupported control keys before launch, exact
real fixture argv and two managed sequential turns, and active-start/raw-user/raw-steer
rejection without writes or later retargeting. Focused/full suites passed: JVM
`clojure -Srepro -M:test` and `bb test` each ran **291 tests / 5,920 assertions**,
zero failures/errors, approximately 14:53 PDT. No unresolved failures. No paid/native
provider/control/model/tool call. Due policy read; independent review/A/B remain
pending under exhausted authorization, with no Due execution findings/publication.

## Claude duplex tool/permission launch checkpoint — October 12, 2026

Pinned Rust DuplexOptions and Elixir Query.spawn_args expose tool availability,
allow/deny patterns and permission mode. Installed --help confirms six mode strings
and explicit empty tools value; no paid model call is needed for help inspection.
Legacy default alias and wrapper empty-list omission do not replace the existing
Clajent print contract. Added four typed top-level duplex launch fields through the
same print validators/emitter with top-level paths and stable argv order.

Preserve absent/default availability, explicit tools [] as empty scalar, empty filter
vectors as omitted flags, literal patterns and separate stdio exposure. Do not
invent cross-field policy conflicts, automatic permission responses or enforcement/
delivery/tool-effect claims. Raw permission-tool/bypass/transport override keys
remain outside the accepted subset. No runtime mutation or steering contract added.

Four new tests / 92 assertions cover all mode values, literal/vector/empty/omitted
parity, invalid/NUL/control/dash values and legacy/unknown modes before child launch,
actual argv/stdio exposure and sequential permission/control outcomes. Initial
fixture selection matched the pre-admission startup permission ID, correctly rejected
by the library. Test now selects the active ID and explicitly verifies startup ID
rejection; no runtime fix required. Focused 8 tests / 153 assertions passed.
Both complete suites passed: `clojure -Srepro -M:test` and `bb test` each ran
**295 tests / 6,012 assertions**, zero failures/errors, approximately 15:07 PDT.
No unresolved failures. No paid/native provider/model/tool/control call. Due policy
read; independent review/A/B remain deferred under exhausted authorization, without
Due execution findings/publication.

## Claude duplex budget launch checkpoint — October 12, 2026

Rust DuplexOptions guides max-turns/max-budget-usd; Elixir's reused Query.spawn_args
and earlier installed parser audit guide legacy max-thinking-tokens. No typed Rust
legacy builder is claimed. Reuse print validators/emission, keeping JS safe-integer
counter bounds instead of copying Rust u32, explicit legacy zero and absent defaults.
Require finite positive JSON budget amount with positive finite double representation.

Added typed top-level duplex fields through the same shared helper and error paths.
Keep requested limits separate from local managed prompt count, host timeout,
observed usage/cost and verified enforcement. No host budget tracker, guaranteed
spend ceiling or runtime mutation. Provider-shaped cap subtype/errors remain provider
failure evidence, without timeout/cancellation relabeling or fabricated accounting.

Four new tests / 107 assertions cover numeric boundaries and JSON decimals, rejection
before child launch (nil/negative/fraction/string/bool/safe-integer excess/ratio/nonfinite/
overflow/underflow), literal actual argv, sequential reuse with nil accounting, and
cap terminals/explicit next turn. Initial expected error-message string was corrected
to the existing fixture payload; no runtime repair. Focused 12 tests / 260 assertions
passed. Both full suites: `clojure -Srepro -M:test` and `bb test` each ran **299 tests /
6,119 assertions**, zero failures/errors, approximately 15:22 PDT. No unresolved
failures. No paid/native provider/model/tool/control call. Due policy read; independent
review/A/B pending under exhausted authorization, without Due execution findings.

## Claude duplex effort/fallback launch checkpoint — October 12, 2026

Pinned Rust DuplexOptions and Elixir Query.spawn_args expose effort/fallback-model.
Installed help confirms five effort strings and native scalar/comma-separated
fallback model sequence. Added typed top-level fields through print validation/
emission with top-level paths. Preserve omission, exact scalar/attached values and
stable argv; no aliases/array coercion, local retry, guessed conflict or mutation.
Native capability/overload handling/model choice and primary retry remain native-owned.

Four new tests / 72 assertions cover all five efforts, default/literal/attached
fallback forms and shared descriptor order, invalid and unsupported values before
launch, exact real fixture argv, sequential managed inputs without fabricated
observed model/effort/accounting, and native failure without an extra local prompt
or fallback process. Focused 16 tests / 332 assertions passed. Both complete suites:
`clojure -Srepro -M:test` and `bb test` each ran **303 tests / 6,191 assertions**,
zero failures/errors, approximately 15:36 PDT. No unresolved failures. Local
forwarding/projection only, not actual model choice/effort support/overload recovery.
No paid/native provider/model/tool/control call. Due policy read; independent review/
A/B pending under exhausted authorization, without Due execution findings/publication.

## Native independent review follow-up — October 12, 2026

The user permitted native subagents when Due blocks review. One read-only native
reviewer checked Claude duplex launch/shared validators/tests and found no actionable
issues. It reported 33 additional synthetic numeric probes per runtime with identical
argv/error outcomes (BigInt/integral decimal/Float/subnormal/overflow/underflow).
These probes are outside the suite count. Caller source inspection agrees with the
validation-before-launch and metadata boundaries. No implementation changes or broad
suite repetition. Same-model review only; other-provider review and live adoption/
enforcement remain unverified. No Due execution/publication or native model call.

## Claude duplex directory/MCP launch checkpoint — October 12, 2026

Read-only Rust/Elixir sources remain clean at pinned commits c65e12ac14df95a0aa1b381ab8b19ecb9ef541b8
and 150c1502d7533b9f314968f7d71ab22199d7a363. They guide repeatable add-dir/mcp-config
strings and strict-mcp-config. Installed help snapshot describes JSON config files/
strings. Existing shared print validation/emission additionally serializes vector
objects. Added these top-level duplex fields with errors remapped before launch;
preserve literal values/order/duplicates, attached leading-dash data and empty-vector/
explicit-object/false/true semantics. No local config/file/schema inspection or server
startup, effective access/MCP inventory inference, or fixed transport escape hatch.

Four new tests / 126 assertions cover scalar/vector/JSON shapes and JSON round-trip,
invalid-before-process, actual child argv for omission/empty/strict cases, and managed
sequential reuse with unchanged observed session/text and nil accounting. Initial JVM
run had one test error from selecting the flag rather than its JSON value; corrected
the test index only. Focused Babashka: 20 tests / 458 assertions, zero failures/errors.
Final full suites `clojure -Srepro -M:test` and `bb test`: **307 tests / 6,317 assertions
each**, zero failures/errors, approximately 15:51 PDT. No unresolved failures.
Native MCP loading/startup, strict selection and directory policy remain unverified;
fixtures prove forwarding/lifecycle only. No extra paid/live CLI/model/tool/MCP calls,
Due execution or publication. Due policy read; a read-only native same-model reviewer
found no actionable issues in the source/tests, and caller inspection agrees. It ran
no probes; other-provider review and live enforcement remain unverified. Live/A/B
validation needs new bounded authorization. Refreshed documentation and source bundle.

## Claude duplex settings/source launch checkpoint — October 12, 2026

Clean read-only Rust/Elixir references remain at c65e12ac14df95a0aa1b381ab8b19ecb9ef541b8
and 150c1502d7533b9f314968f7d71ab22199d7a363. Both builders/shared spawn paths preserve
explicit empty setting-source strings and file/JSON settings. Installed help snapshot
lists user/project/local sources and settings file/JSON strings. Added top-level duplex
settings/setting-sources via print validation/emission with errors before launch;
object serialization and source vectors reuse the established Clojure contract.
Preserve opaque/literal strings, attached leading-dash values, source order/duplicates
and empty scalar selection. Do not read files, validate native settings schema, trim
aliases, imply extra hermetic/strict flags or infer configuration loading/isolation.

Four new tests / 138 assertions cover exact argv including omission/empty sources,
JSON round-trip, scalar/object/literal/attached settings, exact source enum and type
errors before process creation, actual synthetic child argv and sequential managed
reuse with unchanged observed session/text and nil accounting. Focused Babashka:
24 tests / 596 assertions, zero failures/errors. Final `clojure -Srepro -M:test` and
`bb test` each passed **311 tests / 6,455 assertions**, zero failures/errors, around
16:05 PDT. No unresolved failures. Native settings loading/precedence/isolation
remains unverified. A read-only native same-model reviewer found no actionable issues;
caller inspection agrees. Reviewer ran no probes; not other-provider/live evidence.
Due policy read; no Due execution/publication, A/B or extra live CLI/model/config
probe. Cross-provider/live evidence remains budget-constrained. Refreshed docs/audit
and source bundle.

## Claude duplex hermetic/exclusion launch checkpoint — October 12, 2026

Clean read-only Rust/Elixir references remain at c65e12ac14df95a0aa1b381ab8b19ecb9ef541b8
and 150c1502d7533b9f314968f7d71ab22199d7a363. Both guide empty/full or user/project
sources plus strict MCP/dynamic-section exclusion. Rust applies at setter time with
later source overrides; Elixir explicit sources win during expansion. Clajent duplex
reuses its stricter print preset contract, rejecting contradictions and exclusion
with replacement system prompts. Installed help says exclusion moves machine sections
to first user input and is ignored with replacement prompts. No bare/auth selection
or local transformation, config reads or inferred hermetic process guarantee.

Four new tests / 130 assertions verify exact scope expansion, matching/contradictory
fields, invalid types/scopes before process creation, root conflict paths/keys/reason,
actual child argv and two sequential literal user inputs per scope with no inferred
seal/settings/accounting. Existing unsupported-hermetic test now checks unsupported
hermetic-scope alias. Focused Babashka: 28 tests / 726 assertions. Final full JVM
`clojure -Srepro -M:test` and `bb test` each passed **315 tests / 6,585 assertions**,
zero failures/errors, around 16:20 PDT. No unresolved failures. Native source isolation,
prompt relocation and auth effects remain unverified. Read-only native same-model
review found no actionable issues; caller inspection agrees, reviewer ran no probes.
Not other-provider/live proof. Due policy read; no Due execution/publication, A/B or
extra live CLI/model/config probe. Refreshed docs/audit and source bundle.

## Claude duplex agent/definition launch checkpoint — October 12, 2026

Clean read-only Rust/Elixir references remain at c65e12ac14df95a0aa1b381ab8b19ecb9ef541b8
and 150c1502d7533b9f314968f7d71ab22199d7a363. Both expose agent/agents_json builders
through shared spawn flags; installed help describes JSON-or-file print definitions.
Added top-level duplex agent/agents/agents-json via print validation/emission. Object
encoding is existing Clojure convenience; opaque strings/names and leading-dash
attachment stay literal. Alias conflicts retain root [] keys/reason before process
creation. No local file/name resolution, agent-schema check, host worker creation or
inferred persona. The Rust comment's older CLI unknown-name fallback is not evidence
of current installed behavior.

Four new tests / 151 assertions cover omission/alias/scalar/object/attached forms,
JSON round-trip, invalid shapes and conflicting aliases before child launch, actual
synthetic argv, unresolved selected names and sequential managed reuse with full
source preset and no inferred persona/accounting. Initial focused load failed from
an extra doseq-closing parenthesis; fixed test only. Focused Babashka: 32 tests /
877 assertions passed. Final JVM `clojure -Srepro -M:test` and `bb test` each passed
**319 tests / 6,736 assertions**, zero failures/errors, around 16:36 PDT. No unresolved
failures. Native definition loading/persona adoption/execution remains unverified.
Read-only native same-model review found no actionable issues; caller inspection
agrees, reviewer ran no probes. Not other-provider/live proof. Due policy read; no
Due execution/publication, A/B or extra live CLI/model/agent probe. Refreshed docs/audit
and source bundle.

## Claude duplex prompt-file launch checkpoint — October 12, 2026

Clean read-only Rust/Elixir references remain at c65e12ac14df95a0aa1b381ab8b19ecb9ef541b8
and 150c1502d7533b9f314968f7d71ab22199d7a363. Elixir file builders/shared spawn emit
system-prompt-file/append-system-prompt-file; pinned Rust duplex/shared spawn has no
typed file builders. Existing installed 2.1.296 declaration audit confirms hidden
flags and inline/file composition; this is not public-help or live-loading evidence.
Added top-level duplex file fields via shared print validation/emission, preserving
literal paths/attached leading dashes without local file reads/path checks/prompt
injection. Inline/file pairs stay allowed; replacement files conflict with exclusion/
hermetic expansion, appended files remain compatible. Updated the old file boundary.

Four new tests / 119 assertions cover omitted/literal/attached path shapes, inline/
file pairs, wrong types/blank/NUL and preset/exclusion conflicts before process
creation, actual child argv and sequential literal root inputs with observed session/
text and nil accounting. Focused Babashka: 36 tests / 996 assertions passed. Final
JVM `clojure -Srepro -M:test` and `bb test` each passed **323 tests / 6,855 assertions**,
zero failures/errors, around 16:51 PDT. No unresolved failures. Native loading/
composition/adoption remains unverified. Read-only native same-model review found
no actionable issues; caller inspection agrees, reviewer ran no probes. Not other-
provider/live proof. Due policy read; no Due execution/publication, A/B or extra live
CLI/model/prompt-file/config probe. Refreshed docs/audit and source bundle.

## Claude duplex appended-subagent prompt checkpoint — October 12, 2026

Clean read-only Rust/Elixir references remain at c65e12ac14df95a0aa1b381ab8b19ecb9ef541b8
and 150c1502d7533b9f314968f7d71ab22199d7a363. Neither has typed appended-subagent
prompt setters; the existing installed 2.1.296 declaration audit establishes hidden
print-only inline/file flags and conflict. Added top-level duplex fields through
existing print validation/emission: explicit empty/blank inline text, nonblank file
paths, no NUL, literal/attached leading-dash values and root [] conflict keys/reason
when both variants are present. No host environment API, file read, root-user prompt
injection, worker creation or inferred native subagent adoption.

Four new tests / 116 assertions cover exact omission/empty/literal/file argv and
shared order, wrong types and simultaneous variants before child launch, actual
synthetic argv and sequential root inputs/session/text with nil accounting. Focused
Babashka: 40 tests / 1,112 assertions passed. Final JVM `clojure -Srepro -M:test` and
`bb test` each passed **327 tests / 6,971 assertions**, zero failures/errors, around
17:06 PDT. No unresolved failures. Native feature-switch/prompt loading/child execution
remains unverified. Native read-only same-model review found no actionable issues;
caller inspection agrees, reviewer ran no probes. Not other-provider/live proof.
Due policy read; no Due execution/publication, A/B or extra live CLI/model/subagent/
prompt-file probe. Cross-provider/live comparison remains authorization-constrained.
Refreshed docs/audit and source bundle.

## Claude duplex snapshot/persistence checkpoint — October 12, 2026

Clean read-only Rust/Elixir references remain at c65e12ac14df95a0aa1b381ab8b19ecb9ef541b8
and 150c1502d7533b9f314968f7d71ab22199d7a363. Both guide no-session-persistence;
installed help/audit guides snapshot on/off and feature-dependent recording. Neither
audited wrapper has typed snapshot setters. Added duplex fields through shared print
validation/emission, retaining absent defaults, false omission and strict strings.
No local prompt cache/history deletion, guessed conflict, re-identification or inferred
persistent/resumable state. Observed native session identity remains intact.

Four new tests / 106 assertions cover exact argv, enum/type errors before launch,
actual child omission/combined values and sequential session/turn indices/root inputs
with nil accounting. Focused Babashka: 44 tests / 1,218 assertions passed. Final fresh
JVM `clojure -Srepro -M:test` and `bb test` each passed **331 tests / 7,077 assertions**,
zero failures/errors, around 17:22 PDT. No unresolved suite failures. Native prompt
recording/disk history/later resume remains unverified.

The newly available workspace nREPL64642 (Clojure1.12.5) verified five pure shared
print cases outside the suite count. Loading duplex failed because its older loaded
process namespace has private daemon! metadata, whereas current source is public;
the follow-up duplex expression also could not compile. No whole-namespace reset or
live-var repair attempted. This persistent-REPL probe remains unresolved and is not
counted as duplex REPL success; fresh-process validation passed independently. No
server was started or configured by the caller. Native same-model static review found
no actionable source/test issues; caller inspection agrees. Reviewer ran no probes,
did not inspect REPL state; not other-provider/live proof. Due policy read; no Due
execution/publication, A/B or extra live CLI/model/persistence probe. Refreshed docs/audit
and source bundle.

## Claude duplex resource/plugin/beta checkpoint — October 12, 2026

Clean read-only Rust/Elixir references remain at c65e12ac14df95a0aa1b381ab8b19ecb9ef541b8
and 150c1502d7533b9f314968f7d71ab22199d7a363. Both guide resource/plugin/beta fields;
Elixir beta lists use one variadic flag, Clajent retains shared print repeated flags.
No native parser/header equivalence claim. Installed executable resolves to2.1.296;
read-only constant excerpts confirm variadic file/beta grammar, not parser effects.
Added four duplex fields using string-vector validation (scalar beta also accepted),
empty omission, literal order/duplicates and attached leading-dash data, with errors
before launch. No local semantic/path/URL/header validation, file reads/downloads,
plugin loading/auth change or inferred inventory.

Four new tests / 152 assertions cover exact actual argv and shared order, duplicate/
empty/literal/attached values, intentionally unresolved native values, malformed
API inputs before process creation and sequential root inputs/session/text with nil
accounting. Focused Babashka: 48 tests / 1,370 assertions passed. Final fresh JVM
`clojure -Srepro -M:test` and `bb test` each passed **335 tests / 7,229 assertions**,
zero failures/errors, around 17:37 PDT. No unresolved suite failures. Native resource/
plugin/beta effects remain unverified. Five pure shared-option REPL assertions passed
outside suite count; existing stale duplex process metadata remains unresolved and
untouched, no new failed reload. Native same-model static review found no actionable
issues; caller inspection agrees, reviewer ran no probes. Not other-provider/live
proof. Due policy read; no Due execution/publication, A/B or extra live CLI/model/
download/plugin/beta probe. Refreshed docs/audit and source bundle.

## Claude duplex debug checkpoint — October 12, 2026

Clean read-only Rust/Elixir references remain at c65e12ac14df95a0aa1b381ab8b19ecb9ef541b8
and 150c1502d7533b9f314968f7d71ab22199d7a363. Both guide debug-filter/debug-file through
shared spawn; installed help/print contract guides bare boolean debug. Added three
duplex fields retaining true/filter coalescing, false/filter-or-file conflicts before
launch, root conflict paths/keys and top-level invalid paths. Literal strings/leading
attachment preserve transport; no local path/filter checks, log creation/reads,
configuration change or effective-debug inference.

Four new tests / 118 assertions cover exact actual argv, omissions/enabling/conflicts,
invalid inputs before child creation, absent synthetic log file, sequential root
inputs/results and bounded owned capture. Optional fixture startup stderr_text emits
an independent burst with unchanged default behavior. Snapshot 512-character preview
and closed 16384-character tail match the burst suffix; child is stopped after close.
Focused Babashka: 52 tests / 1,488 assertions passed. Final fresh JVM
`clojure -Srepro -M:test` and `bb test` each passed **339 tests / 7,347 assertions**,
zero failures/errors, around 17:53 PDT. No unresolved suite failures. Native debug
routing/file output/filter effects remain unverified. Six shared pure REPL assertions
passed outside suite count; existing stale duplex process metadata stays unresolved
and untouched. Native same-model static review found no actionable issues; caller
inspection agrees, reviewer ran no probes. Not other-provider/live proof. Due policy
read; no Due execution/publication, A/B or extra live CLI/model/debug probe. Refreshed
docs/audit and source bundle.

## Claude duplex event launch checkpoint — October 12, 2026

Clean read-only Rust/Elixir references remain at c65e12ac14df95a0aa1b381ab8b19ecb9ef541b8
and 150c1502d7533b9f314968f7d71ab22199d7a363. Partial defaults differ: Elixir strips query
partial then always adds it to duplex; audited Rust build/shared/automatic global
paths omit it despite ownership comment. Added explicit Clajent boolean choice
without changing its existing omission default. Hooks have typed wrapper mappings;
forwarding uses installed-help/print evidence. All three satisfy fixed print/stream-
json requirements; true flags/false omission and transport remain shared/unchanged.

Four new tests / 126 assertions cover all boolean combinations, exact actual argv,
malformed-before-launch and observation/terminal separation. Optional fixture per-turn
extra_events adds hook-shaped system/opaque data and parent-tagged user/delta frames,
independently of argv. Both false/true cases retain raw frames, preserve root partial,
reject child/foreign completion and await gated root terminal. Later no-hook turn
makes no delivery inference. Sequential literal inputs/session/text/accounting retained.
Initial fixture patch-context mismatch corrected before mutation; no runtime/test
failure. Focused Babashka: 56 tests / 1,614 assertions passed. Final fresh JVM
`clojure -Srepro -M:test` and `bb test` each passed **343 tests / 7,473 assertions**,
zero failures/errors, around 18:10 PDT. No unresolved suite failures. Native event
emission/execution remains unverified. Five pure shared REPL assertions passed outside
suite count; stale duplex process metadata remains unresolved and untouched.
Native same-model static review found no actionable issues; caller inspection agrees,
reviewer ran no probes. Not other-provider/live proof. Due policy read; no Due
execution/publication, A/B or extra live CLI/model/hook/partial/subagent probe.
Refreshed docs/audit and source bundle. Next checkpoint prioritizes bounded REPL
compatibility repair while preserving existing handles/state.

## Persistent REPL helper compatibility checkpoint — October 12, 2026

Existing workspace nREPL64642/Clojure1.12.5 contained private daemon!, private
one-argument terminate! and missing cleanup constants. Fresh source was public/
two-argument. Explicit public metadata now supports older Var redefinition; cleanup
keeps a legacy one-argument call with no-op diagnostics. Evaluated only two helpers/
two constants from source, preserving process marker and snapshot/cancel roots,
without reloading process/start! or resetting process namespace/state.

The pre-refresh synthetic public handle remained inspectable and cancelled idempotently.
Current owned-stdio/duplex/turn loaded and completed two literal managed fixture turns,
observed synthetic-session and indices0/1, then closed/stopped child. Independent PID
checks confirmed both synthetic children gone; disposable files cleaned. No old
common API migration claimed: preserved older snapshot had no process map. The prior
observed REPL duplex-load failure is resolved; no generic reload-safety guarantee.

Three new tests / 17 assertions cover daemon envelopes/errors, stale private source
helper redefinition in an isolated namespace and real child cleanup under both arities.
Initial BB precondition assumed private qualified eval rejects; SCI permits it.
Adjusted precondition and adopted native review's direct visibility assertion. Focused
BB 6 / 39 passed before final assertion; early full 346 / 7,489 passed. Final refreshed
`clojure -Srepro -M:test` and `bb test` each **346 tests / 7,490 assertions**, zero
failures/errors, around 18:35 PDT. No unresolved suite or observed load failures.
Static same-model review found no source defect; one coverage suggestion applied;
caller independently verified effects. Not other-provider/live proof. Due policy read;
no Due execution/publication, A/B, new server/auth change or extra paid/live CLI/model
probe. Refreshed docs/evidence and source bundle. Recovery artifact and sanitized
local evidence are in work/repl45-helper-refresh.clj and work/repl-compatibility-evidence.md.


## Duplex safety/skill checkpoint — October 12, 2026

Five shared boolean launch fields added: restricted, safe-mode, disable-slash-commands,
dangerously-skip-permissions and allow-dangerously-skip-permissions. Existing print
true/false/omission and restricted/active-bypass conflicts reused without native defaults
or local enforcement. Allow-bypass availability does not itself enable bypass. Both
clean pinned wrapper references cover three typed common builders; installed Claude
2.1.296 help and print contracts cover restricted/allow-bypass without typed parity.

Four tests / 177 assertions replace an obsolete unsupported-skip assertion (net176).
Exact argv, invalid-before-launch, distinct allow/bypass intent and explicit controlled
permissions verified. No auto-answer despite launch flags; allow keeps native input,
deny remains explicit, duplicate rejected, local flush distinct from root terminal,
sequential reuse/session/root text and stopped child checked. Synthetic requests are
scripted independently of argv; no native restriction, bypass or skill effect inferred.

Initial focused BB had two incorrect controlled-fixture final-text expectations;
corrected the test only. Focused BB **60 tests / 1,790 assertions**, zero failures/errors.
Existing JVM nREPL reloaded duplex and returned expected exact argv and conflict. Its
test-namespace require failed because test paths are absent; no classpath/server or
process namespace reset. Final fresh `clojure -Srepro -M:test` and `bb test` each passed
**350 tests / 7,666 assertions**, zero failures/errors. No unresolved suite failures.
Caller direct source/contract review; independent other-provider review/A/B pending
under exhausted live-call authorization. Due policy read; no delegated model work,
Due execution/reporting, live CLI/model/permission/skill probe or publication. Refreshed
canonical docs/audit and source bundle. Remaining spawn ownership/advisor/autocompact
is the next bounded chunk; native effects remain unverified.


## Duplex advisor/autocompact and ownership checkpoint — October 12, 2026

Added two shared launch mappings: opaque advisor model string and explicit native
compaction window. Existing print validation preserves100k–1M integer/auto/suffix
values, spelling/units and attached leading-dash models; bare numeric strings and
shorthand remain outside the print API. Neither clean pinned wrapper has typed
setters for this pair. Installed2.1.296 cached help/prior parser audit and current
read-only binary constants confirm grammar, without native effect/acceptance proof.
Remaining19print descriptors classified by permission, identity, workspace/label,
auth, communication, integration and transport/terminal ownership; no raw bypass.

Four tests / 147 assertions cover shared order/boundaries/literals, invalid-before-
launch, exact synthetic argv and sequential root reuse/cleanup. Scripted compaction
system metadata stays exact side observation; root terminal alone settles, and later
absence does not fabricate delivery from intent. Observed session/index/root text and
nil accounting preserved. No fixture protocol changes or implementation/test failures.

Focused BB **64 tests / 1,937 assertions** passed. Existing JVM nREPL64642 reloaded
duplex only and confirmed four argv plus three invalid window cases; no process-
namespace/test-path/server change. Final `clojure -Srepro -M:test` and `bb test` each
passed **354 tests / 7,813 assertions**, zero failures/errors. No unresolved suite
failures. Caller direct source/contract inspection; other-provider review/A/B remains
pending under exhausted live-call authorization. Due policy read; no delegation,
Due execution/reporting/publication or extra live advisor/compaction/model call.
Canonical docs/audit and byte/CRC-verified source bundle refreshed. Next name/worktree
pair keeps label/workspace launch intent separate from native effect observation.


## Duplex session label/worktree checkpoint — October 12, 2026

Added name/worktree through shared print validation/emission. Both clean pinned
wrapper references provide typed shared spawn forms; installed2.1.296 cached help
confirms display name and optional worktree name. Name opaque nonblank no-NUL;
worktree absent/false omitted, true bare, string named. Preserve literal spelling,
whitespace and attached leading-dash values without host Git/workspace/label/path
mutation or invented native conflict. Current remaining print inventory17, updated.

Four tests / 157 assertions verify shared order/omission/literals, invalid-before-
launch, exact actual argv/initial cwd and sequential root observations/cleanup.
Synthetic fixture records independent startup cwd.txt; canonical explicit child cwd
matches even with workspace intent. No fixture Git/requested worktree creation.
Scripted differing label/path/workspace metadata stays exact raw side observation,
not effective settings or session selector; later absence fabricates no frame.
Literal prompts, observed session/index/root text, nil accounting and stopped child
retained. Python fixture syntax and allowlist/shared-emitter alignment checked.
No native provider label/worktree creation or process-cwd transition proof claimed.

Focused BB **68 tests / 2,094 assertions** passed, zero failures/errors. Existing
JVM nREPL64642 reloaded duplex only; five exact argv/four invalid-value cases passed,
without process/test-path/server reset. Final `clojure -Srepro -M:test` and `bb test`
each passed **358 tests / 7,970 assertions**, zero failures/errors. No observed test
failure or unresolved suite failure. Caller direct source/contract inspection;
other-provider review/A/B pending under exhausted live-call authorization. Due policy
read; no delegation, Due execution/reporting/publication or extra paid/native model/
Git/worktree/label call. Canonical docs/audit and byte/CRC-verified source bundle
refreshed. Next explicit bare-mode boolean/auth semantics remain separate from
hermetic/safe-mode, lifecycle/transport and unverified native effects.


## Bare mode, optional contracts and Git checkpoint — October 12, 2026

Explicit bare boolean added with shared validation, false/omission and preset
independence. No auth/env/config mutation or native adoption inference. Two tests /
53 assertions, plus two updated obsolete unknown-key cases. Initial focused BB found
one remaining obsolete bare case; corrected test only, fixture child exited on stdin
closure and independent process check found none left. Focused BB70/2147 passed.
Existing JVM REPL reloaded duplex only and verified explicit/preset/invalid nil cases.
Full `clojure -Srepro -M:test` and `bb test` each **360 tests / 8,023 assertions**,
zero failures/errors. Optional Malli pilot separately passes **2 tests / 21 assertions
on each runtime**, through `clojure -Srepro -M:contracts` and `bb contracts:test`.

Malli0.20.1 is optional, selected from a cached verified pin; first BB invocation
missed dependency classpath, next required cache write permission. Final dynamic-deps
task passes. Closed input/output, generated closed/required JSON properties and plain
checker diagnostics compose with unchanged work prepare/check. Existing Spec tests
pass in core suite. No production schema migration/coercion/global instrumentation.
Decision and primary documentation links in DATA-CONTRACTS.md.

Verified remote private/empty; baseline15345a4 committed/pushed to main; milestone
branch created. Git EOF whitespace check fixed three existing blank EOFs, no semantic
changes. Local caches/ports/generated artifacts ignored. Cadence updated through app
automation API for checkpoint branch commits/pushes and green milestone merges/main
pushes. Caller direct review; other-provider/A/B still pending; no extra paid calls,
Due execution/reporting or public publication. Canonical docs and source ZIP refreshed.


## Opt-in native smoke and standing authorization — October 12, 2026

Standing user authorization now permits bounded testing calls on both providers,
superseding the original three-call cap for tests. Actions quota exhausted this month;
local JVM/Babashka suites are merge gate. Added :live / bb test:live with exact env1,
direct-helper guard and strict optional provider selection. Default tests stay synthetic
even with opt-in set. Four new harness tests/36assertions cover gate-no-launch, bounded
plan controls, selection and symlink-safe cleanup. Opt-out JVM/BB entries skip without
calls. Existing JVM REPL pure gate/plan checks passed, no process namespace reset.

Five real fresh one-shot calls with disposable empty cwd, structured fixed marker,
90s host timeout and explicit no-edit settings; no auto retry. Installed Claude2.1.296
and Codex0.162.0. JVM Claude all7assertions passed. Initial JVM Codex provider-exit1,
three failed assertions; original diagnostic omitted, cause remains unknown. Separate
BB Claude/Codex passed14assertions after diagnostic retention improvement. Deliberate
Codex-only JVM recheck passed7assertions. All five direct children stopped and cwd
remained empty. No claim the initial intermittent failure is fixed; future native
errors retain ignored local diagnostics. Last batch reference2026-10-13T02:43Z.
Claude observed reported cost0.00083246USD for its two calls; Codex cost unavailable.
Curated durations/limits in LIVE-TESTS.md. Interactive transports remain unverified live.

Early local suites362tests/8051assertions passed. After selection/cleanup coverage,
final `clojure -Srepro -M:test` and `bb test` each **364 tests / 8,059 assertions**,
zero failures/errors. Optional Malli unchanged. No remaining local suite failures;
initial native failure remains unclassified. Caller direct implementation/review;
no Due delegation/execution/reporting or public publication. Existing heartbeat updated
for useful approximately-hourly paid batches alternating runtimes, last-batch check,
no auto retry and local merge gate. Canonical docs/source ZIP refreshed; verified
checkpoint committed/pushed on native-runner-stabilization.


## Duplex explicit fresh session identity — October 12, 2026

Fresh session-id reuses print UUID validation/emission, supported by clean pinned
Rust/Elixir typed setters/shared emission and cached Claude2.1.296 help. Intent stored
separately, observed state initially nil. First root init matches explicit UUID case-
insensitively before binding and preserves actual spelling. Mismatch includes expected/
observed originals, resolves failed/closes/reaps without context fabrication/retry.
Default non-UUID observed sessions unchanged; known init change retains exact comparison/
precedence. Missing/invalid root identity unchanged; matching provider error retains
projection/reuse. Child init cannot bind/rescue root. No user-envelope ID injection.

Four tests / 150 assertions plus updated obsolete unknown-selector fixture case:
exact argv/UUID boundaries, both case directions, sequential inputs/observed references,
parented init/raw side retention, mismatch/missing/invalid closure, provider failure and
changed-init precedence. Delivery caveat explicit: check follows admission/consumption,
so mismatch can follow prompt delivery even if startup init already queued. No early
handshake, no-effects, persistence, version/ancestry/history or stronger late-terminal
correlation guarantee. Caller directly inspected source/contract/allowlist alignment.

Focused BB74/2283 first passed, then74/2297 after child isolation addition. Existing
JVM nREPL64642 reloaded duplex/turn only; explicit uppercase/omission/malformed argv
checks passed without process namespace reset. Final `clojure -Srepro -M:test` and
`bb test` each **368 tests / 8,209 assertions**, zero failures/errors. No observed
failures this checkpoint. Optional Malli unchanged. No live calls: last batch02:43Z
just completed, and native fresh-ID/interactive behavior remains unverified. Original
Codex intermittent failure remains unclassified. Due policy read; no delegation,
Due execution/reporting or independent other-provider review claimed. Docs/audit/ZIP
refreshed, verified checkpoint committed/pushed on native-runner-stabilization.
Next separately gated managed native group closes the small milestone if green.


## Managed native smoke milestone — October 12, 2026

Separate :live-managed / bb test:live:managed opt-in group with direct-helper guards,
strict selection,90s turn/10s init-thread waits, draining side observations, ignored
local diagnostics and explicit cleanup. Default paid entries skipped on both runtimes.
Fixture gate/plans, Claude sequential IDs and Codex init/ack/root outcomes passed;
timeout closes/reaps without retry, diagnostics retained and test artifact removed.
Three harness tests/22assertions. Extra timeout test initially missed io require;
corrected import. First persistent REPL load had stale live-support lacking delete-tree!;
loaded current helper files, pure plans/gate passed. No process namespace reset.

Authorized JVM native group passed **2 tests / 29 assertions**, three completed model
turns. Two Claude markers with requested fresh UUID preserved across indices0/1;
Codex initialize/thread/start acknowledgment then separately scoped terminal marker.
Both direct children stopped, closed phase and empty fixture cwd. Exact curated IDs/
counts in LIVE-TESTS.md. No automatic retries, auth/config edits or raw log publication.
Accounting unknown for managed projection. Last paid batch reference03:10Z; next
unchanged hourly batch approximately04:10Z. Prior one-shot Codex failure remains
unclassified. Managed BB live, steer/interrupt/permissions/queues/descendants and broader
parameter effectiveness remain separate; these successful turns do not verify them.

Early full JVM/BB370/8226 passed, then after timeout coverage final
`clojure -Srepro -M:test` and `bb test` each **371 tests / 8,231 assertions**, zero
failures/errors. Caller direct source/contract inspection; optional Malli unchanged.
No Due delegation/execution/reporting/independent review claimed. Local merge gate
plus scoped live smoke closes the first milestone: checkpoint commit/push, clean
merge commit into main/main push, new native-continuation-controls branch. Source
bundle/docs refreshed; no public publication or Actions usage.


## Exact duplex resume mapping — October 12, 2026

Typed resume canonical UUID emits --resume after model/before shared args. Both clean
pinned wrappers expose resume; native cached help has wider optional picker forms,
not adopted here. Existing print UUID check factored into shared internal helper,
no print behavior change. Shared session combination validation supplies fresh/resume
conflict with top-level keys/session remap; fork/latest/PR/raw remain unsupported.

Three tests /108assertions replace one obsolete invalid-selector assertion (net107).
Malformed-value rejection before launch, equal/different fresh selector conflicts,
exact actual argv/order, case-preserved observed identity, false/true persistence
intent, two literal turns/no injected ID and mismatch/missing/changed init closure
with stopped child verified. Resume target stored separately from observed identity,
never fabricated into missing context. Matching ID is not saved-history/durability/
no-fallback-effects proof; no local history lookup or extra persistence conflict.
Inspection still follows write admission and can follow prompt delivery.

Focused BB **77 tests / 2,404 assertions** passed. Existing JVM nREPL options/duplex/
turn reload and uppercase resume/name rejection/shared conflict probes passed without
process namespace reset. Final `clojure -Srepro -M:test` and `bb test` each
**374 tests / 8,338 assertions**, zero failures/errors. No observed failure this chunk.
Caller direct source/contract/allowlist review; no Due delegation/execution/reporting/
independent review claimed. No paid calls: last managed03:10Z just completed; native
resume/history loading remains unverified and prior one-shot Codex failure unexplained.
Optional Malli/live groups unchanged. Docs/audit/source ZIP refreshed; verified
checkpoint committed/pushed on native-continuation-controls, base merge2681804.
Next targeted BB continuation group separately checks closed-connection resume and
random toy-token recall under standing test authorization.


## Babashka Claude close/resume recall — October 12, 2026

Separately gated two-turn group uses explicit persisted fresh UUID then exact resume
on a different owned child after first completion/reaping, same disposable cwd. Random
toy token appears only in first prompt; identity and recall checks separate. Timeout
prevents resume, wrong recall fails despite matching ID, no automatic retry. Raw failed
traces stay ignored locally. No history/auth reads; native toy history intentionally
persists. Scope remains two bounded model turns with no-edit controls.

Synthetic4tests/28assertions pass both runtimes; final default JVM/BB each
**378 tests / 8,366 assertions**, zero failures/errors. Both disabled entrypoints skip.
Existing JVM nREPL pure launch/prompt checks passed without process reload.
BB native at03:35Z passed1test/18assertions: two completed turns, same observed ID,
different PIDs, token recalled without reseeding, closed children/empty cwd. See
LIVE-TESTS.md for curated IDs/settings. Usage/cost/model observation unknown; no claim
of broader durability, JVM native resume, controls or descendants. Prior initial
Codex failure stays unclassified. Caller direct review; no delegated/Due work. Branch
native-continuation-controls checkpoint committed/pushed, source bundle refreshed.


## Babashka Claude native interrupt and reuse — October 12, 2026

Separate opt-in two-turn group: observed session and root partial on pending result
before typed control, then correlated acknowledgment plus scoped root terminal before
marker reuse. The original terminal remains failed/error_during_execution, not locally
relabeled. Ack-only timeout prevents reuse, early completion is not-exercised failure,
no automatic retry. Safe/tools[]/dontAsk/strict MCP/no persistence/no-edit inputs remain.
Four harness tests/30assertions cover those boundaries with invented owned children.
Existing bounded side-draining wait shared by managed/control harnesses.

Final JVM/BB default suites each **382 tests / 8,396 assertions**, zero failures/errors;
both disabled control entrypoints skip. Existing JVM nREPL load/gate passed without
process reload. Targeted BB native03:40Z passed1test/14assertions, two model turns,
partial/written/acknowledged/root error terminal then same-session marker completion
at index1, stopped child/empty cwd. LIVE-TESTS.md records IDs and limits. This establishes
that text-control subset, not tools/permissions/steering/descendants or JVM native
controls. Earlier Codex one-shot failure still unknown. Caller direct validation,
no Due/delegated/other-provider review claimed; four Claude turns this batch, no retry.
Commit/push Claude continuation/control checkpoint and merge coherent green milestone
into main; new native-codex-controls branch, local tests gate/no Actions usage.


## JVM Codex native steer and reuse — October 12, 2026

Separate exact-opt-in group: two turn starts/one steer input on owned ephemeral
read-only/never thread, disabled web/multi_agent and low effort. Observe pending active
turn/root partial, steer with fresh marker absent from original prompt, require captured
turn acknowledgment plus scoped completed final marker before same-thread/distinct-turn
reuse. The Rust reference documents delivery at an item boundary; counting limited to
800 lines. Request counts do not guarantee billing limits. Elixir pinned source lacks
a corresponding steer path. No delegation/Due execution/other-provider review claimed.

Six synthetic tests/46assertions cover false-success/timeout/rejection/early completion
and no retry/fallback. Shared peer extensions preserve existing default behavior.
Initial JVM388/8442 passed; BB had one EOFException in older Claude rejection test:
peer stopped before input-log JSON completed. Final diff inspection found the first edit matched the analogous fresh-ID assertion,
leaving resume unchanged; corrected both upper-bound checks to count physical records
without parsing incomplete JSON. No production behavior changed.
Renamed helper shadowing clojure.core/methods. Final JVM/BB each
**388 tests / 8,442 assertions**, zero failures/errors. Disabled entrypoints skip on both;
existing JVM nREPL source load/disabled gate/prompt verified without process reload.

Targeted JVM03:52Z passed1test/19assertions: active partial, written/matching steer ack,
scoped completed exact random marker, same-thread/new-turn fixed marker, child stopped,
cwd empty. LIVE-TESTS.md records curated IDs/settings. Two turn starts plus one steering
input, no retry, model/usage/cost unprojected/unknown. This native subset leaves BB
control parity, interrupt/approvals/queues/descendants unverified. Prior one-shot Codex
failure remains unexplained. Docs/source bundle and checkpoint on native-codex-controls
(base/main3c8fa96) saved to private origin; no Actions usage or premature unified facade.


## Babashka Codex native interruption and reuse — October 12, 2026

Separate gated two-turn-start probe captures observed active partial/thread/turn ID,
checks local write and correlated RPC ack separately, requires matching root native
and projected interrupted terminal before same-thread/distinct-turn marker reuse.
A completed/failed terminal after ack fails without reuse; early completion is
not-exercised, preserving its original settled result in local failure diagnostics.
No retry/queue/start fallback or host cleanup relabeled native interruption. Shared
bounded Codex harness waits/prompt do not change the public or production interface.

Seven new synthetic tests/56assertions cover those boundaries and wrong reuse marker.
Fixture terminal_status override preserves defaults. Focused BB13/102 passed; final
JVM/BB each **395 tests / 8,498 assertions**, zero failures/errors. Both disabled
entrypoints skip; existing JVM nREPL load/disabled gate passed without process reload.
No observed failures this chunk, prior fixture log-race correction remains green.
Caller direct reference/implementation review, no Due/delegated/other-provider review.

New targeted BB native04:05Z passed1test/18assertions, two turn starts/no retry: active
partial, written/correlated ack/captured target, matching root interrupted terminal,
same-thread/new-turn exact marker completion, stopped child/empty cwd. LIVE-TESTS.md
records IDs/settings. Native model/usage/cost unknown. Evidence is limited to BB text
interrupt/reuse; JVM interrupt, BB steer, approvals, queue consumption, full settings
and descendant cleanup remain separate. Earlier Codex failure remains unexplained.
Commit/private push and local-green Codex controls milestone merge/main push, followed
by native-codex-queues branch; merge tree matches tested tree, no Actions usage.


## Owned idle queue probe and native limitations — October 12, 2026

Added separate exact-opt-in stage-aware receipt/list/selected start/scoped marker/
removal probe, one fresh owned submission and at most one explicit queued start.
No fallback/retry/daemon discovery; default/CI remains synthetic. Initial fixtures
7/56 passed/default402/8554 each. JVM04:20Z native failed add: RPC-32600 rejects
queued submissions on ephemeral threads. Stopped child/empty cwd, no explicit start;
paid runner1/20 with13failures. Raw evidence local ignored, LIVE-TESTS.md records IDs.

Investigated exact error; changed only queue group to fresh non-ephemeral toy thread
(history may persist; no manual auth/history reads/deletion). Fixed misleading report
of client-ID match on RPC rejection to compare actual native echo. Fixture-tested wire
intent. Deliberate new JVM04:25Z accepted receipt/client echo but first listing was
empty/count0/cursor nil, failing queue-before acceptance.1test/21assertions with
10failures, no explicit queued start; stopped child/empty cwd. Receipt has no state
explaining disappearance. Model activity/usage/cost/delivery/completion unknown; no
third run. Automatic consumption is only a hypothesis. No Due/delegated/model review.

Original drain discarded unsolicited notifications, limiting both initial traces.
Final bounded drain retains raw notifications/queue hints locally; fixtures verify
retention, no native run of this recorder yet. Final7harness tests/61assertions; JVM/BB
**402 tests / 8,559 assertions**, zero failures/errors. Both disabled runners skip;
existing JVM nREPL pure gate/opt-in/persistence intent verified without process reload.
Paid native selected-start group remains failing/unverified; keep queue branch unmerged.
Source docs/ZIP/checkpoint on native-codex-queues (base29237d9) saved privately. Next
bounded handler/notification investigation, no unchanged paid repeat before05:25Z.
Earlier one-shot Codex failure remains unclassified. No Actions use/public publication.


## Native automatic idle queue-consumption observation — October 12, 2026

Version-aligned release source explains queue/add waking idle loaded thread and deleting
submission upon successful automatic start; previous guessed handler paths404 were
resolved using tag directory/tree index, not treated as missing release. Tagrust-v0.162.0/
treec1382380de69521303b416720a52f42d51af6248; actual CLI0.162.0. Official OpenAI docs
cover general lifecycle only; experimental source references in LIVE-TESTS.md. No
source/binary identity beyond version alignment is claimed; earlier dropped events
cannot be reconstructed. No Due delegation/comparison/independent provider review.

Separate exact-opt-in fresh-owned-thread observation harness, one queued toy marker,
no explicit start/steer/replacement, pre-ack event retention and local message lease,
matching-thread start/same-turn final/completed marker then empty queue. Bounded waits/
frame count/cleanup, persistent native toy history permitted, raw traces local-only even
on success. Fixture automatic modes default-preserving;4tests/28assertions cover wrong
marker, missing start, foreign thread, receipt-only timeout and retained success events.
Final JVM/BB **406 tests / 8,587 assertions**, zero failures/errors; both opt-out entrypoints
skip, existing JVM nREPL load/gate pass without process reset. No test failures.

One new BB native04:44Z passed1test/12assertions, receipt/unsolicited start/scoped exact
marker completion/post-terminal empty queue/stopped child/empty cwd. Curated IDs in
LIVE-TESTS.md; raw trace ignored/local, model/usage/cost unprojected. Native subset is BB
idle auto-consumption, not JVM parity or mid-turn/selected start/mutations/approvals/
descendants. Earlier explicit-idle probe still fails its pre-start listing assumption;
ephemeral rejection remains a native restriction and one-shot Codex failure unexplained.
Commit/private push on native-codex-queues, milestone active/unmerged; docs/source ZIP
refreshed. Next mid-turn queue/interrupt/remaining-item selected-start probe, no unchanged
native repeat before05:44Z; no Actions usage or public publication.


## Native mid-turn queue, interrupt and selected consumption — October 12, 2026

Added exact-opt-in bounded group: active partial, enqueue/list exact input, correlated
interrupt acknowledgment/matching interrupted root, retained pending listing, explicit
selected start/distinct scoped completed marker and empty queue. Two starts, one enqueue,
one interrupt; no early-completion success, fallback/retry or public API changes. Existing
fixture modes suffice. Four tests/65assertions cover sequence/target/raw terminal evidence,
missing listings, RPC rejection, ack-only timeout, wrong root status/answer and early
completion without mutation. Default JVM/BB each **410 tests / 8,652 assertions**, zero
failures/errors. Both disabled live entrypoints skip; existing JVM nREPL helper load and
disabled gate verified. Test helper renamed to avoid clojure.core/methods shadow warning;
final focused BB fixtures pass, final JVM suite checks matching terminal retention.
No Due delegation/comparison/independent provider review claimed.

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

Checkpoint/private push, coherent queue subset milestone merge with merge commit/main
push, then native-queue-mutations branch. Merge tree must match tested checkpoint tree;
full queue/runtime/parameter/approval/descendant completeness is not a merge claim.
Source bundle/reference refreshed, ignored raw trace excluded.


## Native interrupted queue mutation effects — October 12, 2026

Separate exact-opt-in group after matching native interruption: three inputs, complete
initial listing, one replacement/fresh content listing, explicit reorder/fresh order and
content listing, three true deletions/fresh empty listing. Watch owned unsolicited turns
while awaiting replies; bounded observation/cleanup/local raw evidence. No receipt-only
effect inference, selected start/retry/consumption claim or public API changes. Existing
fixture modes suffice. Four tests/54assertions include gates, native-shaped effects,
rejected mutations, receipt without listed effect, false deletion and unexpected starts.
Initial focused fixtures passed; relaxed an overly strict single-add count to the true
three-input bound because unsolicited notification can race RPC replies before detection.
No observed test failures. Default JVM/BB each **414 tests / 8,706 assertions**, zero
failures/errors; final focused JVM/BB each4/54 pass. Both opt-out entrypoints skip, existing
JVM nREPL load/gate verified without process reload.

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

Verified checkpoint/private push, coherent mutation subset merge commit/main push,
then native-queue-selection branch. Merge tree must match tested checkpoint tree.
Docs/reference/source ZIP refreshed, raw traces excluded.


## Non-head selected queued input and automatic remainder — October 12, 2026

Separate exact-gated fresh-owned-thread probe: matching active interruption, two exact
listed marker inputs, explicit second-ID start/scoped completed second marker, then
sole distinct matching-thread automatic start/final first marker/completed root/empty
queue. Capture pre-ack/managed side messages and replay after selected ID resolves;
drain before connection lease handover. Two explicit starts/two submissions/one interrupt,
three expected roots, no fallback/retry/general adoption API. New opt-in fixture tail
setting preserves defaults and emits remainder either before or after selected reply.
Four tests/60assertions cover exact selector and both answers/retention, wrong answers,
wrong remaining terminal, extra turn, leftover input and missing/foreign starts. Initial
helper parse failed for one missing closing delimiter; fixed before execution/native
calls. Focused BB4/60 passed, default JVM/BB **418 tests / 8,766 assertions**, zero failures/
errors. Both disabled entrypoints skip; Python compile and existing JVM nREPL load/gate
pass without process reload. Native proof separate from fixtures.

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

Verified checkpoint/private push, coherent non-head-selection merge commit/main push,
then native-turn-options branch. Tested merge tree must equal checkpoint tree; source
bundle/reference refreshed, raw traces excluded.


## Managed turn model, effort and summary parameters — October 12, 2026

Added optional closed turn/start model/effort/summary map and pure params while preserving
legacy arity. Native nullable fields/exact omission/null/string domain verified from
0.162.0 schema; model includes empty string, effort accepts nonempty future/whitespace
strings rather than invented enum, summary closed set. Local NUL guard/documentation,
indexed errors without values, no invalid lease/RPC/worker admission or native adoption
claim. Pinned Rust8af7cfb typed model/effort/raw extras and Elixir5a886b5 exec-only model/
config guides inspected read-only; no app-server counterpart invented for Elixir. No
new live provider calls or Due delegation/comparison/independent model review.

Five focused fixtures/94assertions passed. Initial full JVM/BB each423/8860 had7failures/
0errors: legacy start! delegated to its redefined Var at arity4 inside older three-arity
fixtures, causing ArityException. Preserved those fixtures and corrected legacy call to
pure mapping/launch directly. Final repaired JVM/BB each **423 tests / 8,860 assertions**, zero failures/errors. Existing JVM nREPL
narrow turn namespace refresh/pure null/effort/summary mapping passed; process marker/
namespace not reloaded. Latest paid batch remains05:27Z, no repeat this chunk. Core/public
API and optional Malli unchanged. Checkpoint/private push, branch native-turn-options
active pending next outputSchema slice; no main merge. Docs/source bundle refreshed.


## Managed turn outputSchema mapping — October 12, 2026

Added literal JSON-compatible :output-schema -> outputSchema using existing JSON data
predicate before lease/RPC/worker; preserve false/true/null/absence/nested string-keyed
extension data and finite numbers, reject records/non-JSON/nonfinite/ratio/keyword keys
with bounded errors. No schema-file load, coercion, automatic answer validator or native
semantic/adoption claim. Pinned Rust Value setter versus Elixir exec file-path distinction
and installed0.162.0 definition inspected read-only. Core/public API/Malli unchanged.

Five new focused BB tests/73assertions pass, including byte-counted exact1MiB acceptance,
oversize no-write/waiter+lease release/reuse, and close/snapshot during schema encoding
without request transmission/stopped child. Real wire schema/false/null/absence/combined
options/legacy reuse and unchanged plain answer prove request validation is separate from
answer checking. Prior invalid-options case updated now the field is supported. Full
JVM/BB each **428 tests / 8,933 assertions**, zero failures/errors; no observed failures.
Existing JVM nREPL narrow turn refresh/pure false+null mapping passes without process
reload. No paid batch/Due delegation/model comparison/independent provider review; latest
native05:27Z unchanged. Verified checkpoint/private push on native-turn-options, milestone
open/no main merge; docs/source ZIP refreshed, raw traces excluded. Next cwd/tier fields.


## Managed turn cwd and sticky/per-turn service tiers — October 12, 2026

Added nullable exact-string cwd/serviceTier/serviceTierForTurn mappings preserving
relative/empty/whitespace/future values and omission/null. Native descriptions distinguish
sticky cwd/thread tier from start-only per-turn tier; no merged fields, local reset,
path normalization/creation or observed adoption/cost inference. Pinned Rust cwd/raw
extras and Elixir exec --cd/Config process cwd inspected read-only; public core/Malli
unchanged and no reference/provider/Due/model comparison/independent review execution.

Three focused BB tests/96assertions pass; exact wire/retained intent with model/schema,
nullable/legacy sequential reuse without injected resets, invalid aliases/values before
lease/RPC/worker, and actual child cwd/PID unchanged through synthetic fixture/cwd query.
That explicit diagnostic is not a native RPC or evidence of native workspace adoption.
Full JVM/BB each **431 tests / 9,029 assertions**, zero failures/errors. Python fixture
compile and existing JVM nREPL narrow turn refresh/pure mapping pass without process
reload. No observed failures/paid calls; latest native05:27Z unchanged. Checkpoint/private
push on active native-turn-options, no main merge; docs/source ZIP refreshed. Next
approval policy/reviewer with shared validation and preserved thread compatibility.


## Managed approval policy and reviewer parameters — October 12, 2026

Added nullable approvalPolicy/approvalsReviewer intent on turns, exact granular boolean
flags/optional absence/false and legacy reviewer spelling. Extracted existing thread
predicate verbatim/shared reviewer set, preserving thread input shapes/indexed errors/
nil rejection while turn null remains valid. Pinned Rust/Elixir and native0.162.0
AskForApproval/ApprovalsReviewer inspected read-only. No policy normalization/default,
automatic command response/local authorization/grant inference, core/Malli change or
provider/auto-review/delegation/A-B/independent review execution.

Four BB focused tests/85assertions passed. Shared domains/request nullability, invalid
pre-admission errors, exact real flags/reviewer/null/legacy wire, explicit scoped decline
separate from never/auto_review requested intent, and remaining pending approval expiry
at root terminal. Synthetic requests do not prove native reviewer behavior. Full JVM/BB
each **435 tests / 9,114 assertions**, zero failures/errors; no observed failures. Existing
JVM nREPL narrow policy/thread/turn refresh/pure mappings passed without process reload.
No paid batch; latest native05:27Z unchanged. Verified checkpoint/private push on active
native-turn-options, no main merge; docs/source ZIP refreshed. Next permissions/inline
sandbox policy with explicit conflict/subset semantics.


## Managed turn permission selections — checkpoint67

Native0.162.0 release-tag turn_processor.rs confirms permissions/sandboxPolicy conflict
only when both are non-null; generated tagged sandbox schema and pinned Rust/Elixir
transport boundaries inspected. Pure local subset validation forwards exact JSON fields,
no profile lookup, normalization/defaults or effective permission inference. Five new BB
fixture tests/99assertions pass, including exact all-variant wire/current/legacy reuse,
null/conflict/invalid pre-admission errors, oversize/no-write lease release/reuse and
close during encoding/no-write/stopped child. One initial missing test delimiter fixed
before focused execution. Existing JVM nREPL narrow policy/turn refresh/pure mapping
passed without process reload. Full JVM/BB each **440 tests / 9,213 assertions**, zero
failures/errors. No new paid/native parameter
probe; latest paid remains2026-10-13T05:27Z. Direct caller review only; independent
provider review remains unclaimed. Earlier native failures/coverage limits unchanged.


## Managed turn disabled plugin IDs — checkpoint68

Inspected installed0.162.0 schema, release-tag turn handler and pinned Rust/Elixir
transport boundaries. Nullable vector mapping preserves exact selection/duplicates/
empty/null/omission; native preservation/clear semantics remain requested intent.
Five focused BB tests/55assertions pass: pure domains/pre-admission rejection, actual
synthetic child frames/current+legacy reuse, oversize/no-write lease release/reuse and
close during encoding/no-write/stopped child. JVM existing nREPL narrow turn refresh
and pure mapping assertions passed without process reload. Full JVM/BB each
**445 tests / 9,268 assertions**, zero failures/errors.
No observed failures or paid calls; latest paid remains2026-10-13T05:27Z. No native
plugin adoption/enforcement or independent model review claim. Audit records all27
native fields (12 optional mappings,2 owned,13 pending contracts) with no arbitrary
managed parameter escape hatch; prior evidence and unresolved failures unchanged.


## Managed turn runtime workspace roots — checkpoint69

Extracted sandbox absolute-root/vector validation into internal.codex-path without
changing accepted policy domain, added nullable runtimeWorkspaceRoots mapping. Inspected
native0.162.0 schema/environment handler and pinned wrapper transport boundaries; cwd+
roots accepted, explicit native environments own their roots, top-level roots remain
compatibility inputs for default environments. No local roots/cwd mutation or permission
inference. New focused BB5tests/81assertions and existing sandbox5tests/99assertions pass,
covering shared domains/nested-null distinction, invalid pre-admission values, exact
combined/legacy wire, []/null/omission, distinct sandbox lists/unchanged child cwd,
oversize/no-write release/reuse and encoding-close/no-write/stopped child. Existing JVM
nREPL narrow path/policy/turn refresh and pure assertions passed without process reload.
Full JVM/BB each **450 tests / 9,349 assertions**, zero failures/errors.
No observed failures or paid calls; latest native remains05:27Z.
Native workspace effectiveness/remaining contracts and earlier failure records unchanged.


## Managed caller message ID and trigger — checkpoint70

Native0.162.0 nullable string schema/handler and pinned wrapper boundaries inspected.
Five focused BBtests/73assertions pass: exact non-UUID/future/empty/null/omission domains,
indexed rejection before admission, combined/current/legacy wire, caller ID independent
of observed native turn identity, unrelated terminal filtering/foreign connection
rejection/no write, oversized metadata/release/reuse and encoding-close/no-write/stopped
child. Existing JVM nREPL narrow turn refresh/pure literal+null assertions pass without
process reload. Full JVM/BB each **455 tests / 9,422 assertions**, zero failures/errors.
No observed failures/paid call/native metadata
adoption/replay/classification claim. Current27-field audit now15optional/2owned/10pending;
previous runtime/parameter/approval/descendant/failure records unchanged. Direct caller
review only; no independent model review claim. Latest native batch remains05:27Z.


## Managed additional context — checkpoint71

Native0.162.0 schema/map_additional_context and pinned wrapper boundaries inspected.
Closed client-supported plain source->kind/value maps preserve literal JSON strings,
kind tags, empty/null/omitted presence; no local root prompt injection/trust/grants.
Five focused BBtests/62assertions pass for domains/pre-admission errors/actual combined
and legacy wire/unchanged root prompt/oversize lease release+reuse/encoding-close no-write
and stopped child. JVM existing nREPL narrow turn refresh/pure context+input assertions
passed without process reload. Full JVM/BB each **460 tests / 9,484 assertions**, zero
failures/errors. No observed failures/paid calls or
native context-effect claim; latest native remains05:27Z. Field audit16optional/2owned/
9pending out of27; previous native/runtime/approval/descendant/failure limits unchanged.
Direct caller review only; independent model review unclaimed.


## Managed ResponsesAPI client metadata — checkpoint72

Read0.162.0 release-tag responses_metadata.rs/turn_metadata.rs/client.rs and resolved
36 native reserved keys plus2documented local specialized exclusions. Distinguish native
config ASCII/count/value validation from app-server reserved-only filtering; preserve
ordinary exact JSON string map under responsesapiClientMetadata, no local flattening.
Five focused BBtests/96assertions pass malformed/reserved/specialized pre-admission errors,
config-limit separation, actual combined/current/legacy nested wire/unchanged prompt,
null/empty/omission, oversize release+reuse and encoding-close/no-write/stopped child.
Existing JVM nREPL narrow metadata/turn refresh/pure mapping+rejection assertions pass
without process reload. Full JVM/BB each **465 tests / 9,580 assertions**, zero failures/
errors. No observed failures or paid/native
metadata/reviewer/Guardian test; latest native remains05:27Z. Native configuration/
execution setting precedence is source evidence, not observed adoption; managed frames
are not HTTP/ws capture.17optional/2owned/8pending fields; earlier limitations unchanged.
Direct caller review only; no independent provider review or Due finding claim.


## Managed collaboration mode — checkpoint73

Inspected0.162.0 schema/handler normalization/core world-state collaboration instructions
and pinned wrapper boundaries. Nullable exact typed mode/settings request, supported
plan/default, required model, optional nullable effort/instructions; native defaults/
precedence/catalog overrides remain server-owned. Five focused BBtests/76assertions pass
supported domain/presence, malformed pre-admission errors, real combined/current+legacy
wire/different top-level model-effort/unchanged root prompt/no instruction injection,
oversize release+reuse and encoding-close/no-write/stopped child. Existing JVM nREPL
narrow turn refresh/pure nested-null+top-model assertions pass without process reload.
Full JVM/BB each **470 tests / 9,656 assertions**, zero failures/errors.
No failures/paid/native mode/model/tool/delegation probe, latest
native05:27Z.18optional/2owned/7pending native fields; earlier limits/failures unchanged.
Direct caller review only; independent provider review/Due finding unclaimed.


## Managed environment vector — checkpoint74

Read0.162.0 request helper/core ID validator/LegacyAppPathString and wrapper boundaries.
Raw literal mapping preserves foreign path strings/order/roots/nested absence/null;
known-ID/path interpretation/native defaults/dedup/byte validation are server-owned.
Duplicate environment IDs reject locally; shape success does not establish absolute
path acceptance or environment access. Initial alias fixture incorrectly targeted valid
:environments keyword, producing1error on intentionally nil connection; corrected test.
Final focused BB5tests/70assertions pass domains/malformed+duplicate pre-admission errors,
actual nested combined/current+legacy/empty/null/omission wire/unchanged input+child cwd,
oversize release+reuse and encoding-close/no-write/stopped child. Existing JVM nREPL
narrow turn refresh/pure vector assertions passed without process reload. Full JVM/BB
each **475 tests / 9,726 assertions**, zero failures/errors. No unresolved failures/paid/
native environment/path/remote test; latest05:27Z.
19optional/2owned/6pending fields; earlier limits/failure records unchanged. Direct caller
review only; no independent provider review or Due finding claim.


## Managed parent/root attribution — checkpoint75

Inspected native0.162.0 schema/start-only/core lineage and setter behavior plus pinned
wrapper boundaries. Nullable exact independent strings, no derived IDs/pairing/ancestry
proof; parent presence has native subagent admission semantics, not local authority.
Six focused BBtests/79assertions and Python fixture compile pass. Optional synthetic
root_turn_id config supplies distinct provider root in normal ack/terminal while default
frames unchanged; tests confirm requested other-turn does not replace actual turn target,
unrelated terminals ignored/foreign ownership rejected, current+legacy/null/empty/omission
wire, independent fields, invalid admission, oversize release+reuse and encoding-close/
no-write/stopped child. JVM existing nREPL narrow turn refresh/pure parent+null-root
assertions passed without process reload. Full JVM/BB each **481 tests / 9,805 assertions**,
zero failures/errors. No observed failures/
paid/native lineage/delegation probe; latest native05:27Z.21optional/2owned/4pending fields,
previous limits/failure records unchanged. Direct caller review only, no model review/Due
finding claim. Synthetic raw roots do not establish native causal ancestry.


## Deprecated managed compatibility fields — checkpoint76

Inspected0.162.0 schema/turn handler/core config/thread+step settings and pinned wrapper
boundaries. multi_agent_mode unconsumed; personality stored as setting intent while
schema disclaims style selection. Current declared schema subset rejects lower-level
legacy none alias rather than translating it. Shared personality enum preserves thread
nil rejection/domain. Five focused BBtests/83assertions pass domains/pre-admission errors,
exact mixed/current+legacy/null/omission wire/no inferred effort-ultra/instructions,
unchanged prompt/oversize release+reuse/encoding-close no-write+stopped child. Existing
JVM nREPL narrow policy/thread/turn refresh/pure assertions passed without process reload.
Full JVM/BB each **486 tests / 9,888 assertions**, zero failures/errors.
No observed failures/paid/style/model/delegation experiment; native
latest05:27Z.23optional/2owned/2pending fields; earlier coverage/failure records unchanged.
Direct caller review only; independent provider review/Due finding unclaimed.


## Managed program intent and final input audit — checkpoint77

Inspected0.162.0 API/core enum conversion/on_start/provider-auth policy and toolOutput
alternate-input handler plus pinned wrapper boundaries.24optional text mappings/2owned/
1explicit alternate-input field; no claim of full native effects. Native toolOutput has
unset call IDs and conflicts with text, not a correlated callback acknowledgment.
Experimental annotations identified across prior mappings; default fixture acceptance
is not native capability proof, local admission hardening scheduled next. Program wire
fixtures explicitly initialize experimentalApi. Six focused BBtests/64assertions pass
domains/malformed pre-admission cases, exact combined/current+legacy/null/omission wire/
unchanged settings, toolOutput alias/null/non-null rejection, combined oversize release+
reuse and encoding-close no-write+stopped child. Existing JVM nREPL narrow turn refresh/
pure enum-null assertions pass without process reload. Full JVM/BB each
**492 tests / 9,952 assertions**, zero failures/errors. No failures/
paid/program/provider/model/tool/access test; latest native05:27Z. Earlier limits/failure
records unchanged. Direct caller review only, independent provider review/Due finding
unclaimed. Native provider/auth policy may ignore/forward/reject intent; no grant inference.


## Managed experimental capability admission — checkpoint78

Read0.162.0 trait/derive/official gate tests. Source-aligned detection8 direct markers+
granular variant: Some(empty) requires opt-in, null/omission stable; schemas not scanned.
Pre-lease/RPC/worker and final locked write checks; no auto-enable/reinitialize/fallback.
Explicit synthetic opt-in added only where intended, stable helpers unchanged. Extra
new test delimiter corrected before focused execution. Focused BB6tests/94assertions
pass markers/false-null-absent cap no side effects/reuse/stable+null+legacy/true empty
admission/closed readiness/encoding capability race no-write+RPC abandon+lease release.
Initial full JVM/BB each498tests/10033assertions had1error: named-profile sandbox fixture
missing opt-in; setup corrected, guard retained. Focused sandbox5tests/99assertions pass.
Final full JVM/BB each **498 tests / 10,046 assertions**, zero failures/errors.
Existing JVM nREPL narrow experimental/turn refresh/pure
empty-null assertions pass without process reload. No paid/provider/model/tool/program
probe; latest native05:27Z. Internal capability mutation is synthetic only, not a public
reconfiguration API. Source guards not entitlement/effectiveness proof; previous limits/
failure records unchanged. Direct caller review, no independent model review/Due claim.


## Managed structured-answer harness and BB native validation — October 13

Five synthetic tests/61assertions validate exact gate/no launch, full JSON consumption,
nonce/integer/required/no-extra contract, scoped final identity, exact schema/control
wire, raw evidence retention, rejection/timeout/missing answer/native failed terminal/
unexpected-action failure and no fallback. Initial BB5/60 had4failures from undersized
PushbackReader and raw-string versus managed keyword frame access; repaired harness,
then focused5/60/full JVM+BB503/10106 passed. Native BB one turn at10:20Z passed1/12,
matching completed thread/turn/final random-marker JSON, no observed actions/stopped
child/empty cwd. Raw ignored artifact and bounds in LIVE-TESTS.md. Native creation reply
reports gpt-6-astra; curated observed-thread-settings projection and one fixture assertion
added afterward, no paid repeat. Final JVM/BB each **503 tests / 10,107 assertions**, zero
failures/errors. Python fixture compile/disabled entrypoints/JVM nREPL exact JSON and
trailing-document checker pass without process reload. Source confirmed shell/apps/
multi_agent controls; no universal tool-disable claim or MCP audit. Requested settings
remain distinct from observed thread config and unknown effective generation/usage/cost.
Version0.162.0 check exit0 warned alias creation not permitted; no mutation/retry. Due
policy read, no delegation/A-B/independent provider review/Due findings claim. Local gate,
private checkpoint609a2b9/milestone merge4207b99 (identical tested tree), both pushed;
active next native-runtime-parity tracked/pushed. Broader runtime/settings/approvals/descendants and
original native failures remain explicit. Raw trace/source scratch never stage/upload.


## BB native steer/reuse parity and success evidence — October 13

Expanded steer harness to retain available stages/side observations on both success
and failure, requested/reported thread settings, early failure snapshots and explicit
reuse acknowledgment/native terminal matching.2048 observation guard, prior wait bounds,
no third start/retry/fallback. Baseline BB6/46 and JVM503/10107 passed; new test source
missing one delimiter repaired before execution. Expanded BB7/64 and JVM/BB504/10125
passed. Disabled groups skip; existing JVM nREPL gate/marker checks passed without
process reload. Native BB10:32Z one group/22assertions passed active partial/steer ack/
scoped exact marker effect/same-thread distinct acknowledged completed reuse/stopped
child/empty cwd. Two explicit starts/one input may include additional generation.
Raw25records local ignored codex-steer-fea3d382-051a-4e6a-b798-53ebadd2d526.edn.
Thread reply gpt-6-astra/openai/low/never/readOnly network false/default tier reports
inherited auto_review; no retained request frame but full wire/reviewer-execution proof
unavailable. Future runs now pin user via factory; fixture-only added assertion, no paid
repeat/native reviewer validation. Final JVM/BB **504 tests / 10,126 assertions**, zero
failures/errors. NATIVE-COVERAGE.md distinguishes runtime subsets/open gaps. Source
version0.162.0; PATH-alias warning exit0, no mutation/retry. Effective generation model/
usage/cost unknown. No Due delegation/comparison/review findings claimed. Milestone stays
open on private native-runtime-parity; local checks gate merges. Original queue-selected/
one-shot failures and approval/tool/descendant/full-parameter limits remain explicit.


## JVM Codex interrupt parity and success evidence — October 13

Interrupt harness now retains success/failure stage and bounded after-control side
observations, requested/reported thread config, current-operation failure snapshot,
explicit user reviewer plan and exact reuse start/native completed ID agreement.
Expanded10synthetic tests/76assertions cover success diagnostics, plan, false interrupted
terminals, ack-only timeout/RPC rejection/early completion, wrong/failed reuse/no third
start and observation overflow capped2048 plus failure summaries. JVM/BB each **507 tests /
10,146 assertions**, zero failures/errors; no initial failures. Disabled entrypoints/
existing JVM nREPL narrow load/pin/gate pass without process reload. Native CLI0.162.0
version exit0 PATH-alias permission warning, no mutation/retry.

One authorized JVM native10:45Z group passed1test/22assertions, active partial/correlated
interrupt acknowledgment/matching native interrupted terminal before distinct same-thread
acknowledged completed marker reuse/stopped child/empty cwd. Two starts/one interrupt,
no retry. Thread01a134de-4819-7911-9427-be6bf2102ac1, interrupted
01a134de-49e5-7153-b249-eb6310b2b668, reuse01a134de-5aaf-7600-8bb9-cabc2a197667.
Raw19records ignored codex-interrupt-b42ea0d9-d716-405c-bb74-34e9654843d6.edn.
Reports thread gpt-6-astra/openai/low/never/user/readOnly network false/default tier;
requested/reported reviewer selection is not reviewer execution/approval behavior proof.
Effective generation model/usage/cost unknown. Active-phase side draining and managed
projection are not full wire capture or tool/descendant interruption proof. No Due
execution/A-B/independent provider review claimed or native failure relabeled Due finding.
Private milestone remains open for core Claude JVM gaps; local checks gate merge, prior
unexplained one-shot/failed idle-selected queue assumptions stay explicit.


## JVM Claude close/resume recall and retained success evidence — October 13

Continuation helper now requires root success/exact token/observed identity/stopped
first child before resume, and matching observed session/distinct positive PIDs for
aggregate success. Success/failure per-child open/result/close stages, bounded side
observations, requested settings/prompts, reported init fields and raw terminal usage/
modelUsage/cost retained. Launch failure, identical reported PIDs and2048-observation
limit fixtures reject with no retry/extra child; guard plus bounded failure summaries.
BB7/51 and intermediate full JVM/BB510/10169 passed. Added presence fixture metadata;
first BB8/56 had1failure Double versus BigDecimal expectation, corrected expected value
only. Final BB8/56/full JVM/BB **511 tests / 10,174 assertions**, zero failures/errors.
Python compile/disabled entrypoints/existing JVM nREPL helper/gate/prompt checks pass
without process reload; Claude2.1.296 read-only version exit0. Ad-hoc inspection regex
argument corrected without native activity.

JVM native11:03Z1test/21assertions passed: session1bcb0f06-e0ad-4983-9a6a-fcdb824376ef,
PIDs33596/34027 closed/stopped, exact recall with token omitted from second prompt,
root successes/index0/event-count2 per child, cwd empty. Two turns/no retry. Raw10records
ignored claude-continuation-26e76e55-909a-46a3-99f8-344e71be9703.edn. Requested haiku;
init reports claude-haiku-5-5/dontAsk/version2.1.296. Native usage/modelUsage/total_cost_usd
fields retained exactly; costs0.00049565 then0.00064546, resumed modelUsage aggregate
4 input/86 output differs from resumed usage2 input/43 output. No summed cost/counters,
normalized/effective model or invoice equivalence claim. Native toy history persists,
no manual auth/history reads/deletion. Managed observation is not full wire capture,
long-term durability/approval/tool/descendant proof. No Due delegation/comparison/review
findings claimed. Private milestone stays open for JVM Claude interrupt, local checks
merge gate and older Codex failures remain explicit.


## JVM Claude control parity and strict settlement acceptance — October 13

Control probe now requires written/correlated captured target ack, scoped failed native
root error_during_execution/is_error true before same-connection/session next-index
root-success marker reuse. Reject natural success/other error subtype, launch failure,
recorder overflow or bad reuse without retry/third turn. Local index is managed state,
not expected native turn ID. Success/failure stages/bounded side frames/requested settings/
reported init/raw terminal metadata/current-op catch snapshot retained. BB6/59 and initial
JVM/BB513/10203 passed; added launch/wrong-reuse cases final BB8/70/full JVM/BB **515 tests /
10,214 assertions**, zero failures/errors. No initial failures. Optional fixture terminal
override leaves defaults intact. Python compile/disabled entrypoints/existing JVM nREPL
narrow helper/gate pass without process reload; Claude2.1.296 read-only version exit0.

JVM native11:19Z1test/22assertions passed active partial/correlated interrupt ack/scoped
root error settlement/same connection+session index1 completed exact marker/stopped child/
empty cwd. Session6bf703db-7729-4b1d-8cfc-9479332cf215/PID59957, two turns/one interrupt/
no retry. Raw17records ignored claude-control-8407a33e-5409-4ce5-8d97-659deb27e055.edn.
Requested haiku, reported init claude-haiku-5-5/dontAsk/version2.1.296. Native error reason
is opaque EDE diagnostic, not interruption-cause enum; raw failed status retained. Error
root reports zero usage/cost despite observed partial; no free generation/accounting
completeness claim. Reuse raw total_cost_usd0.0001396/usage/modelUsage preserved, no
normalization/invoice/effective identity inference. Core recall/controls runtime baseline
ready for common-contract work; native approvals/full parameters/queue parity/descendants/
structured-JVM/alternate toolOutput remain explicit. No Due delegation/comparison/review
findings claimed. Private checkpointb08d643/parity mergee4d8872 (identical tested tree) both pushed;
active next unified-session-contracts tracked/pushed. Local checks gate/no Actions; prior native
failures remain documented rather than reclassified success.


## Pure common managed opening envelope and optional Malli parity — October 13

Internal session-request validation/plan adds a closed ordinary-map provider/cwd/native
options envelope. Existing Claude spawn/Codex thread/start validators remain authoritative;
common-owned binary/cwd/argv reject in provider options. Original presence/literal paths/
false/config extensions retained, process command pinned, no session/ready/capability
facts invented. Bounded prefixed error paths/no original values or bulk native keys.
Four new default tests43assertions include guarded no-launch/RPC/write/worker behavior;
JVM/BB each **519 tests / 10,257 assertions**, zero failures/errors. Optional Malli both
runtimes **3 tests / 63 assertions**, separate counts, proves descriptor-derived envelope
shape/explainer parity and native semantic boundary without a core dependency or duplicate
native authority. JVM nREPL narrow planner load/exact request/false/no-session checks pass
without process reload. No initial failures or paid/provider/config/auth probes.
Due clean source76d33d410319d860425a2dd3609863a4ba5ca565 request/contracts/schema read-only;
closed/shape/semantic/offline boundaries referenced, not profile overlays/default/relative
path or runtime compatibility. No delegation/A-B/independent worker review or Due trial
finding claimed. Scope in UNIFIED-SESSIONS.md; private milestone remains open, local gate/
Actions quota/prior native limitations unchanged. Source bundle excludes raw scratch.


## Pure Codex initialization authority and opening intent — October 13

Extracted native initializer checks without domain/error changes; initialize! validates
before phase/RPC/write. Common optional closed initialization container retains exact
params/wait and requested capability absence/null/false, rejects Claude intent and exposes
only a planned stage. Direct records/extensions remain native input-domain compatible;
common params outer map is plain. Neither authority proves encoding/server compatibility.
Five new tests177assertions cover direct domains/errors/no mutation and four synthetic
peer invalid-then-valid exact handshakes plus bounded common errors/no-launch/write/worker.
Focused BB9tests220assertions pass; initial load extra delimiter corrected before execution.
Full JVM/BB each **524 tests / 10,434 assertions**, zero failures/errors; optional Malli
both **3 tests / 89 assertions** separate counts, expanded nested shape/explainer parity.
Existing JVM nREPL narrow authority/connection/planner reload and pure exact/null/false
intent checks pass without process namespace reload. No paid/provider CLI probes. No
Due runtime/worker/A-B/independent review claim; native coverage/prior failures unchanged.


## Pure executable selection and complete opening intent — October 13

Optional common binary preserves one exact nonblank NUL-free string and pinned provider
argv, with no lookup/shell expansion/normalization. Separate Codex thread wait lives beside
params, preserves bounded integer data, rejects Claude and never resets handshake budget.
Pure open-plan requires complete Codex setup while partial plan behavior is unchanged.
Three new tests113assertions cover literals/domains/ownership/bounded independent waits/
complete-vs-partial validation and no launch/RPC/write/worker/mutation/file-read guards.
Focused BB9tests217assertions passes; full JVM/BB each **527 tests / 10,547 assertions**,
zero failures/errors. Optional Malli both **3 tests / 121 assertions**, separate counts,
shape/explainer parity with provider/completeness semantics remaining in planner. Existing
JVM nREPL narrow planner reload/pure literal binary/separate waits/no-ready checks pass
without process reload. No initial failures/paid calls/native CLI probes. Inspected shared
stdio launch admission/native thread promise projection; actual opening/cleanup still later.
No Due runtime/worker/A-B/independent review claims; prior native limitations unchanged.


## Internal common owned opener/closer — October 13

Complete pure intent plus explicit cleanup wait validates pre-launch. Claude opens local
owned process only; Codex exact handshake + one acknowledged thread creation uses separate
budgets. Opaque handle/scoped opening facts on success; sanitized staged failure and honest
cleanup status on failure. Host close/repeated close awaits direct-child supervisor, no
native interrupt/descendant/remote-effect/persistence/generation promise. Unexpected failure
before a connection returns reports cleanup unavailable, not assumed no effects.
Seven new tests157assertions cover real synthetic provider success/exact frames/closure,
invalid no-launch, executable rejection, init/thread RPC/timeout/invalid IDs/EOF, serialization
cleanup, missing supervisor settlement and raw error/resource redaction. Fixture-only thread
hang sends an unrelated notification before withholding reply; no notification substitution.
Focused BB7/157 passed before/after the unknown cleanup-status refinement. Full JVM/BB each
**534 tests / 10,704 assertions**, zero failures/errors; optional Malli both **3 tests /
121 assertions** unchanged separate counts. Python compile/existing JVM nREPL narrow common
load/no-launch preflight/wrong-handle checks pass without process reload. No initial failures
or paid/provider CLI calls. Scope/remaining common snapshots/identity in UNIFIED-SESSIONS.md.
No Due runtime/worker/A-B/independent review claim; prior native failures/limits unchanged.


## Bounded shared snapshots and fact contracts — October 13

Snapshot reads current native managed state/identity under lock without frame consumption,
write or mutation; opening facts stay distinct. Requested ID never supplies observed ID.
Codex creation owner known; Claude queued init remains unknown until native managed binding.
2048-character native ID completion remains accepted; common observation over1024UTF-16 code
units is withheld with explicit reason/length rather than truncation. Shared plain closed
connection/opening/snapshot/cleanup shapes supply runtime predicates/nil-pass bounded checker/
optional Malli schemas; no core dependency or native semantic/state validator duplication.
Six new default tests initially156assertions, focused BB13/313 passed. Initial load delimiter
corrected before test execution. First full BB540/10860 passed; JVM540/10860 had1failure from
asynchronous startup notification arrival during full native snapshot equality assertion.
Fixed test to compare stable facts/monotonic unread count, retain no-send/no-consume guards;
no production relaxation. After that fix both full suites540/10862 and focused BB13/315 passed. Added sanitized
close cause projection/explicit nullable shape and rechecked relevant suites after this change.
Final focused BB13/317; final JVM/BB each **540 tests / 10,864
assertions**, zero failures/errors. Optional Malli both **4 tests / 238 assertions** separate
counts, tagged fact-shape/explainer parity. JVM nREPL narrow fact/common reload/pure checker/
wrong-handle assertions passed without process reload/resources. No paid/provider CLI calls,
no Due runtime/worker/A-B/independent review claim; prior native limits unchanged.


## Pure common managed text-turn planning — October 13

Closed literal prompt/native-options envelope maps on opaque owned provider context; no
caller identity/raw-input override. Claude supplied option container rejects even empty;
Codex existing24-field mapping preserves absent/null/false/literal JSON/conflicts. Pure
availability/thread/experimental/raw-write guards are extracted/shared with native admission;
existing control handover read-only. No message lease/RPC/write/worker/index/session adoption,
no readiness/delivery/completion reservation; native execution must recheck at admission.
Six new tests116assertions pass exact plans/no effects/current state/provider rejection,
all nine experimental empty/null cases both opt-ins, native guard domains/messages/errors,
foreign/busy/closed/raw-write/uncertain control/wrong handle/bounded diagnostics. Test record
renamed before JVM check; no initial failures. Focused BB6/116, final JVM/BB each **546 tests /
10,980 assertions**, zero failures/errors. Optional Malli both **5 tests / 300 assertions**
separate counts proves shape/explainer parity and native semantic boundary. Existing JVM
nREPL narrow guard/native/common reload/pure exact false-null/no-handle checks pass without
process reload/resources. No paid/provider CLI calls/Due runtime/worker/A-B/independent
review claim. Common actual turn operation/result/control facade follows separately.


## Internal common native turn execution adapter — October 13

Opaque OwnedTurn wraps one native starter after preflight; native admission rechecks current
ownership/state/capability/write guards. Claude2-arity and Codex absent3/explicit4 arities
preserved. Native promise identity is retained in explicitly native written/context-or-start/
result view, no manufactured universal ack/projection worker/timeout/retry/fallback. Raw native
errors/outcomes stay native; known immediate diagnostics bounded, unexpected start failure
sanitized with native-effects unknown/caller-owned session. No rollback claim for bookkeeping.
Seven tests146assertions verify gated pending root versus distinct original context/start,
exact input/start params/actual IDs/root success-error/reuse/overlap/closed rejection,
post-preflight closure/capability faults no input/lease/RPC, invalid operation/request no start,
raw exception redaction/no retry, native frame bound/no input/released stream/explicit different
reuse and preserved Claude local-index gap. Focused BB6/125 then7/146 pass. Final JVM/BB each
**553 tests / 11,126 assertions**, zero failures/errors; optional Malli both **5 tests /300
assertions** unchanged separate counts. Existing JVM nREPL narrow common reload/preflight
wrong handle/operation checks pass without process reload/resources. No initial failures,
paid/provider CLI calls or Due runtime/worker/A-B/independent review claims. Normalized
terminal result/event/control contracts remain next; previous native limits unchanged.


## Internal common terminal result contract — October 13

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


## Internal common native interrupt adapter — October 13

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


## Bounded common control receipts and live common smoke — October 13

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


## Common managed side-observation polling — October 13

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


## Common-only smoke observation diagnostics — October 13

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


## Read-only common turn state and JVM common live counterpart — October 13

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


## October 13 — static implemented-client capability contract

Added a pure per-provider descriptor and `session/capabilities` over the immutable owned handle.
Common implemented operations are separate from native-only steer/queue/callback reply surfaces,
unsupported client interfaces and unexposed streaming/reference/adoption/toolOutput contracts.
Codex experimental queue source0.162.0/explicit initialization and experimental text option guard
remain intent boundaries, not negotiated availability or permission authority.

Three default tests53assertions cover exact provider facts, fifteen closed shape/domain cases,
bounded path-only diagnostics, unreadable synthetic native resources/no admission or snapshot
access, invalid handles, and real synthetic owned sessions before/after stopped-child closure
with experimental initialization both false and true. Focused BB3/53 passed. Full JVM/BB each
**592 tests / 12,090 assertions**, optional Malli each **6 tests / 595 assertions** (separate)
passed; capability compiled schema/explainer parity uses the same descriptor authority, no core
Malli dependency or parallel native validator. Existing JVM nREPL narrow data/capability/common
reload and pure descriptor/wrong-handle checks passed without process reload/resources.
No executed test failures or provider/CLI/paid activity. One patch attempt failed its runner
context match before changing files; corrected edit applied without partial mutation.

Due policy read/direct caller work; independent provider review/A-B unperformed, no Due runtime
finding or empirical review claim. Prior14:38Z JVM common pair remains latest paid batch and
BB13:54Z retains the old diagnostic-path scope. Common native control-receipt delivery, updated
BB observation path, full parameters/approvals/descendants remain separate. Duplicate local
remote tracking-ref/fetch failure remains preserved/unrepaired; specific private pushes work.
Capabilities milestone remains open for public API facade coherence. Source bundle158files
refreshed excluding Git metadata/raw work; local tests remain gate while Actions quota exhausted.


## October 13 — public owned-session facade

Added `clajent.session` with exactly fourteen documented fixed-arity functions delegating to
existing common/native authorities. Pure opening plan remains partial review; actual opening
requires complete explicit Codex setup. Arguments/null/false/zero poll/exact native promise
and returned resource identity/errors pass through unchanged; no defaults/retry/new state or
worker. Public surface marker/plan operation promoted deliberately in static descriptors.
Common live harness now imports public facade, retaining exact gate/bounds/diagnostic path;
prior native evidence is not relabeled a new public paid run.

Four default tests154assertions pass: exact exports/arities/single delegation/error and return
identity; pure literal partial plan/incomplete cleanup/setup no launch; invalid owned/session/
turn/control requests no write; real synthetic public opening/active partial/root pending/
receipt acknowledgment without settlement/explicit interrupted or failed root/marker reuse/
side observation/current and historical snapshots/repeated stopped close/closed admission for
both transports. Existing one-shot core exports and both synthetic one-shot runs remain
compatible. Focused BB4/154 and full JVM/BB each596tests/12244assertions pass. Optional Malli
both6tests595assertions separate; disabled common entrypoints skip. Existing JVM nREPL narrow
capability/public reload/pure plan/export agreement/wrong-handle checks pass without process
reload or resources. No executed check failures. Two exploratory fixture filename guesses were
wrong; corrected reads used rg inventory, no provider activity. No paid/native CLI probes.

Due policy read/direct caller work; independent provider review/A-B unperformed. No delegated
trial means no empirical Due findings reported. Direct diff/contract inspection plus local
checks gate this coherent public capability milestone; do not claim independent review pass.
Sandbox GitHub DNS lookup failed, same read-only remote verification succeeded with approved
network escalation. Remote main89fb954 verified directly; duplicate local tracking-ref issue
preserved/unrepaired. Commit/private push, then no-ff milestone merge/main push with identical
tested tree; new unified-session-live-controls branch for next bounded common receipt probe.
Source bundle160files refreshed/raw excluded. Latest paid batch remains14:38Z JVM pair;
public native interrupt receipts, updated BB observation path, approvals/full params/descendants
remain separate. Local merge gate only while Actions quota exhausted.


Git completion: public checkpointd526e60/private push, milestone merge4f97ba0/main push
confirmed; merged tree matches the tested checkpoint exactly. Active next branch
unified-session-live-controls/base4f97ba0, documentation-only handoff. No fetch/ref repair.


## October 13 — separately gated public native control harness

New group selects exactly one provider, exact opt-in before creation; at most two start attempts
and one interrupt attempt, no retry/third turn/steer/queue fallback. Public API drives lifecycle,
original native signals only diagnostic. Active known identity/partial/pending root required;
written/correlated raw-request receipt and matching actual native root settlement separately
required before exact-marker/same-connection distinct observed reuse. Source-specific Claude
root error versus Codex interrupted state retained. Existing common side capture reused,2048
normal cap plus two bounded failure/closed summaries; no universal wire/action/inactivity claim.
Synthetic Claude fixture adds explicit complete-after-ack case; older cases unchanged.

Six new synthetic tests169assertions cover exact gate/selection/invalid preflight, literal factory
settings, both successful public stages/raw traces/stopped children; early natural completion,
rejection, ack-only timeout, wrong native settlement, wrong or failed reuse/no third start, injected
foreign projected identities, deferred permission/approval actions and bounded overflow. Initial
load had missing condition delimiter, fixed before execution. First focused5/139 had4failures in
trace-cap test: native active partial reached acceptance before cap. Test-only preview suppression
now keeps polling to exercise2048 guard; no acceptance weakening. Focused5/139 then6/169 pass.
Full JVM/BB each602tests12413assertions pass, optional Malli each6tests595assertions separate;
Python compile/disabled entrypoints pass. Existing JVM nREPL first helper load met old alias
internal/public conflict; removed only that harness alias/private metadata and narrow-loaded
helpers, then pure selection/factory/gate assertions pass, no process reload/resources.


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

Due policy read/direct work, no runtime/worker/A-B/independent review/empirical Due claim;
review unperformed/comparison deferred without delegated task. Native configured hook evidence
is provider-layer behavior, not a Due finding. Local synthetic checks gate verified checkpoint/
private push, milestone remains open for Claude public counterpart. Main4f97ba0 unchanged;
duplicate local origin tracking-ref/fetch issue preserved/unrepaired, no metadata deletion.
Source bundle163files current/raw excluded; local gate/Actions quota unchanged.


## October 13 — scoped Claude public controls and diagnostic metadata

Curated harness report now selects only matching actual-session/connection root init and
separate per-terminal raw usage/modelUsage/total_cost_usd. Requested identity/foreign owner or
session/child init cannot fill reported facts; absent/null/empty/zero remain exact. Normalized
model/usage/cost remain unknown. Explicit action-detection scope limits the existing boolean
claim to managed tool/request evidence; acceptance criteria/attempt ceilings/native code are
unchanged. Two new fixtures16assertions prove selection/missing metadata/no secret-key copying
and real synthetic raw metadata0 versus0.25/usage0 versus2/init report without adoption/summing.

Initial extra test delimiter fixed before execution. First focused8tests185assertions had1
failure: an existing deferred-request test assumed every callback arrives before interrupt
admission. Corrected test expectation to0..1 attempt plus failure/no reuse; detector remains
unchanged and cannot undo admitted send. Final focused8/185/full JVM and BB each604tests12429
assertions pass, optional Malli each6tests595assertions separate. Disabled entrypoints/narrow
existing JVM nREPL pure projection/gate reload pass without process reload/resources. No
production API/dependency/Malli changes or broad test repeat after code stabilized.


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

Due policy read/direct caller work/no runtime/worker/A-B/independent review or empirical Due
claim; independent review unperformed/comparison deferred without delegated work. Local contract/
diff inspection plus JVM/BB fixtures/native BB pair gate this coherent public control milestone,
not an independent review pass or full native coverage. Public setup/core APIs unchanged.
Private remote main4f97ba0 verified read-only before no-ff merge; known duplicate local tracking
ref/fetch issue preserved/unrepaired, no metadata deletion. Checkpoint/private push then milestone
merge/main push/identical tested tree check; next branch unified-session-control-parity. Current
bundle163files/raw excluded; local checks remain merge gate while Actions quota exhausted.


Git completion: checkpoint8ba1697/private push, no-ff mergef23a9ca/private main push confirmed;
merged tree identical to tested checkpoint. Active unified-session-control-parity/basef23a9ca
with documentation-only handoff. Both native groups are BB scoped; JVM public-control counterpart
remains separate. No fetch/ref repair/raw trace staging or redundant provider test.


## October 13 — public Codex control JVM runtime gap

Reviewed current owned public harness/source/live ceilings with no production or test code
changes. Focused shared harness passes8tests185assertions on JVM and BB, no failures/errors;
prior full604tests12429assertions each runtime and optional6tests595assertions remain baseline.
An erroneous initial `-M:test -e` command used alias main-opts and ran the full JVM suite instead
of focus; it passed604/12429 and made no provider calls. Corrected focused JVM command uses
-Sdeps paths src/test with -M -e. Extra broad JVM check is explicitly recorded, not intended
or claimed as the focused run; no extra BB broad/optional repeat. No nREPL/process namespace
reload/resource changes or acceptance weakening. This interval's bounded chunk is native
runtime verification and evidence bookkeeping, not a code/API expansion.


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

Due policy read/direct work, no runtime/worker/A-B/independent review/empirical Due findings;
review unperformed/comparison deferred without delegation. Native hook/accounting evidence is
provider-layer behavior, not a Due issue. Documentation/evidence checkpoint committed/private
push on unified-session-control-parity; mainf23a9ca unchanged until separate Claude JVM gap.
Duplicate origin/unified-session-contracts 2/fetch issue remains preserved/unrepaired, specific
pushes work/no metadata deletion. Source bundle163files verified current/raw excluded. Actions
quota unchanged; local tests merge gate. Future app work waits user direction.


## October 13 — public Claude control JVM runtime gap

Unchanged source/harness/native admission/acceptance reviewed. Focused public control harness
JVM and BB each8tests185assertions pass with no failures/errors. No broad/optional repeat,
no code/dependency/public API changes; prior full604tests12429assertions each runtime/optional
6tests595assertions remain baseline. Correct focused JVM invocation uses explicit -Sdeps paths
src/test and -M -e, avoiding alias main-opts. No process namespace reload/resources. This bounded
chunk is native runtime verification/evidence bookkeeping, with independent receipt/root/reuse
facts and honest cleanup/accounting scopes.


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

Due policy read/direct caller work/no runtime/worker/A-B/independent review/empirical Due findings;
review unperformed/comparison deferred without delegation. Local contract/diff review and scoped
shared checks/native groups gate completed parity milestone, not independent review or complete
capability proof. Private remote mainf23a9ca verified read-only before no-ff merge/checkpoint push/
main push/identical tested code-tree verification. New branch unified-session-work-contracts for
pure text-result/work checking boundary. Broken duplicate origin tracking ref/fetch remains
preserved/unrepaired, no metadata deletion. Source bundle163files/raw excluded/current. Local
merge gate/Actions quota unchanged; application work still awaits user direction.


Git completion: checkpoint30b84ed/private push, no-ff merge3d8cc26/private main push confirmed.
Merged tree matches verified checkpoint; code tree unchanged fromf23a9ca baseline. Active next
unified-session-work-contracts/base3d8cc26, documentation-only handoff/no extra provider call.


## October 13 — managed text-result work checking boundary

Added public work/check-session(spec,input,common-result), sharing current work checker engine
and closed session-data/turn-result authority. Exact :answer is the value; acceptance gets
original result/input identities, no converted :text result or mutable/next-turn fill. Native
completion and separate acceptance report remain distinct. Noncompleted/pending skipped/no
checks preserved; completed structured schema presence rejects before callbacks, not generic
JSON parsing. No provider I/O/worker/wait/poll/identity/permission claims or new dependency.
Checker functions remain ordinary caller host code, not automatically pure/sandboxed.

Factored private check-value selection to a key read only after current completion/no-checks/
structured-data-presence gates, preserving legacy work/check ordering/domains/errors/exact
context/nil-data behavior. Old preparation/input/prompt and native APIs unchanged. Six new
tests134assertions verify exact whitespace/NUL/JSON-looking string/original object context,
noncompleted/no-checks/schema intent, nil versus false/empty rejection/short circuit/errors/
malformed return and finite problem budget, existing report equivalence, Spec-alpha, closed
malformed/record/resource/receipt/opaque-key bounded errors and real synthetic public results
for both providers with success/native failure separate from checking. Focused BB6/134 passed;
full JVM/BB each610tests12563assertions and optional Malli each6tests595assertions passed, zero
failures/errors/no initial executed failures. Existing JVM nREPL narrow work reload/exact result/
value and pending skip assertions pass without process reload/resources. No paid/CLI calls.

Read Due request.rs/contracts.rs closed/presence/offline contract patterns at clean
76d33d410319d860425a2dd3609863a4ba5ca565 start/end. Source reference only, not profile/CLI
native-argument overlays copied into this API. Caller policy read/direct work; no Due runtime/
worker/A-B/independent review/empirical finding claim, review unperformed/comparison deferred
without delegation. Current work-contract milestone remains open for pure turn preparation;
checkpoint committed/private push, main3d8cc26 unchanged. Known duplicate local remote ref/fetch
failure preserved/unrepaired, specific pushes work/no metadata deletion. Current source bundle
164files/raw excluded; native limits/last16:08Z paid batch and Actions quota/local merge gate
remain unchanged. Future app work awaits direction.


## October 13 — pure managed text work preparation

Added work/prepare-session(spec,input,options) returning separate local work-id and exact
common request. Only explicit closed plain optional provider-options container accepted;
shared turn-request descriptors check options before callbacks and rendered prompt afterward.
No provider/cwd/metadata/native ID injection, defaults, JSON parsing, launch/send/worker/wait.
Provider-specific options/admission remain session/turn-plan/start authorities, no reservation.
Schema presence in work output or native output-schema including nil/false rejects before input
check/render. Host callbacks are ordinary code, not automatically pure or sandboxed.

Factored legacy check-input!/render-prompt! without changing input nil-pass/problem/error behavior,
render exception cause or old prompt domain/schema/metadata order. Four new fixtures106assertions
preserve exact whitespace/JSON-looking strings/order/input/native container identity/empty-absent
nullfalse values/local provenance; invalid options/records/opaque keys/schema presence before
callbacks; input/render error equality with legacy prepare, old false schema metadata behavior;
real synthetic owned turn-plan on both providers proves native mapping/rejections remain separate.
First focused10tests238assertions had1error from expecting legacy null schema acceptance and1failure
from wrong planned native map key. Corrected fixtures to supported false schema and native-options,
production unchanged. Final focusedBB10tests240assertions/full JVM-BB each614tests12669assertions/
optional Malli each6tests595assertions pass, zero failures/errors. Narrow existing JVM nREPL work/
turn-request reload/exact prompt/container/provenance assertions pass without process reload or
native resources. No paid/provider CLI calls, no new dependency/native validator/fact schema.

Due caller policy read/direct caller work; no delegation/runtime/A-B/independent review or empirical
finding claim, independent review unperformed/comparison deferred without delegation. Earlier source
reference remains recorded; no new Due source trial or availability claim. Work milestone remains
open for one runnable example/end-to-end synthetic public preparation-root-checking boundary before
coherent merge. Checkpoint committed/private push, main3d8cc26 unchanged; Git duplicate tracking ref/
fetch failure preserved/unrepaired, specific pushes used. Current source bundle164files/raw excluded,
latest paid16:08Z and native limits/prior failures/local Actions merge gate unchanged. No app work.


## October 13 — composed public text-work example and milestone validation

Added examples/clajent/managed_work.clj: namespace require and runnable -main only prepare/print;
explicit REPL forms require exact live opt-in and caller-owned handle, one explicit turn/root wait
and cleanup. No new production API/defaults/retries/schema parsing or bundled providers/live run.
Three new fixtures125assertions exercise example require/CLI under no-managed-effects guard/input
reject, and actual public composition on both synthetic transports: native completed output failure,
acceptance rejection, accepted exact whitespace/Unicode input/result/identity, native failed skip;
all sends counted and exact prompt frames verified, direct children stopped separately. Gated root
pending report skips checks/no new input/no kill, then explicitly awaited same turn completes/checks.
First focused13/365 had1failure from expecting Claude content blocks rather than actual string;
fixture-only corrected path, final focused13/365 passes zero failures/errors. No production weakening.
Full JVM/BB each617tests12794assertions pass; optional Malli6tests595assertions prior baseline
unchanged/no descriptor changes/redundant repeat. Both JVM/BB runnable example CLIs print pure intent;
existing JVM nREPL narrow example load/preparation assertions pass without process reload/resources.

Due caller policy read/direct work, no runtime/worker/A-B/independent review/empirical findings;
independent review unperformed/comparison deferred without delegated task. Direct contract/diff/local
checks gate coherent text-work milestone, not provider review or structured/approval/full capability
coverage. No paid/provider CLI calls. Latest paid16:08Z/windows/native previous failures unchanged.
Private remote main3d8cc26 verified via ls-remote, malformed duplicate tracking ref preserved/no
fetch repair. Checkpoint committed/pushed then coherent no-ff text-work milestone merged/main push,
identical tested checkpoint tree verification; new structured-contract branch next source/intent
slice, no speculative implementation or model call. Bundle165files/current/raw excluded.


Git completion: checkpoint b04b4a5 pushed privately; no-ff milestone merge f876707 pushed
main. Merged tree exactly matches tested checkpoint (git diff --exit-code); no redundant broad
or paid rerun. Active unified-session-structured-contracts starts from f876707 for the next
pure source/intent slice. This handoff changes documentation only; no native support claim.


## October 13 — pure structured schema-stage intent

Added internal structured-request closed provider/output-schema descriptor, nil-pass bounded
checker/validator and schema-only plan. Codex planned turn-start fragment preserves exact schema;
Claude current managed schema launch boundary unsupported/stage opening, not provider incapability
or skipped successful request. No prompt/session/thread/readiness/capability/permission/completion
facts, encoding/file/defaults/IO/launch/send/worker/extraction/model calls. Factored existing object-
or-boolean JSON-compatible root predicate to data/json-schema? shared by old one-shot request;
legacy domain/messages/error payload remain stable. Native Codex raw JSON domain unchanged.
Text work prepare/check still reject schema presence; internal intent not executable/public API.

Four default tests141assertions cover literal extensions/false/true/empty/nested null-NUL values,
required presence/null/root/nonfinite/resource/record/opaque key bounded rejection, original pointer
no effects/no encoding, one-shot domain/error equivalence and raw native broader domain, Claude
current argv unsupported versus one-shot supported. Initial test namespace missing delimiter fixed
before assertions; focusedBB4/141 passes without executed failures. Initial diff-check extra EOF
blank removed, final diff-check passes. Full JVM/BB each621tests12935assertions and optional Malli
JVM/BB each7tests662assertions pass zero failures/errors, compiled shape/explainer parity from same
fields/predicates. Narrow existing JVM nREPL data/intent reload/false-pointer/unsupported assertions
pass without process reload/resources. No paid/provider CLI calls or extra dependency/JSON decoder.

Read wrapper/native source boundaries at clean start/end: Claude Rustc65e12ac14df95a0aa1b381ab8b19ecb9ef541b8,
Claude Elixir150c1502d7533b9f314968f7d71ab22199d7a363, Codex Rust8af7cfbd54d87a5812f33196ece369160caee9d2,
Codex Elixir5a886b560cc0509294d179562ec31b5516ca2e7d. Previously saved0.162.0 source/schema re-read:
output_schema Option<JsonValue> -> final_output_json_schema, Rust app-server Value setter distinct
from both exec wrappers' paths. Claude spawn_args retain json_schema, result helper drops scalar/
false/null and is not copied. Current Clajent managed launch rejects flag/projector requires text;
raw structured_output remains native. See STRUCTURED-WORK.md for exact non-extraction boundary.
Several exploratory unmatched path/glob searches were corrected via rg --files; no provider effect.

Due caller policy read/direct work/no runtime/worker/A-B/independent review/empirical findings;
review unperformed/comparison deferred without delegation. Verified checkpoint/private branch push,
mainf876707 unchanged/milestone open for Claude launch support before structured root extraction.
Latest paid16:08Z/windows/native broader limits/prior failures retained. Known malformed local ref/
fetch issue preserved/unrepaired, specific pushes work. Docs/source bundle168files current/raw
excluded; no future application work/local Actions merge gate unchanged.


## October 13 — Claude managed schema launch mapping

Duplex now accepts optional :json-schema through shared object/boolean JSON-root predicate and
emits one encoded --json-schema argument before process creation. Omission/false/true/empty/nested
literal extensions preserved; null/preencoded JSON/filepath/record/non-JSON/nonfinite values reject
at [:json-schema], common opening prefixes provider-options. Existing model/resume/shared spawn/
one-shot ordering/domains unchanged, no per-turn Claude mutation/automatic schema reopen. Schema
intent now planned Claude opening fragment rather than unsupported; pure intent still not encoded.
Managed text result projector/work structured boundaries/public capability facts remain unchanged:
launch mapping is not native adoption or structured-only completion/extraction/schema validation.

Three new fixtures96assertions plus updated schema-intent expectations: literal argv/pinned fields/
JSON escapes, invalid direct/common open zero stdio opens, forced encoding error before creation;
real synthetic common opening exact argv/no observed session/no user input/per-turn rejection and
stopped direct-child cleanup for false/true/empty/extension maps. Test edit extra closing delimiter
corrected before execution; focusedBB7tests233assertions pass with no executed failures. Full JVM/BB
each624tests13027assertions pass zero failures/errors. Optional schema shapes unchanged, prior7/662
baseline retained/no redundant repeat. Existing JVM nREPL narrow duplex/schema-plan reload/false argv/
opening-stage assertions pass without process namespace reload/resources. No paid/native CLI probes.

Re-read Claude Rustc65e12ac14df95a0aa1b381ab8b19ecb9ef541b8 and Elixir150c1502d7533b9f314968f7d71ab22199d7a363
spawn schema guidance, clean start/end/no reference edits. Due caller policy read/direct caller work,
no runtime/worker/A-B/independent review/empirical findings; review unperformed/comparison deferred
without delegation. Checkpoint/private push on active unified-session-structured-contracts,
mainf876707 unchanged/milestone open. Next original owned Claude root structured_output projection,
preserving absent/null/false/scalar/object/array without text JSON parsing/coercion/retry. Public
structured preparation/checking and bounded native probe later. Docs/bundle169files current/raw
excluded; last paid16:08Z/native scoped limits/prior failures/Actions merge gate/Git fetch issue
unchanged, no metadata cleanup/application work.


## October 13 — owned native Claude structured terminal projection in library worktree

Work confined to explicit clajent-worktrees/library; primary/app/dashboard/primary nREPL/evidence
untouched. Connection stores only local launch schema presence (false counts), not raw schema
in snapshots. Original successful matching root projects exact structured_output as native :data
only when requested/present, including null/false/scalars/empty and nested JSON values. Structured-
only :text nil, actual text retained; malformed present text/missing requested field/provider failed
root cannot pass. Unrequested structured field stays raw and legacy text final rules unchanged.
Common text await raises unsupported structured-only-result rather than inventing empty answer
or rewriting original native completion; common text shape/work/capabilities unchanged. Error reason
missing-structured-output whitelisted in bounded diagnostic authority; callback/root admission unchanged.

Six fixtures208assertions: ten value/presence cases/sequential local identity, missing/native failed/
malformed text and explicit reuse, no-schema compatibility, orphan/child/foreign/replay exclusion,
common raw completion vs unsupported text/exact text alongside data/missing requested output,
actual native frame overflow/stopped child/no extra send. Python fixture adds only opt-in field copy;
prior frames unchanged. FocusedBB6/208, initial full JVM/BB630tests13235assertions zero failures/errors.
Then added one diagnostic shape case: focusedBB2/334 and optional JVM/BB7/665 pass; combined-tree
full checks follow main incorporation below. Initial orchestration reference error ran no shell or
file writes and was corrected. Python compile()/diff checks pass. No paid/provider calls, no primary
nREPL reuse or reload. BB contracts:test initially exited1 on denied home .clojure cache write;
using library JVM-resolved classpath with bb -m same runner avoided outside writes and passed,
not a provider/code failure or permission bypass. JVM optional passed. No production dependency.

Due policy read/direct work/no runtime/worker/A-B/independent review/empirical findings, review
unperformed. Integration session advanced primary/origin-main to ba5f3e0 with dashboard colocation/
closeout while library work isolated. Read incoming AGENTS/DEVELOPMENT ownership/integration rules;
commit verified library checkpoint first, then merge latest main into library (no rebase/primary
switch/merge/restart). Relevant combined checks and exact merge evidence recorded afterward. Structured
milestone still not merge-ready; common structured extraction/work integration/native effectiveness/
review pending. Product code loop may use one-shot APIs independently. Preserve original paused3/3
trial and primary evidence. Last paid16:08Z/native limits/Git fetch issue/Actions local gate retained.


## Library integration checkpoint — October 13

Native checkpoint ca48ade preserved, then no-ff main-to-library merge dd51dad incorporated
coordinated mainba5f3e07bb2c63d07037868f11841deb731b6434 without conflicts. apps/dashboard,
bb.edn, AGENTS.md and DEVELOPMENT.md exactly match imported main; no dashboard source edits.
Combined portable suites JVM/BB each630tests13237assertions pass zero failures/errors; optional
JVM/BB7tests665assertions pass (BB uses JVM-resolved classpath to avoid denied home cache write).
Dashboard wrapper test command returned0 and63tests407assertions pass, then printed sandbox-denied
sysctl cleanup-hook warning. Direct underlying app JVM test rerun63/407 passes cleanly/exit0,
not a code/provider failure or product restart. No Electric rebuild needed for byte-identical
imported frontend; no claim of new browser/runtime verification. Python fixture compile/diff pass.
No primary nREPL/model/provider/product trial activity. Main/runtime controlled by integration
session; old paused exhausted3/3 state/evidence untouched. Current library branch still not full
structured milestone merge-ready: native slice verified, common structured API/work/native probe/
independent review pending. Product one-shot code loop remains independent.

Library-local curated bundle includes portable src/test/examples/root docs and instructions,
excludes dashboard app/runtime/private archives/raw evidence/build output. Primary ignored outputs
remain untouched. README/root tasks describe full Clajent; use Git for full product source. Specific
branch push saves combined checkpoint; no switch/merge/restart or push of primary main by this session.


## October 13 — internal typed structured wait/extraction report

Work confined to assigned library. await-structured-turn requires original OwnedTurn/provider
format/supported original schema intent and explicit bounded wait. Only original result promise
consumed; no send/lease/worker/control/queue/retry/termination. Pending expiry distinct; settled
report has native root status/historical identity/bounded error and separate local output status.
Noncompleted not-evaluated; Claude normalized data presence/reference exact; Codex strict whole
JSON doc/trailing-data/raw-control rejection only explicit JSON format. Local invalid document
error preserves native completed root/original text/status, no schema validation or fake failure.
Shared historical identity factor preserves text result domain; closed report enforces root/output
status pairing and JSON data presence/null/false/scalars/objects/arrays. Existing public APIs and
work guards/capability tables unchanged, internal adapter pending review/promotion.

Six new tests345assertions: report shapes/pairing/data absent/resource errors, twenty provider/value
native roots with explicit reuse/close and original identities, six JSON invalid-document roots
that remain completed/no retry/exact text, pending/noncompleted-no-decode, handles/formats/provider
mismatch/waits/missing schema pre-wait errors, native raw null/scalar/array intent domain separation.
Initial source/helper and test missing/extra delimiters corrected before assertion execution.
Focused first5/322 then shape refinement5/323 passed zero executed failures; final full JVM/BB
636tests13582assertions and optional JVM/BB8tests713assertions pass zero failures/errors. New optional
shape cases compile/explain parity from same predicates. BB uses JVM-resolved classpath to avoid
known denied home cache write; no new permission escalation/cache changes. Primary nREPL not reused;
library JVM process verification. No paid/provider calls, app source edits/product restart/state
replay/primary artifact changes. Dashboard compatibility result recorded below when completed.

Direct caller work/Due policy read; no runtime/worker/A-B/independent review/empirical findings by
this session, review pending before completed milestone integration. Primary/main remains owned
by coordinating session; current library includes prior coordinated mainba5f3e0. No new main merge
or push. Product note one-off memory/report storage remains app-owned direction, no new storage API
or trial scope inferred. Verified checkpoint/private library push, next public structured facade/
capability promotion with explicit contracts separately; work adapter/native probes/review later.
Known Git fetch metadata issue not repaired/rechecked, native limits/failures/local Actions gate retained.


Dashboard compatibility for this slice: direct app JVM63tests407assertions passed/exit0,
no BB wrapper cleanup warning on this invocation. Imported app source byte-identical to
coordinated mainba5f3e0, no app edits/build/serve/browser/product-state claim. No primary
operations. Structured milestone still open/not merge-ready, independent review pending.


## Public structured waiter facade — library checkpoint October 13, 2026

Fixed3-arity public delegate plus deliberate static implemented-client capability format/stage/intent/
no-schema-validation fields. Original internal result/promise/native root-local output split retained.
Two real synthetic public-provider tests cover exact false/original promise/text coexistence/explicit
structured-only boundary/local JSON error without root rewrite/reuse-close/history/stopped child and
invalid pre-wait format/budget/schema intent with no effects. Public exports/single delegation/error
identity and legacy one-shot remain checked. Four capability malformed-shape cases added to compiled
optional parity. First focused9/258 had2failures from missing requested structured_output on Claude
reuse fixture; corrected explicit-null fixture only. Final9/258 passed. Initial full JVM638/13633 passed; BB638/13633 had1 unrelated permission startup
arrival race. Test now waits boundedly for four initial queued frames before admission, preserving
frames and production rules; fixture ready file alone was insufficient. Focused BB19/363 passed.
Final runtime totals below.
No new provider CLI/paid/native efficacy/Due worker/A-B/independent review. Policy read/direct work;
review pending, milestone not merge-ready. Explicit library runtimes and app JVM compatibility only;
primary nREPL/artifacts/app source/serve/build/browser/trial state unchanged. No auto schema validator/
work conversion/control grant/timeout cancel/retry. Known Git fetch issue unrepaired/not rechecked.

Final full library JVM and Babashka each638tests13633assertions passed zero failures/errors/exit0
on the fixed fixture tree. Optional compiled contracts each8tests725assertions passed; BB uses JVM-
resolved classpath avoiding home cache writes. Dashboard direct JVM63tests407assertions passed/exit0,
app source byte-identical to imported mainba5f3e0, no build/serve/browser/running-version claim.
No primary REPL/resources/artifacts touched, paid activity unchanged16:08Z. Local173-file portable
bundle current bytes/CRC verified, excludes apps/private/raw/build; primary outputs unchanged.
Direct diff/contract checks, not independent review; full structured milestone not merge-ready.


## Structured work result checking — library slice October 13, 2026

Six new fixtures308assertions for named checker/shared report authority/exact decoded values/original
context/nil-pass output-acceptance/local rejection-error/skip states/schema intent/Spec/legacy parity/
real synthetic public roots/no added sends/stopped children. Shared work callback helper extracted
without altering legacy conditional lookup/domains/order/diagnostics. New structured exceptions
omit raw messages/data, retain bounded class/kind; callback finite EDN problems retain old semantics.
Source/helper and test missing delimiters fixed before assertions; focused BB34/793 then6/308 pass
zero failures/errors. Full library/dashboard results below. Optional8/725 descriptor baseline
unchanged; no new schema/dependency or repeat. No paid/provider activity/primary REPL/app source/
serve/build/browser/trial/primary artifact operations. Direct caller work/Due policy read/no runtime/
worker/A-B/empirical findings, independent review pending. Milestone not merge-ready; preparation/
native efficacy still separate, primary integration owned by coordinator.

Final library JVM/Babashka each644tests13941assertions passed zero failures/errors/exit0.
Dashboard direct JVM63tests407assertions passed/exit0; app source still byte-identical to imported
mainba5f3e0, no app build/serve/browser/product-state claim. Optional report/capability8tests725
assertions prior baseline unchanged/no new shape or repeat. Library-only fresh runtimes, primary
nREPL/evidence/artifacts untouched/no paid activity. Curated174-file local library bundle current
bytes/CRC verified/excludes apps/private/raw/build; primary outputs unchanged. Verified checkpoint
private branch push only, preparation/native efficacy/independent review pending/not merge-ready.


## Core public API/example consolidation — October 13, 2026

No production source/dependency/API behavior changes. Canonical guide covers two native runners
and common one-shot/owned managed interfaces; extended README material retained in execution
reference, advanced examples preserved. New main/require never call providers; separately selected
live forms gated. Three synthetic fixture tests42assertions verify plan-only main, exact native
flat/common nested options and original result vocabulary, both managed opening/one turn/stopped
child cleanup. Focused BB3/42 passed zero failures/errors, full/CLI verification below. No new
shared descriptors/optional Malli repeat; prior8/725 baseline retained.
App candidate clean/committed/pushed dashboard-code-work89ade79; actual private remote verified
with read-only ls-remote, no new app commit required. Primary mainba5f3e0 clean and unchanged.
Schedule verified PAUSED, no app source/remove/build/serve/restart/trial3/3/primary artifact changes.
Due policy read/direct work/no delegated runtime/A-B/empirical findings or independent review;
saved structured milestone incomplete/review pending. Feature work expressly on hold by user.

Final library JVM/Babashka each647tests13983assertions passed zero failures/errors/exit0. New
example focused3/42 passed; actual JVM/BB canonical CLI usage and plan-only commands exit0 and
printed plan EDN equivalent. Consolidated local Markdown links resolve. No production src/deps/
bb.edn/app changes from prior library checkpoint; no optional descriptor changes/Malli repeat or
app broad repeat needed. Prior optional8/725 and app63/407 baselines retained with their original
scope. No paid/provider/native trial activity. Docs/examples-only checkpoint saved/private branch;
local178-file library bundle CRC/current bytes verified/excludes app/private/raw/build/primary outputs.
Main/app/runtime unchanged, schedule remains PAUSED, feature work on hold. Independent review of
prior incomplete structured milestone remains pending, not a requirement to add its next feature.


## Release direction planning — October 13, 2026

Read-only tracked-file/deps/runtime-evidence audit plus docs/README positioning. Missing library-root
license/changelog/build-POM-coordinate-version/workflow recorded, app files not adopted as library
metadata. Proposed three readiness rounds/supported-experimental boundary not release promises.
No source/examples/tests/deps/app/runtime/tag/publish/private-to-public/auth/provider activity. Prior
647/13983 JVM-BB and optional8/725 unchanged/not rerun for prose. Consolidated local links/content
checked and library bundle refreshed; schedule stays paused/features held. Due policy read/direct
work/no delegated trials/findings, exact-candidate independent review remains planned/pending.


## Release readiness round1 API audit — October13,2026

Read source423a7bc and native evidence; public inventory/arity and recognized-option sets match on
JVM/BB. All27 exports classified in proposal18supported/9experimental with mechanical coverage
assertions; documentation only/no runtime metadata or validator changes. Focused existing public/
request/portable handle/result/control/canonical example tests each40tests880assertions pass zero
failures/errors on JVM/BB, synthetic peers only. Prior full647/13983 and optional8/725 retained
original scope/no broad repeats. Dynamic inventory tmp artifacts are local, not provider traces.
Audit captures real input/error/identity/callback/result/raw-payload/capability differences; initial
JVM exec failure plus successful later BB/JVM exec acknowledged without root-cause/fix inference.
Support policy and compatibility recommendations pending owner acceptance, not release guarantee.
Due policy read/direct audit/no runtime/worker/A-B/empirical findings; independent candidate review
pending. Schedule remains paused/no features/source/tests/deps/app/main/runtime/trial/publish/tag.

Final coverage verifier passes on JVM/BB: every current export/arity exactly matches API-AUDIT.edn,
and supported native option subsets are recognized. A one-off verification form/script had a missing
delimiter on initial parse attempts (BB and JVM); corrected before assertions ran, no library/source
failure. Focused6namespace40/880 tests each runtime remain passed/no executed test failures. Local
Markdown links resolve; source/examples/tests/deps/app diff empty from audited code baseline. Local
181-file library-only reference bundle current bytes/CRC verified/excludes apps/private/raw/build,
not a release artifact. Owner support-boundary acceptance and subsequent package/candidate review
still pending. Private branch documentation checkpoint only; schedule PAUSED/features held/main unchanged.


## Packaging round2 proposal and accepted support boundary — October13,2026

Documentation only. Owner acceptance recorded in audit EDN/guide/readiness without runtime changes.
JVM/BB verifier each exit0: all27 exports/arity/native-subset coverage plus accepted-boundary/date and
exact18supported/9experimental tiers. Changed guides36 local links resolve; diff-check passes and
src/test/examples/deps.edn/bb.edn/apps diff empty. No production tests changed or redundant passing
broad checks; prior647/13983 JVM-BB and optional8/725 retain scope. Official license/build/group/
version/deps references read; recommendation tools.build0.10.14 not downloaded/executed. Clojars
coordinate ownership/availability unverified (endpoint retrieval error is not nonexistence).
Root license/build script absent confirmed; package choices/version/pin pending acceptance. No build/
JAR/POM/checksum/consumer/provider/auth/native/app/primary runtime effects. Local documentation bundle
check below; it is not a release artifact. Schedule PAUSED; independent candidate review pending.

Local182-file library reference bundle CRC/current bytes verified, app/private/raw/build content
excluded and primary artifacts untouched. This ZIP is not a consumable release package.


## Managed wait caller interruption — October13,2026

Public text/root/structured/receipt waits retain same InterruptedException and restore current thread
flag without touching native work. New2tests79assertions: both synthetic providers, original promises,
pending result/receipt and later explicit collection, no new start/control, same identity/false-data,
same native root settlement/reuse and direct-child stopped close. Red baseline BB2/79 had6 expected
flag failures; helper then focused JVM-BB2/79 zero failures/errors. Initial broad JVM649/14062 exit0;
BB649/14020 exit1 with2failures1error in existing signal-view test. Native worker was accidentally
blocked by a global test queue-read guard; fix scopes guard to inspecting thread only. Post-fix focus
JVM-BB9tests225assertions exit0. Source schemas/arities/classification unchanged; optional8/725 baseline
not rerun. Mechanical public inventory/classification verifier passes JVM/BB; diff-check clean.
No provider native harness/app/runtime/primary REPL activity. Full BB final evidence below.

One independent Due Claude supplied-facts review could not run: dry-run exit0 planned; execution
exit1/statusfailed/provider error Not logged in, structured output absent, model/accounting unknown.
Trace summary8records/zero gaps/drops/observed terminal/final incompletefalse; no successful review
or A/B finding. No retry/auth changes/substitute. Sanitized evidence posted to matching issue11,
https://github.com/joshrotenberg/due/issues/11#issuecomment-6160225109; raw supplied source/trace/result
stay ignored local work/reviews. Native error classification retained, auth root cause not inferred.
Review remains pending before integration. Library core schedule active30 minutes/features-hardening
allowed, app revival under consideration/no new live trial/pub/tag/license/build adoption.

Final broad BB649tests14062assertions exit0/zero failures-errors; broad JVM649/14062 passed before
test guard refinement and focused JVM9/225 passed afterward. No production changes after broad checks
except explanatory public docstrings. Independent review pending; no merge/publication claim.

Local183-file reference bundle CRC/current bytes verified; excludes app/private/raw/build content,
primary outputs untouched. Code checkpoint locally verified only; independent review still pending.


## History/recall source and bounded design — October13,2026

Docs only; no scanner/parser/descriptor/public export or native state activity. Three reference
checkouts clean at recorded revisions, read repository history/session implementation source only.
No private provider history/auth/config content read. Design examples are synthetic, not captured
observations. Body-scanning Claude summaries versus Codex filename listing/cwd-read distinction
and differing cache-read summation recorded without endorsing either as normalized accounting.
Mechanical EDN/roundtrip/support-inventory checks and local bundle below; production/test/deps
unchanged, prior649/14062 JVM-BB scopes/optional8/725 retained, no broad paid or provider repeat.
No Due/runtime/worker/A-B/independent review this interval; prior blocked review remains pending.

Final JVM/BB mechanical checks exit0: synthetic design EDN roundtrip/provider/file provenance and
exact zero stats, unchanged full27-export/arity/native-subset/accepted18-9 inventory. These checks are
not schema validation of an implemented history API. Changed-guide local links29 resolve, diff-check
clean and src/test/examples/deps/bb.edn/apps diff empty. All three reference checkouts remain clean.
No broad/optional/provider repeats. One scratch verifier extra delimiter corrected before evaluation;
no library assertion/test failure. Local185-file library-only reference bundle CRC/current bytes
verified, apps/private/raw/build excluded, primary artifacts untouched.


## Internal historical filename request/plan — October13,2026

Focused JVM/BB4tests118assertions zero failures/errors: closed plain request/limits/exact explicit
budget/path domains, bounded errors with indexed paths, literal candidate names/order/duplicates/
unknown/withheld identity and original request reference. Empty input is planned with0inspected,
not an empty-history observation. Source inspection confirms Java File.isAbsolute/getName are
lexical; tests guard Clojure read/write/runner/worker/stdio/RPC helpers. These checks are not proof
of a filesystem metadata reader, which is not implemented. No native private history read.
Optional compiled shape/default checker/plain explainer parity JVM/BB9tests828assertions passes,
including cross-field max-files and26shared cases. No core Malli dependency, handle/result authority
or public support-tier change. JVM optional shell wrapper failed after passing tests due to zsh
readonly status variable; no executed library test failure. Full/default outcomes below.

Independent Due review remains unperformed/pending after prior Not-logged-in attempt; no automatic
retry/auth/substitute/native/A-B/provider activity. Packaging/consumer verification pending.

Final default JVM/BB each653tests14180assertions exit0/zero failures-errors. Optional9/828 each
passed separately (BB JVM-resolved classpath avoids home-cache writes). Full27public export/arity/
native-subset/accepted18-9 verifier passes both runtimes, unchanged supported surface. Design EDN
checks and local187-file bundle/current bytes/CRC recorded below. No app/native/primary activity.

Final synthetic design EDN requests pass internal planner on JVM/BB with candidates/0inspected,
not captured metadata. Diff-check/local changed-guide links pass. Local187-file curated library
bundle rebuilt and CRC/current bytes verified; app/private/raw/cache/build excluded and primary
artifacts untouched. No scanner or history/public API promotion.


## Internal supplied metadata report — October13,2026

JVM/BB new focused4/184 initial pass; final focusedBB4tests190assertions and full each657tests14370
assertions exit0/zero failures-errors. Pure supplied reports exercise exact signed64 bounds/zero/
negative timestamps, per-file failures/unattempted outcomes, retained order/duplicates/unknown and
withheld IDs, resources/records/malformed counts/statuses/identity/source and bounded indexed errors.
Constructor uses existing filename planner plus shared report consistency authority; no filesystem
or provider observation. No-effects helper guards plus source inspection retained. No executed
failure/acceptance weakening. Optional same-predicate validator/default checker/plain explanation
parity each10tests1008assertions separate,38report cases; BB existing JVM-resolved classpath.
No JSONSchema-export/native causality/adoption/grant/accounting proof or core dependency. No paid
provider/Due/A-B/review/auth retries; independent review and packaging/consumer checks remain pending.

Final JVM-BB inventory27exports/exact arities/native subsets/accepted18-9 passes unchanged; design
EDN supplied reports pass new checker with evidence supplied-outcomes/candidate IDs, not captured
metadata. Diff-check and12local changed-guide links pass. Local189-file library-only reference
bundle CRC/current bytes verified; excludes apps/private/raw/cache/build and primary artifacts.


## Explicit-file stat reader — October13,2026

New focusedBB5tests99assertions and affected JVM9/296 pass. Full JVM-BB each662tests14476assertions
exit0/zero failures-errors. Optional each11tests1085assertions/16operation cases separate; same-predicate
schema/default checker/explainer parity, no production dependency. Disposable fixtures only: zero
size/epoch, exact native modified-ms/size projection, duplicate paths, directory/leaf symlink/parent
resolution/missing/deleted file, coverage. Helpers guard body read/write/runner/RPC/worker effects;
source inspection confirms only basic-attributes stat call. No real native history/auth content read.
Mocks prove preflight-before-stat/max one call/path/no retry, bounded expected/unexpected exception
labels and flag-preserving stop without next stat. JVM actual exception-class injection separately
checks denial/interrupted-I/O classification; not native denied filesystem or BB subclass import proof.
BB unavailable direct subclass imports resolved through IOException/class ancestry; source/test load
and scratch-verifier quoting errors fixed before assertions. No executed assertion failures.
At-most count bound, no elapsed-time/atomicity/containment/format/provider/grant/descendant proof.
No paid native/Due/review/A-B/auth attempt; prior independent review and packaging gates still pending.

Final public27-export/arity/native-subset/accepted18-9 inventory passes JVM/BB unchanged. Synthetic
design EDN reader-wrapper check passes JVM/BB with disposable-fixtures-only scope (no stat performed
by that check). Diff-check/13local changed-guide links pass. Local191-file library-only bundle
CRC/current bytes verified; excludes app/private/raw/cache/build, primary artifacts unchanged.


## Known NIO path failure classification — October13,2026

JVM-BB reproducer: lexical check valid, actual NIO class InvalidPathException, prior bounded whole-
batch unexpected error. Red focusedBB7tests103assertions had1expected error. After scoped class catch,
focused JVM-BB11tests330assertions pass: malformed surrogate paths remain failure entries, later valid
file inspected, duplicate/exact source preserved, spoofed IllegalArgumentException message still
aborts after one call/no raw payload. No request-domain narrowing/new defaults/retry/public effect.
Manual disposable FIFO probe both runtimes exit0/nonregular/one attempt/0inspected without writer;
externally10s-bounded probe is not a library stat deadline or general mounted-filesystem proof.
Same-predicate optional report/operation schemas retain parity; internal failure enum only.
No provider/auth/history/app activity; independent Due review/package/consumer gates remain pending.

Final JVM-BB each664tests14512assertions exit0/zero failures-errors; optional each11tests1091assertions
separate, both new invalid-path report/operation cases included. Focused11/330 preceded final extra
operation-shape case; full checks cover final tree. Attempt includes NIO conversion failure before OS
stat, not exact syscall count. JVM/BB public inventory/design/current bundle checks recorded below.

Final JVM-BB27-export/arity/native-subset/accepted18-9 checks and synthetic design wrapper checks
pass unchanged. Diff-check/13local guide links pass. Local191-file library-only bundle/current
bytes/CRC verified, apps/private/raw/cache/build excluded and primary artifacts untouched. Only
explanatory docstring formatting after broad checks; no implementation/test changes afterward.


## Synchronous core/native runner wait interruption — October13,2026

New focused JVM-BB2tests86assertions pass. Mock all6arity routes rethrow exact exception/restore flag/
one start. Real synthetic common-Claude/common-Codex/native-Claude/native-Codex paths keep original
handle pending/direct child alive/exact stdin/no stop reason after caller interruption; explicit
later collection or cancellation settles same handle/stops child. No new launch/cancel/result rewrite.
Initial nonexistent mock cwd caused input error, fixture corrected to actual owned directory; existing
one-shot validation preserved. Corrected redBB2/86 had10expected flag failures, green zero errors/fails.
Catch starts only after successful start!, raw native promise semantics unmodified. No descriptors,
core dependencies, public exports/tier promotion; prior optional11/1091 retains recorded scope.
No paid native/Due/review/auth/A-B/app/history calls. Independent review/packaging gates pending.

Final full JVM-BB each666tests14598assertions exit0/zero failures-errors. Optional11/1091 unchanged
prior scope/no schema changes, not rerun. Public export/arity/tier/inventory and source bundle checks
recorded below. No implementation/test edits after broad checks.

Final JVM-BB27-export/arity/native-subset/accepted18-9 inventory passes unchanged, diff-check and
23local changed-guide links pass. Local192-file library-only reference bundle CRC/current bytes
verified; excludes apps/private/raw/cache/build, primary artifacts untouched. No review/merge claim.


## Interrupted host cleanup — October13,2026,23:58 Pacific

Controlled disposable Python child ignoring SIGTERM reproduced prior internal terminate! behavior:
pre-interrupted cleanup threw InterruptedException/flag false/direct child still alive. New two
fixtures42assertions cover both helper arities/pre-interrupted and mid-grace interruption (fixture
SIGTERM marker, no timing guess), assert stopped direct child before rethrow/flag true/bounded return
and no graceful cleanup-complete claim. RedBB2/42 had12expected flag/live-child failures, no errors.
Narrow fix retains first wait interruption, force-signals observed descendants/root, waits against
a single forced-stage monotonic deadline, restores flag/rethrows after attempted cleanup. No
new worker/retry/default/provider call/root-status rewrite/public control. Existing500ms normal
grace/1000ms forced stage/termination map domains/helper1-2arity preserved. Stop may fail; syscall
latency and arbitrary diagnostic callbacks are not hard wall-clock bounded by timed waits.

Focused JVM-BB cleanup/process/session/runner checks each61tests1921assertions passed. A separate
JVM synthetic Process double repeatedly threw the same interruption:72wait calls/1023ms, decreasing
forced-stage remaining budgets, exact first exception rethrown/flag true/explicit did-not-exit
diagnostic. It intentionally reported alive; this is deadline/exception evidence, not real-child
termination proof. BB cannot proxy java.lang.Process in that exploratory probe (No matching clause);
actual-child fixtures pass both runtimes. No portability or supervising-worker completion claim
from the JVM double. Full-suite evidence recorded below. Optional11/1091 retains prior shape scope,
no descriptor changes/no repeat. Compatibility: internal cleanup ownership hardening only, public
27exports/18supported9experimental unchanged. No paid native/Due/A-B/review/auth/history/app/primary
REPL/trial/artifact effects. Review and packaging acceptance pending; not merge-ready/released.

Next bounded chunk: separately examine one-shot/owned-stdio supervisor settlement when the cleanup
helper rethrows after stopping a child, before claiming worker-level completion/flag guarantees.
Do not infer that user cancellation interrupts the supervisor or equals native provider interrupt.

Final full JVM-BB each668tests14640assertions exit0/zero failures-errors. Optional11/1091
unchanged/not rerun. Public27-export/exact-arity/native-subset/accepted18-9 inventory both pass;
no implementation/test edits after broad checks. Guide links/diff/local bundle checked separately.

Final11local changed-guide links/diff-check pass; local193-file library-only reference bundle
CRC/current bytes verified, apps/private/raw/cache/build excluded and primary outputs untouched.


## Owned supervisor closure after cleanup interruption — October14,2026,00:26 Pacific

Controlled post-cleanup rethrow fixture uses an actually stopped disposable child then throws
InterruptedException with worker flag set, equivalent to the earlier cleanup helper's outward
interruption behavior. No real provider/worker interruption API or native control request.
One-shot both-provider cancellation keeps first cancelled status/error, one terminate! call,
original result collection/stopped child, captured supervisor returns with flag true. Owned
stdio both-provider pending reader gate exposed loss of flag/supervisor InterruptedException:
child stopped but original done promise never delivered/common close timeout/stale process facts.
RedBB2tests52assertions had14expected owned-settlement failures/no errors; one-shot passed.

Narrow production change only in owned-stdio supervisor drain/settlement: capture/clear restored
worker flag locally, await each existing task once for at most100ms, retain incoming drain
interruption, deliver original done/current actual child facts, restore flag in finally. No
new worker/retry/replaced promise/lease/write/root turn/control/native cause/default; existing
cleanup error diagnostic/first close cause/helper fallback unchanged. Timeout of drain is not
reader completion proof. Closed does not mean successful native root or whole-tree cleanup.

New3tests74assertions exercise both public owned providers/open-close-repeat snapshot/actual
stopped child/correlated first local-close/cleanup diagnostic/no user-turn submission, plus
one-shot both providers. A second drain fixture interrupts actual supervisor at an exact
pending-promise wait entry; one100ms attempt/no retry/flag true/closure delivered. Initially
IBlockingDeref fixture could not load in BB (not supported interface), changed only fixture to
one identity-selected original-promise deref view; no global queue guard or production weakening.
GreenfocusedBB3/74 passed; affected focused/full runtime evidence recorded below. Optional
11/1091 remains prior descriptor scope/no shape change/no repeat. Public27exports/18supported
9experimental unchanged. Direct caller work/no paid/native CLI/Due/review/A-B/auth/history/app/
primary REPL/trial changes. Independent review and packaging acceptance pending/not merge-ready.

Next: investigate whether an interrupt before owned supervisor observes closure needs a separate
cleanup safeguard; controlled synthetic evidence first. This chunk only covers post-cleanup/task
drain interruption, and user cancellation does not imply supervisor interruption/native interrupt.

Affected focused JVM-BB each62tests1909assertions and final full each671tests14714assertions
exit0/zero failures-errors. No implementation/test edits after full checks. Optional11/1091
retains prior descriptor scope/not rerun. Worker flag evidence covers stopped-child post-cleanup
rethrow and held-drain entry; interruption in earlier poll/cleanup fallback remains unprobed.
Public27-export/arity/native-subset/accepted18-9 inventory both pass,11local guide links/diff-check
pass. Local194-file library-only bundle/current bytes/CRC verified; excludes apps/private/raw/cache/
build and primary artifacts untouched. No independent review/integration/publication claim.


## Early owned-supervisor interruption — October14,2026,01:01 Pacific

Explicitly gated supervisor starts after both-provider synthetic public opening. Flag injected
before its first closure poll exposed live child/no terminate! call/lost flag/worker exception/
original done pending/close timeout; already-closed cases kept existing first local-close cause.
Initial test-vars probe displayed20failures but returned0 because the scratch runner omitted
aggregation/exit logic; not a passed check. Correct counted redBB1test60assertions20expected failures/
0errors exit1. No native provider/model/task call or public worker interruption interface.

Narrow fix: worker-wide interruption record/finally; early poll InterruptedException closes
admission with existing {:kind :transport :reason :cleanup}, then runs same cleanup/drains/
settlement. Existing close! atomic first-cause authority/no callback grant/message adoption unchanged.
Catch concrete cleanup InterruptedException/current flag and fallback wait interruption before
it can be lost, restore worker flag after settlement. Existing normal-grace/forced/fallback/drain
budgets/one original supervisor/closure promise unchanged; no new retry/reopen/native interrupt/
control/root/worker/default/supported export. Stopped direct child is not descendant/root proof.

Two new tests82assertions: both providers with open versus already-closed admission, exactly1
terminate! call/stopped child/original done/snapshot/repeated closure/first cause/no user turn;
cleanup exception with consumed flag then actual live-child fallback cleanup/restored worker flag.
Initial fallback probe5/156 had1failure from fixture naturally exiting when writer closed stdin.
Added explicit hold_after_stdin toy setting to both synthetic peers, default frames/EOF unchanged,
retained the live-before-fallback assertion. No production acceptance weakening. Final focusedBB
5/156 passed; Python peers compile without cache writes. Other affected checks below.

No shared data descriptor/native domain/tier/arity changes; optional11/1091 prior scope/not rerun.
Due caller policy read/direct work, no delegation/runtime/review/A-B/auth/history/native CLI/app/
primary REPL/trial effects; independent review and packaging acceptance pending/not merge-ready.
Next bounded slice: controlled caller interruption during public session/close!'s explicit local
cleanup wait. Its catch path was source-inspected, not a reproduced/fixed bug. Preserve current
cleanup reports/native ownership/wait versus host/native cancellation; no paid baseline repeat.

Affected focused JVM-BB each64tests1991assertions and final full each673tests14796assertions
exit0/zero failures-errors; no implementation/test changes afterward. Optional11/1091 not rerun/
prior descriptor scope. JVM-BB public27-export/exact-arity/native-subsets/accepted18-9 pass unchanged;
24local changed-guide links/diff-check pass. Local194-file portable library bundle CRC/current
bytes verified, apps/private/raw/cache/build excluded and primary outputs untouched.


## Caller interruption during managed cleanup wait — October14,2026,01:30 Pacific

Controlled actual original connection/done promise: both synthetic providers retain open
child after stdin EOF, helper gate holds original supervisor cleanup, caller closes admission
then waits on original done. Both already-interrupted and mid-wait caller variants returned
the existing failed cleanup map but cleared caller flag. Counted redBB1test80assertions4expected
flag failures/0errors exit1; other76assertions already passed. Worker flag false/one opening/one
cleanup/first local-close/pending original done/live child preserved; no public replacement wait
promise or registry. Three-line InterruptedException catch restores caller flag/returns same
{:status :failed :error {:kind :transport :reason :cleanup}}, broader failure catch unchanged.
It does not rethrow like await-turn/control/structured; old cleanup result authority is retained.

Two new tests99assertions: four real public close cases/return-map/flag/original promise identity/
admission closed-cleanup pending/worker unaffected/exact one open-cleanup/no user turn; release
original worker then same-handle explicit closure collection/stopped child/repeatable result.
Additional rejected Codex initialization then interrupted cleanup retains original RPC reason/
code/stage/no public handle, pending/live before release and original done/stopped child after.
FocusedBB3/159 then4/178 green, affected runtime evidence below; no executed green-test failures.
No native domain/error/report shape/default/retry/turn/control/worker change; same fixed arities/
27exports/18supported9experimental. Shared failed-open helper only guarantees interrupted cleanup
wait flag preservation, not every opener stage. Optional11/1091 prior descriptor scope/not rerun.

Due policy read/direct caller, no model delegation/review/A-B/paid native/auth/history/app/primary
REPL/trial actions. Independent review and packaging acceptance pending/not merge-ready.
Next: inspect/probe caller interruption during Codex common opening initialization/thread waits,
synthetic only, before making a universal opening flag claim. No baseline paid repeat.

Affected focused JVM-BB each26tests737assertions, final full each675tests14895assertions exit0/
zero failures-errors. No implementation/test changes after full checks. Optional11/1091 prior
descriptor scope/not rerun. JVM-BB27exports/exact arities/native subsets/accepted18-9 pass unchanged;
24local changed-guide links/diff-check pass. Local194-file library-only source bundle CRC/current
bytes verified, apps/private/raw/cache/build excluded, primary outputs untouched.


## Caller interruption during Codex common setup — October14,2026,02:05 Pacific

Original native initialize reply and projected thread-result waits each lost common opener
caller flag while keeping expected failed stage/setup error/closed cleanup/no handle. Fixture
markers after complete recorded RPC pin the wait phase; before-wait flag and mid-wait interrupt
variants. One missing test delimiter fixed before assertions. First redBB1/80 had8failures:4
flag losses and4 spy double-counts because native request!3arity delegates through4arity var.
Corrected fixture spy only at actual4arity boundary, no production/RPC weakening; corrected
red1/80 had4expected flag failures/0errors exit1 (76other assertions passed).

Common opener failure boundary records concrete InterruptedException, clears any collaborator-
restored caller flag locally for the existing bounded cleanup attempt, restores in finally.
Exact stage/error report/no returned handle/native admission and params/explicit separate setup
budgets/child cleanup/one original connection-promise pipeline unchanged. No retry/reopen/native
interrupt/root turn/worker/promise/registry/new default/shape/export/tier. Sent setup can have
remote effects even when owned child stops; closure isn't remote rollback/completion proof.

One new test124assertions: six variants/actual native written-and-recorded request/original reply
settled closed/RPC pending0/thread projected promise identity and closed result/one open-cleanup/
exact setup methods/stopped child/no user turn. Additional native collaborator wrapper restores
flag before original exception rethrow; identity-selected caller done-wait observes flag false
during bounded cleanup, flag true on return. Native code itself unchanged; no direct-native
initializer flag guarantee/public promotion. BB5/258 then expanded5/302 green; Python marker-only
peer compiles without cache writes/default output unchanged. Affected/full runtime checks below.

Optional11/1091 prior descriptor scope/not rerun/no data shape changes; public27exports/18supported
9experimental retained. Due caller policy read/direct work; no model delegation/review/A-B/paid
native/auth/history/app/primary REPL/trial activity. Independent review/packaging acceptance pending/
not merge-ready. Next: review/consolidate the verified caller-versus-worker interruption behavior
in the supported public lifecycle docs/examples, no new features or paid repeats for that slice.

Affected focused JVM-BB each32tests861assertions, final full each676tests15019assertions exit0/
zero failures-errors; no implementation/test edits afterward. Optional11/1091 prior descriptor
scope/not rerun. JVM-BB27exports/exact arities/native subsets/accepted18-9 pass unchanged;24local
changed-guide links/diff-check pass. Library-only194-file source bundle CRC/current bytes verified,
apps/private/raw/cache/build excluded and primary outputs untouched.


## Public lifecycle reference consolidation — October14,2026,02:26 Pacific

Documentation-only release-readiness slice: PUBLIC-API now has one caller-outcome/owned-work
reference for synchronous waits, raw deref, managed root/receipt/structured awaits, opening and
cleanup waits. Separate budget/control table distinguishes invocation deadline, local waiting,
host cancellation, native control receipt/root settlement and direct-child cleanup. Arbitrary
callback/launch/native-only interruption behavior remains outside these scoped guarantees.
Canonical example comments explain retained handles and thrown versus returned failures;
reader forms are byte-independent equal to the prior example, so executable forms are unchanged.
API-AUDIT/RELEASE-READINESS link to the consolidated reference; accepted27exports/18supported9
experimental unchanged. Corrected history prose: internal explicit-file metadata prototype exists,
public discovery/recall is unexported; no new private-history access is authorized.

JVM-BB scratch checks pass: actual exports/exact arities/native option subsets/accepted18-9,
unchanged example reader forms, default-main usage and both provider plans under guarded execution
entry points. Printed plans are identical across runtimes. No executed failures, source/dependency/
API/feature change or new committed tests. Reused full676tests15019assertions per runtime from
6a9a00e and optional11/1091 prior descriptor scope, neither repeated for prose/comments.
Changed-guide local links/diff-check and library-only194-file bundle/current bytes/CRC checked;
apps/private/raw/cache/build excluded, primary artifacts untouched.

Due policy read/direct caller work; no delegation/review/A-B/paid native/auth/history/app/primary
REPL/trial actions. Independent review and packaging acceptance remain pending/not merge-ready.
Next: audit supported one-shot callback failure/loss ownership and documentation against current
implementation/synthetic evidence, before proposing any change. No automatic paid baseline repeat.


## Supported one-shot callback audit — October14,2026,02:54 Pacific

Source audit of process observer/evidence/native facade mapping and existing synthetic tests.
PUBLIC-API now documents common envelope versus original native string-keyed payload, daemon
FIFO admission,64-entry queue/overflow/unstarted closure discard,100ms optional grace/deadline
accounting, original result authority and frozen counters. Completed observer count includes
thrown callbacks; in-flight at closure is not later liveness. Admitted host code can outlive
result delivery and have its own effects; cancellation cannot revoke/undo it. No callback join,
reliable delivery, permission response, byte-memory bound or native-protocol normalization.

Clarified a documentation gap: last16 diagnostic entries is a count limit, not a character cap
or redaction of caller exception messages. Actual process message helper preserves getMessage
(or class name); no separately bounded callback text policy is implemented. No new bug/fix or
runtime field/domain claimed from this source audit. Linked accepted audit/release/extended
reference and added comment-only observer inspection to canonical example; executable reader
forms unchanged. Public27exports/18supported9experimental remain accepted/unchanged.

Fresh existing focused JVM-BB each7tests107assertions, zero failures/errors: projection unaffected
by callbacks, native facade evidence (Claude raw callback; Codex result), slow callback success,
projection deadline, both-provider blocked flood/late error frozen facts, responsive cancellation
and quick FIFO/early-error diagnostics. Common both-provider tests plus shared native wrapper
source inspection do not invent a new direct Codex-native callback-specific live proof.
JVM-BB inventory/exact arities/native subsets/accepted18-9/default-main/guarded plans and unchanged
reader forms pass; printed plans identical. No new committed tests or production/dependency/API/
tier changes. Reused full676/15019 per runtime from6a9a00e and optional11/1091 prior shape scope;
not repeated. Guide links/anchors/diff and library-only194-file current-byte/CRC bundle checked,
apps/private/raw/cache/build excluded, primary artifacts untouched.

Due policy read/direct caller work; no delegated review/A-B/paid CLI/auth/history/app/primary
REPL/trial activity. Independent review/packaging acceptance pending; not merge-ready.
Next: assess a bounded local callback exception-message policy and its compatibility before
implementation; preserve original native payloads/outcomes and observer counter authority.


## Bounded local callback diagnostic text — October14,2026,03:28 Pacific

Compatible supported-interface hardening: only stored local callback-error message now uses the
existing suffix helper/final2048UTF-16 code units. Short/empty messages and class-name fallbacks
within that limit remain exact. Original Throwable/native frames/root outcome/diagnostic kind/
observer counter authority unchanged; no message redaction, general diagnostic or caller-memory
bound, callback revocation or publication safety promise. Existing last16 diagnostic entries and
observer64 queue/100ms optional grace unchanged. No new arity/export/tier/shape/dependency.

One controlled synthetic test156assertions: both providers, literal whitespace/newline/Unicode/NUL,
empty/nil-message class fallback, exact2048lambda units, oversize prefix plus retained lambda suffix,
65536-unit message plus end marker. Original gated child holds terminal until second serial callback
proves first thrown-error catch/finally completed. Checks local bound/exact suffix/no ex-data/original
exception unchanged, one error count, native completed text/terminal kind and stopped direct child.
RedBB1/156 had8expected oversized-message failures/0errors (148other assertions passed); production
constant plus callback-only tail expression then JVM-BB1/156 and observer group8/263 passed.
No test acceptance weakening or executed unrelated failure. Native facades share the path; this
new test is common both-provider scope, not a paid native callback-specific proof.

Final full JVM-BB each677tests15175assertions exit0/zero failures-errors, no source/test edits after.
Optional11/1091 prior descriptor scope/not rerun (no descriptor change). Actual public27exports/
exact arities/native subsets/accepted18supported9experimental pass both. Public/audit/extended/release
references updated to distinguish callback cap from other diagnostics and redaction. Local guide
links/anchors/diff and194-file library-only source bundle/current bytes/CRC checked; apps/private/
raw/cache/build excluded, primary artifacts untouched.

Due caller policy read/direct work; no delegation/review/A-B/paid native/auth/history/app/primary
REPL/trial actions. Independent review/packaging acceptance pending; locally verified/not merge-ready.
Next: refresh dated PORTABILITY.md evidence/reproduction claims against current validation/native
coverage ledger; no new OS/JDK/platform guarantee, environment install or paid baseline repeat.


## Portability evidence reconciliation — October14,2026,03:58 Pacific

Documentation-only audit of PORTABILITY against validation/native coverage and actual public
inventory/source types/deps/tasks. Removed current-reading claims that only original three paid
calls exist or actual RPC handshake remains unverified. Preserved dated initial one-shot/REPL/
toolbox evidence and latest paid native harness16:08Z October13, distinct from failed Due review.
Coverage summary now separates ordinary-root groups from four public common control counterparts
and retains old BB Codex1/15 versus later1/16 harness scopes. No raw evidence/history read.

Clarified shared API versus runtime class support, one-shot original promises versus opaque
managed handles, actual toy peers versus native effects, caller/worker interruption and current
callback text limits. JVM-only repeated-wait Process double/BB NIO import restrictions remain
explicit, not relabeled as cross-runtime proof. README/release/portability identify intended17+
minimum versus recorded21 JVM/macOS/BB1.13.225; Linux/Windows/other runtimes/fresh artifact consumers
remain unverified. No minimum/runtime/version metadata change, environment install or stronger
platform/schema/approval/descendant/accounting/persistence guarantee.

Fresh JVM-BB scratch inventory27exports/exact arities/native subsets/accepted18supported9experimental,
default-main/guarded both-provider plans/unchanged example reader forms pass; printed plans match.
No source/test/dependency/arity/tier change, new tests or executed failures. Reused full677/15175
frome76dfb3 and optional11/1091 prior descriptor scope; neither broad nor optional repeated.
Changed-guide links/anchors/diff and194-file library-only bundle/current bytes/CRC checked;
apps/private/raw/cache/build excluded, primary artifacts/runtime/REPL/trial untouched.

Due policy read/direct caller; no delegation/review/A-B/paid CLI/auth/history/app/primary actions.
Independent review/packaging acceptance pending; locally verified/not merge-ready.
Next: prepare a local candidate review packet/checklist for supported lifecycle hardening and
experimental exclusions, source/test provenance and remaining gates. No automatic Due retry
without relevant external change/explicit decision, no claim that packet preparation is review.


## Local pinned lifecycle review packet — October14,2026,04:33 Pacific

Prepared REVIEW-HANDOFF.md/edn, not independent review or merge readiness. Candidate85ace09 full
commit/tree pinned; comparison20de90e includes first281c7cc managed-wait fix, not a proposed main
merge base. Source/test delta23paths exposed; seven-production-file lifecycle focus separated
from internal history lane and earlier experimental structured baseline, not a whole-library or
artifact audit. Exact inventories/arity/tier snapshot, reused checkpoint evidence/failures,
first-cause/resource/promise/caller-worker/native-local rules, reviewer questions and release gates.
Future review must name actual revision/tree; packet commits do not silently retarget the candidate.

Fresh ignored library work/reviews directory contains full source/tests patch123624bytes and
focused lifecycle patch19790bytes. Deterministic Git options/SHA256 recorded in manifest; patch
bytes regenerate exactly, base ancestry and emptye76dfb3..85ace09 src/test/examples/deps/bb diff
verified. No app/deps/bb change in comparison delta. No patch/raw trace/private history/upload or
artifact content staged. Manifest is static documentation data, not a new runtime descriptor/API.

JVM-BB scratch EDN roundtrip/commit-tree/path/diff/audit hashes/candidate gates/public27exports/
exact arities/native subsets/accepted18supported9experimental pass. Initial scratch checker extra
closing delimiter ended let early, both runtimes had read-bytes scope compilation errors; checker
only corrected, no library test/code failure. Fresh Git regeneration/ignored status/source equality
checks pass. Reused full677/15175 frome76dfb3, optional11/1091 at02924f5, older JVM pre-guard versus
post-guard focused/BB full scopes retained; no broad/optional/native repeats or new library tests.
Changed-guide links/diff and196-file library-only bundle/current bytes/CRC checked; apps/private/
raw/cache/build excluded, primary outputs/runtime/REPL/trial untouched.

Due policy read/direct caller; no delegation/review/A-B/paid CLI/auth/history/app/primary actions.
Prior Due281c7cc review failed pre-review, no new answer/provider availability/binary mapping claim;
no retry/substitute/publication. Independent review/packaging acceptance still pending/not merge-ready.
Next: audit one-shot stdout/last-message UTF-8 decoding and exact-string/byte-limit error authority
from source and existing fixtures before any probe/change; no assumed defect or paid baseline repeat.


## UTF-8 decoding and byte-cap audit — October14,2026,05:00 Pacific

Source audit: stdout jsonl/frame-reader and Codex artifact/read-utf8! both use String(bytes,UTF_8)
after bounded accumulation; owned stdio shares frame-reader. Existing fixtures cover valid Unicode,
frame endings/buffer boundaries/exact byte caps/oversize/growth/symlink behavior, not malformed bytes.
No production change or strict encoding promise inferred from byte limits/strict JSON syntax.

Fresh JVM-BB in-memory scratch probe outputs match: lone continuation80, truncatedC2, overlongC0AF,
surrogateEDA080, out-of-rangeF4908080 replacement units and valid literalEFBFBD (U+FFFD). Six cases
at frame EOF/LF/CR/CRLF and answer EOF; under limit1, malformed80plus78 still fails output-limit/
limit1/observed2 before decoding. Invented in-memory Claude terminal/Codex answer evidence with
41 80 42 can project completed A-U+FFFD-B, not actual owned provider/model/completion evidence.
No real child/CLI/filesystem artifact/provider-history/auth read, no malformed-native-run or
historical unexplained Codex failure cause/fix claim. Valid literal replacement char means a
post-decode U+FFFD detector would reject valid text and cannot restore original bytes.

Public/extended/release docs explicitly distinguish exact decoded string from byte-faithful wire
or strict UTF-8 validity. First multi-file patch context mismatch made no changes, corrected exact
context; no executed probe failures. Future strictness must deliberately map local decoding error,
preserve all valid Unicode/literalU+FFFD and raw-cap precedence, and fixture-check shared owned-stdio
admission/first-cause/cleanup/root/control before claiming managed coverage. No silent admission
change/runtime helper/dependency/new public field/schema/tier or new committed tests this slice.

Actual27exports/exact arities/native subsets/accepted18supported9experimental pass JVM-BB.
Source/test/example/deps/bb equality to pinned85ace09 retained; review packet not retargeted/reviewed.
Reused full677/15175 e76dfb3 and optional11/1091 earlier scope, no broad/optional/paid repeats.
Changed-guide links/anchors/diff and196-file library-only bundle/current bytes/CRC verified;
apps/private/raw/cache/build excluded, primary artifacts/runtime/REPL/trial untouched.
Due policy read/direct caller; no delegation/review/A-B/auth/native-history/app/primary actions.
Independent review/packaging acceptance pending; locally verified/not merge-ready.
Next: design the explicit strict UTF-8 helper/error mapping and compatibility slice, with pure
malformed/valid-byte regressions before production changes. Shared managed consumers need their
own evidence; no automatic paid probe, native failure/identity invention or old packet approval.


## Strict UTF-8 design and pure prototype — October14,2026,05:28 Pacific

Added UTF8-DESIGN.md: proposed fresh REPORT decoder over already bounded bytes, exact valid
text/literalU+FFFD/BOM/NUL, no trimming/default/fallback/IO. Proposed constant transport/invalid-utf8
without raw bytes/path/offset/native ID/cause. Compatibility explicitly narrows malformed-byte
admission only when later wired. Current process stdout catch would discard helper reason; owned
stdio fail! would map generic stdout; shared common reason enum also needs explicit review.
Separate stdout/artifact/owned/common mappings and first-cause/native-local/resource/cleanup gates
documented, no broad arbitrary ex-data admission or consumer settlement proof. Current replacement
readers/admission/source/test/dependencies/exports/arity/tier remain unchanged.

Pure scratch CharsetDecoder prototype JVM-BB each2tests121assertions exit0/zero failures-errors:
14valid cases include Unicode boundaries/empty/literalU+FFFD/retainedBOM/NUL/CR/LF;17malformed
cases cover truncation/overlong/surrogates/range/illegal leads/continuations. Exact bounded error/
absent cause/input unchanged and valid follow-up after errors checked. Both existing readers still
replace A-80-B;80-78 limit1 output-limit precedes decode. No child/provider/artifact file/private
history/auth read; pure bytes are not managed/root/control/cleanup/native efficacy evidence.
Prototype SHA256 recorded in design, scratch not shipped/durable test gate. No executed failures.

Fresh JVM-BB actual27exports/arities/native subsets/accepted18supported9experimental pass.
Source/test/examples/deps/bb diff to pinned85ace09 empty; old prepared review packet not retargeted.
Reused full677/15175 e76dfb3 and optional11/1091 prior descriptor scope, no redundant suite/native
repeat/new committed tests. Changed-guide links/anchors/diff and197-file library-only bundle
current bytes/CRC checked; apps/private/raw/cache/build excluded/primary artifacts untouched.
Due policy/direct caller/no delegation/review/A-B/paid CLI/auth/history/app/primary REPL/trial.
Review/packaging acceptance pending/not merge-ready; source ZIP not consumable JAR.
Next: shared helper/durable pure regressions and bounded reader wiring with raw-cap precedence;
separately actual synthetic one-shot/owned mapping/first-cause/root/control/cleanup fixtures before
claiming managed coverage. Any future source candidate must be freshly pinned for review.


## Internal strict UTF-8 helper — October14,2026,05:53 Pacific

Added internal.utf8/decode: per-call REPORT decoder over supplied byte array, exact valid
Unicode/literalU+FFFD/BOM/NUL, no IO/size selection/normalization/fallback/shared decoder state.
Only CharacterCodingException maps to constant transport/invalid-utf8, no raw bytes/path/offset/
native IDs/cause. New default3tests116assertions:14valid/17invalid cases, exact bounded errors/
no cause/input unchanged/valid call after failure,49167-byte whole-array exact repeated content.
No reader calls it yet; replacement admission and process/owned/common error mappings remain
unchanged/proposed. Stderr/outbound/domain/defaults/public27exports/arity/18supported9experimental/
dependencies/descriptor shapes unchanged. Compatible internal addition, not supported strictness.

Focused JVM-BB each9tests156assertions pass, including unchanged frame/artifact contracts.
Final full each680tests15291assertions exit0/zero failures-errors; no code/test edits after full.
Optional11/1091 retains prior descriptor scope/not repeated. Actual inventory27/arities/native
subsets/accepted18-9 passes both. No executed test failures, no native/paid/Due/review/A-B/auth/
private-history/app/primary REPL/trial actions; default suite uses existing synthetic child peers.
Fresh helper tests aren't actual strict-reader/managed root/control/cleanup efficacy evidence.
Docs mark implemented helper versus pending consumer mappings;43local links/anchors/diff checked.
Local199-file library-only bundle/current bytes/CRC verified/excludes apps/private/raw/cache/build,
primary artifacts untouched. Old review packet remains pinned85ace09/prepared-not-reviewed; new
source diverges and must name its own exact revision/tree for future review. Independent review/
packaging acceptance pending/not merge-ready, source ZIP not consumable release JAR.
Next: wire bounded frame/artifact consumers and known error mapping with malformed/valid/endings/
EOF/raw-cap precedence regressions; separately actual synthetic one-shot/owned first-cause/resource/
root/control/cleanup fixtures and optional descriptor checks when error-reason domain changes.


## Bounded strict UTF-8 reader wiring — October14,2026,06:27 Pacific

Frame EOF/LF/CR branches and bounded Codex answer EOF now call shared strict decoder after raw
byte caps. Malformed bytes fail transport/invalid-utf8; exact valid Unicode/literalU+FFFD/BOM/NUL
remain, no replacement fallback/normalization/retry. Artifact adds last-message context without
raw cause; stdout/owned handlers preserve only exact known helper error, not arbitrary transport
ex-data. Shared closed error-reasons explicitly includes invalid-utf8; three plain/Malli cases
cover both transports and forbidden raw bytes. Other errors/first-cause/budgets/native payloads/
resources/promises/exports/arities/18supported9experimental/dependencies unchanged. Deliberate
pre-release narrowing of malformed admission, not provider failure/identity/effective setting proof.
Stderr and outbound encoding outside this slice.

Reader redBB13tests248assertions52expected failures/0errors under replacement; shell tail command
returned0 after printing runner failures, not passing evidence. Green readers13/248. Six new default
tests plus extended existing cases add176assertions to full count. Focused JVM-BB18tests687assertions
pass: malformed EOF/LF/CR/CRLF, valid exact literal replacement/BOM/NUL, raw-cap precedence, actual
malformed disposable artifact and no raw cause. Synthetic both-provider common stdout rejects bad/
late buffered frames without callback admission, keeps prior identity/narration/event count and
stops direct child. Native/common sync/retained async Codex keeps toy turn.completed/exit0 yet local
artifact failure/no answer-data-last-message promotion/removes owned artifacts. Actual Codex owned
connection invalid bytes close original pending RPC replies/first cause/frozen snapshot/reap child.
No public common managed opening/root/control mapping or Claude invalid-byte settlement proof;
shared-reader use/plain shape validity not that evidence. Those gates remain next.

Final full JVM-BB each686tests15467assertions exit0/zero failures-errors; no code/test edits after.
Optional each11tests1102assertions separate/pass; BB uses JVM-resolved classpath/no home writes.
Public27exports/exact arities/native subsets/accepted18-9 pass both, Python peer compile/no cache,
local guide links/anchors/diff and199-file library-only bundle/current bytes/CRC checked. Synthetic
peer changes opt-in only/default frames unchanged; no paid/native CLI/Due/review/A-B/auth/private
history/app/primary REPL/trial actions. Primary artifacts untouched/excludes apps/private/raw/cache/
build. Old85ace09 review packet excludes this new source; new exact commit/tree needed for future
review, not independent approval. Review/packaging acceptance pending/not merge-ready/no publication.
Next: both-provider actual owned/common managed malformed-before-ready and active root/control
fixtures preserving original resources/native-local outcomes/first-cause/cleanup; no paid probe or
baseline repeat absent source/failure. Broader runtime/descendant/effective native claims deferred.


## Managed UTF-8 opening/root/control fixtures — October14,2026,07:02 Pacific

Three new default tests294assertions use both actual synthetic transports: Codex initialize and
thread-start failure; Claude closed-before-opening-facts versus opened-before-invalid-byte orderings
(local ready, not handshake). Claude former primary setup/connection-closed remains separate from
actual invalid-utf8 cleanup cause; no handle on failed opening, no setup retry/user turn/control.
Test-only native-opener wrapper orders the pre-facts case, not a new production wait/guarantee.
Active roots retain original written/result promises, accepted partial/exact historical identity,
close locally with invalid-utf8/no answer or matching buffered poison terminal promotion. Pending
control written/raw reply/projected receipt/root remain original distinct promises and close with
first encoding cause. Already acknowledged reply/receipt stay settled while original root closes;
not native interruption/cancellation causality. One start/one control per case/no resubmit/retry.
First cause/frozen connection snapshot survives later close attempts; direct child actually stopped.
Not exhaustive races/pre-ack states/descendants/provider-model encoding or effectiveness proof.

First focused BB3/208 had3fixture failures: connection ID lives in original state, and Codex thread
stage has already initialized ready marker. Assertions corrected only/no production weakening;
BB3/208 then pending-vs-acknowledged extension3/284 and final frozen-snapshot3/294 pass. JVM-BB
full each689tests15761assertions exit0/zero failures-errors. After full, private test helper partial
renamed expected-partial to remove JVM core-name shadow warning; final focused JVM-BB3/294 pass.
Full precedes that test-only rename; no production/schema/dependency/API/tier changes. Optional
11/1102 retained7c80a47 descriptor scope/not repeated. Public27exports/arities/native subsets/
accepted18supported9experimental both pass. Opt-in Python gates compile/no cache/default frames
unchanged; local links/anchors/diff and200-file library-only bundle/current bytes/CRC verified.
Due policy/direct caller; product direction read-only via main:docs/PRODUCT.md per replacement
human AGENTS, no main import/merge/app action. No paid CLI/Due/review/A-B/auth/history/primary REPL/
trial activity. App/cadence ownership separate, primary artifacts untouched/excludes apps/private/
raw/cache/build. Old review packet85ace09 excludes new UTF-8 source; review/packaging acceptance
pending/not merge-ready/source ZIP not consumable JAR. Next: pin refreshed exact UTF-8/lifecycle
review candidate and scoped provenance; preparation isn't independent review/no automatic Due retry.


## Portfolio adoption and P001 environment — October14,2026,11:38 Pacific

Verified actual human direction in Agent Lisp meta: full BB/Clajent product; Clojure accepted,
frontend/Squero/Due development paused, meta owns cadence/rollups. Read accepted portfolio and shared
Page sequence3 findings build/evolve/transfer design; no Page edits. Preserve latest existing active
30-minute product prompt/no schedule mutation/restore.2PM Pacific portfolio review not automatic stop.

Created expressly authorized primary ignored work/agent-environment, local-only product-work Git
(no remote); primary/main tracked state still clean/untouched, dashboard/REPL/trial preserved.
Product checkpoint3f6377227da24f76cfecfe95d092ebd17efafcbe/treefc613ae013a90f393f8244f90205be8909fa6610;
62source hashes verified. Library src/deps vendored45files exact33cf572 pin/hashes, not working-tree
following or license adoption. Bootstrap/discover/plan/run/inspect, EDN members, ordinary task code,
mechanical summary/deterministic fake agent through supported Clajent core APIs, retained unique
plans/results/checks/local acceptance/review-not-performed, unfinished/corrupt records unknown.
No workflows/external cancellation/resident service/real-model adapter/transfer proof claimed.

Initial API JVM-BB6/74 pass; generated CLI failed absolute BB paths before task execution. First
relative fix failed macOS parent alias:7/89,13failures1error; canonical endpoint-relative generation
fixed it, no effect assertions removed. Final product JVM-BB7/94 pass plus independent generated
CLI demo bootstrap/discover/plan/mechanical+synthetic runs/inspect same report, rejected CLI retains
completed execution with rejected local checks/exit1. Clojure1.12.5/JDK21/macOS/BB1.13.226 current;
not broader/minimum platform proof. Runtime/test source unchanged afterward; source62 hashes match.
Product source/verification/progress docs retained; license/publication/review pending. No Due/
model worker/A-B/native paid/history/auth activity; old library689/15761/final-focused3/294 and
optional11/1102 evidence reused by exact prior scope, no redundant suites. Curated library bundle
remains library-only/excludes product/local state, primary outputs untouched. Next P002 fixed corpus/
behavior acceptance and deterministic Python report build, then evolution/transfer per shared design.


## P002 findings build — 2026-10-14 11:58 PDT

Read current portfolio/shared Page sequence3/Due policy; direct caller implementation only. Frozen
findings acceptance/corpus checkpointa38f2ca precedes tool/runtime edits; exact contract/corpus
retained, external depth2000 invalid-shape case extends tests without weakening acceptance.
Productc8d0648425f8451485e62c70bfe8d5466632ec56/tree7c4e911e33c54100d9b120c383affd9e8beabd61;
66source files/local-only product-work repository. Python grouped report (file scalar lexical,
error-warning-info, ID sort) plus generated mechanical BB task; exact strings/labels/no path reads.
Small runtime extension for explicit project argument/local check symbol/declared source hashes.
Tool exit2/empty stdout/literal invalid-input stderr retained as completed host call/rejected checks;
check exceptions also retained/rejected. No compare/filter/fresh-lead transfer or teams claimed.

Fresh product JVM-BB10tests188assertions zero failures/errors/exit0; external Python3methods83CLI
invocations pass: all valid permutations/key orders/Unicode plus invalid domains/keys/encoding/JSON/
usage/deep shape. New test delimiter caused BB parse failure before assertions; fixture syntax fixed,
no executed assertion failure. Final source/tool/tests unchanged after checks. Fresh generated demo
run4ea4fa1c-796e-4374-9eed-56a12cdbf0fd accepted/review-not-performed; inspect exact same retained
report. Source66hashes/stage ZIP CRC/current bytes and copied45-file Clajent33cf572 pin verified.
Mechanical process/interpreter/read-output bounds/concurrent load isolation and independent review
remain explicit gaps. Product work/progress.json and local build-stage environment snapshot updated.
Library source/test/API/deps untouched; earlier library suites retain prior scopes/no rerun. No Due/
A-B/provider model/auth/history/app/main/primary REPL/trial or schedule mutation. Meta owns30min
product cadence; frontend/Squero/Due development remain paused. Publication/licensing unadopted.
Next: freeze comparison acceptance/evolve reusable task/tool, then fresh-lead exact-severity transfer.


## P002 snapshot comparison — 2026-10-14 12:25 PDT

Product81136c28765cbf6854d126b4a23687f7d17cbbef/treebe4bfb6b87ef041309b107b70f7aed53e0e0dd57;
69source files/local-only product-work. Frozen comparison acceptance/corpus/tests0a265ad precede
implementation. Reuses Python snapshot validation/canonical fields and mechanical task/check path;
new/resolved/unchanged/changed by exact ID, full before/after, scalar ID order. Report input/output
unchanged; compare command/usage deliberately extends CLI boundary. Fresh JVM-BB13/393 and external
build3methods83CLI cases/compare3methods136CLI cases pass/zero failures-errors. Final source/tests
unchanged after checks. Negative completed/wrong-category result rejected with original exit/output
retained. Isolated copy of prior project discover/plan/run/inspect pass; runcab3a037-7950-40c8-b8fd-
ee2bf7f6d3a1 accepted/review-not-performed. Original9project source files/results preserved; new
69source/9evolved files/45library pin hashes plus stage ZIP CRC verified; progress/snapshot updated.
No library runtime/test/API/deps/tier change/old broad-optional-paid repeat. Due policy direct caller;
no delegation/review/A-B/auth/history/app/main/primary REPL/trial/schedule activity. Independent
review/transfer pending; next prepare frozen severity-filter fresh-lead handoff/explicit allowances.
Interpreter/read-output bounds/mechanical cancellation/load isolation remain product gaps.


## Minimal BB findings trial complete — 2026-10-14 14:10 PDT

Josh resumed sole Clajent15min focus and explicitly approved one three-call Clajent product trial;
other projects/Elixir/frontend paused, full-product81136c2 preserved/deferred. Product35c906731e1f3175
42fcfc51f762009149fafa91/live kitd3d6834. Ordinary BB tasks/one namespace/roles; no consumer deps or
new dependency/launcher/framework. Fixture6/66 pass, no broad library repeat. Exactly3admissions/
fresh Codex roots completed native exit0, stage checks passed; no retry/repair/A-B/Due delegation.
Agent-authored project BB task210checks and caller unchanged Build3methods82cases pass. Fresh same-
provider review accepts exact8file source/check hashes; not kit/library/cross-provider approval.
Caller bb inspect same report/source without new native run. Prior actor blocked-external log stays
intact; later caller pass distinct. Optional actor validation wrapper excluded from four-file BB
example, exact-reviewed code hashes and current210/82checks pass. Source/test/libraryAPI unchanged;
original3/3trial/main/REPL/app/auth/history/schedules untouched. Native result/source evidence local
ignored only. New3/3allowance exhausted; await next decision, recommend keeping kit small. Kit/library
independent review remains pending; no license/build/remote publication or global installation.


## bb-playground shipped skills — 2026-10-14 14:31 PDT

Docs-only product7c6c688550005c06af1fd32133dcad750aadb437/tree16d522dfe87f39c73de1c87d07e6681f32e094f3.
Read README/bb.edn/demo/local libraries; clean c5a484f feat/nrepl reference advanced concurrently to
clean main e59dd2e. Committed selected sources/hash/diff checked; nREPL/app additions not adopted.
Concise capability skill: built-ins/deps/pods selection, native task composition/CLI/checks, optional
JVM/Java/separate deps role, on-demand pod namespace/data/stream/error/cleanup limits, provenance and
portability. Primary docs plus installed pod API presence checked without loading a pod. Separate
BB toy dependency-value/imperative/parallel/return-value and CLI/JSON/process5assertions pass;3local
links/diff pass. No reference tasks/hook/format/build/watch, added dependency/pod/JVM execution,
provider call or allowance change. Existing6/66/82/210 scopes reused, not rerun. Playground/main/app/
other projects untouched; minimal trial still3/3exhausted, independent kit/library review pending.
