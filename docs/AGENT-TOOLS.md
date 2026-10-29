# General-purpose agent work libraries

Clajent is the reusable library home for the work around agents, as well as the
Claude/Codex execution APIs. Babagent supplies the `bba` CLI, CLI task dispatch,
configuration layers and plugin packaging. A script, REPL or dashboard can call
the library directly, using ordinary Clojure functions and explicit inputs.

`clajent.git` and `clajent.gh` are adapted from `babagent.git`, `babagent.gh` and
their behavior tests. They use Clajent's existing dependencies and the same source
on JVM Clojure and Babashka.

## Boundary

Git/GitHub calls do not load a BBA layer, choose a state directory, discover tasks,
register a CLI command or require a workflow context. They neither start an
agent nor add provider/model policy. Existing `clajent.core`, `clajent.session`
and `clajent.work` keep their contracts.

Every Git invocation receives an absolute existing working directory. Every
GitHub invocation receives explicit `:cwd`; `:binary` can choose a `gh` executable
and `:env` overlays string environment variables on the inherited environment.
No login, credentials or native configuration are rewritten.
The inherited Git environment still applies: GIT_DIR, GIT_WORK_TREE and
GIT_INDEX_FILE can override repository selection despite the process cwd.

## Git

```clojure
(require '[clajent.git :as git])
(git/status "/absolute/repository")
;; {:branch {...} :changes [{:path "src/a.clj"
;;                          :staged :unmodified :unstaged :modified}]
;;  :untracked [...]}
(git/log "/absolute/repository" {:n 10})
;; [{:sha ... :short ... :author ... :email ... :date ... :subject ...}]
(git/resolve-commit "/absolute/repository" "HEAD~1")
(git/diff-stat "/absolute/repository")       ; working tree versus index
(git/diff-stat "/absolute/repository" "HEAD") ; working tree versus resolved commit
```

Status and diff statistics use NUL framing, preserving spaces, tabs, newlines and
UTF-8 Unicode in paths. Non-UTF-8 byte paths cannot round-trip through this text
API. Renames include `:from`. Binary diff counts are `nil`, rather
than zero. Untracked paths are reported by status but excluded from diff stats.
History is an eager vector, defaults to ten commits and accepts `:n` from 1 to
10000. No pager is started. Malformed machine records fail explicitly.

`git/git` is the low-level escape hatch: `(git/git cwd "rev-parse" "HEAD")` returns
stdout. The caller chooses its arguments and effects; it can also run mutations.
Revision resolution uses `--end-of-options` to keep revision text separate from
Git options.

