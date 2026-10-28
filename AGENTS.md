# Working on Clajent

Main contains the portable Clojure/Babashka library and the `cj` CLI
(`src/clajent/cli*`, `skills/`, `plugin/`). Application work is parked on
`apps-paused`; do not reintroduce apps or their dependencies through older PR
branches. See `docs/PARKED-APPS.md` and `docs/PRODUCT.md`.

Use an owned branch/checkout and inspect status before changes. The clean
integration checkout is `clajent-mainline` under Josh's Code directory. Preserve
the original app/primary checkouts, their ignored state, trials and runtime.
The old shared Git metadata has malformed duplicate refs; do not delete those
refs or rewrite history to work around them. Use the clean clone for integration.

Josh authorized review and merge of our PRs after exact candidate review and
relevant checks. Reconcile current main and dependencies first, use non-fast-forward
merges, and never force-push. Do not restart an existing app while merging library
work. Read `docs/DEVELOPMENT.md`, the latest `docs/WORK-LOG.md` checkpoint and
`docs/ISSUE-CADENCE.edn`. The existing PR stack #3/#4/#12/#13/#14 is merged;
confirm fresh refs before new work. Later issues retain the 45-minute checkpoint
cadence, with unfinished work carried forward and no overlapping mutations.

The Due source trial is disabled by the latest human instructions. Do not use
Due or its caller-policy/reporting/A-B workflow unless explicitly requested again.
Read `/Users/joshrotenberg/.codex/RTK.md`. Use saved public Clajent run/task/agent
workflows for the authorized product dogfooding. Workers do not recursively
delegate or publish. Preserve the original document trial's paused/exhausted
accounting; never replay unknown effects.

Retain exact workflows and all attempts, including failures, under `dogfood/`.
Pin selected namespace skill versions/context and explicitly chosen prior lessons.
Promote verified usage patterns into versioned EDN guidance. Provider completion,
caller acceptance and integration are separate. Raw prompts/results/state stay
local and ignored; commit selected scripts, manifests, checks and lessons.

The October 26 experiment uses longer caller-authored executable plans and several
sequential worker roles per run. Evaluate step coverage/order, completion,
continuation effort, final quality and actual/hypothetical steering separately.
The finite three-round plan is `dogfood/plans/executable-work.edn`; keep unrun
rounds pending. Parallel model execution is deferred until the serial evidence
justifies it. This is ordinary dogfooding code, not a new orchestration framework.
