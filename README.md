# clajent

clajent runs the `claude` and `codex` CLIs from Clojure and returns their
results as EDN. It starts the installed CLIs with explicit requests, owns their
processes, and turns their native streams into plain data: one turn with
`clajent.core`, or a long-lived session with native interrupts, follow-ups and
permission callbacks with `clajent.session`. `clajent.core` also runs one turn
of the `gemini` CLI. It runs on Babashka and on the JVM.

Reasoning and agent tools stay in the installed CLIs. clajent does not change
their login, configuration, or permissions; a hermetic `:context` keeps a turn
from loading the machine's configuration when that matters
([CONTEXT-HERMETICITY.md](docs/CONTEXT-HERMETICITY.md)).

From Clojars, once the first release is published:

<!-- x-release-please-start-version -->
```clojure
{:deps {io.github.joshrotenberg/clajent {:mvn/version "0.0.0"}}}
```
<!-- x-release-please-end -->

Or from git:

```clojure
{:deps {io.github.joshrotenberg/clajent {:git/url "https://github.com/joshrotenberg/clajent.git"
                                         :git/sha "SHA"}}}
```

Public namespaces are `clajent.core`, `clajent.session`, `clajent.claude` and
`clajent.codex`; everything under `clajent.internal` is private. Every function
takes explicit inputs (an absolute `:cwd`, a request map) and returns plain data.
Requiring a namespace starts nothing.

## Agent turns

`clajent.core` runs one turn of `claude`, `codex` or `gemini` and returns a
terminal map.

```clojure
(require '[clajent.core :as agent])

(def request
  {:provider :claude
   :cwd "/absolute/existing/directory"
   :prompt "Answer in one sentence. What is 2 + 2? Do not use tools."
   :timeout-ms 120000
   :provider-options {:tools [] :permission-mode "dontAsk" :max-turns 3}})

(agent/plan request)               ; validate and inspect; launches nothing
(def turn (agent/start! request))  ; derefable handle
(agent/snapshot turn)              ; small printable progress map
(agent/events turn)                ; the turn's events so far, no callback needed
@turn                              ; terminal result
;; (agent/cancel! turn)
;; (agent/run! request)            ; start and wait in one call

(def chat (agent/conversation (dissoc request :prompt)))
@(agent/turn! chat "Pick a number.")  ; each turn resumes the previous turn's session
@(agent/turn! chat "Double it.")
```

For Codex use `:provider :codex` with native options such as
`{:sandbox "read-only" :approval-policy "never"}`. For the Gemini CLI use
`:provider :gemini` with options such as `{:approval-mode "plan" :skip-trust
true}`; it takes no `:output-schema` and no hermetic `:context`. `:context {:mode :hermetic
:house-rules [...] :instructions [...]}` runs the turn without ambient context
from the machine and with those files given explicitly; see
[CONTEXT-HERMETICITY.md](docs/CONTEXT-HERMETICITY.md). Results carry `:status`
(`:completed`, `:failed`, `:cancelled`, `:timed-out`), `:text`, `:data` (when
`:output-schema` was given), `:session`, `:usage`, `:cost-usd`, and `:error`.
`:completed` means the provider finished the turn, not that the work is correct.
Request fields, events, errors, and limits are in [API.md](docs/API.md);
provider options are in [CLAUDE-OPTIONS.md](docs/CLAUDE-OPTIONS.md),
[CODEX-OPTIONS.md](docs/CODEX-OPTIONS.md) and
[GEMINI-OPTIONS.md](docs/GEMINI-OPTIONS.md).

## Owned sessions

`clajent.session` keeps a Claude duplex or Codex app-server connection open for
several turns, with native interrupts and explicit cleanup.

```clojure
(require '[clajent.session :as session])

(let [opened (session/open! {:provider :claude :cwd "/absolute/existing/directory"
                             :side-overflow :drop ; this example never polls next-observation!
                             :provider-options {:tools [] :permission-mode "dontAsk" :max-turns 3}}
                            5000)]
  (when (= :opened (:status opened))
    (let [handle (:handle opened)]
      (try
        (session/await-turn (session/start-turn! handle {:prompt "Reply exactly FOUR."}) 90000)
        (finally (session/close! handle))))))
```

A turn's side queue holds 64 frames (tool results, system and rate-limit events,
subagent frames). By default a 65th fails the turn and closes the connection, so a
caller that waits with `await-turn` should also poll `next-observation!`, or open with
`:side-overflow :drop` to drop and count the excess instead (see `:side-queue` in
`turn-snapshot`). Server requests such as approvals are never dropped. Frames that
arrive between turns are kept in a bounded idle buffer, counted on `snapshot`.

With `:follow-up-limit n` in the opening request, `start-turn!` on a busy session
queues up to n follow-up turns that start in order as the turn ahead settles;
`cancel-turn!` removes one before it starts. Codex openings also need
`:initialization` and `:thread-timeout-ms`; see
[UNIFIED-SESSIONS.md](docs/UNIFIED-SESSIONS.md),
[CLAUDE-DUPLEX.md](docs/CLAUDE-DUPLEX.md), and
[CODEX-APP-SERVER.md](docs/CODEX-APP-SERVER.md).

