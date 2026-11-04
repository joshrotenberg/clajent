# Development

## Layout

| Path | Contents |
|---|---|
| `src/clajent/*.clj` | Public library namespaces |
| `src/clajent/internal/` | Implementation; not a supported API |
| `src/clajent/cli.clj`, `src/clajent/cli/` | The `cj` command |
| `skills/` | Built-in cj skills (`NAME/SKILL.md`) |
| `recipes/` | Built-in cj recipes (`NAME.clj`) |
| `cj.edn` | Built-in cj config: tiers and per-recipe tiers |
| `plugin/` | The Claude Code and Codex plugin that `cj init` installs |
| `examples/clajent/` | Runnable examples; each has a `-main` |
| `test/` | Behavior tests and the Python CLI doubles in `test/fixtures/` |
| `bin/cj` | Runs `cj` from a checkout |
| `.cj/` | This repository's cj project layer: `recipes/`, `skills/`, and `project.*` code in `src/project/` |

## Workflow

Work on a branch and open a pull request against `main`. Use conventional-commit
prefixes for branch names, commit subjects, and PR titles. Merge with a merge
commit. Application work is parked on `apps-paused`; do not bring it back into
`main` through older branches.

## Checks

Run both suites before pushing. There is no hosted CI.

```sh
bb test
clojure -Srepro -M:test
```