The higher-level readers disable optional Git locks, preventing status from
refreshing/writing the index. Status explicitly enables rename detection and
normal untracked listing even when display configuration hides them. The raw
`git/git` escape hatch retains native locking and configuration behavior.
Diff statistics explicitly enable rename detection and root-relative paths even
from a subdirectory, overriding diff.renames/diff.relative display settings.
History requests UTF-8 output rather than inheriting i18n.logOutputEncoding.
`resolve-commit` requires `rev-parse --end-of-options` support; that option already
exists in [Git 2.39.0 source](https://github.com/git/git/blob/v2.39.0/builtin/rev-parse.c).
The current host uses Git 2.54.0 (Apple Git-157); older binaries were not executed.

## GitHub

```clojure
(require '[clajent.gh :as gh])
(def context {:cwd "/absolute/repository" :repo "owner/repository"})
(gh/issue-list (assoc context :state "open" :limit 20 :labels ["bug"]))
(gh/issue-view 101 context)
(gh/pr-list context)
(gh/pr-view 42 (assoc context :fields [:number :title :headRefOid]))
(gh/pr-checks 42 context)
;; {:state :pending :counts {:pass 1 :fail 0 :pending 1 :skipping 0 :cancel 0}
;;  :checks [{"name" ... "bucket" ...}] :exit 0 :stderr ""}
```

`pr-view` and `pr-checks` accept `nil` to select the working directory's current
branch. Issue views require an explicit number or URL. List operations accept
`:state`, `:limit`, `:labels` and `:fields`, and `pr-list` also `:head` for the
pull requests whose head is one branch; view operations accept `:fields`.
Fields can be comma-separated text or a vector of string/keyword names. Omitting
`:repo` uses the native CLI's repository resolution from the explicit `:cwd`.
Label strings retain gh's comma-separated flag semantics; a literal label name
containing a comma is not represented as one exact label by this helper.

GitHub JSON keys stay strings, including unusual keys. This deliberately differs
from Babagent's convenience keywordization. The local summary has keyword keys
and preserves native check objects under `:checks`, plus `:exit` and `:stderr`.
Check failures/cancellation outrank pending checks. Unknown buckets yield
`:unknown`, rather than an assumed pass. Skipping-only resolves to `:pass` as a
non-failure summary; `:counts` still records zero actual passes. Exits 0/1/8 are
accepted defensively with check arrays or the native no-checks message; API/auth
failures throw. State comes from JSON buckets even when the exit is zero.
The [gh 2.102.0 JSON exporter](https://github.com/cli/cli/blob/v2.102.0/pkg/cmd/pr/checks/checks.go)
returns before pending/failure table-mode exit calculation. Synthetic nonzero
JSON fixtures do not establish that native JSON mode emits those exits.

```clojure
(gh/api "repos/{owner}/{repo}/issues"
        (assoc context :method "GET" :fields ["per_page=50"] :paginate true))
```

The raw API accepts `:method`, vectors of `:fields` (`-F`) and `:raw-fields` (`-f`),
and `:paginate`. Native `-F` converts booleans/null/integers, expands repository
placeholders and reads local files for `key=@path` values. Use `:raw-fields` for
literal or untrusted text; argv framing does not disable gh's field semantics.
Native gh fields select POST by default; explicitly select GET
for query parameters. `:repo` supplies `GH_REPO` for endpoint placeholders.
Pagination uses `--paginate --slurp`; arrays concatenate, maps merge recursively
and later scalars win. That is a convenience projection, not a preserved page
envelope. `combine-pages` is separately available for already saved pages.
Pagination requires gh 2.48.0 or newer for `--slurp`, introduced in the
[2.48.0 release](https://github.com/cli/cli/releases/tag/v2.48.0).
The current host uses gh 2.102.0.

`gh/run` accepts explicit gh argv and execution options, including an optional
`:ok-exits` set. Both it and `api` can perform mutations. Calls run exactly once;
the caller owns any decision to reconcile or repeat an external action.

## Worktrees

Two workers in one checkout switch branches under each other. `clajent.worktree`
gives each worker its own git worktree and records which process is using it.

```clojure
(require '[clajent.worktree :as worktree])
(def repo "/absolute/repository")             ; the main checkout or any worktree
(worktree/create! repo {:branch "fix-17"})     ; ../repository.worktrees/fix-17 from HEAD
(worktree/list repo)
;; [{:path "/absolute/repository" :branch "main" :main? true :dirty? false :claimed? false ...}
;;  {:path "/absolute/repository.worktrees/fix-17" :branch "fix-17" :head "<sha>"
;;   :dirty? false :claimed? true
;;   :owner {:pid 123 :started "2026-..." :what "work-issue 17" :live? true}}]
(worktree/find repo {:branch "fix-17"})       ; or {:path "/absolute/..."}
(worktree/with-worktree repo {:branch "fix-17" :what "my job"}
  (fn [{:keys [path]}] (git/status path)))     ; create or reuse, claim, run, release
(worktree/remove! repo "/absolute/repository.worktrees/fix-17" {:delete-branch :merged})
(worktree/prune! repo)                         ; records of worktrees whose directory is gone
```

`create!` checks out an existing local branch, or makes the branch from `:base`
(default `HEAD`); the default location is `REPO.worktrees/BRANCH` beside the main
checkout. `claim!` runs `git worktree lock --reason "cj pid=PID started=INSTANT
what=WHAT"`, and for the main checkout, which git cannot lock, writes the same
text to `cj-claim` in the common git directory. A claim whose process is gone,
by pid and start instant (the check `clajent.durable` makes for run owners), is
stale: `list` reports `:claimed? false` with the old `:owner` and `claim!` takes
it over. A live claim, or a lock cj did not write, makes `claim!` throw
`:worktree-claimed` naming the owner, unless `:force?`. Before taking a stale
claim over, `claim!` reads it again, and after locking it checks that the lock
is its own, so of two processes taking over one stale claim the one that loses
stops with `:worktree-claimed`. `release!` removes only this process's claim.
`find` leaves out a worktree whose directory is gone; `list` reports it with
`:prunable? true`. `remove!` refuses the main checkout, a dirty worktree
(`:dirty-worktree`) and a claimed one unless `:force?`; `:delete-branch :merged`
runs `git branch -d`, `:force` runs `-D`. `prune!` with `:merged?`, a predicate
over `{:branch :head :path}`, also removes the clean, unclaimed worktrees it
accepts, with their branches, but never the worktree containing `cwd` or one on
a remote's default branch, and leaves local branches without a worktree alone;
a candidate that fails is reported under `:errors` and the rest still go.
`cj worktree prune --merged` passes a predicate that asks `gh pr list --head`
for a merged pull request containing the branch's tip, so squash merges count. `prepare!` creates a worktree on a new branch, makes an empty
kickoff commit, pushes it with its upstream set, and opens a draft pull request.

## Errors and execution limits

Invalid inputs throw `ExceptionInfo` with `:kind :invalid-input` before launch.
Command failures carry `:kind :command-failed`, command, argv, cwd, exit, stdout
and stderr. GitHub errors additionally retain a parsed native `:body` when
available. There are no BBA exit annotations or application-specific exceptions.
Blank or decoded non-array slurped pagination output raises `:invalid-command-output`
after launch, retaining argv/cwd/exit/stdout/stderr. It is not an input rejection
and does not imply that no request was sent.
Other strict JSON decode failures currently propagate decoder data without command
evidence; malformed pr-checks output is `:command-failed` even with exit 0. Blank
failed-command stdout currently gives a present `:body nil`.
Malformed Git records use `:invalid-command-output`; malformed JSON fails strict
single-document decoding. Process launch failures, such as a missing executable,
remain host I/O exceptions. Exceptions are caller-visible and are not converted
into an agent result or local acceptance report.

Commands collect UTF-8 stdout/stderr synchronously in memory. These helpers
add no timeout, cancellation handle, streaming API or output-size
bound. Use these helpers for bounded queries; process supervision is a separate
library boundary. A native command may have its own retries/configuration;
Clajent adds no retry loop.

## Related libraries

Other agent-work libraries follow the same pattern: explicit inputs, explicit
storage, and application defaults kept at the call site.

- Immutable terminal agent/workflow records, exact lookup and bounded summary
  queries: [HISTORY.md](HISTORY.md).
- Scoped context records and briefs: [CONTEXT.md](CONTEXT.md).
- Process ownership, logs and status: [PROCESSES.md](PROCESSES.md).
- Native session recall and search: [RECALL.md](RECALL.md).
- Reusable task/run execution and process-local scheduling:
  [WORKFLOWS.md](WORKFLOWS.md), with scheduler checkpoint/restore in
  [RECOVERY.md](RECOVERY.md).

## Verification

The behavior tests run from both `bb test` and `clojure -Srepro -M:test`.
They use local temporary Git repositories and `test/fixtures/gh.py`, which records
synthetic argv/environment and emits canned JSON without reaching GitHub. No live
provider calls or GitHub requests are made.
