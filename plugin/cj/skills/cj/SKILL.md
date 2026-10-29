---
name: cj
description: Use when a task matches a cj recipe or skill (review a PR, work an issue, or another listed one), or is easier as a few lines of Clojure over git, GitHub, JSON or Claude/Codex runs. Run `cj skills` and `cj run` to see what is available.
---

# cj

`cj` is the command-line entry point for clajent. It must be on PATH (`cj doctor`
checks the rest).

1. Run `cj skills` to list skills (guidance) and `cj run` to list recipes
   (things to run). Each entry is EDN with `:name`, `:description` and `:layer`.
2. Read a skill with `cj skills NAME`, and a recipe's arguments and docs with
   `cj doc NAME`, before using it.
3. Run a recipe with `cj run NAME ARGS...`. It prints its result as EDN.
4. For one-off work, `cj eval 'FORMS'` evaluates Clojure with `git`, `gh`, `agent`,
   `run`, `task`, `work` and `proc` aliased to the clajent namespaces, and `cwd`
   bound to the absolute directory `cj` was run from. Library calls take an
   explicit absolute `cwd`: `(git/status cwd)`, `(gh/pr-view 42 {:cwd cwd})`.
   `cj doc clajent.gh` lists a namespace's functions and `cj doc clajent.gh/pr-view`
   shows one.

## Sandboxed shells

If `cj` fails before it starts with `java.io.FileNotFoundException` and
`(Operation not permitted)` on a path under the system temp directory, the shell
is sandboxed (Claude Code's Bash sandbox, for example) and the bbin launcher
cannot write its temp file there. Point Java's temp directory at `$TMPDIR`:

```bash
bb -Djava.io.tmpdir="$TMPDIR" ~/.local/bin/cj doctor
```

This form applies only when `~/.local/bin/cj` is the launcher bbin installed.
Running `cj init` outside the sandbox replaces that launcher with one that writes
no temporary file; after that, plain `cj` works in the sandbox. A later
`bbin install` or upgrade restores bbin's launcher until `cj init` runs again.

Or install cj without bbin's launcher: from a clajent checkout,
`ln -s "$PWD/bin/cj" ~/.local/bin/cj`. That launcher is a bash script that writes
no temporary file; run `cj` directly with it, not through `bb -D...`.

Inside the sandbox, either way, `cj doctor`, `cj skills`, `cj run` with no
arguments and `cj doc` work. Recipes that start provider turns, call `gh`, or use the network still
have to run outside the sandbox.

## First use

If `cj doctor` shows `:config` with a `:hint` (no user config), offer to set one
up with the user before relying on defaults: run `cj config init --dry-run`,
go through which CLIs (`claude`, `codex`) they have and want recipes to use, and
which models suit `:default`, `:fast` and `:strong`, then run `cj config init`
and edit `~/.config/cj/cj.edn` with their choices. `cj config --origin` shows
where each value comes from.

`cj skills cj` is the full guide. `cj skills run` covers writing a recipe and
`cj skills examples` has example recipes.
