# clajent-mcp

An MCP server with task tools, so Claude Code and Codex can delegate work to clajent tasks.

## What it is

`mcp/` is a stdio MCP server named `clajent` (version 0.1.0). Its eight tools work at the task level: a parent agent starts tasks, waits in bounded steps, answers the tool requests tasks raise, and reads receipts. The task loop itself runs in the kernel. The server holds no task state; each tool call becomes one kernel op (`:task/spawn`, `:task/wait`, and so on) through `clajent.client`.

It sits above the client library (`../client`, which uses `../protocol`) and is built on presa, an MCP server library. It serves the stateless `2026-07-28` revision that Claude Code uses, and answers `initialize` for the older `2025-11-25` and `2025-06-18` revisions, which Codex uses. Nothing in this repository depends on it.

Registration today: agent-stack's plugin still registers its own copy of this server. Issue #245 moves it into cj's plugin.

## Use it when

You want an agent host (Claude Code, Codex) to spawn and follow subagent tasks through MCP tools. For scripts and programs use `../client` directly; for a person at a terminal use `../tui`.

## Depend on it

The repository is private for now. In `deps.edn`:

```clojure
io.github.joshrotenberg/clajent-mcp {:git/url "https://github.com/joshrotenberg/clajent.git"
                                     :git/sha "SHA"
                                     :deps/root "mcp"}
```

Code inside this repository reaches it with `:paths ["../mcp/src" ...]` in a sibling's `bb.edn`, together with the paths it needs below it (`../client/src`, `../protocol/src`). Its own `deps.edn` takes the client as `{:local/root "../client"}`.

## Run it

From `mcp/`:

```
bb tasks                         # list the tasks
bb mcp                           # tasks on the kernel daemon, started if needed
bb mcp --local                   # tasks on a kernel inside this process
bb mcp --port N                  # connect to a kernel already listening on port N
bb mcp --state-dir DIR           # the daemon's state directory
bb test [ns-regex]               # see Test it
```

`--local` runs an embedded kernel and ignores the other options. With `--port` the server connects to that port. Otherwise it starts the daemon for `--state-dir` if none is running, then connects to it. The connection is made on the first tool call. A task's `cwd` defaults to the directory the server was launched in.

To check a server, pipe in an `initialize` request, a `notifications/initialized` notification and `tools/list`; with `--local` it exits when stdin closes. Use `--local` or a temporary `--state-dir`, not the default state directory.

### Tools

| Tool | What it does |
|---|---|
| `spawn_task` | Start a subagent task and return its id at once. Options: provider, model, profile (`read-only`, `edit`, `trusted`), cwd, worktree and base, check command, max attempts, timeouts, title. |
| `wait_tasks` | Wait up to `timeout_s` (default 45, at most 280) for any, or with `all` every, task to finish or need an answer. |
| `answer_request` | Allow or deny a tool request a task is waiting on, with an optional message. |
| `task_receipt` | A task's receipt: status, answer, attempts and checks, tool decisions, worktree changes. |
| `list_tasks` | Every task, newest first, optionally filtered by status. |
| `follow_up` | Give a finished task's session another assignment. |
| `cancel_task` | Interrupt and stop a task. |
| `clean_up_task` | Close a finished task's session and remove its worktree, keeping the branch; refused with uncommitted changes unless `force`. |

Kernel errors come back as `isError` tool results, not protocol errors. Each result carries structured content and a text form.

## Public namespaces

- `clajent.mcp`: the server (`server`, `tools`, `-main`) and the data conversion to JSON (`jsonify`, `spawn-params`).

## Test it

`bb test` from `mcp/`, or `bb test REGEX` to run only namespaces matching the regex. The suite runs the server through presa's in-process client against an embedded kernel with the tasks extension. It covers the tool list, spawn, wait and receipt, permission requests reaching the parent, and the kernel's event contract. It uses the CLI doubles under the root `test/fixtures/` and starts no real provider.

## Dependencies

Fetched: `metosin/malli` 0.20.1 and `io.github.joshrotenberg/presa`. presa is a private dependency pinned by sha to the branch `agent-stack/v1`, which presa keeps fixed for this server (issue #246). In `deps.edn` the client comes in as a local root; in `bb.edn` it and the protocol come in as `:paths`. The test task also adds `../src`, `../kernel/src` and `../kernel/test`.

Babashka provides `babashka.cli`, `clojure.string`, `clojure.walk` and `clojure.test` built in. `bb.edn` requires Babashka 1.13.225 or newer.

## Docs

- [../kernel/docs/ARCHITECTURE.md](../kernel/docs/ARCHITECTURE.md): agent-stack's overview, as imported.
- [../client/](../client/): the client library this server calls the kernel through.
- [../README.md](../README.md): the root library.
- `docs/KERNEL.md` (issue #240) and `docs/OVERVIEW.md` (issue #248) are planned and do not exist yet.
