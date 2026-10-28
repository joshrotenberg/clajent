# Parked application work

Main contains only the portable library and the `cj` CLI. Application work, the
dashboard under `apps/dashboard` and its build/serve aliases, is kept on the
`apps-paused` branch and is not part of main.

| Branch | Contents |
| --- | --- |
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
