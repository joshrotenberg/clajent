# Code work, first slice

`lab.code-candidate` is an app-owned helper. It prepares a detached Git worktree
at an exact commit, checks that raw checkout content matches that commit, then
observes the candidate after its writer has stopped. Checkout conversions such as
CRLF/smudge output that change raw content are rejected before any worker starts.
It does not start an agent, run checks, commit, merge, or alter the running app.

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
accepted or tested. The provider/check names are validated intent only; they do
not execute anything. Workers must leave HEAD at the pinned base for this slice.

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
files for inspection; there is no automatic retry or cleanup. Captured objects
have no durable ref yet and can eventually be collected by Git.

Next: run named checks in a fresh checkout of the captured tree, persist the
candidate and evidence, and invalidate evidence after any change. Add process/
output bounds before live use. Then wire public Clajent turns, other-provider
review, UI and explicit acceptance. Keep the old document trial independent.