## MCP: subagents, recall and recipes

`clajent.mcp` and its sub-namespaces serve these over MCP, as
[presa](https://github.com/joshrotenberg/presa) parts that a server combines.
They need presa, which clajent does not declare: add
`io.github.joshrotenberg/presa {:mvn/version "0.1.2"}` (or later) to use them. Running a recipe from a command
line (`clajent.mcp.recipe/run!`) also needs babashka.cli, which Babashka
includes; on the JVM, add `org.babashka/cli`.

| Namespace | Does |
|---|---|
| `clajent.mcp` | `part`: spawn, follow_up, inspect, wait and interrupt over `clajent.core` turns, with profiles, affinity lanes (related spawns continue one conversation until it reaches a context limit), provider health (a provider at its usage limit or overloaded is picked around until it recovers; `status` shows it), worktree isolation (a run works in its own git worktree beside the checkout, and what it changed is committed when it succeeds) and structured output; `recipe-part`; `serve!` and `-main` for a server of this part alone |
| `clajent.mcp.store` | where an engine keeps runs, sessions and lanes beyond its memory: `memory`, or `sqlite` (a file several servers share, through pod-sqlite, with optional retention), so runs, sessions, lanes and provider health outlive a server and are shared between servers |
| `clajent.mcp.recipe` | assignments as data (arguments, a prompt template with optional sections, a profile, and targets that pick what to look at), run from a bb task or offered as tools, optionally in a worktree |
| `clajent.recall` | local Claude Code and Codex sessions: an SQLite FTS5 index (through [pod-sqlite](https://github.com/joshrotenberg/babashka-pod)), `refresh!`, `sessions`, `search`, `transcript`, redacted |
| `clajent.mcp.recall` | the recall part: search, sessions, transcript |
| `clajent.mcp.plugin` | install a toolkit as a Claude Code and Codex plugin, versioned by its contents so a reinstall updates it in place |
| `clajent.mcp.install` | install a toolkit's files over an existing copy with a three-way merge, keeping edits to it |

Detached runs: with a shared sqlite store and a `:launcher` (the reference one
is `clajent.internal.detached/launcher`, for Linux and macOS), `spawn` and
`follow_up` take `detached true` and recipes take `--detached` (a flag) or a
boolean `detached` argument. The turn then runs in a worker process of its own.
The run is `starting` until the worker claims it, then `running`; any server on
the store can wait on, inspect or interrupt it. It survives the starting server's
exit. It does not survive a machine reboot or a killed worker: that run reads as
`lost` and is never replayed. See [API.md](docs/API.md#runs-that-outlive-their-server-detached).

A user-level toolkit (mozzo) is built on `clajent.mcp` in a separate
repository.

## Docs

- [API.md](docs/API.md): request fields, results, events, errors and limits.
- [CLAUDE-OPTIONS.md](docs/CLAUDE-OPTIONS.md), [CODEX-OPTIONS.md](docs/CODEX-OPTIONS.md) and [GEMINI-OPTIONS.md](docs/GEMINI-OPTIONS.md): provider options.
- [UNIFIED-SESSIONS.md](docs/UNIFIED-SESSIONS.md), [CLAUDE-DUPLEX.md](docs/CLAUDE-DUPLEX.md) and [CODEX-APP-SERVER.md](docs/CODEX-APP-SERVER.md): owned sessions.
- [CONTEXT-HERMETICITY.md](docs/CONTEXT-HERMETICITY.md): what a turn sees.
- [NATIVE-COVERAGE.md](docs/NATIVE-COVERAGE.md), [LIVE-TESTS.md](docs/LIVE-TESTS.md) and [PORTABILITY.md](docs/PORTABILITY.md): what is covered, live checks, and JVM and Babashka differences.

## Development

Requirements: Babashka 1.13.225 or later, or JDK 17+ with the Clojure CLI;
Python 3 for the synthetic CLI doubles the tests use. Live runs need `claude`,
`codex` or `gemini` on PATH and logged in.

```sh
bb test                    # the suite, Babashka
clojure -Srepro -M:test    # the suite, JVM
bb check                   # both suites, links, em dashes and commit messages, before a push
bb tasks                   # the opt-in live tests
```

Tests never start a real provider. [DEVELOPMENT.md](docs/DEVELOPMENT.md) covers
the layout, workflow and checks.

## Elsewhere

The `stack` branch holds what used to live here alongside the wrappers: the
`cj` command (recipes, skills and its plugin), the resident kernel and its
clients (`protocol/`, `kernel/`, `client/`, `tui/`, `mcp/`), and the toolkit
namespaces (Git and GitHub, worktrees, workflows and schedules, durable runs,
history and recall, HTTP and direct API turns, checks). Application work (a
dashboard) is parked on `apps-paused`; see [PARKED-APPS.md](docs/PARKED-APPS.md).
