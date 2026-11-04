# clajent-kernel

## What it is

The kernel is a daemon over `clajent.session`. It holds live Claude and Codex sessions, publishes one event stream for all of them, and routes permission requests to whoever answers. Clients talk to it with one message per line, EDN or transit+json, over a loopback socket. Every operation is an entry in an op registry, and extensions add ops, observers and interceptors to that registry. It uses the root library (`../src`) for sessions and `../protocol` for the event schemas, the fold from events to a view, the wire codecs and the state-directory paths. `../client` is the layer above it (and `../tui` and `../mcp` sit on the client).

## Use it when

Sessions must outlive the process that starts them, or several clients must watch and answer them. Otherwise call `clajent.session` from the library directly (see `../docs/UNIFIED-SESSIONS.md`); for scripts that only need a view of the kernel, use `../client`.

## Depend on it

From another project's `deps.edn`:

```clojure
io.github.joshrotenberg/clajent-kernel {:git/url "https://github.com/joshrotenberg/clajent.git"
                                        :git/sha "SHA"
                                        :deps/root "kernel"}
```

The repository is private for now, so the coordinate only resolves for users with access to it.

Inside this repository, a subproject reaches the kernel by path. In `bb.edn`, put `../kernel/src` on `:paths`, together with `../src` and `../protocol/src`. In `deps.edn`, use `{:local/root "../kernel"}`.

## Run it

From `kernel/`:

```
bb kernel [--state-dir DIR] [--port 7980] [--nrepl 1667] [--journal FILE] [--ext ns ...]
```

- `--state-dir DIR`: the state directory. Default is `$CLAJENT_KERNEL_HOME`, else `~/.local/state/clajent/kernel`.
- `--port N`: the loopback port. Default 7980; `--port 0` picks a free one.
- `--nrepl N`: also start an nREPL server on that port, and write it to `.nrepl-port` in the state directory.
- `--journal FILE`: the event journal. Default is `journal.edn` in the state directory.
- `--ext ns`: an extension namespace to load; repeat it for several. Without `--ext`, `clajent.kernel.ext.tasks` loads. Passing `--ext` replaces that default, so list `clajent.kernel.ext.tasks` again to keep it.

One kernel runs per state directory. It holds `kernel.lock` for its lifetime and writes `kernel.edn` (port, pid, state dir, journal) so clients can find it; a second kernel on the same directory prints the running one's pid and port and exits 1. Use `--state-dir` with a temporary directory to run a second kernel.

`clajent.kernel.ext.examples` (a console observer, round-robin provider routing, a cap on open sessions) is opt-in: `bb kernel --ext clajent.kernel.ext.tasks --ext clajent.kernel.ext.examples`.

The tasks extension gives a session an assignment and runs it to an end state:

- A task opens a session, runs a turn, and runs an optional `:check` command. A failing check's output is sent back as the next attempt, up to `:max-attempts` (default 3 with a check, 1 without).
- Profiles `:read-only`, `:edit` and `:trusted` set the tools and sandbox. A request a profile does not cover waits for the parent to answer (`:task/answer`), and a watcher denies it when nobody answers in time. A deny list (`rm -rf`, `git push`, `sudo`, and similar) applies in every profile.
- `:worktree` runs the task in a new git worktree on its own branch.
- The parent reads the outcome from the task's receipt (`:task/get`).

The journal records durable events (not `:session/native` frames) and is replayed at startup. A journal longer than 10000 events is compacted at startup to one `:kernel/checkpoint` holding the current view.

`clajent.kernel.local` is the embedded transport: a kernel inside the calling process with no socket, used when a client opens with `:kernel :local`. It loads the tasks extension by default and closes its sessions when the process exits.

## Public namespaces

- `clajent.kernel.core`: entry point; recovers the journal, registers the built-in ops, loads extensions, serves RPC and nREPL.
- `clajent.kernel.daemon`: the state-directory lock and the port file.
- `clajent.kernel.events`: the event stream: sequence numbers, the view, the journal and compaction, bounded subscriber queues.
- `clajent.kernel.local`: the embedded transport for clients.
- `clajent.kernel.registry`: the extension registry (commands, observers, interceptors).
- `clajent.kernel.rpc`: the line-framed RPC server, validation and error codes.
- `clajent.kernel.sessions`: session lifecycle over `clajent.session`.
- `clajent.kernel.ext.tasks`: the tasks extension (default).
- `clajent.kernel.ext.examples`: example extensions, opt-in.

## Test it

From `kernel/`:

```
bb test [ns-regex]
```

The optional regex selects namespaces, for example `bb test tasks`. The suite (about 51 tests) covers the event stream and journal, the registry, RPC, sessions, the tasks extension and the daemon lock. It takes a few minutes in full. It runs against the CLI doubles under the root `test/fixtures/` and starts no real provider.

## Dependencies

Fetched: `metosin/malli` 0.20.1 (from `bb.edn`). `deps.edn` adds the root library `io.github.joshrotenberg/clajent` and `clajent-protocol` as `:local/root` siblings. Babashka provides `babashka.cli`, `babashka.process` and `babashka.nrepl` built in. The `test` task also puts `../client/src` and `test` on the path, because the suites drive the kernel through the client.

## Docs

- [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md): the stack's overview, as imported from agent-stack.
- [../README.md](../README.md): the repository's entry point; the library itself is [../docs/LIBRARY.md](../docs/LIBRARY.md).
- [../docs/UNIFIED-SESSIONS.md](../docs/UNIFIED-SESSIONS.md): sessions.
- `docs/KERNEL.md` (issue #240) and `docs/OVERVIEW.md` (issue #248): planned, not written yet.
