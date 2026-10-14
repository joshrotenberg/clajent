# One Clajent project

The primary checkout is the running `main` revision. The library session owns
its library worktree; the dashboard session owns its dashboard worktree. Use
explicit working directories because a Codex chat's displayed cwd may still
point at the primary checkout. Existing ignored evidence stays where it was.

## Provider-call authorization

On October 14, 2026, Josh authorized all Claude and Codex calls for this work.
This includes task-related development/review and Clajent product trials. Do not
ask again solely for provider-call authorization. Keep each task bounded, use
Due for delegated development and public Clajent APIs for product execution,
and retain failed or unknown effects before deciding follow-up work. Host
permissions still apply. This does not reset the original exhausted document
trial, accept a candidate, or authorize unrelated publication or deployment.

## Checks

From a worktree root:

```sh
bb test                       # portable library, Babashka
clojure -Srepro -M:test        # portable library, JVM
bb dashboard:test             # app deterministic fixtures
bb dashboard:build            # paired Electric client/server build
CLAJENT_PORT=4315 bb dashboard:serve  # optional isolated smoke server
```

Use isolated local state for a candidate server. A copied persisted schedule can
start work when the server starts; check that it is paused before serving.
The current migrated document trial is paused, exhausted, and retained as evidence.
Build/test namespaces do not start providers. Root library tests use synthetic CLIs.

## Integrate and restart

1. Finish a bounded change in the assigned worktree. Inspect actual changed paths,
   run relevant checks, obtain independent review through Due, and commit the
   reviewed candidate. Push to the private branch at verified checkpoints.
2. Coordinate with the primary owner. Ensure the target is clean, inspect the
   candidate/base revisions, and merge the completed milestone with `--no-ff`.
   If another milestone advanced main, verify the combined result before serving.
3. At an idle boundary, preserve state/evidence and stop the owned server. Build
   on main, then `bb dashboard:serve`. Observe the page and retained state before
   declaring the new revision running. Keep the previous revision available for
   recovery. Do not reload lifecycle namespaces under active provider handles.

No automated self-upgrade or restart service is needed initially. The first live
`#/code` task produced a four-file duration-display candidate: Codex wrote it,
caller-run tests/build passed, and Claude reviewed the exact candidate. Main was
returned to disabled mode with the ready result retained. Josh then accepted it;
it was merged into main `e9ea524`, rebuilt and observed in the browser. The next
bounded task produced read-only recent outcomes and passed host checks/review,
but browser verification found an empty-state rendering defect. Its original
candidate remains unmerged pending correction. See
`apps/dashboard/CODE-WORK.md` and `apps/dashboard/plans/self-development.edn`.
The main runtime may lag the development branch until its next coordinated merge.
