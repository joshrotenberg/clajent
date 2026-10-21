# General-purpose agent work libraries

Clajent is the reusable library home for the work around agents, as well as the
Claude/Codex execution APIs. Babagent supplies the `bba` CLI, CLI task dispatch,
configuration layers and plugin packaging. A script, REPL or dashboard can call
the library directly, using ordinary Clojure functions and explicit inputs.

The first extraction adapts `babagent.git`, `babagent.gh` and their behavior tests
from Babagent revision `45adae3`. It uses Clajent's existing dependencies and the
same source on JVM Clojure and Babashka. Babagent itself and its vendored Clajent
have not changed; moving its callers onto these APIs is a later consumer change.

## Boundary

Git/GitHub calls do not load a BBA layer, choose a state directory, discover tasks,
register a CLI command or require a workflow context. They neither start an
agent nor add provider/model policy. Existing `clajent.core`, `clajent.session`
and `clajent.work` keep their contracts.

Every Git invocation receives an absolute existing working directory. Every
GitHub invocation receives explicit `:cwd`; `:binary` can choose a `gh` executable
and `:env` overlays string environment variables on the inherited environment.
No login, credentials or native configuration are rewritten.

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
Unicode in paths. Renames include `:from`. Binary diff counts are `nil`, rather
than zero. Untracked paths are reported by status but excluded from diff stats.
History is an eager vector, defaults to ten commits and accepts `:n` from 1 to
10000. No pager is started. Malformed machine records fail explicitly.

`git/git` is the low-level escape hatch: `(git/git cwd "rev-parse" "HEAD")` returns
stdout. The caller chooses its arguments and effects; it can also run mutations.
Revision resolution uses `--end-of-options` to keep revision text separate from
Git options.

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
;;  :checks [{"name" ... "bucket" ...}] :exit 8 :stderr ""}
```

`pr-view` and `pr-checks` accept `nil` to select the working directory's current
branch. Issue views require an explicit number or URL. List operations accept
`:state`, `:limit`, `:labels` and `:fields`; view operations accept `:fields`.
Fields can be comma-separated text or a vector of string/keyword names. Omitting
`:repo` uses the native CLI's repository resolution from the explicit `:cwd`.

GitHub JSON keys stay strings, including unusual keys. This deliberately differs
from Babagent's convenience keywordization. The local summary has keyword keys
and preserves native check objects under `:checks`, plus `:exit` and `:stderr`.
Check failures/cancellation outrank pending checks. Unknown buckets yield
`:unknown`, rather than an assumed pass. Known check exits 1 and 8 are accepted
only with check arrays or the native no-checks message; API/auth failures throw.

```clojure
(gh/api "repos/{owner}/{repo}/issues"
        (assoc context :method "GET" :fields ["per_page=50"] :paginate true))
```

The raw API accepts `:method`, vectors of `:fields` (`-F`) and `:raw-fields` (`-f`),
and `:paginate`. Native gh fields select POST by default; explicitly select GET
for query parameters. `:repo` supplies `GH_REPO` for endpoint placeholders.
Pagination uses `--paginate --slurp`; arrays concatenate, maps merge recursively
and later scalars win. That is a convenience projection, not a preserved page
envelope. `combine-pages` is separately available for already saved pages.

`gh/run` accepts explicit gh argv and execution options, including an optional
`:ok-exits` set. Both it and `api` can perform mutations. Calls run exactly once;
the caller owns any decision to reconcile or repeat an external action.

## Errors and execution limits

Invalid inputs throw `ExceptionInfo` with `:kind :invalid-input` before launch.
Command failures carry `:kind :command-failed`, command, argv, cwd, exit, stdout
and stderr. GitHub errors additionally retain a parsed native `:body` when
available. There are no BBA exit annotations or application-specific exceptions.
Malformed Git records use `:invalid-command-output`; malformed JSON fails strict
single-document decoding. Process launch failures, such as a missing executable,
remain host I/O exceptions. Exceptions are caller-visible and are not converted
into an agent result or local acceptance report.

Commands collect UTF-8 stdout/stderr synchronously in memory. This first
extraction adds no timeout, cancellation handle, streaming API or output-size
bound. Use these helpers for bounded queries; process supervision is a separate
library boundary. A native command may have its own retries/configuration;
Clajent adds no retry loop.

## Further extraction

Use the public library to develop these pieces wherever practical. Preserve the
actual workflow, inputs, checks and lessons for every attempt under
[`dogfood/`](../dogfood/README.md), including unsuccessful attempts. Namespace-aligned
EDN skills are planned in [SKILLS.md](SKILLS.md); implementation is tracked in
[issue #11](https://github.com/joshrotenberg/clajent/issues/11).

Bring behavior and tests across in bounded changes, keeping application defaults
at the call site:

1. Immutable terminal agent/workflow records, exact lookup and bounded summary
   queries now live in [HISTORY.md](HISTORY.md), with an explicit store. Queries
   provide deterministic ordering, filters and portable keyset cursors; every
   page scans within entry/byte budgets and fails explicitly on corruption.
2. Scoped context records and briefs, with explicit provenance and storage.
3. Process ownership/logs/status, including honest cleanup and reattachment facts.
4. Native session recall/search, with explicit archive roots.
5. Named agent specifications and bounded fan-out where they compose with the
   existing session/work contracts without rewriting native results.

Reusable task/run execution and process-local scheduling now live in Clajent;
see [WORKFLOWS.md](WORKFLOWS.md). BBA's CLI task dispatcher remains a consumer
concern. Calendar schedules, workflow recovery and persistent runner services
remain later work. Storage and process helpers can compose with these execution
contexts while retaining standalone library calls.

## Verification

The new behavior tests run from both `bb test` and `clojure -Srepro -M:test`.
They use local temporary Git repositories and `test/fixtures/gh.py`, which records
synthetic argv/environment and emits canned JSON without reaching GitHub.

October 20, 2026: both complete library suites passed **631 tests / 12,873
assertions**, zero failures/errors, on Babashka 1.13.226 and JVM Clojure 1.12.5.
The new extraction contributes 14 tests / 79 assertions. No live provider calls
or GitHub requests were made.
