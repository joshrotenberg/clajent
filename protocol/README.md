# clajent protocol

The kernel's contract: event schemas, the view fold, wire codecs and state-dir paths.

## What it is

`protocol/` holds what the kernel and its clients must agree on. It defines
the event schemas (malli), a pure fold from events to a session view, the
line-delimited wire codecs (EDN and transit+json), and the paths of a kernel's
state directory. The tasks extension's events, schemas, fold and receipt live
here too, so both sides fold task events the same way.

It sits at the bottom of the kernel stack and uses nothing from this
repository. The kernel (`../kernel/`) and the client library (`../client/`)
use it; the TUI and the MCP server reach it through the client. A client that
has seen events up to `:seq N` holds exactly the kernel's view at N, because
both apply `clajent.protocol.model/apply-event`. `model`, `schema` and `tasks`
are `.cljc`, so a ClojureScript client can share them.

## Use it when

You are writing something that speaks the kernel's event stream or wire
format, or that folds events into a view. To drive the kernel from a script,
use `../client/` (a replica of the view, transports and ops as functions)
instead of this layer. To run Claude or Codex without a kernel, use the root
library in `../src/`.

## Depend on it

From outside this repository, in `deps.edn`:

```clojure
io.github.joshrotenberg/clajent-protocol {:git/url "https://github.com/joshrotenberg/clajent.git"
                                          :git/sha "SHA"
                                          :deps/root "protocol"}
```

The repository is private for now, so fetching it needs access to
`joshrotenberg/clajent`.

Inside this repository, siblings reach it by path. A `bb.edn` puts
`"../protocol/src"` on `:paths` (the kernel does:
`:paths ["src" "../src" "../protocol/src"]`), and a `deps.edn` uses
`io.github.joshrotenberg/clajent-protocol {:local/root "../protocol"}`.

## Run it

There is no run task. It is a library the kernel and clients load. The kernel
requires it to validate and fold events, and clients require it to hold a
replica of the view and to encode and decode lines. `bb tasks` in `protocol/`
lists one task, `test` (see below).

## Public namespaces

- `clajent.protocol.model`: the fold from kernel events to the session view
  (`apply-event`, session settling, `register-reducer!` for extension
  reducers). cljc.
- `clajent.protocol.schema`: malli schemas for the kernel's events
  (`:kernel`, `:session`, `:registry`, `:extension`), `register-events!` for
  extensions, `schema-for` and `explain`. cljc.
- `clajent.protocol.wire`: one message per line in two codecs, EDN and
  transit+json, with `detect`, `write-msg!` and `read-msg`.
- `clajent.protocol.paths`: the state directory (`$CLAJENT_KERNEL_HOME`,
  default `~/.local/state/clajent/kernel`) and its port, lock, log and
  journal files.
- `clajent.protocol.tasks`: the tasks extension's fold and receipt. cljc.
- `clajent.protocol.schema.tasks`: the `:task/*` event schemas, registered
  when it loads. The kernel's tasks extension and the tests require it;
  clients do not. cljc.

The folds (`model`, `tasks`) need nothing beyond Clojure, so a client loads
them on Babashka built-ins alone; only the schema namespaces need malli.
`client/`'s load test checks this.

## Test it

From `protocol/`:

```
bb test
bb test schema     # optional regex over namespace names
```

The suite covers the fold (session lifecycle, queued turns, terminal status
surviving late completion, snapshots) and the schemas (valid and invalid
events, closed kernel namespaces, open maps). It is pure data and starts no
real provider.

## Dependencies

Fetched, from `bb.edn`: `metosin/malli` 0.20.1. Babashka provides transit
built in, so `bb.edn` does not list it. `deps.edn` (for the JVM) lists
`metosin/malli` 0.20.1 and `com.cognitect/transit-clj` 1.0.333. Babashka
1.13.225 or newer is required (`:min-bb-version`).

## Docs

- [Kernel architecture, as imported from agent-stack](../kernel/docs/ARCHITECTURE.md)
- [Repository README](../README.md)
- `docs/KERNEL.md` is planned (issue #240) and `docs/OVERVIEW.md` is planned
  (issue #248); neither exists yet.
