# Direction

clajent is a library for composing agent work in Clojure: run `claude` and
`codex` turns and sessions, check their results, and combine them with Git,
GitHub, subprocesses, tasks, scheduling, and stored history. Everything composes
through ordinary functions and data. Provider identity, permissions, storage,
and process lifecycle stay explicit.

`cj` is the command-line entry point. It installs with `bbin`, registers a
Claude Code and Codex plugin with `cj init`, lists skills (SKILL.md guidance
for agents), runs recipes (single-file Clojure programs over the library), and
documents recipes and library vars with `cj doc`. Skills and recipes come from
built-in, user, and project layers.

Add to the library when a recipe needs something it cannot do with what exists.
Recovery, persistent services, and frontends come only through their own
contracts once the library pieces under them are useful. Application work (a
dashboard) is parked on `apps-paused`.

Output and configuration are EDN. JSON appears only where a host or tool
defines it: provider streams, `gh --json`, JSON Schema for structured output,
and plugin manifests.
