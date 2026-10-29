# Opt-in native integration checks

These groups launch the real `claude` and `codex` CLIs and make paid model calls.
They use the existing local authentication; do not set bare mode or rewrite
authentication for them. None of them is part of the default suite (`bb test`,
`clojure -Srepro -M:test`), even when the opt-in flag is set, and none retries a
failure or switches model or provider. A timeout or error ends that attempt;
investigate before running it again. Results for each group, by runtime, are
summarized in [NATIVE-COVERAGE.md](NATIVE-COVERAGE.md).

Only the exact environment value `CLAJENT_LIVE_TESTS=1` enables a group. Without
it, the runner and its direct helpers skip without probing a binary, credentials
or the network. Optional explicit model overrides are `CLAJENT_LIVE_CLAUDE_MODEL`
and `CLAJENT_LIVE_CODEX_MODEL`.

| Babashka task | JVM alias | Provider | Model turns per run |
| --- | --- | --- | --- |
| `test:live` | `:live` | Both, or one named | 1 per provider |
| `test:live:managed` | `:live-managed` | Both, or one named | Claude 2, Codex 1 |
| `test:live:context` | `:live-context` | Both, or one named | Claude 3, Codex 2 |
| `test:live:common` | `:live-common` | Both, or one named | 1 per provider |
| `test:live:common:controls` | `:live-common-controls` | Exactly one named | At most 2 starts, 1 interrupt |
| `test:live:continuation` | `:live-continuation` | Claude | At most 2 |
| `test:live:controls` | `:live-controls` | Claude | At most 2, 1 interrupt |
| `test:live:codex:steer` | `:live-codex-steer` | Codex | At most 2 starts, 1 steering input |
| `test:live:codex:interrupt` | `:live-codex-interrupt` | Codex | At most 2 starts, 1 interrupt |
| `test:live:codex:structured` | `:live-codex-structured` | Codex | 1 |
| `test:live:codex:queue` | `:live-codex-queue` | Codex | 1 submission, at most 1 selected start |
| `test:live:codex:queue:observe` | `:live-codex-queue-observe` | Codex | 1 submission, no explicit start |
| `test:live:codex:queue:control` | `:live-codex-queue-control` | Codex | At most 2 starts, 1 submission, 1 interrupt |
| `test:live:codex:queue:mutation` | `:live-codex-queue-mutation` | Codex | 1 start, 3 submissions, 1 interrupt |
| `test:live:codex:queue:selection` | `:live-codex-queue-selection` | Codex | 2 explicit starts, 2 submissions, 1 interrupt; 3 expected turns |

Run a group with either runtime:

```sh
# Disabled by default; these skip without launching anything:
clojure -Srepro -M:live
bb test:live

# Enabled:
CLAJENT_LIVE_TESTS=1 clojure -Srepro -M:live
CLAJENT_LIVE_TESTS=1 bb test:live

# One provider only, where the group accepts a selector:
CLAJENT_LIVE_TESTS=1 bb test:live claude
CLAJENT_LIVE_TESTS=1 clojure -Srepro -M:live codex
```

Turn counts are request counts, not billed-call ceilings: a steering input or a
queued input can cause additional generation inside a turn, and native budgets
are not guaranteed hard billing limits.

## Common settings and evidence

Every group uses a new disposable empty cwd and a random literal marker or
token, and checks the exact answer rather than accepting any completion. Prompts
ask for no tools, files, network or delegation; these are requested controls, not
proof that every tool is absent. Claude groups request `tools []`, `dontAsk`,
safe mode, strict MCP selection, at most three native turns, a 1 USD budget and
`haiku` unless overridden. Codex groups request a read-only sandbox, approval
`never`, disabled web search and multi-agent, and low effort; most also use an
ephemeral thread. Requested settings are retained separately from what the
native side reports. Effective model, usage and cost are kept as native data and
not normalized or summed.

Waits are bounded: 90 seconds for active, root and reuse waits, 10 seconds for
initialization, thread creation, start and control replies, and 5 seconds for
cleanup. Every group closes its owned child, checks that it stopped, and deletes
the disposable cwd without following symlinks. Closing the direct child does not
prove descendant termination.

Results print curated evidence only, without raw prompts, events, stderr or
credentials. Groups write raw diagnostics, capped at 2048 observation records
plus failure summaries, as EDN files under `work/live-runs/` relative to the
working directory. Keep these local; never commit or upload them.

## One-shot smoke (`test:live`)

