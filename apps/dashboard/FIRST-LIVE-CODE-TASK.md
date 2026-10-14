# First live code task: restart review

Status: app development resumed by the user, October13,2026. This is preparation, not authorization
to execute the proposed live task. No providers, server, primary merge/restart or trial replay ran.
Core library work continues on the30-minute cadence; every interval reports done/next/blockers/
decisions plus code or screenshot evidence.

Saved app: dashboard-code-work89ade794baba911ff3b84c41ad797e8ea0da3611.
Primary remains mainba5f3e07bb2c63d07037868f11841deb731b6434. Independently maintained library branch
last inspected281c7cc. Its unfinished structured work/review is not a prerequisite for the app's
existing public one-shot execution path.

## Existing complete fixture loop

Submit -> isolated worker checkout -> actual capture/retention -> fresh-checkout caller checks ->
opposite-provider review -> matching local validation -> explicit accept/reject. #/code exposes
task/diff/check logs/review/decision. Submission identity, unknown recovery and duplicate decisions
are guarded. Acceptance retains a local ref; it never merges or changes the running version.
Prior browser evidence covered both provider orders and reload/recovery with synthetic agents.
This is not live permission/schema/self-development proof.

## Gates before a provider launch

| Gate | Required evidence | Current state |
| --- | --- | --- |
| Exact source/runtime | Clean pinned candidate, integration owner, known built/running revision | Branch clean at inspection; main not integrated/restarted |
| Baseline checks | Deterministic tests in intended execution context | Host-context103tests/647assertions pass; restricted sandbox103/591 has14failures/14errors |
| Paired build/UI | Selected Electric client/server build; #/code disabled-mode inspection | Prior saved build/browser evidence; new deployment not checked |
| Check-runner context | Fresh verification checkout runs fixed catalog, resolves dependencies and observes child cleanup | Restricted host denied ProcessHandle.descendants; host-context tests pass |
| Provider access | Both selected CLIs usable in the actual app context | Not established now; recent restricted Due Claude review reported Not logged in |
| New trial scope | One task, selected provider order, limits and separate evidence home | Proposal below, not enabled/executed |
| Decision/recovery | Exact candidate/check/review binding; unknown blocks admission; explicit decision | Implemented with fixtures, live path unverified |

The current check runner throws when macOS denies descendant enumeration. Its documented cleanup
coverage depends on that access: resolve deployment context or implement a deliberately narrower,
tested failure/cleanup contract before live use. Do not suppress errors to call the suite green or
infer the agent account needs a new login. Host tests were run with approved process-enumeration
access, without providers or server startup; that does not establish provider access.

Before enabling CLAJENT_CODE_WORK_LIVE=1: verify idle/unknown-job state, selected build and runtime,
provider access, fresh check checkout, and concrete task scope. Keep original document trial paused/
exhausted3/3 and unchanged. Do not copy an active schedule into an isolated server. Coordinate main
integration/restart at an idle boundary with its owner; this review changes no running application.

## Proposed first task and limits

Show the already-recorded duration of each completed worker/review stage. The runtime projection
already carries :duration-ms; the UI currently shows only role/provider/status. This is a useful small
frontend change with pure formatting tests, paired build, actual review and decision.

```clojure
{:action :code-submit
 :id "<fresh submission UUID>"
 :area :dashboard
 :provider :codex
 :title "Show elapsed time for completed code-work stages"
 :acceptance
 "Show recorded duration-ms beside completed worker/reviewer stages. Preserve zero;
  absent duration is unknown. Add pure formatting tests and register them. Keep
  pending/status/identity/budgets/calls unchanged. No cost inference or live enablement."}
```

Repository/base are resolved by the server, never browser input. Record exact base before admission
and recheck before decision. Current dashboard area permits apps/dashboard/src/, test/ and resources/
under that app directory; this is a directory boundary, not a guarantee of only requested files.
Expected change: stage row, small pure presentation helper/test and test registration. Inspect all
changed/deleted/untracked paths and reject unrelated edits. A prompt/worktree is not an OS sandbox.

Proposed new trial: at most one Codex worker600000ms and one Claude reviewer300000ms, no retry/repair/
fallback. Caller dashboard/test300000ms with1MiB output, then dashboard/build900000ms with2MiB.
Diff64KiB cap stops oversized review. These are stage bounds, not a whole-operation deadline or
cost ceiling: Git preparation/capture is synchronous. Model/effort currently inherit native settings;
requested configuration is distinct from effective generation settings/accounting.

Worker intent: Codex workspace-write/approval never/web disabled/agents disabled/command network
disabled. Native config/hooks/MCP may still be inherited; no total tool suppression claim. Reviewer:
Claude tools[]/dontAsk/permission-prompts none/strict empty MCP/Agent disabled. Independently validate
its structured base/tree/commit/verdict/findings against the exact candidate. No auth/config mutation,
provider permission bypass or unrelated delegation. Public Clajent product calls remain under their
separate explicit trial; delegated development/review outside that product trial uses Due per AGENTS.

## Observe, decide, retain

1. After gates and a bounded live decision, record new trial/submission IDs, source/runtime revision,
   provider order and separate code-work home before admission. No reused original trial budget.
2. Require actual worker completion/stopped writer before capture. Narrative/schema success is not
   changed-file proof. Retain exact candidate before checks.
3. Run fixed caller checks in a fresh retained-commit checkout. Bind actual exits/logs/source inspection
   to candidate identity; a zero exit with source mutation is not a pass.
4. Independently validate completed review of the same candidate. Failed/changes-needed/unknown keeps
   evidence and starts no automatic follow-up.
5. Present actual diff/checks/review; accept/reject explicitly. Acceptance creates only a local ref.
6. Check reload discoverability with no new calls or main/runtime change. Later integration/restart is
   a separate serialized operation.

Current UI displays one current result. Older directories remain retained but lack browsable history;
do not claim full durable-result discovery. After the first useful live loop, add history and one-off
research/review/memory outcomes around retained results, without keeping idle workers merely to
make their output discoverable.

## gen_agent / ensemble patterns

Read-only references: committed gen_agent pipeline/checkpointer/workspace guides at
73801835423b1aa07c06c7a06ccc0d3f1b6e252b via git show (checkout has unrelated dirty guide/design files),
and archived gen_agent_ensemble README at clean60c3ee49436b54d94609c256f39e97caa76c98bd. No Elixir
runtime/trial/comparison or source edits. Patterns are references, not selected dependencies or a
claim of current archived API parity.

| Pattern | Useful Clajent direction | Boundary |
| --- | --- | --- |
| Pipeline | Existing worker/capture/check/review/decision stages, with failure propagation | No generic engine needed first |
| Checkpointer | :ready waits for a human decision without terminating logical manager identity | Native success/review/user acceptance stay separate |
| Workspace hooks | Setup before writer; immutable capture after writer; evidence retained on failure | App-owned Git/storage, outside portable runner |
| Logical coordinator | Durable project/work state above ephemeral provider calls | PID/session handle is not project identity |
| Backend composition | Same work envelope with provider-native requests/results | Preserve permission and identity differences |
| Pools/fan-out | Later independent research/code in isolated checkouts, bounded concurrency | First prove one loop; no concurrent writers to one candidate |

Supervisor/debate/consensus/reusable pools follow demonstrated need, not this task's prerequisites.
Small ordinary Clojure pipeline/fan-out examples are a plausible library target; retain caller-owned
handles/waits/local checks. Application scheduling, persistence and promotion remain app concerns.
