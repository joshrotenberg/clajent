# Code work, candidate and checks

`lab.code-candidate` is an app-owned helper. It prepares a detached Git worktree
at an exact commit, checks that raw checkout content matches that commit, then
observes the candidate after its writer has stopped. Checkout conversions such as
CRLF/smudge output that change raw content are rejected before any worker starts.
It does not start an agent or alter the running app. `retain!` writes a candidate
commit under a local ref without changing any branch or working HEAD.

```clojure
(require '[lab.code-candidate :as candidate])

(def checkout
  (candidate/prepare!
    {:repository "/absolute/clajent"
     :base "<full commit ID>"
     :directory "/absolute/new-candidate-directory"
     :provider :codex
     :allowed-paths ["apps/dashboard/src/" "apps/dashboard/test/"]
     :acceptance "Describe one bounded change and its acceptance criteria."
     :checks [:dashboard/test :dashboard/build]}))

;; After the exclusive writer has stopped:
(select-keys (candidate/capture! checkout)
             [:status :base :tree :changed-paths :outside-scope :diff-sha256])
```

Allowed paths are literal files or directory prefixes ending in `/`, not globs.
A capture returns `:unchanged`, `:outside-scope`, or `:captured`. None means
accepted or tested. Preparation/capture only validates provider/check names. `lab.code-checks/run!`
executes the named checks; `lab.code-work` supplies the bounded provider sequence. Workers must leave HEAD at the pinned base for this slice.

A disposable index captures working-tree bytes, including staged/unstaged edits,
tracked deletions and nonignored untracked files. It leaves the worker's real
index and the source checkout's branch/files unchanged. Git objects and worktree
metadata are written in the repository. Raw content, executable bits, binary
patches and leaf symlink targets contribute to the receipt. Capture does not run
clean filters or read symlink targets; directory symlinks and submodules are
unsupported. Only project `.gitignore` rules apply to the inventory; global ignore rules and
shared `info/exclude` cannot hide a newly created file. Project-ignored files are
listed separately and are not part of the tree or the changed-path scope verdict.
They must not enter the later fresh checkout used for checks/promotion.
Case-only renames on case-insensitive filesystems and non-UTF-8 paths are rejected
explicitly rather than silently omitted.
The diff string is for display; tree identity and SHA-256 cover raw Git content
and patch bytes, including data that cannot be represented as UTF-8 text. The
Git tree is the source identity. The patch digest describes this local rendering;
Git diff settings can change presentation across environments.

The caller must own the checkout exclusively while capturing. Git worktrees share
repository metadata and are not a filesystem sandbox. This is a small trusted
local-repository primitive, not a bounded runner for arbitrary repositories.
Creation uses ordinary local Git checkout behavior. Failure retains candidate
files for inspection; there is no automatic retry or cleanup. Use `retain!` before relying on captured objects: its unique
`refs/clajent/candidates/<id>` ref prevents normal Git garbage collection.

## Caller-run checks

```clojure
(require '[lab.code-checks :as checks])
(def retained (candidate/retain! checkout (candidate/capture! checkout)))
(def evidence
  (checks/run! checkout retained
    {:directory "/absolute/new-verification-checkout"
     :evidence-directory "/absolute/new-check-evidence"}))
(checks/assert-passed! checkout retained evidence)
```

Checks run from a fresh checkout of the retained commit, so worker caches do not
supply test inputs. The server-owned catalog maps four names to argv vectors;
there is no model-provided shell command. Default limits are five minutes for
tests, fifteen for the Electric build, and one/two MiB of combined output.
These bounds cover the check command; existing Git preparation/capture operations
still use ordinary synchronous Git. Catalog injection is only for caller fixtures.

`checks.edn` and numbered bounded logs record base/tree/commit/ref, actual argv,
working directory, exit, time, output limits, log digest, and source inspection.
The first failed command or detected source mutation stops the sequence. Failed
checkouts/logs stay available. Only ignored outputs at catalog-declared cache/build paths may accumulate between
named checks. Other ignored additions fail the check, including a new ignore file
that hides itself and new source. Outputs are never part of the retained source. `assert-passed!` rechecks the
original candidate, retained ref, current command catalog, verification checkout
identity/content and logs
before subsequent review/acceptance. This is caller-owned evidence, not a signed
attestation or a browser/model-submitted proof.

Commands inherit the app environment, with Git redirects and live-test opt-ins
removed, and stdin is closed. They execute trusted repository code with the host's
permissions. Deadline/output cleanup covers the root and observed descendants;
Java process-handle observation cannot guarantee capture of quickly detached or
escaped processes. Checks must be finite commands that do not start background
services. Evidence records this limited cleanup coverage. Worktree isolation is
not an operating-system sandbox or an authorization to run arbitrary repositories.

