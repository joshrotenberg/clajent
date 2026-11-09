# clajent client

## What it is

The client library for the resident kernel. It keeps a local replica of the
kernel's view: it folds the kernel's event stream with the protocol's own
`apply-event`, skips events it has already seen, and after a disconnect
reconnects and resumes with `:since`. On top of the replica it offers the
kernel's ops as functions (errors throw `ex-info` carrying the kernel's
`:code`), `await-turn` and `await-session`, and scopes for scripts that open
sessions, run turns, answer approvals and run a verifier command.

A client connects over a socket (EDN or transit+json, one message per line), by
the daemon's port file, or to an embedded kernel in the same process
(`:kernel :local`). The API is the same in every case. The client uses
`protocol/` for schemas, the fold, wire codecs and state-dir paths; `tui/` and
`mcp/` use the client. The embedded kernel is resolved at runtime, so a socket
client never loads `kernel/` or the root library.

## Use it when

You are writing a program or script that drives sessions on a kernel. To talk to
the kernel from an agent, use `mcp/`; for an interactive view, `tui/`; to run
Claude or Codex directly without a kernel, use the root library (`src/clajent/*`).

## Depend on it

```clojure
io.github.joshrotenberg/clajent-client {:git/url "https://github.com/joshrotenberg/clajent.git"
                                        :git/sha "SHA"
                                        :deps/root "client"}
```

The repository is private for now, so the coordinate resolves only with access
to it. Code inside this repository reaches the client with `:paths ["../client/src"]`
in a `bb.edn` (plus `../protocol/src`), or `{:local/root "../client"}` in a `deps.edn`.
An embedded kernel also needs `../kernel/src` and `../src` on the classpath.

## Run it

From `client/`:

```sh
bb tasks                              # lists script and test
bb script FILE [ARGS...]              # run a script with the client, root library and kernel/src on the classpath
bb script examples/verify_fix.clj --issue "..." --check "bb test" [--provider codex] [--model M] [--cwd DIR] [--approve all] [--remote] [--port N]
```

`verify_fix.clj` asks a worker to fix something, runs `--check` as a verifier,
and sends the failing output back for one revision. Without `--remote` the agent
runs in a kernel inside the process; `--remote` uses the daemon (started if
needed), and `--port` a kernel on that port. Tool requests are denied unless
`--approve all`.

A snippet that connects to an embedded kernel and lists sessions:

```clojure
(require '[clajent.client :as a])
(let [c (a/connect :kernel :local)]
  (a/await-live c 5000)   ;=> true
  (a/sessions c)          ;=> nil, no sessions yet
  (a/disconnect c))
```

For a scripted workflow:

```clojure
(a/with-scope [scope {:kernel :local :on-approval (fn [_request _session] :allow)}]
  (let [worker (a/open! scope {:provider :claude :cwd "/abs/path"})]
    (a/turn! worker "Say hello" :timeout-ms 60000)))
```

`with-scope` takes `{:daemon true}`, `{:port N}` or `{:kernel :local}`. Without
`:on-approval`, every tool request is denied.

## Public namespaces

- `clajent.client`: connect, the replica (`state`, `view`, `sessions`, `watch!`), ops as functions (`create!`, `prompt!`, `approve!`, `deny!`, `interrupt!`, `close!`, `resume!`, `events`, `call`), `await-turn`, `await-session`, and scopes (`scope`, `open!`, `turn!`, `exec`, `with-scope`).
- `clajent.client.conn`: one RPC socket connection; routes replies to requests and queues pushed events.
- `clajent.client.daemon`: `status`, `ensure!`, `start!` and `stop!` for the kernel daemon of a state directory. `$CLAJENT_ROOT` names the checkout whose `kernel/bb.edn` starts it; the daemon runs in its own session and logs to `kernel.log` in the state directory.
- `clajent.client.text`: tasks as readable text (`receipt-text`, `wait-text`), shared by the CLI and the MCP server.

## Test it

```sh
bb test             # from client/
bb test REGEX       # only namespaces matching REGEX
```

The suite checks that replicas equal the kernel's view over the embedded and
socket transports (EDN and transit), reconnect and resume, ops, waiting and
scopes. It runs against an embedded kernel and the CLI doubles under the root
`test/fixtures/` and starts no real provider.

## Dependencies

The client loads on Babashka built-ins and `protocol/` alone (the sibling
`protocol/`, a `:local/root` in `deps.edn`); its load test runs it with no
deps. `bb.edn` still fetches `metosin/malli` 0.20.1 because its `test` and
`script` tasks load the kernel, whose event contract uses it. Babashka provides the rest built in:
`babashka.process`, `babashka.cli` (used by the example), `clojure.edn`, and
`java.net` sockets. Requires Babashka 1.13.225 or later.

## Docs

- [Kernel architecture](../kernel/docs/ARCHITECTURE.md): agent-stack's overview, as imported.
- [Root README](../README.md): the repository's entry point; the library is [../docs/LIBRARY.md](../docs/LIBRARY.md).
- `docs/KERNEL.md` (issue #240) and `docs/OVERVIEW.md` (issue #248) are planned.
