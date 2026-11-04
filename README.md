# clajent

clajent runs the `claude` and `codex` CLIs as subagents from Clojure. This
repository holds three things that build on each other and can be used apart:

- **The library** (`src/`): agent turns and sessions, work contracts, Git and
  GitHub, subprocesses, workflows and schedules, HTTP and history, all as plain
  data. It runs on Babashka and on the JVM.
- **`cj`** (`cj/`): a tool environment over the library, a task runner for
  agents. It runs recipes (single-file Clojure programs such as `review-pr` or
  `work-issue`), serves skills for agents, and installs a plugin so Claude
  Code and Codex can use both.
- **The kernel** (`protocol/`, `kernel/`, `client/`, `tui/`, `mcp/`): a
  resident process that holds live Claude and Codex sessions and tasks, with
  one event stream that clients watch and answer: a client library for your
  own code, a terminal UI, and an MCP server for host agents.

Reasoning and agent tools stay in the installed CLIs. clajent starts them,
passes explicit requests, and returns their results as EDN; it does not change
their login, configuration, or permissions.

## Modules

| Path | What it is | Uses | README |
|---|---|---|---|
| `src/` | The library | the `claude` and `codex` CLIs | [docs/LIBRARY.md](docs/LIBRARY.md) |
| `cj/` | The `cj` command: recipes, skills, the plugin | the library | [cj/README.md](cj/README.md) |
| `protocol/` | The kernel's contract: event schemas, the view fold, wire codecs, paths | malli | [protocol/README.md](protocol/README.md) |
| `kernel/` | The daemon: sessions, events, RPC, extensions, tasks | the library, `protocol/` | [kernel/README.md](kernel/README.md) |
| `client/` | The client library for scripts and apps | `protocol/` | [client/README.md](client/README.md) |
| `tui/` | The terminal UI: sessions, tasks, chat | `client/`, charm.clj | [tui/README.md](tui/README.md) |
| `mcp/` | The MCP server: task tools for Claude Code and Codex | `client/`, presa | [mcp/README.md](mcp/README.md) |

Each module has its own `deps.edn` and `bb.edn`, so a project takes only the
layers it needs.

## Ways to use it

**The library in your own app.** Depend on the repository root and run agent
turns, sessions, workflows and schedules in your process. No `cj`, no kernel.

```clojure
(require '[clajent.core :as agent])
@(agent/start! {:provider :claude :cwd "/absolute/project" :timeout-ms 120000
                :prompt "Answer in one sentence. What is 2 + 2? Do not use tools."
                :provider-options {:tools [] :permission-mode "dontAsk" :max-turns 3}})
```

[docs/LIBRARY.md](docs/LIBRARY.md) covers every namespace.

**`cj` as it is.** Install it, run the built-in recipes, and write your own in
`.cj/recipes/`, for example by copying one to start from:

```sh
bbin install clajent/cj --as cj   # from the directory holding the checkout; see cj/README.md
cj init                           # register the plugin with Claude Code and Codex
cj run review-pr 42
cj copy review-pr --as review-issue
```

**Sessions in a kernel, your own app driving them.** Run a kernel, and use
`client/` to start and prompt sessions, follow the event stream, and answer
permission requests from your own code.

```sh
cd kernel && bb kernel             # or let clajent.client.daemon/ensure! start one
```

```clojure
(require '[clajent.client :as a])
(def c (a/connect))                ; finds the kernel through its port file
(a/await-live c 5000)
(let [{id :session/id} (a/create! c {:provider :claude :cwd "/absolute/project"})
      {turn :turn/id} (a/prompt! c id "Summarize README.md in one line.")]
  (:answer (a/await-turn c turn 120000)))
```

**The full stack.** A kernel with the TUI to watch and answer sessions and
tasks, and the MCP server so Claude Code and Codex can delegate tasks to it:
`bb tui` and `bb chat` in `tui/`, `bb mcp` in `mcp/`. Starting these from `cj`
(`cj kernel`, `cj task`, `cj tui`, `cj chat`) and registering the MCP server
through `cj init` are planned in #242 to #245.

## Depending on one module

The library alone is the repository root:

```clojure
{:deps {io.github.joshrotenberg/clajent {:git/url "https://github.com/joshrotenberg/clajent.git"
                                         :git/sha "SHA"}}}
```

A kernel module adds `:deps/root`, for example the client:

```clojure
{:deps {io.github.joshrotenberg/clajent-client {:git/url "https://github.com/joshrotenberg/clajent.git"
                                                :git/sha "SHA"
                                                :deps/root "client"}}}
```

The repository is private for now.

## Development

Requirements: Babashka 1.13.225 or later, or JDK 17+ with the Clojure CLI;
Python 3 for the synthetic CLI doubles used by tests; `git`; pod-sqlite for the
recall-index tests that `cj run check --require-pod` runs
([RECALL.md](docs/RECALL.md#cj-recall) gives the install command). Live runs
need `claude` and/or `codex` on PATH and logged in.

```sh
bb test                    # the library suite, Babashka
clojure -Srepro -M:test    # the library suite, JVM
bb check                   # the library's checks, without cj
bb tasks                   # other tasks, including opt-in live tests
```

The cj suite runs from `cj/` (`bb test`, `clojure -Srepro -M:test`), and each
kernel module's suite with `bb test` from its directory. `cj run check
--require-pod` from the root runs the library and cj suites and the repository
checks before a push; the kernel modules' suites join it in #239.

Tests never start a real provider: provider and `gh` tests use Python doubles
and temporary repositories. Live tests are opt-in and spend provider usage; see
[LIVE-TESTS.md](docs/LIVE-TESTS.md). [DEVELOPMENT.md](docs/DEVELOPMENT.md) covers
the workflow, [cj/DEVELOPMENT.md](cj/DEVELOPMENT.md) working on cj, and [PORTABILITY.md](docs/PORTABILITY.md) the JVM and Babashka
differences. [TOOLBOX.md](docs/TOOLBOX.md) describes the `bb review:*` tasks, and
`examples/clajent/repl.clj` runs the same review with both providers.

Application work (a dashboard) is parked on the `apps-paused` branch; see
[PARKED-APPS.md](docs/PARKED-APPS.md).
