# clajent-tui

## What it is

A terminal UI over the clajent kernel, built on charm.clj. It has three screens: sessions, tasks and chat. It renders the client's local replica of the kernel's view and sends ops; connecting, resuming and folding events are the client's job. It sits above `client/` (which uses `protocol/`) and nothing in this repository depends on it. When no `--port` or `--local` is given it starts a kernel daemon for the state directory if none is running (`clajent.client.daemon/ensure!`), then connects to it.

## Use it when

You want to watch and drive live Claude and Codex sessions and tasks interactively in a terminal. For scripts or other programs, use `../client/`; for task tools inside Claude Code or Codex, use `../mcp/`.

## Depend on it

```clojure
io.github.joshrotenberg/clajent-tui {:git/url "https://github.com/joshrotenberg/clajent.git"
                                     :git/sha "SHA"
                                     :deps/root "tui"}
```

The repository is private for now, so the coordinate resolves only with access to it. Inside this repository, `tui/bb.edn` reaches the siblings through `:paths` (`"src" "../client/src" "../protocol/src"`), and `tui/deps.edn` uses `:local/root "../client"`.

## Run it

From `tui/`:

```
bb tui                       # the kernel daemon for the default state dir, started if needed
bb tui --state-dir DIR       # the daemon for DIR
bb tui --port N              # a kernel already listening on port N
bb tui --transit             # transit+json instead of EDN on the wire
bb tui --local               # an embedded kernel in this process
bb chat                      # open a chat on a new session in the current directory
bb chat --provider claude|codex --model M
```

`bb chat` is `bb tui --chat`; `--chat`, `--provider` and `--model` also work on `bb tui`. `--provider` is read as a keyword.

Screens and main keys (the help line shows them):

- Sessions: `enter` opens the session in chat, `n` new session, `p` prompt, `a`/`d` allow or deny the first pending request, `i` interrupt, `x` close (asks first), `r` resume, `tab` switches the live/all filter, `v` goes to tasks, `q` quits. Extensions can add keys.
- Tasks: `n` new task, `a`/`d` allow or deny, `f` follow up, `c` cancel, `x` clean up, `tab` filter, `v` back to sessions, `q` quits.
- Chat: `enter` sends (queued while the agent works), `esc` stops the turn, or leaves when idle, `ctrl+o` expands tool output, `pgup`/`pgdn` scroll, `a`/`d` answer a pending request. Commands: `/new`, `/sessions`, `/tasks`, `/quit`.

## Public namespaces

- `clajent.tui`: entry point (`-main`), the program's init, update and view, and the sessions screen.
- `clajent.tui.chat`: the chat screen, a transcript folded from one session's kernel events.
- `clajent.tui.tasks`: the tasks screen: receipts, session logs and the task keys.
- `clajent.tui.common`: what screens share: ops off the UI thread, flash messages, inputs, modals, the approval box.
- `clajent.tui.style`: colors and small layout helpers.

## Test it

```
bb test            # from tui/
bb test REGEX      # only namespaces matching REGEX
```

The suite (`clajent.tui-test`) drives the TUI's update function headless, with key presses against an embedded kernel, and checks what the view renders for the sessions, tasks and chat screens. It runs the provider CLI doubles under the root `test/fixtures/` and starts no real provider.

## Dependencies

Fetched: `io.github.timokramer/charm.clj` (tag `v0.2.125`) and `metosin/malli` `0.20.1` (in `bb.edn`); `deps.edn` lists charm.clj and the local `../client`. The `test` task also adds the root `../src`, `../kernel/src` and the kernel tests to its paths. Babashka provides `babashka.cli`, `clojure.string`, `clojure.test` and the rest of the standard library.

## Docs

- [Kernel architecture](../kernel/docs/ARCHITECTURE.md): agent-stack's overview as imported.
- [Client](../client/): the library this UI renders.
- [Root README](../README.md).
- `docs/KERNEL.md` (issue #240) and `docs/OVERVIEW.md` (issue #248) are planned and do not exist yet.
