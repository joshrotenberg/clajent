---
name: cj
description: The cj guide. Commands, skills and recipes, layers, output conventions, and how to write a recipe.
---

# cj

`cj` is the command-line entry point for the clajent library. It runs on
Babashka and pr## Commands

| Command | Does |
|---|---|
| `cj skills` | List skills as EDN: `:name`, `:description`, `:layer`, `:skill?`, `:recipe?` |
| `cj skills NAME` | Print a skill's SKILL.md (`cj skill NAME` also works) |
| `cj run` | List recipes, in the same shape |
| `cj skills --all`, `cj run --all` | Every entry in every layer with `:path`, `:active?`, and `:shadowed-by` for hidden ones |
| `cj run NAME ARGS...` | Run a recipe and print its return value as EDN |
| `cj run NAME --help` | Print a recipe's ns docstring and SKILL.md |
| `cj eval 'FORMS'` | Evaluate Clojure and print the last value |
| `cj doctor` | Report bb version, tools on PATH, plugin state, visible skills and recipes |
| `cj init [--dry-run] [--host claude\|codex]` | Install or refresh the Claude Code and Codex plugin |

## Skills and recipes

A **skill** is guidance for an agent: a `SKILL.md` with frontmatter `name` and
`description`, in the same format Claude Code and Codex read. A **recipe** is
something to run: a `main.clj` whose `ns` defines `-main`. Both live in an entry
directory, which can hold either or both:

```
NAME/
  SKILL.md   # makes NAME a skill
  main.clj   # makes NAME a recipe
```

A recipe without a SKILL.md takes its description from the first line of its
ns docstring. Entries are read from three layers, and a later layer wins:
project beats user beats built-in. Skills and recipes are chosen separately, so
a project `review-pr/SKILL.md` alone changes the guidance and keeps the built-in
recipe, and a user `review-pr/main.clj` alone replaces the recipe and keeps the
built-in guidance. When the active SKILL.md and main.clj for a name come from
different directories, listings show `:mismatch? true` with the other half's
layer, and `cj run NAME --help` says so. `--all` shows what is shadowed:

1. built-in: `skills/` in the clajent installation
2. user: `~/.config/cj/skills/` (or `$XDG_CONFIG_HOME/cj/skills/`)
3. project: `.cj/skills/` in the current directory

`-main` receives the arguments after the recipe name as strings and returns
data. `cj` prints the return value as EDN; return nil to print nothing. Throw
`ex-info` with a message to fail with exit status 1. The working directory is
the directory `cj` was run from.

A minimal project recipe:

```clojure
;; .cj/skills/open-prs/main.clj
(ns my.recipes.open-prs
  "Open PRs in this repository as number and title."
  (:require [clajent.gh :as gh]))

(defn -main [& _]
  (mapv #(select-keys % ["number" "title"])
        (gh/pr-list {:cwd (System/getProperty "user.dir")})))
```

`cj run open-prs` then prints the vector. Add a SKILL.md beside it when an
agent needs to know when and how to use it.

)})))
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
- Recipes that change things (branches, files) say so in their description.
  Nothing built in pushes, posts or merges.
