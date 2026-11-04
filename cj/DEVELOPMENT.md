# Developing cj

`cj` is the command line over the clajent library, kept here as a subproject:
[README.md](README.md) describes it, and
[docs/DEVELOPMENT.md](../docs/DEVELOPMENT.md) covers the repository's workflow
and checks.

## Layout

| Path | Contents |
|---|---|
| `src/clajent/cli.clj`, `src/clajent/cli/` | The `cj` command |
| `skills/` | Built-in cj skills (`NAME/SKILL.md`) |
| `recipes/` | Built-in cj recipes (`NAME.clj`) |
| `cj.edn` | Built-in cj config: tiers and per-recipe tiers |
| `plugin/` | The Claude Code and Codex plugin that `cj init` installs |
| `test/clajent/` | The cj tests and their runner, `clajent.cli-test-runner` |
| `bin/cj` | Runs `cj` from a checkout |
| `bb.edn` | `:paths ["src" "../src"]`, `:bbin/bin` and the `test` task. No `:deps`, so `bin/cj` resolves nothing and writes no temporary file |
| `deps.edn` | The library as `{:local/root ".."}`, for the JVM and `bbin install`, and the `:test` and `:nrepl` aliases |

`clajent.cli.skills/source-root` is the directory three levels above
`clajent/cli/skills.clj` on the classpath: this one. Built-in skills, recipes,
the plugin and `cj.edn` are found there, `cj init`'s launcher runs this
`bb.edn`, and turn hooks run this `bin/cj`.

cj uses a few library namespaces under `clajent.internal`: `durable`,
`hermetic`, `liveness`, `strict-json`, `toolkit` and `tools`.
`cli_boundary_test.clj` fails when `src/` or `recipes/` requires another one;
add to the library's public API, or to that list on purpose.

## Running and testing

`bin/cj` runs the CLI from this checkout. To test the installed path, run
`bbin install ./cj --as cj` from the repository root and then `cj doctor`.
After changing `plugin/`, run `cj init` and reload plugins in the host.

```sh
bb test                    # the cj suite, Babashka (from cj/)
clojure -Srepro -M:test    # the cj suite, JVM (from cj/)
```

Both suites run from `cj/` with `../test` on the classpath, for the helpers
and Python doubles they share with the library suite (`tools-test-support`,
`python-fixtures`, `test/fixtures/`). New test namespaces go in
`test/clajent/cli_test_runner.clj`, in both the `:require` list and the
`run-tests` call. `cj run check --require-pod` from the repository root runs
these and the library's checks; see [docs/DEVELOPMENT.md](../docs/DEVELOPMENT.md#checks).

## Recipes and tests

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
(`clajent.cli.receipts/envelope`), so the test runner (`clajent.cli-test-runner`) replaces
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
and `nrepl/nrepl` from `cj/deps.edn`'s `:test` alias under the JVM suite. Code more than one recipe needs goes in a library namespace, such as
`src/clajent/cli/turn.clj` (the editing turn of `work-issue`, `work-issues`,
`address-review` and `fix-ci`, and the tier, isolation and budget handling
`cj agent` shares), `src/clajent/cli/schema.clj` (output schema files and their
strict form, for `extract` and `cj agent --schema`) or `src/clajent/cli/diff.clj`,
not in another recipe. A recipe
that reuses an issue- or PR-specific part of another built-in requires its
namespace (`cj.recipes.work-issue`); `cj run` loads it first
(`clajent.cli.recipes/load-recipe!`), and tests load such a recipe with
`load-recipe!` rather than `load-file`. A built-in recipe that writes runs its
turn in a worktree it claims through `clajent.worktree` (tested in the
library's `worktree_test.clj`), never by switching the branch of the checkout it runs
from; its tests make the repository under the test directory (`issues-repo!`,
in `tools-test-support`)
so that `REPO.worktrees` beside it is removed with it.

`cj run`, `cj eval`, `cj doc` and `cj nrepl` add the user source root
(`~/.config/cj/src`, `user.*` namespaces) and the project source root
(`.cj/src`, `project.*` namespaces) to the classpath; `src/clajent/cli/src.clj`
holds the roots and the `cj doctor` checks over them. `cj nrepl --jvm` runs
`clojure -Srepro -Spath -M:nrepl` in `cj/`, so `~/.clojure/deps.edn`
is not merged in, and starts `clajent.cli.nrepl`'s
`-main` on that classpath in the caller's directory; `clojure -M:nrepl` in a
checkout's `cj/` starts it there directly.
