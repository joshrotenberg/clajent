# Development

## Layout

| Path | Contents |
|---|---|
| `src/clajent/*.clj` | Public library namespaces |
| `src/clajent/internal/` | Implementation; not a supported API |
| `src/clajent/cli.clj`, `src/clajent/cli/` | The `cj` command |
| `skills/` | Built-in cj skills (`NAME/SKILL.md`) |
| `recipes/` | Built-in cj recipes (`NAME.clj`) |
| `plugin/` | The Claude Code and Codex plugin that `cj init` installs |
| `guidance/` | EDN namespace guidance read by `clajent.skills` |
| `examples/clajent/` | Runnable examples; each has a `-main` |
| `test/` | Behavior tests and the Python CLI doubles in `test/fixtures/` |
| `bin/cj` | Runs `cj` from a checkout |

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
`cj skills run` describes the format. Tests in `test/clajent/cli_test.clj`
check built-in recipes' arguments and helpers without running them.

## Portability

Library code runs on Babashka 1.13.225+ and JVM Clojure with the dependencies
pinned in `deps.edn`. [PORTABILITY.md](PORTABILITY.md) lists the known
differences. `src/clajent/cli*` and the built-in recipes target Babashka.
