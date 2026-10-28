---
name: cj
description: The cj guide. Commands, layers, output conventions, and where to look next.
---

# cj

`cj` is the command-line entry point for the clajent library. It runs on
Babashka and prints EDN.

## Commands

| Command | Does |
|---|---|
| `cj skills` | List skills as EDN: `:name`, `:description`, `:layer` |
| `cj skills NAME` | Print a skill's SKILL.md (`cj skill NAME` also works) |
| `cj run` | List recipes in the same shape; the description is the first line of the ns docstring |
| `cj skills --all`, `cj run --all` | Every entry in every layer with `:path`, `:active?`, and `:shadowed-by` for hidden ones |
| `cj run NAME ARGS...` | Run a recipe and print its return value as EDN |
| `cj run NAME --help` | Same as `cj doc NAME` |
| `cj doc NAME` | A recipe's layer, path, usage, docstring, arguments and examples, as text |
| `cj doc NS`, `cj doc NS/VAR` | A library namespace's docstring and public vars, or a var's arglists and docstring |
| `cj eval 'FORMS'` | Evaluate Clojure and print the last value |
| `cj doctor` | Report bb version, tools on PATH, plugin state, visible skills and recipes, source roots (`:src`) and `:warnings` |
| `cj init [--dry-run] [--host claude\|codex]` | Install or refresh the Claude Code and Codex plugin |

## Skills and recipes

A **skill** is guidance: `skills/NAME/SKILL.md` with frontmatter `name` and
`description`, in the format Claude Code and Codex read. The directory may hold
other reference files. A **recipe** is something to run: `recipes/NAME.clj`,
a single Clojure file whose first form is an `ns` with a docstring and whose
`-main` returns data.

Both are read from three layers. For skills and recipes separately, project
beats user beats built-in:

| Layer | Root |
|---|---|
| built-in | the clajent installation |
| user | `$XDG_CONFIG_HOME/cj`, default `~/.config/cj` |
| project | `.cj/` in the current directory |

Each root holds `skills/` and `recipes/`. `--all` shows what is shadowed. The
user and project roots may also hold `src/` with `user.*` and `project.*`
library code for recipes and `cj eval`; `cj skills run` covers it.

Built-in skills: `cj` (this guide), `run` (writing recipes), `examples`
(example recipes). Read `cj skills run` before writing a recipe.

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

`cj doc clajent.gh` lists a namespace's functions; `cj doc clajent.gh/pr-view`
shows one. All calls take an explicit absolute `cwd`;
`(System/getProperty "user.dir")` is the directory `cj` was run from. GitHub
JSON keeps string keys; clajent's own keys are keywords.

An agent turn returns `:status` (`:completed`, `:failed`, `:cancelled`,
`:timed-out`), `:text`, `:data` (with `:output-schema`), `:usage`, `:cost-usd`
and `:error`. `:completed` means the provider finished the turn, not that the
work is correct.

## Conventions

- Listings and results are EDN; `cj doc` and `cj skills NAME` print text.
- Output and configuration are EDN. JSON appears only where a host or tool
  defines it: provider streams, `gh --json` fields, JSON Schema for structured
  output, and plugin manifests.
- Failures print `cj: MESSAGE` and an EDN map with `:kind` to stderr and exit 1.
- Recipes that change things (branches, files) say so in their description.
  Nothing built in pushes, posts or merges.
