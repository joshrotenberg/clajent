# Working on Clajent

Main contains the portable Clojure/Babashka library. Application work is parked
on `apps-paused`; do not reintroduce apps or their dependencies through older PR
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
`docs/ISSUE-CADENCE.edn`; Josh requested continuous review and integration of the existing PR stack on
October 21. Work through #4, #12, #13 and #14 sequentially without waiting for
an interval. The later issue queue retains the 45-minute checkpoint cadence.
Reconcile unfinished work before starting another mutation.

Read `/Users/joshrotenberg/Code/github.com/due/docs/caller-policy.md` at each task
start. Direct caller work is allowed. Delegated work uses Due under that policy;
the explicitly authorized Clajent product dogfooding uses saved public Clajent
run/task/agent workflows and retains its own scope and evidence. Workers do not
recursively delegate, publish or initiate comparison trials. Preserve the original
document trial's paused/exhausted accounting; never replay unknown effects.

Retain exact workflows and all attempts, including failures, under `dogfood/`.
Pin selected namespace skill versions/context and explicitly chosen prior lessons.
Promote verified usage patterns into versioned EDN guidance. Provider completion,
caller acceptance and integration are separate. Raw prompts/results/state stay
local and ignored; commit selected scripts, manifests, checks and lessons.
