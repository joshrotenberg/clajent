---
name: cj
description: Use when a task matches a cj skill (review a PR, work an issue, or another listed skill), or is easier as a few lines of Clojure over git, GitHub, JSON or Claude/Codex runs. Run `cj skills` to see what is available.
---

# cj

`cj` is the command-line entry point for clajent. It must be on PATH (`cj doctor`
checks the rest).

1. Run `cj skills` to list skills. Each entry is EDN with `:name`, `:description`,
   `:layer` and `:runnable?`.
2. Read a skill before using it: `cj skills show NAME`.
3. Run a runnable skill with `cj NAME ARGS...`. It prints its result as EDN.
4. For one-off work, `cj eval 'FORMS'` evaluates Clojure with `git`, `gh`, `agent`,
   `run`, `task`, `work` and `proc` aliased to the clajent namespaces.

`cj skills show cj` is the full guide, including how to write a new skill.
