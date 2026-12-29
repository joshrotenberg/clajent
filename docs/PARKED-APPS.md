# Parked application work

Main contains only the CLI wrapper library: `clajent.core`, `clajent.session`,
`clajent.claude` and `clajent.codex`. The `mcp-recall` branch holds
`clajent.mcp`, `clajent.mcp.*` and `clajent.recall` as they were when they left
main. The `stack` branch holds cj, the
kernel stack and the toolkit namespaces as they were when main was narrowed.
Application work, the dashboard under `apps/dashboard` and its build/serve
aliases, is kept on the `apps-paused` branch. None of them is part of main.

| Branch | Contents |
| --- | --- |
| `mcp-recall` | Main at `785a120`, the last commit that holds `clajent.mcp`, `clajent.mcp.*` (engine, store, recipe, profiles, worker, plugin, install, recall) and `clajent.recall`, with `clajent.internal.redact`, `recall-projection`, `sqlite`, `detached` and `worktree`, their tests, and the presa and babashka.cli test dependencies. Nothing depends on them: mozzo, the toolkit built on `clajent.mcp`, is being archived, and banco builds its own modules over `clajent.core` and `clajent.session`. |
| `stack` | Main immediately before it was narrowed to the wrappers: `cj/`, `protocol/`, `kernel/`, `client/`, `tui/`, `mcp/`, `.cj/`, and the toolkit namespaces with their tests and docs. |
| `apps-paused` | The dashboard app tree on top of the library as it was when the apps were removed. |
| `apps-main-snapshot` | Main immediately before the apps were removed. |
| `apps-paused-recent-work` | An unfinished Recent Work view for the dashboard. It has a known rendering defect: the populated view also shows the empty-state text. Not merged into `apps-paused`. |

To look at the app code without changing your checkout, use a separate worktree:

```sh
git fetch origin apps-paused
git worktree add ../clajent-apps origin/apps-paused
```

Start with `apps/dashboard` in that worktree. Its library code is older than main,
so changes there do not carry over to main automatically.
