---
name: clajent
description: Working on the clajent repository. Where the rules are, the pre-push check, and the live test groups.
---

# Working on clajent

Read [AGENTS.md](../../../AGENTS.md) for the rules and
[docs/DEVELOPMENT.md](../../../docs/DEVELOPMENT.md) for layout, workflow and
checks.

## Before pushing

```sh
cj run check --require-pod
```

It runs `bb test`, `clojure -Srepro -M:test`, a relative-link check over tracked
Markdown and a search for retired names, and returns an EDN report with
`:ok?`, `:failed` and one entry per step. Push only when `:ok?` is true.
`--require-pod` fails the check when no pod-sqlite binary is found, instead of
skipping the recall-index tests. `--skip-jvm` skips the JVM suite for a quick
local pass; run the full check before pushing.

## Live tests

`cj run live` lists the opt-in live groups with their provider and model turns.
`cj run live --group NAME` runs one group with `CLAJENT_LIVE_TESTS=1` and
spends provider usage. Run one only when asked to.

## Project code

The check recipe's generic steps are in `clajent.checks` (`cj doc
clajent.checks`). The clajent-specific ones, the retired-name search and plugin
validation, are in `.cj/src/project/` as `project.checks` (`cj doc
project.checks`).
