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
   `run`, `task`, `work` and `proc` aliased to the clajent namespaces.
   `cj doc clajent.gh` lists a namespace's functions and `cj doc clajent.gh/pr-view`
   shows one.

`cj skills cj` is the full guide. `cj skills run` covers writing a recipe and
`cj skills examples` has example recipes.