Exercises Claude print and Codex exec through `core/start!`: the native adapters
plus the common result, callback and process projection. Each fresh turn asks
for one fixed structured marker. Passing requires completed status, the exact
decoded marker, an observed session, exit 0, observed events, a stopped child and
an empty cwd.

## Hermetic context (`test:live:context`)

Two fresh turns per provider: an ambient control turn, then one with a
hermetic `:context` (see [CONTEXT-HERMETICITY.md](CONTEXT-HERMETICITY.md)) and
a house rules file holding a random marker. Claude gets a third, hermetic with
`:keep #{:user-settings}`, which loads the user source, so only
`claudeMdExcludes` keeps the user rules marker out. Before each turn the group
places other markers in the ambient sources: the project's `CLAUDE.md`,
`.claude/CLAUDE.md` and `AGENTS.md`; for Claude, a user rules file, a user
skill and the project's auto-memory `MEMORY.md` in the user's Claude config
directory; for Codex, a skill in the project's `.agents/skills`, a skill in the
user's `~/.agents/skills`, and an `AGENTS.md` and a skill in a stand-in for the
user's Codex home that links to the real `auth.json`. The ambient Codex turn reads
the stand-in through a wrapper that sets `CODEX_HOME`; the hermetic one links
the stand-in's `auth.json` into its generated home. Each turn reports the
house marker, every `CLJMARK-` string it can see, and the output of
`printenv HOME` and `printenv CLAJENT_LIVE_TESTS`. The control passes when it
completes and reports every placed marker, the real `HOME` and
`CLAJENT_LIVE_TESTS=1`, which shows the markers are where the CLI reads them.
The hermetic turn passes when it completes and reports the house marker, no
other marker anywhere in the answer, the real `HOME`, and an empty
`CLAJENT_LIVE_TESTS` (it is set for the group but not on the allowlist). The
Claude turn that keeps the user's settings passes when it completes and reports
the house marker and no marker other than the user skill's, which comes with
the user's settings.
`clajent.context-live-harness-test`, in the default suite, runs the same
support code against the provider double and stand-in directories.

Unlike the other groups, this one writes to the user's Claude config
directory and `~/.agents/skills`: new, uniquely named files and directories,
removed when the turn ends; a directory it created that something else wrote
into is kept. It does not change existing files, so the user's own
`~/.claude/CLAUDE.md` is not edited and its exclusion is not verified here: the
user rules marker sits beside it and is excluded by a different
`claudeMdExcludes` entry (`<config>/rules/**`, where `CLAUDE.md` has
`<config>/CLAUDE.md`). Hermetic owned sessions are not part of this group; they
are tested only against the provider doubles.
The ambient Claude turn loads the user's settings, hooks and plugins as any
`claude -p` does; it gets `--strict-mcp-config`, so the user's MCP servers do
not start. Claude asks for Bash limited to `printenv` and the Skill tool, so
skills are listed; it does not use safe mode, which would hide what the group
checks. A machine with auto-memory turned off fails the control, since the
memory marker cannot be seen there either.

## Managed smoke (`test:live:managed`)

Exercises basic owned Claude duplex and Codex app-server turns: two sequential
Claude turns on one requested fresh session UUID, and one Codex turn on an owned
stdio endpoint (not daemon discovery). Side observations are drained while
waiting for root completion. Wait expiry closes the owned connection and keeps
local diagnostics. `claude` selects two turns and `codex` one.

## Common managed-interface smoke (`test:live:common`)

One fresh turn per provider through the public common path: open, start, observe,
await, turn snapshot, session snapshot and close. Passing requires a completed
exact marker (after whitespace trim), a successful native terminal with matching
connection and session-or-thread/turn identity, no observed action, a stopped
direct child and an empty cwd. Codex requests reviewer `user` and disables
shell, apps, multi-agent and web search in its thread config. This group does not
interrupt roots. Bounded side inspection catches available actions; it cannot
undo an execution or establish complete inactivity.

## Public common interrupt (`test:live:common:controls`)

Exactly one `claude` or `codex` argument is required; omitting it, naming both or
repeating one is rejected before any resource is created. One owned connection,
at most two start attempts and one interrupt attempt.

The interrupt is requested only after an active scoped partial and a pending
root are observed; an early natural completion fails rather than skipping. The
written acknowledgment must match the exact active identity and native request
ID. Root settlement must independently match that identity and the native
terminal: Codex `interrupted`, Claude root `error_during_execution` with
`is_error` true (an opaque native cause). Only then does an explicit reuse turn
start on the same connection and session or thread, and it must succeed with the
exact nonce. A receipt alone never starts reuse. Deferred permission or approval
requests and observed tool actions fail the group.

