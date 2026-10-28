---
name: cj
description: The cj guide. Commands, skill layers, output conventions, and how to write a new skill.
---

# cj

`cj` is the command-line entry point for the clajent library. It runs on
Babashka and prints EDN.

## Commands

| Command | Does |
|---|---|
| `cj skills` | List skills as EDN: `:name`, `:description`, `:layer`, `:runnable?`, `:path` |
| `cj skills show NAME` | Print a skill's SKILL.md |
| `cj NAME ARGS...` | Run a skill's `main.clj`; a skill without one prints its SKILL.md |
| `cj eval 'FORMS'` | Evaluate Clojure and print the last value |
| `cj doctor` | Report bb version, tools on PATH, plugin state, visible skills |
| `cj init [--dry-run] [--host claude\|codex]` | Install or refresh the Claude Code and Codex plugin |

## Skills

A skill is a directory:

```
NAME/
  SKILL.md   # frontmatter with name and description, then the guidance
  main.clj   # optional: (ns some.name ...) with a -main
```

Skills are read from three layers. A later layer replaces a skill of the same name:

1. built-in: `skills/` in the clajent installation
2. user: `~/.config/cj/skills/` (or `$XDG_CONFIG_HOME/cj/skills/`)
3. project: `.cj/skills/` in the current directory

The names `init`, `doctor`, `skills`, `eval` and `help` are reserved.

`-main` receives the command-line arguments as strings and returns data. `cj`
prints the return value as EDN; return nil to print nothing. Throw `ex-info`
with a message to fail with exit status 1. The process's working directory is
the directory `cj` was run from.

A minimal project skill:

```clojure
;; .cj/skills/open-prs/main.clj
(ns my.skills.open-prs
  (:require [clajent.gh :as gh]))

(defn -main [& _]
  (mapv #(select-keys % ["number" "title"])
        (gh/pr-list {:cwd (System/getProperty "user.dir")})))
```

## eval

`cj eval` aliases these namespaces:

| Alias | Namespace | For |
|---|---|---|
| `git` | `clajent.git` | `(git/status cwd)`, `(git/log cwd {:n 5})`, `(git/diff-stat cwd "HEAD~1")` |
| `gh` | `clajent.gh` | `(gh/pr-view 42 {:cwd cwd})`, `(gh/issue-list {:cwd cwd})`, `(gh/pr-checks 42 {:cwd cwd})` |
| `agent` | `clajent.core` | `(agent/run! {:provider :claude :cwd cwd :prompt "..."})` |
| `run`, `task` | `clajent.run`, `clajent.task` | Workflows with named tasks, `task/map!` fan-out |
| `work` | `clajent.work` | Work contracts with output checks |
| `proc` | `clajent.proc` | Owned subprocesses with deadlines |

All calls take an explicit absolute `cwd`; `(System/getProperty "user.dir")` is
the directory `cj` was run from. GitHub JSON keeps string keys; clajent's own
keys are keywords.

An agent turn returns `:status` (`:completed`, `:failed`, `:cancelled`,
`:timed-out`), `:text`, `:data` (with `:output-schema`), `:usage`, `:cost-usd`
and `:error`. `:completed` means the provider finished the turn, not that the
work is correct.

## Conventions

- Output and configuration are EDN. JSON appears only where a host or tool
  defines it: provider streams, `gh --json` fields, JSON Schema for structured
  output, and plugin manifests.
- Skills that change things (branches, files) say so in their description.
  Nothing built in pushes, posts or merges.
