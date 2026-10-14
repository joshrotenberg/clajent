# One Clajent project

The primary checkout is the running `main` revision. The library session owns
its library worktree; the dashboard session owns its dashboard worktree. Use
explicit working directories because a Codex chat's displayed cwd may still
point at the primary checkout. Existing ignored evidence stays where it was.

## Current focus

Latest human steering resumes Clajent alone on the meta-owned15-minute cadence: focus on the
minimal BB kit and one design → implement → review findings Build experiment. Broader full-product
backlog is preserved/deferred; other projects, frontend and Elixir remain paused. Product work stays
in ignored work/agent-environment/minimal-bb; library changes stay in this worktree. No primary/main/
REPL/runtime integration. See docs/AGENT-ENVIRONMENT.md and product CURRENT.md/minimal-bb/VALIDATION.md.
Josh approved one cumulative three-call Clajent product-trial exception; it completed3/3, accepted.
No further live calls/retries/repair/A-B or broader feature work without the next decision. Existing
Due remains exclusive outside that narrow trial. Meta owns the sole schedule; do not create another.

Preserve the accepted18-supported/9-experimental library boundary and native ownership/evidence
contracts. Use public APIs from the product. Library review and PACKAGING proposals remain pending;
no tags/publication/visibility changes. Independent local product packaging can be provisional;
those release choices do not block useful product work. Preserve the exhausted original3/3 trial,
primary artifacts/REPL and other projects. Meta owns cadence changes; do not restore an older prompt.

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