## One code-work sequence

`lab.code-work/run!` now connects preparation, one fresh worker, candidate capture,
retention, caller checks, one opposite-provider review, and local review validation.
It writes a private `work.edn` plus raw result/check artifacts in a new run directory
outside the source checkout. Its successful terminal state is `:ready`, awaiting a
separate decision. There is no automatic retry, scheduler or resume.

The public Clajent starter is disabled by default. An authorized product caller must
set `:live-authorized? true`; fixture tests inject `:start` and a command catalog.
Records distinguish `:live` from `:injected` execution. The declared per-task budget
is one worker call (ten minutes) and one review call (five minutes), plus the named
check deadlines. No cost cap is claimed. The review prompt includes acceptance,
exact base/tree/commit, actual check facts and the full diff, limited to 64 KiB.
Oversized diffs stop for inspection rather than sending an incomplete review.

Claude workers get file-reading/editing tools with native `acceptEdits`, no Bash,
Agent or MCP tools. Codex workers get native workspace-write with no approvals,
network access or native agents enabled. Those policies are not equivalent OS
sandboxes. Reviewer prompts request no tools; Claude tools are disabled and Codex
uses native read-only permissions. The app still inherits the host/provider setup.
These invocation plans are fixture-tested. One Codex-writer/Claude-reviewer product task completed successfully in the approved host context; this is not general provider-policy parity.

The caller must serialize admission and supply a `:handle` atom. `:on-state` publishes
saved stage transitions; `:stopped?` prevents starting subsequent stages. Stop does
not interrupt a running check command. The caller may cancel an owned turn through
public Clajent APIs, then wait for `run!` to return. If cancellation/waiting throws,
the coordinator retains the unsettled handle and records `:interrupted`; admission
must stay closed until that handle is settled. `read-work` marks records left in
running phases as interrupted without changing the file or replaying a turn.

```clojure
(require '[lab.code-work :as work])
;; After the coordinator has returned :ready and all writers have stopped:
(work/decide! run-directory :accept) ; production catalog rechecked
;; Or explicitly decline a ready / changes-needed result:
(work/decide! run-directory :reject)
```

Acceptance revalidates source, checks, matching review, and the clean pinned target.
It creates `refs/clajent/accepted/<candidate-id>` and saves that identity. It never
moves the running checkout or merges a branch. Unknown persistence/Git outcomes
remain unknown with the intended ref recorded, and cannot be retried automatically.
Manual integration must recheck the target again before merge/restart.

## Task page and runtime

The **Code work** link opens `#/code`: title/acceptance, a fixed area, worker
provider, actual diff, caller check logs, opposite-provider review and explicit
accept/reject controls. The project notes panel stays available; those notes are
not a code-task conversation or extra instructions for the worker.

`lab.code-runtime` owns one job and its public handle. Admission and decisions
are serialized. A browser cannot choose the repository, base, argv or evidence
paths. The server resolves HEAD when admitting the task, maps the chosen area to
literal allowed paths and named checks, and persists the submission UUID before
starting. Duplicate submissions and repeated completed decisions do not repeat
their effects. A late submit response does not erase a newer draft.

Code-work storage is separate from the document trial: `CLAJENT_CODE_WORK_HOME`
defaults to a sibling `clajent-code-work` directory outside the repository. It
holds `current.edn` and private per-submission directories. Recovery preserves a
known submission ID/title even if its work file is missing. Interrupted or unknown
outcomes require inspection and block new submissions; no retry/reset button is
provided. Accepted/rejected results allow a new submission, retaining previous
run directories on disk. The page currently displays only the current result.

`CLAJENT_CODE_WORK_LIVE=1` enables the server-owned live path only after a separate
bounded task is authorized. It is off by default. Injected starters explicitly
label the page as a fixture rehearsal. Requiring/building the namespace does not
start providers. Stop requests owned-turn cancellation and prevents later stages;
running checks finish at their own limits. Restart normally only when idle.

Verified: deterministic provider sequences, actual disposable Git changes/checks,
admission/recovery guards, and browser submission/acceptance/reload with synthetic
agents. The first actual Codex-writer/Claude-reviewer task passed caller checks and review, was explicitly accepted, then merged and observed running on main. Other native combinations remain separately scoped.
The old paused/exhausted document trial stays independent.


## Resumed development and first live readiness

App work resumed October13,2026. [FIRST-LIVE-CODE-TASK.md](FIRST-LIVE-CODE-TASK.md) records the
reviewed preparation gates, actual restricted/host test outcomes, a small stage-duration task proposal,
and useful gen_agent/ensemble patterns. It does not enable the proposed trial or restart main.
Each20-minute interval reports done/next/blockers/decisions plus a code or screenshot snippet.
