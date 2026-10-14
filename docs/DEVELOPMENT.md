# One Clajent project

The primary checkout is the running `main` revision. The library session owns
its library worktree; the dashboard session owns its dashboard worktree. Use
explicit working directories because a Codex chat's displayed cwd may still
point at the primary checkout. Existing ignored evidence stays where it was.

## Current focus

User direction: continue portable-library core features, hardening and release readiness on the
resumed30-minute cadence. This supersedes the prior pause and core feature hold. Use PUBLIC-API.md
and examples/clajent/public_api.clj as the entry point; preserve the accepted18-supported/9-experimental
boundary and review compatibility effects of changes. App development resumed on its own30-minute
cadence in the dashboard worktree/original integration chat; saved readiness checkpointde7401d.
No app edits/merge/restart from the library cadence, and no resumed3/3 trial.

Release preparation follows docs/RELEASE-READINESS.md. The support boundary is accepted;
docs/PACKAGING.md proposes license/coordinates/version/build choices that await owner acceptance.
Continue independent useful core work while those choices are pending. No tagging/publication or
repository visibility changes. Use only the assigned library worktree and separate test processes;
primary runtime/REPL and serialized integration remain coordinator-owned. App commands below are
reference material, not permission to launch or restart it.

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

No automated self-upgrade or restart service is introduced. The saved app candidate implements
code-task/check/review/acceptance controls on dashboard-code-work; main is the prior runtime.
See apps/dashboard/plans/self-development.edn and the branch's own work log if app work is resumed.
This consolidation does not validate or deploy that candidate. Preserve serialized integration.
