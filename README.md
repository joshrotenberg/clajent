# Clajent

An agent tooling layer for Clojure and Babashka, wrapping the installed Claude Code and Codex CLIs.
Use ordinary Lisp functions, data and REPL workflows to compose execution and local checks. Clajent
owns validation, processes, protocol evidence and cleanup; the CLIs own model reasoning and tools.

The library is moving toward a first release after further API, packaging and validation rounds.
It is still pre-release: no published artifact or compatibility guarantee is declared yet. Core
features and hardening continue on the resumed30-minute cadence; app work resumes on its own cadence. See the
[release-readiness plan](docs/RELEASE-READINESS.md). The first-round
[accepted API support boundary](docs/API-AUDIT.md) covers a supported text execution core and
experimental structured/work/native diagnostic surfaces. [Packaging choices](docs/PACKAGING.md)
remain proposals; no artifact has been published.

## Choose an interface

| Need | Public namespace | Entry points |
| --- | --- | --- |
| Claude print runner with native options/results | `clajent.claude` | `query!` |
| Codex exec runner with native options/results | `clajent.codex` | `exec!` |
| One invocation with common lifecycle/results | `clajent.core` | `plan`, `start!`, `run!`, `snapshot`, `cancel!` |
| Owned connection with sequential managed turns | `clajent.session` | `plan`, `open!`, `start-turn!`, `await-turn`, controls/observations, `close!` |

The CLI-specific calls take flat native option maps. Common one-shot requests put native settings
under `:provider-options`; managed openings and turns have their own explicit contracts. Internal
Claude duplex/Codex app-server namespaces are implementation details, not additional supported
public facades. [PUBLIC-API.md](docs/PUBLIC-API.md) is the canonical API and example guide.

## Start without provider activity

The intended JVM minimum is JDK17+ with Clojure CLI; recorded JVM tests use JDK21.
Babashka1.13.225 is the tested BB baseline. These are local macOS checks, not a verified
multi-JDK/OS matrix; see [PORTABILITY.md](docs/PORTABILITY.md). Synthetic tests also need Python3;
live calls need installed/authenticated `claude` or `codex`. No app/Electric dependency is needed.

```sh
bb test
clojure -Srepro -M:test

# Usage only, no provider launch:
bb -m clajent.public-api
clojure -Srepro -M:repl -m clajent.public-api

# Inspect both provider plans; use an existing absolute directory:
bb -m clajent.public-api /absolute/existing/disposable-git-directory
```

Requiring [examples/clajent/public_api.clj](examples/clajent/public_api.clj) launches nothing.
Its `-main` only prints usage/plans. Live REPL forms are separately selected and explicitly gated;
this consolidation ran no paid providers.

```clojure
(require '[clajent.public-api :as example]
         '[clajent.core :as core])

(def request (example/one-shot-request :codex "/absolute/existing/disposable-git-directory"))
(core/plan request) ; inspect only
;; Explicit new invocation, when ready:
;; (def run (core/start! request))
;; (deref run 100 ::waiting)
;; @run
```

## Contracts and boundaries

- Explicit provider/cwd; optional model omission preserves native defaults.
- Plans validate intent, not credentials, model entitlement or effective provider configuration.
- A wait timeout is not cancellation. `core/cancel!` requests host termination; session interrupt
  waits for a native receipt separately from root settlement. Close confirms direct-child cleanup.
- Native completion, structured decoding and local work acceptance are separate facts.
- Snapshots/previews/acknowledgments are not completed answers. Observations are bounded managed
  side evidence, not full wire capture or a durable event stream.
- Native controls remain provider-specific; no universal steering/queue/permission abstraction.

`clajent.work` is optional local preparation/checking. The optional Malli example adds no production
dependency. Structured waiter/checker exist on the saved library branch; structured preparation,
broader native efficacy and independent review remain unfinished. No new features are being added.

## References

- [Public API and canonical examples](docs/PUBLIC-API.md)
- [Extended execution/results reference](docs/EXECUTION-REFERENCE.md)
- [Claude options](docs/CLAUDE-OPTIONS.md), [Codex options](docs/CODEX-OPTIONS.md)
- [Managed-session contracts](docs/UNIFIED-SESSIONS.md), [structured boundaries](docs/STRUCTURED-WORK.md)
- [Native evidence and gaps](docs/NATIVE-COVERAGE.md), [validation](docs/VALIDATION.md)
- [Portability](docs/PORTABILITY.md), [current checkpoint](docs/WORK-LOG.md)

The app candidate is retained on private branch `dashboard-code-work` at `89ade79`, separate from
this consolidation. Existing app files/history are preserved. Nothing is merged into or restarted
on main; the Clajent development schedule remains paused.
