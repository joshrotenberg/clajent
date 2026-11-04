# Development

## Layout

| Path | Contents |
|---|---|
| `src/clajent/*.clj` | Public library namespaces |
| `src/clajent/internal/` | Implementation; not a supported API |
| `deps.edn`, `bb.edn` | The library alone: what a project that depends on clajent gets, and the library's tasks |
| `examples/clajent/` | Runnable examples; each has a `-main` |
| `test/` | Library behavior tests, the helpers the cj suite shares, and the Python CLI doubles in `test/fixtures/` |
| `cj/` | The `cj` command, its recipes, skills, plugin and tests; see [cj/DEVELOPMENT.md](../cj/DEVELOPMENT.md) |
| `.cj/` | This repository's cj project layer: `recipes/`, `skills/`, and `project.*` code in `src/project/` |

The library does not require `clajent.cli`.

## Workflow

Work on a branch and open a pull request against `main`. Use conventional-commit
prefixes for branch names, commit subjects, and PR titles. Merge with a merge
commit. Application work is parked on `apps-paused`; do not bring it back into
`main` through older branches.

## Checks

Run the checks before pushing. There is no hosted CI.

```sh
bb test                    # the library suite, Babashka
clojure -Srepro -M:test    # the library suite, JVM
bb check                   # the library's checks, without cj
bb test                    # in protocol/, kernel/, client/, tui/ or mcp/, that subproject's suite
```

`bb check` (`clajent.check-runner`) runs both library suites, the
relative-link check over tracked Markdown and the em dash and commit message
checks, prints a summarized report and exits 1 when a step failed;
`--skip-jvm` skips the JVM suite. `cj run check` (or `cj/bin/cj run check`)
from the repository root runs both library suites, both cj suites from `cj/`
(`:cj-bb-test`, `:cj-jvm-test`), the Babashka suites of the kernel
subprojects, each `bb test` in its own directory (`:protocol-bb-test`,
`:kernel-bb-test`, `:client-bb-test`, `:tui-bb-test`, `:mcp-bb-test`), those
checks, a search for retired names,
and `claude plugin validate cj/plugin/cj --strict`, and returns an EDN report
with `:ok?` and a result per step. The report is summarized
(`clajent.checks/summary`): a passing suite reports its test counts, and a
failing one the `FAIL in` and `ERROR in` lines that name its tests and the
last part of its output. `--verbose` returns every step's whole result. The generic steps come from
`clajent.checks`; the retired-name search and plugin validation are in
`.cj/src/project/checks.clj`. `--skip-jvm` skips both JVM suites; the kernel
subprojects have no JVM suites, so it does not affect them. The plugin
validation is skipped when `claude` is not on PATH. Skipped steps are listed in
`:skipped`. The `clajent.recall-index` tests, and the `cj recall` tests on the
index engine, need a pod-sqlite binary
([RECALL.md](RECALL.md#cj-recall) gives the install command): the check uses `CLAJENT_POD_SQLITE`
when set, otherwise `pod-sqlite` on PATH (the lookup `cj recall` uses), passes
it to every suite, the kernel subprojects' suites included, and reports it
under `:pod`. Without one the tests are skipped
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

New library test namespaces must be added to `test/clajent/test_runner.clj` in
both the `:require` list and the `run-tests` call; cj test namespaces go in
`cj/test/clajent/cli_test_runner.clj` the same way.

Tests use Python doubles for `claude`, `codex`, and `gh` and temporary Git
repositories, so they need no network or login. The doubles need Python 3.
`test/clajent/python_fixtures.clj` resolves one interpreter per run:
`CLAJENT_TEST_PYTHON` when set, otherwise the `sys.executable` that `python3`
on PATH reports. The tests start the doubles with that interpreter, not through
their `#!/usr/bin/env python3` line, so a pyenv or asdf shim adds no startup
time to the deadlines of a few hundred milliseconds that some tests assert.
Each suite prints the interpreter and its measured startup on its first line,
and stops with a message when there is no Python 3. A new test that launches a
double gets its executable from `clajent.python-fixtures/fixture` or `script!`,
and `fixture-path` gives a fixture's path from any working directory, as the
cj suite, which runs from `cj/`, needs.
When a change affects an
example, run it (`bb -m clajent.NAME`; some take `"$PWD"`). Live tests against
the real CLIs are opt-in and spend provider usage; see [LIVE-TESTS.md](LIVE-TESTS.md).

## Portability

Library code runs on Babashka 1.13.225+ and JVM Clojure with the dependencies
pinned in `deps.edn`. [PORTABILITY.md](PORTABILITY.md) lists the known
differences. cj and its built-in recipes target Babashka.
