# Architecture

> This is agent-stack's architecture overview as it was imported (#238): commands such as `bb tui`, `bb cli` and `plugin/` refer to agent-stack's layout. `docs/KERNEL.md` replaces it (#240).

State as of 2026-11-03, branch `feat/harden-foundation`. About 2,200 lines of
Clojure plus 1,000 lines of tests, all running on babashka.

## Layers

```
 apps      bb tui         bb cli          scripts (bb script FILE)       [web: not built]
             │               │                  │
 client    clajent.client: replica of the view · ops as fns · await · scopes
             │  transport: socket (RPC)  or  local (embedded kernel, no socket)
             │
 wire      one message per line · EDN or transit+json, detected per line
             │
 kernel    rpc ── registry (commands · observers · interceptors)
             │        │
             │     sessions ── clajent.session ── claude / codex CLI processes
             │        │
           events: seq · fold into view · journal · bounded subscriber queues
             │
 shared    clajent.protocol.model, clajent.protocol.tasks: the folds from events
           to the view (cljc, no deps)
           clajent.protocol.schema, clajent.protocol.schema.tasks: the event
           contract (malli, cljc), loaded by the kernel and the tests, not clients
```

Each layer uses only the one below it. The kernel is the only part that depends
on clajent. A client loads kernel code only when it asks for an embedded kernel.

## Kernel

| Namespace | Role |
|---|---|
| `clajent.kernel.events` | Publishes events: stamps `:seq` and `:ts`, folds them into the view, journals durable ones, offers them to subscribers, all under one lock. Buffer of the last 4,096 events. Paged reads. |
| `clajent.protocol.model` (shared) | `apply-event`: the view is a pure fold over events. The kernel and every client run it, so equal seq means equal view. |
| `clajent.kernel.registry` | Extensions by qualified keyword, three kinds. Registering an id again replaces it, which is how the REPL edits a running kernel. |
| `clajent.kernel.sessions` | Owns one clajent connection per session. A watcher per turn publishes frames, activity and approval requests until the turn settles. |
| `clajent.kernel.rpc` | Socket server, request validation against declared params, coded errors, event streaming. Every op is a registry command. |
| `clajent.kernel.core` | Startup: journal replay, built-in commands, extension loading, optional socket and nREPL. |
| `clajent.kernel.daemon` | One kernel per state directory (a file lock), and the port file clients use to find it. |

**Extension kinds.**

| Kind | Shape | Guarantee |
|---|---|---|
| `:command` | `{:handler (fn [params ctx]) :required [...] :params [...] :tui {...}}` | Becomes an op; listed by `:ops/list` so clients discover it |
| `:observer` | `{:observe (fn [event]) :on #{...}}` | Own thread and bounded queue; cannot block or change the kernel |
| `:interceptor` | `{:point kw :handler (fn [ctx] ctx') :order n :timeout-ms n}` | Runs in order at a decision point; a throw or timeout is reported as `:extension/failed` and skipped |

**Extension state.** An extension can also ship a cljc model that registers a
reducer for its event namespace (`clajent.protocol.model/register-reducer!`).
The kernel and clients load it, so its part of the view replicates like the
rest, and it needs no deps. The extension's event schemas go in a separate
namespace that calls `clajent.protocol.schema/register-events!` (which closes
that event namespace) and that the extension requires from the kernel side, as
`clajent.kernel.ext.tasks` requires `clajent.protocol.schema.tasks`. Clients
do not load it, so they do not need malli. At startup the kernel requires each extension, calls its `install!` when
it has one, and refolds the journal through the registered reducers.

Decision points: `:session/select-provider`, `:session/create` (may veto),
`:session/prompt` (may veto or rewrite), `:session/permission` (may decide a
tool request).

**Sessions.** Status is `:opening`, `:idle`, `:running`, `:waiting` (a tool
request is pending), `:failed`, `:closed` or `:detached` (the kernel restarted
and the process is gone). The last three are terminal: a turn result that
arrives later does not change them. Turns have kernel ids (`t-...`); clajent
queues up to four turns per session, and a turn can carry a `:timeout-ms` after
which the kernel interrupts it and reports `:timeout`. Tool requests surface as
events and are answered by an interceptor or by `:session/approve` /
`:session/deny`, which can name the turn so a stale reply is refused and record
who decided (`:by`).

`:session/opened` records the options a session was opened with (provider,
cwd, model, provider options). Resume reopens with them. A watcher per session
fails it when its process exits while the kernel still holds it.

Defaults: sessions run in `~/Code/scratch/kernel-sandbox`. Claude may use Read,
Glob and Grep without asking and asks before anything else. Codex has
`workspace-write` and asks before commands it does not trust.

**Events.**

| Event | Notes |
|---|---|
| `:kernel/started`, `:kernel/snapshot` | A snapshot replaces a client's view; `:lost` when events were missed |
| `:registry/changed`, `:extension/failed` | |
| `:session/created`, `:session/opened`, `:session/identified` | `:identified` records the provider's session or thread id |
| `:session/turn-started`, `:session/turn-completed` | Carry `:turn/id`; a failed turn is a completed event with a non-`:completed` status |
| `:session/activity` | One readable line, durable |
| `:session/native` | The provider frame, whole; buffered and streamed, never journaled; frames over 256 KB become `:omitted` |
| `:session/approval-requested`, `:session/approval-decided` | `:decided` records `:by` (a user or an extension) |
| `:session/interrupt-requested`, `:session/rejected`, `:session/failed`, `:session/closed` | `:rejected` is a vetoed create |
| `:session/detached`, `:session/reattached` | Restart and Claude resume |

**Guarantees.**
- Events have one total order (`:seq`); the view at seq N is the fold of events 1..N.
- The journal (`data/journal.edn`, EDN lines) holds every event except `:session/native`. A restarted kernel replays it, keeps seq continuous, and marks sessions that were open as detached. Claude sessions can be reattached with the provider's own resume. `:kernel/compact` (and startup, past 10,000 events) replaces the journal with one `:kernel/checkpoint` of the view.
- Every kernel event matches its schema in `clajent.protocol.schema`. Events in other namespaces belong to extensions and only need an `:event` keyword.
- Publishing never waits on a subscriber. A subscriber that falls behind stops receiving offers and is refilled from the buffer once it drains its queue; it gets a `:lost` snapshot only when the buffer no longer has what it missed.
- A broken extension cannot fail an op or block the kernel: interceptors have deadlines, observers have their own threads.

## Tasks

`clajent.kernel.ext.tasks` (loaded by default) runs an assignment on a session to an end
state: attempts of a turn and an optional check command, the check's failing
output sent back as the next attempt, limits on attempts and time, and a
receipt (status, answer, attempts with their checks, tool decisions and who
made them). A task's permission profile (`:read-only`, `:edit`, `:trusted`)
sets the provider's allowed tools and decides requests in a `:session/permission`
interceptor; a deny list applies first; what the profile does not cover waits
for the parent (`:task/needs-input`) and is denied at its deadline. Ops:
`:task/spawn`, `:task/get`, `:task/list`, `:task/wait` (bounded; `:any` or
`:all`), `:task/answer`, `:task/cancel`, `:task/follow-up`, `:task/clean-up`.
Tasks still running when the kernel restarts are marked `:interrupted`.

With `:worktree true` (or `{:base :branch :root}`) a task works in a new git
worktree on its own branch (`task/<id>`, under `REPO.worktrees/` next to the
repository), and its receipt reports the commits since the base, a diff stat,
changed and untracked files and whether the worktree is dirty. Clean-up removes
the worktree and keeps the branch; it refuses a dirty worktree unless given
`:force`.

## Protocol

Requests `{:id :op :params}`, replies `{:id :result}` or
`{:id :error {:code :message ...}}`, events without `:id`. Codes:
`:parse-error`, `:unknown-op`, `:invalid-params`, `:not-found`, `:not-live`,
`:busy`, `:vetoed`, `:invalid-state`, `:unsupported`, `:failed`. Params are
checked against each command's `:required` and `:params`; unknown keys are
refused. A malformed line gets `:parse-error` and the connection stays open.

Built-in ops: `:ping`, `:ops/list`, `:extensions/list`, `:kernel/info`,
`:kernel/compact`, `:kernel/shutdown` (daemon only), `:events/subscribe`, `:events/read`, `:sessions/list`, `:session/get`,
`:session/create`, `:session/prompt`, `:session/interrupt`, `:session/approve`,
`:session/deny`, `:session/close`, `:session/resume`.

## Client

`clajent.client` keeps a replica (view, seq, ops, connection status), reconnects
and resumes with `:since`, and exposes:

- ops as functions; kernel errors throw `ex-info` with the `:code`
- `await-turn` (answered from a result cache when the turn already finished), `await-session`, `watch!`
- scopes for scripts: `with-scope`, `open!`, `turn!` (status and text; interrupts on timeout or cancel), `exec` (a command with a timeout), `:on-approval` callback that denies by default

Transports: a socket to a running kernel, found by `{:port N}` or through the
daemon's port file, and `{:kernel :local}` for a kernel embedded in the same
process. The API is the same for both. `clajent.client.daemon` finds, starts and
stops the daemon: `ensure!` starts one in its own session (`setsid`) when none
answers, and waits for its port file.

## Apps

- `bb tui`: two screens, switched with `v`. Sessions: table, detail with event log and pending approvals, keys for new, prompt, allow, deny, interrupt, close, resume, plus keys that extension commands declare. Tasks: table, the receipt (the same text as the CLI and MCP), pending requests and the task session's log, keys to start a task in the TUI's directory (profile, worktree, check), answer, follow up, cancel and clean up.
- `bb chat` (and `enter` on a session in `bb tui`): a chat screen modeled on pi's interactive mode. The transcript (prompts, streamed text, tool calls with collapsible results, inline approvals, errors) is a client-side fold over the session's events, rebuilt from the kernel's buffer when a chat opens. Enter sends or queues, esc stops a turn, ctrl+o expands tool output, and `/new`, `/sessions`, `/tasks` and `/quit` are commands. Claude chat sessions ask for partial messages, so text streams.
- `bb cli`: `sessions`, `show`, `new`, `prompt --wait`, `approve`, `deny`, `interrupt`, `close`, `resume`, `ask`, `tail`, `ops`, `events`.
- `examples/verify_fix.clj`: fix, check, revise loop as a script.
- `plugin/`: the agent-stack plugin for Claude Code and Codex (the `subagents` skill and `bb mcp`), installed by `bb cli plugin install`.
- `bb mcp`: an MCP server (stdio, on presa) with task-level tools for parent agents: `spawn_task`, `wait_tasks` (bounded, default 45s, under Codex's 60s tool timeout), `answer_request`, `task_receipt`, `list_tasks`, `follow_up`, `cancel_task`, `clean_up_task`. It serves MCP 2026-07-28 for Claude Code and the initialize-era revisions for Codex. Results carry structured content and the same receipt text the CLI prints (`clajent.client.text`).

## Dependencies and runtime

- babashka for everything, including the kernel. The JVM has not been tried.
- clajent pinned by git sha to the head of clajent PR #235, whose session API the kernel uses (`next-root-observation!`, `pending-callbacks`, `respond-callback!`). Move the pin to the merge commit once it lands.
- malli for the event contract. The client and the folds load without it.
- presa pinned by git sha for the MCP server.
- charm.clj v0.2.125 for the TUI.

## Tests

`bb test` runs 95 tests offline in about 41 seconds: the model fold, the
schemas, the event stream (lag, loss, paging, compaction, replay), the registry
(ordering, veto, broken extensions, observer replacement), the protocol over a
real socket, sessions against clajent's CLI doubles (vendored in
`test/fixtures` from the pinned sha: real processes, no model calls), and the
client (both transports, reconnect, scopes, exec). Every event a test causes is
validated against `clajent.protocol.schema`, with the `:task/*` schemas from
`clajent.protocol.schema.tasks`.

## Known gaps

- Codex sessions cannot be resumed (clajent has no Codex resume).
- One kernel per process: its state is process-global.
- The socket has no authentication; it listens on loopback only.
- Op params are checked by name only; their types and results have no schemas yet.
- Closed sessions stay in the view (and the checkpoint) forever.
- No WebSocket endpoint or ClojureScript transport, so no browser client yet.
- Live provider behavior is checked by hand, not by the suite.
