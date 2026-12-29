# Development

## Layout

| Path | Contents |
|---|---|
| `src/clajent/*.clj` | Public namespaces: `core`, `session`, `claude`, `codex`, `recall`, `mcp`, and `mcp/*` |
| `src/clajent/internal/` | Implementation; not a supported API |
| `src/clajent/internal/provider.clj`, `provider/` | The provider registry and one entry per CLI (see [Providers](#providers)) |
| `deps.edn`, `bb.edn` | The library, its test alias and the opt-in live test aliases and tasks |
| `test/` | Behavior tests, live harnesses, the check runner, and the Python CLI doubles in `test/fixtures/` |

The `stack` branch holds cj, the kernel stack and the toolkit namespaces that
used to live here; see [PARKED-APPS.md](PARKED-APPS.md).

## Providers

The one-turn path (`clajent.core`: `plan`, `start!`, `run!`, `events`,
`conversation`) does not branch on the provider keyword. It reads the
provider's entry from the registry in `clajent.internal.provider`. An entry is
a map of data and functions in a namespace of its own
(`clajent.internal.provider.claude`, `clajent.internal.provider.codex`,
`clajent.internal.provider.gemini`):

- the `:provider-options` keys it accepts and how they validate;
- its argv for a turn, a resumed turn and a schema, and the files a launch
  creates;
- how its stream becomes the common events and the result;
- what it can do (`:capabilities`: structured output, resume, interrupt,
  sandbox);
- its own hermetic `:context` rules.

The registry's docstring lists every key. `clajent.internal.provider.evidence`
holds what entries share for reading a stream. To add a provider, write its
entry and add it to `clajent.internal.provider/entries`; `request`, `process`,
`evidence` and `native` then need no change. A provider that is not registered
is refused at `plan` with `:kind :unsupported-configuration` and the registered
names in `:providers`.

Owned sessions (`clajent.internal.session` and the namespaces under it) still
branch on the keyword and take `:claude` and `:codex` only.

## Workflow

Work on a branch and open a pull request against `main`. Use conventional-commit
prefixes for branch names, commit subjects, and PR titles. Pull requests are
squash-merged.

## Checks

Run the checks before pushing. CI (`.github/workflows/ci.yml`) runs `bb test`
on the minimum and latest Babashka and on macOS, `clojure -Srepro -M:test` and
the release jar on JDK 21 and 25, and `bb lint` against the pull request's
base. Recall's tests skip in CI, as they do anywhere without pod-sqlite and
`zstd`. Releases are described in [RELEASING.md](../RELEASING.md).

```sh
bb test                    # the suite, Babashka
clojure -Srepro -M:test    # the suite, JVM
bb lint [base]             # clj-kondo, links, em dashes, commits in base..HEAD
bb check                   # both suites and the repository checks
```

`bb check` (`clajent.check-runner`) runs both suites, lints `src`, `test`
and `bb.edn` with clj-kondo, checks that relative links in tracked
Markdown resolve, that tracked Markdown, Clojure, EDN and JSON
files contain no em dash, and that commits in `origin/main..HEAD` have
conventional-commit subjects and no attribution trailers. It prints an EDN
report with `:ok?`, `:failed`, `:skipped` and a result per step, and exits 1
when a step failed. `--skip-jvm` skips the JVM suite.

The lint step loads clj-kondo as a Babashka pod (the version is
`clj-kondo-version` in the check runner), so there is nothing to install; the
first run downloads it. It fails on any error or warning and lists the
findings. `.clj-kondo/config.edn` holds the configuration: hooks that tell
clj-kondo which names the test macros (`with-peer`, `with-fixture` and the
like) bind, and two checks turned off where they only report false positives
(`:locking-suspicious-lock`, and `:type-mismatch` in tests, which pass invalid
input on purpose). A new macro that binds names needs a hook there, or a
`:lint-as` entry when it binds like a core form. To lint while editing, run
`clj-kondo --lint src test` if it is installed, or let your editor's
clj-kondo integration pick up the same configuration.

New test namespaces must be added to `test/clajent/test_runner.clj` in both the
`:require` list and the `run-tests` call.

Tests use Python doubles for `claude`, `codex` and `gemini`, so they need no network or
login. The doubles need Python 3. `test/clajent/python_fixtures.clj` resolves
one interpreter per run: `CLAJENT_TEST_PYTHON` when set, otherwise the
`sys.executable` that `python3` on PATH reports. The tests start the doubles
with that interpreter, not through their `#!/usr/bin/env python3` line, so a
pyenv or asdf shim adds no startup time to the deadlines of a few hundred
milliseconds that some tests assert. The suite prints the interpreter and its
measured startup on its first line, and stops with a message when there is no
Python 3. A new test that launches a double gets its executable from
`clajent.python-fixtures/fixture` or `script!`.

Live tests against the real CLIs are opt-in and spend provider usage; `bb tasks`
lists them, and [LIVE-TESTS.md](LIVE-TESTS.md) describes each.

## Portability

The library runs on Babashka 1.13.225+ and JVM Clojure with the dependencies
pinned in `deps.edn`. [PORTABILITY.md](PORTABILITY.md) lists the known
differences.
