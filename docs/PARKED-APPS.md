# Parked application work

Main contains only the CLI wrapper library. The `stack` branch holds cj, the
kernel stack and the toolkit namespaces as they were when main was narrowed.
Application work, the dashboard under `apps/dashboard` and its build/serve
aliases, is kept on the `apps-paused` branch. Neither is part of main.

| Branch | Contents |
| --- | --- |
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
