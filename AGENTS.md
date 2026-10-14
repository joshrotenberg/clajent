# Working on Clajent

Clajent means the frontend and backend. The root portable Clojure/Babashka library
and `apps/dashboard` Electric app are one project. Use public library APIs from
the app; keep Electric/JVM server dependencies out of the portable library.
Product direction, including Clajent as the intended Custode successor and
one-off outcome work, is recorded in `docs/PRODUCT.md`.

The primary checkout runs `main`. Develop in an assigned worktree; inspect its
branch and status before edits. Coordinate merges and restarts with the session
owning the primary checkout. Preserve other worktrees and uncommitted work.
Use verified milestone commits, private pushes, and non-fast-forward milestone
merges; do not force-push. See `docs/DEVELOPMENT.md` for the local work loop.

Read `/Users/joshrotenberg/Code/github.com/due/docs/caller-policy.md` at each task
start. Delegated development/review uses Due exclusively; direct caller work is
allowed. No recursive delegation or provider substitution. Authorized product
trials use Clajent under their separate scope and budget. Preserve the original
document trial's paused/exhausted 3/3 accounting; do not replay unknown turns.

Read the relevant checkpoint before work: `docs/WORK-LOG.md` for the library,
`apps/dashboard/work-log.edn` for the app. Keep checkpoints compact. One small
verified chunk per interval; report Done, Next, Decisions, Blockers and a snippet
or screenshot. Do not commit local state, raw provider transcripts or build output.