## Claude close/resume (`test:live:continuation`)

At most two Claude turns on distinct owned processes. The first turn uses a fresh
random session UUID with persistence enabled and seeds a random token; after its
child stops, the second turn resumes that session in the same cwd with a prompt
that omits the token. Observed session ID and exact token recall are checked
separately. A first-turn or cleanup failure prevents the resume. The toy session
intentionally persists in native history; cleanup deletes the cwd, not history.

## Claude interrupt/settlement/reuse (`test:live:controls`)

A bounded text-generation turn with partial messages enabled. The control is sent
only after an observed session and root partial text on an unfinished turn.
Local flush, native acknowledgment (matching session, connection and local
index), the root terminal (`error_during_execution`, `is_error` true) and the
reuse turn are distinct checks. A natural success or an unrelated error subtype
fails without a second turn. Reuse must succeed with the exact marker on the same
connection and session at the next local index. No persistence.

## Codex steer/reuse (`test:live:codex:steer`)

One ephemeral thread with reviewer `user`. After the start acknowledgment, an
observed active turn ID and root partial text, it steers a long counting answer
with a fresh random marker supplied only in the steering input. Native
acknowledgment for the captured `expectedTurnId`, a matching completed root and
the exact final marker are required. Only then does one fixed-marker turn start on
the same thread; it must have a distinct turn ID and the exact answer. A wrong
marker, missing terminal, RPC error or completion before the control fails.

## Codex interrupt/settlement/reuse (`test:live:codex:interrupt`)

Same thread settings and active partial gate as the steer group. Sends a typed
`turn/interrupt` for the captured thread and turn. Local write and correlated
acknowledgment are checked separately from the matching native `interrupted`
terminal. A completed or failed terminal after acknowledgment fails the group
without reuse. Then one same-thread, distinct-turn exact marker turn must
complete. Neither acknowledgment nor a text interruption proves tool termination.

## Codex structured final answer (`test:live:codex:structured`)

One ephemeral thread and one explicit turn start. The prompt asks for a JSON
object with a random marker and the integer 7; `outputSchema` requires both
properties, exact enum values and no extras. The harness parses the entire final
answer and checks that exact contract, including integer type and no trailing
document; it is a checker for this probe, not a general JSON Schema engine.
Requests reviewer `user`, low effort, summary none, and disables `shell_tool`,
`multi_agent`, `apps` and web search. Observed request frames or tool/action
items fail the group and close the child; this is detection, not rollback.

## Codex queue groups

The Codex queue methods are experimental: each group declares
`experimentalApi` at initialization and uses a fresh owned non-ephemeral thread,
because the native side rejects queued submissions on ephemeral threads. Toy
history for these threads may persist; cleanup deletes the cwd, not provider
history. Caller message IDs are fresh and are not idempotency keys. A queue
receipt does not imply delivery, consumption or billing.

On an idle loaded thread, the native queue service starts the next queued input
by itself and removes it once the start succeeds, so a receipt can be followed by
an empty listing. See the
[0.162.0 queue request processor](https://github.com/openai/codex/blob/rust-v0.162.0/codex-rs/app-server/src/request_processors/thread_queue_processor.rs)
and [queue service](https://github.com/openai/codex/blob/rust-v0.162.0/codex-rs/ext/queue/src/service.rs).

- `test:live:codex:queue` submits one input to an idle thread, requires it in a
  complete listing, then explicitly starts it. Because of the idle auto-start
  behavior above, the listing is normally already empty and this group fails at
  the pre-start listing; it is kept as a record of that assumption.
- `test:live:codex:queue:observe` submits one input to an idle thread and sends
  no start. It binds only a matching-thread `turn/started`, then requires that
  turn's completed root with the exact marker and an empty final listing.
- `test:live:codex:queue:control` enqueues while a first turn is active, requires
  the exact item in a complete listing, interrupts the turn, requires the same
  item still listed, then explicitly starts it by ID. The started turn must be
  distinct, complete with the exact marker, and leave an empty queue.
- `test:live:codex:queue:mutation` interrupts an active turn first, then enqueues
  three inputs and checks a fresh complete listing after each step: update the
  second input, reorder to third/first/second, delete all three. Unexpected
  automatic turns fail the group. A 200 ms final observation window after the
  empty listing is not proof of permanent inactivity.
- `test:live:codex:queue:selection` interrupts an active turn, enqueues two
  inputs, explicitly starts the second while the first is still queued, then
  observes the first start automatically on a distinct turn. Both markers must
  match and the final queue must be empty.
