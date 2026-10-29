# clajent tutorial

A REPL walk through the clajent library, from reading a repository as data to
running agent turns in workflows. Each chapter is a Clojure file. Prose is in
comments; the code is in `(comment ...)` blocks that you evaluate one form at a
time. Loading a chapter runs nothing.

Start a REPL from the clajent repository root, so relative paths such as
`test/fixtures/provider.py` resolve:

```sh
bb nrepl-server        # then connect your editor, or
bb repl                # and paste forms
```

The JVM works too (`clojure -M:repl`), except where a chapter says otherwise.
Chapter 9 starts its REPL with `bin/cj nrepl` instead.

Most chapters run offline. Agent turns use the provider doubles the test suite
uses, which print invented events shaped like the real CLIs' output and cost
nothing: `test/fixtures/provider.py` for one-shot turns, and
`test/fixtures/claude_duplex.py` and `test/fixtures/app_server.py` for sessions.
A block that starts with a keyword is different and says how:

- `:spends-usage` starts a real `claude` or `codex` turn.
- `:reads-local-archives` reads your own Claude and Codex session archives. It
  sends nothing anywhere, but its output depends on your machine.

Skip those if you only want to read along.

| Chapter | Covers |
|---|---|
| [01_data.clj](01_data.clj) | Requiring namespaces, an explicit cwd, git and GitHub as data |
| [02_processes.clj](02_processes.clj) | Owned subprocesses: plan, run, deadlines, bounded output |
| [03_agent_turns.clj](03_agent_turns.clj) | One agent turn: plan, start, observe, cancel, results, structured output |
| [04_work_contracts.clj](04_work_contracts.clj) | Prompts and checks as data: prepare and check |
| [05_workflows.clj](05_workflows.clj) | Runs, named tasks, fan-out, events, artifacts, gates |
| [06_sessions.clj](06_sessions.clj) | Several turns over one connection, interrupts, and Codex sessions |
| [07_memory.clj](07_memory.clj) | History, recall of past sessions, and scoped context |
| [08_recipes_and_hooks.clj](08_recipes_and_hooks.clj) | Writing a cj recipe, calling it from the REPL, and turn hooks as functions |
| [09_persistent_repl.clj](09_persistent_repl.clj) | `cj nrepl`, recipes from the REPL, and a workflow gate answered in a later call |

Each chapter builds on the ones before it, but each also starts with its own
`require`, so you can open any chapter directly. Reference docs live one
directory up: [API.md](../API.md), [WORKFLOWS.md](../WORKFLOWS.md),
[UNIFIED-SESSIONS.md](../UNIFIED-SESSIONS.md), and the option tables in
[CLAUDE-OPTIONS.md](../CLAUDE-OPTIONS.md) and [CODEX-OPTIONS.md](../CODEX-OPTIONS.md).
From the shell, `cj doc NAMESPACE` or `cj doc NAMESPACE/VAR` prints any
docstring used here.