`cj run check` (or `bin/cj run check`) runs both suites, a relative-link check
over tracked Markdown, a search for retired names, em dash and commit message
checks, and `claude plugin validate plugin/cj --strict`, and returns an EDN
report with `:ok?` and a result per step. The report is summarized
(`clajent.checks/summary`): a passing suite reports its test counts, and a
failing one the `FAIL in` and `ERROR in` lines that name its tests and the
last part of its output. `--verbose` returns every step's whole result. The generic steps come from
`clajent.checks`; the retired-name search and plugin validation are in
`.cj/src/project/checks.clj`. `--skip-jvm` skips the JVM suite; the plugin
validation is skipped when `claude` is not on PATH. Skipped steps are listed in
`:skipped`. The `clajent.recall-index` tests, and the `cj recall` tests on the
index engine, need a pod-sqlite binary
([RECALL.md](RECALL.md#cj-recall) gives the install command): the check uses `CLAJENT_POD_SQLITE`
when set, otherwise `pod-sqlite` on PATH (the lookup `cj recall` uses), passes
it to both suites and reports it under `:pod`. Without one the tests are skipped
and `:skipped` lists `:recall-index-pod`; `cj run check --require-pod` fails
instead, and is the form [AGENTS.md](../AGENTS.md) asks for before pushing. A
`CLAJENT_POD_SQLITE` that is not an absolute path or a name on PATH of an
executable fails the check with or without the flag. cj recipe turns are
hermetic and do not pass `CLAJENT_POD_SQLITE` on; when pod-sqlite is not on
PATH, add it to `:context :env-passthrough` in your `~/.config/cj/cj.edn` so a
`work-issue` turn's `cj run check --require-pod` finds it (see
[CONTEXT-HERMETICITY.md](CONTEXT-HERMETICITY.md#cj)).
`cj run live` lists the opt-in live test groups and `cj run live --group NAME`
runs one.

New test namespaces must be added to `test/clajent/test_runner.clj` in both the
`:require` list and the `run-tests` call.

Tests use Python doubles for `claude`, `codex`, and `gh` and temporary Git
repositories, so they need no network or login. The doubles need Python 3.
`test/clajent/python_fixtures.clj` resolves one interpreter per run:
`CLAJENT_TEST_PYTHON` when set, otherwise the `sys.executable` that `python3`
on PATH reports. The tests start the doubles with that interpreter, not through
their `#!/usr/bin/env python3` line, so a pyenv or asdf shim adds no startup
time to the deadlines of a few hundred milliseconds that some tests assert.
Each suite prints the interpreter and its measured startup on its first line,
and stops with a message when there is no Python 3. A new test that launches a
double gets its executable from `clajent.python-fixtures/fixture` or `script!`.
When a change affects an
example, run it (`bb -m clajent.NAME`; some take `"$PWD"`). Live tests against
the real CLIs are opt-in and spend provider usage; see [LIVE-TESTS.md](LIVE-TESTS.md).

## cj

`bin/cj` runs the CLI from this checkout. To test the installed path, run
`bbin install ./cj --as cj` and then `cj doctor`. After changing `plugin/`, run
`cj init` and reload plugins in the host.

A built-in recipe is `recipes/NAME.clj`. Declare its arguments in `:cj/args`
and its usage in the ns docstring rather than parsing arguments by hand;
`cj skills run` describes the format. Tests in `test/clajent/cli_NAME_test.clj`
(for example `cli_review_pr_test.clj` or `cli_fix_ci_test.clj`; `work-issue` and `work-issues` share
`cli_work_issue_test.clj`, `work-issues --plan` has `work_issues_plan_test.clj`,
`plan-issue` and `plan-issues` have `plan_issue_test.clj` and
`plan_issues_test.clj`, `triage` has `triage_test.clj`, `extract` has
`extract_test.clj`, `summarize` has `summarize_test.clj`, and `recall` has
`recall_recipe_test.clj`, since `cli_recall_test.clj` tests `cj recall`) check a built-in recipe's arguments and helpers
without running a provider. The other `cli_*_test.clj` files are grouped by
area (dispatch, eval, `cj edn` with `-q` and `--raw`, nrepl and the REPL API, init, config, source roots,
promote, the project's own `.cj` recipes, `cj project init`, `cj worktree`,
durable runs with `cj runs`, `cj resume` and `cj respond`, turn receipts with
`--receipts`, `cj dash`, `cj watch`, `cj agent`), and `test/clajent/cli_support.clj`
holds the helpers they share. Turn results record the provider CLI's version
(`clajent.cli.receipts/envelope`), so the test runner replaces
`clajent.cli.receipts/provider-version` with a fixed value and no suite runs
`claude --version` or `codex --version`; tests of the probe call
`probe-version` on script doubles. It also points
`clajent.cli.receipts/default-root` at a temporary directory, so no suite
writes receipt files under the user's state directory, and replaces
`clajent.cli.receipts/settings` with `clajent.cli.config/default-receipts`, so
the developer's own `cj.edn` `:receipts` neither turns receipts on nor fails
the `cj run` calls tests make. A test of receipts that `cj.edn` turns on uses
the captured definition (`defined-settings` in `cli_receipts_test.clj`) with
the user's config redirected. A test that needs a turn with receipts on
redefines `clajent.core/start!`, not `run!`, to reach the provider double. `cli_nrepl_test.clj` starts an nREPL server in
the test process on a free 127.0.0.1 port: bb's built-in one under `bb test`,
and `nrepl/nrepl` from the `:test` alias under the JVM suite. Code more than one recipe needs goes in a library namespace, such as
`src/clajent/cli/turn.clj` (the editing turn of `work-issue`, `work-issues`,
`address-review` and `fix-ci`, and the tier, isolation and budget handling
`cj agent` shares), `src/clajent/cli/schema.clj` (output schema files and their
strict form, for `extract` and `cj agent --schema`) or `src/clajent/cli/diff.clj`,
not in another recipe. A recipe
that reuses an issue- or PR-specific part of another built-in requires its
namespace (`cj.recipes.work-issue`); `cj run` loads it first
(`clajent.cli.recipes/load-recipe!`), and tests load such a recipe with
`load-recipe!` rather than `load-file`. A built-in recipe that writes runs its
turn in a worktree it claims through `clajent.worktree` (tested in
`worktree_test.clj`), never by switching the branch of the checkout it runs
from; its tests make the repository under the test directory (`issues-repo!`)
so that `REPO.worktrees` beside it is removed with it.

`cj run`, `cj eval`, `cj doc` and `cj nrepl` add the user source root
(`~/.config/cj/src`, `user.*` namespaces) and the project source root
(`.cj/src`, `project.*` namespaces) to the classpath; `src/clajent/cli/src.clj`
holds the roots and the `cj doctor` checks over them. `cj nrepl --jvm` runs
`clojure -Srepro -Spath -M:nrepl` in the clajent root, so `~/.clojure/deps.edn`
is not merged in, and starts `clajent.cli.nrepl`'s
`-main` on that classpath in the caller's directory; `clojure -M:nrepl` in a
checkout starts it there directly.

## Portability

Library code runs on Babashka 1.13.225+ and JVM Clojure with the dependencies
pinned in `deps.edn`. [PORTABILITY.md](PORTABILITY.md) lists the known
differences. `src/clajent/cli*` and the built-in recipes target Babashka.
