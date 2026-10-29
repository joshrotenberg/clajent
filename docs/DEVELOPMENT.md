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
over tracked Markdown, a search for retired names and
`claude plugin validate plugin/cj --strict`, and returns an EDN report with
`:ok?` and a result per step. `--skip-jvm` skips the JVM suite; the plugin
validation is skipped when `claude` is not on PATH. Skipped steps are listed in
`:skipped`. The `clajent.recall-index` tests need a pod-sqlite binary: the
check uses `CLAJENT_POD_SQLITE` when set, otherwise `pod-sqlite` on PATH, passes
it to both suites and reports it under `:pod`. Without one the tests are skipped
and `:skipped` lists `:recall-index-pod`; `cj run check --require-pod` fails
instead, and is the form [AGENTS.md](../AGENTS.md) asks for before pushing. A
`CLAJENT_POD_SQLITE` that is not an absolute path or a name on PATH of an
executable fails the check with or without the flag.
`cj run live` lists the opt-in live test groups and `cj run live --group NAME`
runs one.

Before starting either suite, the check probes `python3` on PATH to find its
actual interpreter. This keeps launcher overhead (for example, a pyenv shim)
outside the fixtures' short behavior deadlines. The probe has a five-second
deadline and preserves the selected virtualenv. Set `CLAJENT_TEST_PYTHON` to an
absolute executable or a command on PATH to select another Python 3 installation.
Its directory must also provide `python3` for the fixture scripts.

The check's `:python` report names the launcher, interpreter and `python3` path.
Only the test subprocesses receive the adjusted PATH; the parent shell is
unchanged. An invalid selection or failed probe fails the check and skips both
suites, while the independent repository checks still run. Direct `bb test`
and `clojure -Srepro -M:test` invocations do not run this preflight; put the
actual interpreter's directory first on PATH when running them through a slow
launcher.

New test namespaces must be added to `test/clajent/test_runner.clj` in both the
`:require` list and the `run-tests` call.

Tests use Python doubles for `claude`, `codex`, and `gh` and temporary Git
repositories, so they need no network or login. When a change affects an
example, run it (`bb -m clajent.NAME`; some take `"$PWD"`). Live tests against
the real CLIs are opt-in and spend provider usage; see [LIVE-TESTS.md](LIVE-TESTS.md).

## cj

`bin/cj` runs the CLI from this checkout. To test the installed path, run
`bbin install . --as cj` and then `cj doctor`. After changing `plugin/`, run
`cj init` and reload plugins in the host.

A built-in recipe is `recipes/NAME.clj`. Declare its arguments in `:cj/args`
and its usage in the ns docstring rather than parsing arguments by hand;
`cj skills run` describes the format. Tests in `test/clajent/cli_NAME_test.clj`
(for example `cli_review_pr_test.clj`; `work-issue` and `work-issues` share
`cli_work_issue_test.clj`, `work-issues --plan` has `work_issues_plan_test.clj`,
and `plan-issue` and `plan-issues` have `plan_issue_test.clj` and
`plan_issues_test.clj`) check a built-in recipe's arguments and helpers
without running a provider. The other `cli_*_test.clj` files are grouped by
area (dispatch, eval, init, config, source roots, promote, the project's own
`.cj` recipes), and `test/clajent/cli_support.clj` holds the helpers
they share. Code more than one recipe needs goes in a library namespace, such as
`src/clajent/cli/turn.clj` (the editing turn of `work-issue`, `work-issues` and
`address-review`) or `src/clajent/cli/diff.clj`, not in another recipe. A recipe
that reuses an issue- or PR-specific part of another built-in requires its
namespace (`cj.recipes.work-issue`); `cj run` loads it first
(`clajent.cli.recipes/load-recipe!`), and tests load such a recipe with
`load-recipe!` rather than `load-file`.

`cj run`, `cj eval` and `cj doc` add the user source root
(`~/.config/cj/src`, `user.*` namespaces) and the project source root
(`.cj/src`, `project.*` namespaces) to the classpath; `src/clajent/cli/src.clj`
holds the roots and the `cj doctor` checks over them.

## Portability

Library code runs on Babashka 1.13.225+ and JVM Clojure with the dependencies
pinned in `deps.edn`. [PORTABILITY.md](PORTABILITY.md) lists the known
differences. `src/clajent/cli*` and the built-in recipes target Babashka.
