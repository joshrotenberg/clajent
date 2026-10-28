# Clajent

Clajent is a portable Clojure/Babashka library for Claude and Codex agent work.
Main focuses on composable library APIs. Application work is preserved on
`apps-paused`; see [parked apps](docs/PARKED-APPS.md) for revisions and resumption.

The package exposes Claude/Codex execution, provider-native calls, optional work
contracts, bounded subprocesses, Git/GitHub data helpers, immutable terminal
history, scoped context and briefs, task execution and scheduling. It delegates
reasoning and agent tools to
the installed CLIs. Library APIs work independently of a frontend or task runner.

The implementation specification is [docs/SPEC.md](docs/SPEC.md). Validation
evidence and limits are in [docs/VALIDATION.md](docs/VALIDATION.md).
Runner parameter references are
[docs/CLAUDE-OPTIONS.md](docs/CLAUDE-OPTIONS.md) and
[docs/CODEX-OPTIONS.md](docs/CODEX-OPTIONS.md).
The current checkpoint and upcoming work are in [docs/WORK-LOG.md](docs/WORK-LOG.md).
The toolkit boundary, extracted Babagent APIs and remaining extraction work are in
[docs/AGENT-TOOLS.md](docs/AGENT-TOOLS.md).

## cj

`cj` is the command-line entry point. It needs Babashka; `bbin` installs it from
this repository.

```sh
brew install borkdude/brew/babashka babashka/brew/bbin
bbin install io.github.joshrotenberg/clajent --as cj
cj init        # register the cj plugin with Claude Code and Codex
cj doctor      # check tools on PATH and plugin state
```

From a checkout, `bin/cj` runs the same command, or `bbin install . --as cj`.

| Command | Does |
|---|---|
| `cj skills [--all] [NAME]` | List skills as EDN, or print one skill's SKILL.md |
| `cj run [--all]` | List recipes; `--all` includes shadowed ones and paths |
| `cj run NAME ARGS...` | Run a recipe and print its result as EDN; `--help` prints its docs |
| `cj eval 'FORMS'` | Evaluate Clojure with `git`, `gh`, `agent`, `run`, `task`, `work`, `proc` aliased |
| `cj doctor` | Check tools on PATH and plugin state |
| `cj init [--dry-run] [--host claude\|codex]` | Copy `plugin/` to `~/.local/share/cj` and install it through each host's plugin CLI |

A skill is guidance for an agent: a `SKILL.md` with frontmatter `name` and
`description`. A recipe is something to run: a `main.clj` whose namespace defines
`-main`. Both live in an entry directory that can hold either or both, read from
`skills/` in this repository, `~/.config/cj/skills/`, and `.cj/skills/` in the
current directory. A later layer wins (project, then user, then built-in), for
skills and recipes separately; when a name's active SKILL.md and main.clj come
from different directories, listings mark `:mismatch? true`. `cj run --all` and
`cj skills --all` list every layer's entries with their paths and what shadows
them. Built-ins:

- `cj` (skill): the full guide, including how to write a recipe
- `review-pr` (skill and recipe): `cj run review-pr NUMBER` runs one read-only review turn and prints findings as EDN; posts nothing
- `work-issue` (skill and recipe): `cj run work-issue NUMBER` runs one implementation turn on a new local branch; commits nothing

The plugin carries one skill that points agents at `cj skills` and `cj run`, so
new entries appear without reinstalling it. Re-run `cj init` after updating clajent.

## Git and GitHub as data

These library namespaces need no BBA command, task context or configuration layer.
Git calls take an explicit absolute directory; GitHub calls take `:cwd` and use
the `gh` executable's existing authentication.

```clojure
(require '[clajent.git :as git] '[clajent.gh :as gh])
(git/status "/absolute/project")
(git/log "/absolute/project" {:n 5})
(git/diff-stat "/absolute/project" "HEAD~1")
(gh/issue-view 101 {:cwd "/absolute/project" :repo "owner/repository"})
(gh/pr-checks 42 {:cwd "/absolute/project" :repo "owner/repository"})
```

GitHub JSON objects retain string keys; check summaries use local keyword keys.
These are synchronous CLI calls. See [the contracts and examples](docs/AGENT-TOOLS.md)
for command errors, pagination and execution limits. Tests use temporary Git
repositories and a synthetic `gh`; no GitHub account or network is needed.

## Owned subprocesses

`clajent.proc` owns one direct child with explicit argv/cwd, asynchronous handles,
bounded stdout/stderr byte prefixes, deadlines, cancellation and cleanup facts.
Use `task/process!` for explicit workflow cancellation wiring. No implicit shell
or process-tree containment is provided. See [PROCESSES.md](docs/PROCESSES.md).

## Native session recall

`clajent.recall` reads explicit Claude/Codex archive roots with bounded listing,
exact identity lookup, transcript windows and literal text search. Hits preserve
historical source references; no provider or index is started. It
supports plain JSONL and opt-in zstd archives through the bounded process driver.
See [RECALL.md](docs/RECALL.md) and the `clajent.recall-example` workflow.

## Namespace guidance

`clajent.skills` validates bounded namespace EDN, reads exact caller-supplied files
or catalog entries, selects explicit operations and renders whole skill blocks
within a character budget. It never loads referenced APIs or grants permissions.
See [SKILLS.md](docs/SKILLS.md) and `clajent.skills-example` for the run/task seeds.

## Scoped context and briefs

`clajent.context` stores explicitly selected observations and immutable brief
versions at a caller-owned root. Exact scope/ID/version reads and bounded
word/phrase queries preserve caller-supplied provenance. No prompt injection or
automatic summarization occurs. See [CONTEXT.md](docs/CONTEXT.md) and run
`bb -m clajent.context-example` for a synthetic multi-phase example.

## Terminal run history

Save an already collected agent or workflow result explicitly. Stores have a
caller-selected absolute root; publication never overwrites an existing ID.

```clojure
(require '[clajent.history :as history])
(def store (history/store {:root "/absolute/project-history"}))
;; result is an existing terminal clajent.core result:
(def record (history/agent-record result))
(history/publish! store record)
(history/read-record store (:id record))
;; Use history/run-record for a collected clajent.run result.
(def page (history/query store {:provider :codex :limit 10}))
(:items page) ; summaries, newest recording first
(when-let [cursor (:next-cursor page)]
  (history/query store {:provider :codex :limit 10 :cursor cursor}))
```

Reads are bounded and validate exact identity and terminal status. Results retain
their native data; saving does not establish acceptance or restart execution.
Queries support kind, status, provider, native session and inclusive recording-time
filters. Each page performs a full scan within explicit entry and aggregate byte
budgets; exceeding a budget or encountering a malformed candidate fails the query.
See [HISTORY.md](docs/HISTORY.md). Try `bb -m clajent.history-example` for a
synthetic local round trip. The [dogfooding attempts](dogfood/attempts/005/README.md)
record how this slice was built using Clajent itself.

## Tasks and scheduling as libraries

Compose named tasks with ordinary Clojure. Runs own results, events, optional
journals, cancellation hooks and explicit input gates. The same API works from
scripts, REPLs and applications without a BBA dispatcher.

```clojure
(require '[clajent.run :as run] '[clajent.task :as task]
         '[clajent.schedule :as schedule])
(defn batch [ctx issues]
  (task/map! ctx {:concurrency 3}
             (fn [ctx issue]
               (task/run! ctx {:key [:issue issue]} (fn [_] {:issue issue})))
             issues))
(def handle (run/start! {:name "issues"} #(batch % [101 102 103])))
(run/await handle 1000) ; wait only; original handle remains authoritative
(run/events handle)

(def scheduler (schedule/create {:handlers {:issues batch}}))
(schedule/add! scheduler {:id :hourly :task :issues :input [101 102 103]
                         :at-ms (System/currentTimeMillis) :every-ms 3600000})
;; Explicitly tick once, or start the optional timer. Registration starts nothing.
(schedule/tick! scheduler)
(schedule/close! scheduler {:cancel? true})
```

Schedules prevent overlap, coalesce missed occurrences and pause after workflow
failure. Full contracts and limits are in [docs/WORKFLOWS.md](docs/WORKFLOWS.md).
Try `bb -m clajent.workflow` for an invented three-issue plan/implement/review
example that never starts a provider or contacts GitHub.

## Try it

Requirements: JDK 17 or newer plus Clojure CLI, **or Babashka 1.13.225** (the tested
baseline). Python 3 is needed for synthetic process tests; Git for the Git helpers
and toolbox example; `gh` for GitHub helpers. Live runs additionally need `claude`
and/or `codex` on PATH with existing
authentication. Dependencies are pinned in `deps.edn`; no login or user
configuration is changed by Clajent. Provider CLIs retain their own normal
configuration and session storage behavior.

```sh
# From the repository root:
clojure -Srepro -M:test
clojure -Srepro -M:repl
# Or the same library and behavior tests under Babashka:
bb test
bb repl
```

`-Srepro` excludes user-level Clojure dependencies; it does not change provider
configuration. Babashka uses its bundled data.json 2.5.2; the JVM dependency is
pinned to the same version. Test fixtures are invented protocol examples, never presented as
actual CLI captures. Provider tests launch Python CLI doubles; Git/GitHub tests
use temporary local repositories and a synthetic `gh` executable.

In the REPL:

```clojure
(require '[clajent.core :as agent])

(def request
  {:provider :claude
   :cwd "/absolute/existing/disposable-directory"
   :prompt "Answer in one sentence. What is 2 + 2? Do not use tools."
   :timeout-ms 120000
   :provider-options {:tools [] :permission-mode "dontAsk" :max-turns 3}})

(agent/plan request)               ; inspection only, no launch or temp files
(def turn (agent/start! request))  ; validates before launching asynchronously
(agent/snapshot turn)             ; small, immediate, printable map
(deref turn 20 ::waiting)          ; wait only; does not cancel
@turn                             ; terminal result
(realized? turn)
;; (agent/cancel! turn)            ; explicit cancellation; idempotent
;; (agent/run! request)           ; a NEW invocation, same execution path
```

For Codex use `:provider :codex` and native options
`{:sandbox "read-only" :approval-policy "never"}`. An explicit cwd is mandatory;
Codex's native Git trust check still applies. No model key means the native CLI
default. The library does not inherit a model from the manager conversation.

## Owned native sessions

`clajent.session` exposes reusable Claude duplex and Codex app-server connections.
Opening, turns, native interrupts, bounded receipts, observations and closure use
opaque local handles; printable views retain provider-specific identity and scope.

```clojure
(require '[clajent.session :as session])

(def opening
  {:provider :claude :cwd "/absolute/existing/disposable-directory"
   :provider-options {:tools [] :permission-mode "dontAsk" :max-turns 3}})
(session/plan opening) ; pure intent, no launch
(let [opened (session/open! opening 5000)] ; explicit cleanup wait
  (if (= :opened (:status opened))
    (let [handle (:handle opened)]
      (try
        (let [turn (session/start-turn! handle {:prompt "Reply exactly FOUR. Do not use tools."})]
          (session/await-turn turn 90000)) ; pending wait does not cancel
        (finally (session/close! handle))))
    opened))
```

Codex additionally requires explicit `:initialization {:params {"clientInfo"
{"name" "clajent" "version" "0.1"}} :timeout-ms 10000}` and
`:thread-timeout-ms 10000` in the opening request. A pure partial plan may omit
these, but opening rejects incomplete setup before launch. Native turn options
remain provider-specific and separately validated. Capabilities describe this
client's implemented surface, not current readiness or permission grants.
See [managed-session contracts](docs/UNIFIED-SESSIONS.md) for the public operation
signatures, native signal boundaries and explicit failure/cleanup outcomes.

Text work contracts can check an already awaited managed result locally:

```clojure
(require '[clajent.work :as work])
(def text-work {:id :literal/reply :prompt (constantly "Reply exactly FOUR. Do not use tools.")
                :output {:check #(when-not (= "FOUR" %) {:expected "FOUR"})}})
(def prepared (work/prepare-session text-work {} {}))
;; Review/send (:request prepared) with session/turn-plan and start-turn!.
;; result is a plain map returned by session/await-turn:
(work/check-session text-work {} result)
```

Preparation checks input and renders the prompt without provider I/O. Its `:work-id`
stays local; only `:request` is passed to the owned session. Preparation accepts an
optional `:provider-options` container; provider semantics remain session-owned.

The native result stays unchanged; a separate local report is accepted/rejected/error or
not-evaluated. Completed `:answer` is checked exactly, while noncompleted/pending results
skip checks. Acceptance receives the original managed result and input. Structured work
is a separate boundary: this text entrypoint does not parse JSON-looking answers.

The runnable [managed text-work example](examples/clajent/managed_work.clj) prints only
prepared intent by default:

```sh
bb -m clajent.managed-work
clojure -M:repl -m clajent.managed-work
```

Its REPL forms show one explicitly owned handle, one turn and a bounded wait, followed
by local checking and explicit cleanup. A successful native root may be locally rejected;
checking never resubmits. Provider activity in those forms requires the exact live opt-in.

## Same work, both providers

[examples/clajent/repl.clj](examples/clajent/repl.clj) is both a stepwise REPL
demo and a command-line entry point. Requiring it launches nothing. Its fixed
input is a tiny percentage-arithmetic diff. Each provider receives exactly the
same revision, diff, focus, and requested JSON object shape.

Prepare a disposable Git directory for the example:

```sh
mkdir -p /tmp/clajent-demo
git -C /tmp/clajent-demo init
clojure -Srepro -M:repl
```

```clojure
(require '[clajent.repl :as demo])
(def experiment (demo/prepare-experiment "/tmp/clajent-demo"))
(:requests experiment)
(:plans experiment)
(def experiment (demo/start-experiment! experiment)) ; starts both eagerly
(demo/snapshots experiment)
(def experiment (demo/collect experiment 20))         ; may still be waiting
(def experiment (demo/collect experiment 130000))
(:results experiment)
(:reports experiment)
(def follow-up (demo/continue! experiment :codex))    ; pick a successful provider
```

Alternatively, `clojure -Srepro -M:repl -m clajent.repl /tmp/clajent-demo`
launches one fresh turn per provider and at most one continuation. These are
real authenticated agent calls and consume provider usage. The example uses
Claude tools disabled / `dontAsk`, Codex read-only sandbox / never approve, and
prompts that forbid tool use. These native controls have different semantics;
Clajent does not claim they are equivalent or provide a sandbox of its own.

The experiment captures the work definition and input before starting, so
redefining the work var does not change a pending run's contract. Results and
reports stay separate. The follow-up uses the returned same-provider session,
original execution settings, and a new literal prompt without the original
schema or contract. A session reference identifies a native conversation, not
a live connection.

A manager using `clojure-mcp` can evaluate these forms in successive calls.
There is no MCP server/configuration in this project. REPL state lasts until
the runtime process ends; event collection does not wake a manager conversation.

## A reusable project toolbox

Run `bb tasks` to discover documented tasks. The example in
[docs/TOOLBOX.md](docs/TOOLBOX.md) gathers a pinned Git revision, diff and facts as
EDN, prepares both provider requests, and checks saved results using ordinary
functions. `bb review:fixture /absolute/artifact-directory` exercises the whole
artifact path against the synthetic provider executable, without live calls.

An agent can retain a useful function and its `bb.edn` task for another session
to discover later. One-shot tasks exchange saved EDN artifacts; active handles
remain in the process that created them. A persistent Babashka REPL or nREPL can
retain bindings and handles between manager calls. Do not start a turn in a
one-shot task and expect that handle to survive process exit. The toolbox adds no
MCP server, tool registry or automatic self-modification subsystem. Scheduling is
available separately through `clajent.schedule`. Passive checkpoints and explicit restart reconciliation
are described in [RECOVERY.md](docs/RECOVERY.md).

The implementation is shared across runtimes, including parser and process code.
[docs/PORTABILITY.md](docs/PORTABILITY.md) records the tested versions, the handle
incompatibility found, and the behavioral checks used to resolve it. Earlier
Babashka versions are untested.

## Supported API and validation

Common requests accept only `:provider`, `:prompt`, `:cwd`, `:model`, `:session`,
`:output-schema`, `:timeout-ms`, `:provider-options`, and `:metadata`. Optional
keys must be omitted instead of set to nil. `:session` contains exactly
`:provider` and `:id`, with the same provider as the request. Codex IDs must be
36-character hyphenated UUID strings, such as
`"019b1e96-6935-7a02-a61e-325504b0b832"` (illustrative). Uppercase hex is accepted;
names, compact/URN/braced UUIDs, whitespace, and nonstrings are rejected without
trimming or coercion. Claude's ID validation is unchanged. Metadata is an EDN
data map never sent to the CLI. JSON schemas use string object keys and
JSON-compatible values.

The optional second argument to `plan`, `start!`, and `run!` accepts only
`:binary`, `:on-event`, and `:retain-events`. Binary overrides make deployment and deterministic
testing possible. No shell is used; even a Unicode, multiline prompt beginning
with `--` is stdin data. Unknown, conflicting, cross-provider, or wrongly typed
settings throw `ex-info` before launch. Plans include argv, cwd, stdin and named
temporary artifact placeholders; they do not prove authentication or capability.

Native options use native **string** enum values. Claude exposes its expanded
print-runner settings; Codex adds typed exec settings in verified checkpoints:

| Provider | Supported options |
| --- | --- |
| Claude | System/subagent prompts and files, effort/budgets, tools and permission patterns, MCP/settings/agents/plugins, explicit session selection/forking, worktrees, event/debug controls, and fixed-transport assertions; [full types and mappings](docs/CLAUDE-OPTIONS.md) |
| Codex | Sandbox/approval policies, automatic review, full-auto compatibility, rollout budgets, ordered config overrides, reasoning effort/summary, verbosity, web search, profiles, OSS/local providers, added directories, color, images, feature flags, configuration loading, ephemeral turns, worktree/thread settings, and transport assertions; [types, resume restrictions, and remaining scope](docs/CODEX-OPTIONS.md) |

The library exposes these controls without choosing a permission policy for
the caller. Codex sandbox and approval settings use `-c` configuration arguments
on both fresh and resumed turns. Schema and model settings also survive resume.
Codex `:reasoning-effort`, `:reasoning-summary`, `:verbosity`, and `:web-search`
also use typed string `-c` settings on both paths. Effort accepts native custom
strings; the model determines which it supports. Omitting `:web-search` keeps
native configuration, while `"disabled"` explicitly requests disabled search.
Native full-access permissions can promote `"cached"` search to `"live"`; these
settings do not guarantee cache-only networking or exact values sent to a model.
There are no boolean search aliases or shared top-level reasoning settings.
Codex profiles, OSS/local-provider selection, added directories, and color use
parent exec flags before `resume`, so they also work on continuation. A local
provider requires `:oss true`; a profile conflicts with `:ignore-user-config true`.
Added directories do not make a read-only sandbox writable. Planning does not
read profile files or inspect the added directories.

Codex `:approve-for-me true` requests native automatic approval review with
on-request approvals and workspace-write sandboxing on both fresh and resumed
turns. `:full-auto true` is a sandbox-only compatibility option; it emits
workspace-write once without changing approval policy. Contradictory explicit
sandbox/approval settings and bypass mode fail before launch.
Claude controls stay in `:provider-options` on common requests; there are no
shared top-level effort/system-prompt/permission fields. For example:

```clojure
(agent/plan
 (assoc request :provider-options
        {:tools [] :permission-mode "dontAsk" :max-turns 3
         :effort "low" :append-system-prompt "Answer concisely."
         :prompt-suggestions false}))
```

Plans and synthetic fixtures verify the new parameter mappings; the expanded
surface has not been individually live-tested. Native settings can change tools,
auth behavior, integrations, and filesystem use. See the option reference for
dependencies, conflicts, and current Claude 2.1.296 limitations.

Native entry points use flat maps:

```clojure
(require '[clajent.claude :as claude] '[clajent.codex :as codex])
;; These forms launch new real turns when evaluated.
(claude/query! {:prompt "..." :cwd "/absolute/project"
                :tools [] :permission-mode "dontAsk"})
(codex/exec! {:prompt "..." :cwd "/absolute/project"
              :sandbox "read-only" :approval-policy "never"})
```

Both accept `:prompt`, `:cwd`, optional `:model`, `:resume` (Codex requires the
same hyphenated UUID string as common `:session`),
`:timeout-ms`, `:metadata`, and their listed native controls. Claude's schema
key is `:json-schema`; Codex's is `:output-schema`. The second map accepts the
same host settings; native callbacks receive raw string-keyed JSON events.
Claude additionally supports explicit `:continue-session true`. It conflicts
with exact resume and is never selected implicitly. `:from-pr` is rejected because
the current CLI only performs PR-linked session lookup in its interactive path.
Native `:session-id` requires a UUID; combining it with a selected
conversation requires `:fork-session true`. Observing a session ID when
`:no-session-persistence` is enabled does not promise future resumability.
Native results include `:terminal`, `:exit-code`, `:stderr`, `:diagnostics`, and
lifecycle fields. Claude also exposes `:session-id` and its raw terminal as `:result`; Codex
exposes `:thread-id` and `:last-message`. The evidence/parser is shared with the
common API. Neither native API promises full CLI coverage.

Codex also accepts a typed `:rollout-budget` map with a required positive
`:limit-tokens`, optional reminder thresholds and optional nonnegative weights.
It emits the same native config on fresh and resumed turns and rejects feature
toggles that would replace the map. Native accounting units and response-boundary
overshoot make this distinct from a hard token or cost ceiling; see the parameter
reference for fields and defaults.

Codex `:config-overrides` accepts ordered raw `key=value` strings with bare dotted
keys. Native parses the values; Clajent preserves entries and rejects duplicates,
parent/child overlaps and overlap with common or selected typed settings. It
provides no arbitrary argv or config-map serializer. See the parameter reference
for key syntax and ownership rules.

Codex `:fork-from` selects an explicit source UUID through `exec fork` and conflicts
with native resume/common session. Put it in the native flat map or common
provider options. Completion requires a valid distinct observed child UUID,
which is returned as the session/thread ID and can be resumed. JSONL omits fork
ancestry, so this validates child identity without claiming copied-history proof.

## Results, events, and errors

Common result fields include `:run-id`, `:provider`, `:status`, `:text`,
`:session`, `:usage`, `:cost-usd`, `:duration-ms`, `:schema-validation`, `:error`,
and `:native`. Runtime failures resolve terminal maps with partial evidence.
Statuses are `:completed`, `:failed`, `:cancelled`, and `:timed-out`.

`:completed` means the provider completed a turn. It does not prove the task
was performed correctly. Claude's terminal result overrides narration; Codex's
isolated last-message file overrides progress messages. Exit zero alone cannot
produce success. Malformed event JSON, invalid/missing terminal evidence, and
missing/invalid requested structured output are explicit failures. Unknown
valid events remain observable. Unknown usage/cost is nil; no estimated prices
or universal token totals are invented.

Codex continuation additionally requires `thread.started` to report the requested
UUID, compared case-insensitively. Missing or mismatched identity makes an
otherwise successful turn fail with `:protocol`; raw evidence and any observed
UUID remain available, and the requested ID is never substituted for observation.
This avoids treating native name lookup's fresh-thread fallback as successful
continuation. It verifies completion, not policy enforcement or cancellation
before effects. The version-matched source and fixture-only verification limits
are in [CODEX-OPTIONS.md](docs/CODEX-OPTIONS.md).

`:data` is present only when structured output was obtained or decoded. A
present `:data nil` means JSON null; absent `:data` means unavailable. Use
`contains?`. Provider JSON keys and generated object keys remain strings;
Clajent's own keys are keywords. Requests, results, and reports round-trip as EDN.

`:schema-validation` is `:not-requested` or `:not-performed`. Provider schema
submission and JSON decoding are **not** independent JSON Schema validation.

Public error kinds include `:invalid-input` and `:unsupported-configuration`
(thrown before launch), and `:executable`, `:transport`, `:provider`, `:protocol`,
`:decode`, `:output-limit`, `:timeout`, `:cancelled` in runtime results. Native failure details
remain in `:native`; arbitrary prose is not classified into authentication codes.

Common callbacks receive `{:run-id ... :provider ... :type ... :data ...
:native ...}`. Types are `:run-state`, `:message`, `:tool`, and `:unknown`; this
is intentionally loose correspondence between native event systems. Provider
terminal events can precede process exit: the handle's result is authoritative
for the library outcome. No unbounded event history is retained. Callers can
collect their own events in an atom or file.

Malli is being piloted for future unified data boundaries; Spec-compatible work
checkers remain supported. See [data contract direction](docs/DATA-CONTRACTS.md) and
run `clojure -Srepro -M:contracts` or `bb contracts:test` for the optional example.

Basic JVM managed duplex/app-server turns, observed identities and stopped-child
cleanup now have live evidence; broader native controls remain fixture-validated.
Live integration tests are opt-in: `CLAJENT_LIVE_TESTS=1 bb test:live` or
`CLAJENT_LIVE_TESTS=1 clojure -Srepro -M:live` makes two fresh paid provider turns.
Local synthetic checks are the merge gate while Actions quota is exhausted. See
[live tests and standing authorization](docs/LIVE-TESTS.md).

## Work contracts

`work/prepare` takes a definition, input and explicit common request settings.
It checks input and renders a request without managed execution or I/O. It
rejects caller-supplied prompt/schema conflicts. Work IDs become metadata.
Functions are ordinary host code; input/prompt functions should be pure.

`work/check` takes the captured definition, input and execution result. Checkers
return nil to pass, any other finite plain problem data to reject; throwing or
returning a runtime object is an error. Output checking runs before acceptance;
a rejection/error stops further checks. Non-completed execution skips checks.
Missing required structured output rejects even hand-built results. No configured
local checkers yields `:not-evaluated` with `:reason :no-checks`.

An output checker receives decoded data for structured work, otherwise text.
Acceptance receives `{:input input :result result :value value}` and may perform
caller-controlled verification I/O. It is not sandboxed. The demo independently
checks object shape and revision correspondence, not review quality. It also
shows `(partial s/explain-data spec)` composition. There is no schema library,
`defwork`, eval, symbol registry, job queue, or workflow engine.

## App-server foundation

Codex app-server support is being built separately from exec. The internal
foundation now shares strict single-document JSON decoding with existing runners
and classifies requests, notifications, successful replies and RPC errors. It
preserves string-keyed native fields, signed-64-bit/string IDs, unknown methods,
extra metadata and absent versus null fields. Ambiguous or malformed envelopes
fail explicitly; this is Codex's version-field-free envelope shape, not a claim
of complete generic JSON-RPC compliance.

The internal router registers at most 64 pending requests with monotonic numeric
IDs before a future writer sends them. Replies resolve matching waiters in any
order. String IDs remain distinct from numeric IDs; incoming server requests are
returned for explicit handling, never answered automatically. Unknown, duplicate
or late replies are counted and returned without rebinding a waiter. Abandonment
retires a waiter without retrying or asserting that a server operation was undone.
First closure resolves every pending waiter and preserves its cause. No default
event history or completed-response cache is retained.

An internal owned stdio connection now accepts an explicit binary/argv/cwd,
uses separate reader/writer/stderr/supervisor threads, and initializes through a
valid reply followed by a flushed `initialized` notification. Ready records that
local sequence, not a notification acknowledgment or account capability proof.
It bounds writes and incoming messages to 64 queue entries and frames to 1 MiB.
Incoming queue overflow closes the connection explicitly rather than silently
losing authoritative messages. Raw server requests are exposed for caller handling.

Requests return separate reply and local-write promises. A written result means
local write/flush completed, not remote consumption or turn completion. If close
races an attempted write, its effects remain unknown. Timed deref only limits
waiting; explicit closure rejects new writes and resolves pending promises, with
owned-child cleanup completing separately. Close uses the shared host termination
policy, not native protocol interruption or verified stdin-EOF tool cleanup.
Initialization has an explicit bounded local wait and no automatic retry.

The connection remains internal, with no public native thread/turn, steering,
queue or daemon-discovery API. Actual Python fixture processes now verify stdio
and handshake/error/closure behavior on both runtimes; no native app-server was
launched. Synthetic outbound tests now cover a paused reader, saturated queue,
closure during an admitted write and during encoding, wait-only reply timeouts,
and exact/oversized outbound frames. Connection snapshots summarize errors/stderr and
omit promises; queued-message counts can change when callers consume messages.
They also show pending/attempted write counts and queue capacities. A writer may
hold one admitted write in addition to 64 queued writes (65 pending writes total).
Attempted means admitted to attempt I/O, not proof that any bytes reached the peer.

Caller-value encoding runs outside the closure lock; queue admission checks closure
again afterward. Serialization/oversize/write-queue rejection sends no frame,
retires a registered reply waiter and leaves the connection usable. IDs consumed
by rejected requests are not reused. Outbound byte counts cover the encoded JSON
payload before its newline; encoding itself is not a bounded-heap operation.
Timed waits preserve the same promise and may resolve later without retry or
implicit abandonment. Closing during a blocked write reports unknown remote effects,
while queued, unadmitted writes are resolved as unattempted.

Internal thread creation now maps all 15 stable `thread/start` request fields and
returns separate write/reply/result promises. Only a matching RPC reply with a
valid observed UUID can produce a created thread reference, tagged with the local
connection identity. Interleaved `thread/started` notifications remain caller
messages and never supply fallback IDs. Native metadata/settings remain intact;
creation acknowledgment is separate from model turns, persistence and permission
enforcement. RPC/identity failures leave a healthy connection reusable; EOF resolves
the operation without a bound ID. See [the internal app-server reference](docs/CODEX-APP-SERVER.md)
for mappings and limits. The JVM managed live smoke completed a native text turn;
controls remain internal and their live behavior is separate validation.

One internal managed text turn now consumes the owned app-server connection's
message stream exclusively. Start acknowledgment and terminal result are separate;
only matching observed thread/turn identities can complete it. Bounded early events
and side messages preserve interleaved evidence, and streamed final answers survive
empty terminal item arrays. Sequential turns, failure, EOF and local close pass
synthetic checks on both runtimes. Internal `codex-turn/steer!` and `interrupt!`
now send controls for the active observed turn through the same owned connection.
Steer uses `expectedTurnId`; interrupt uses `turnId`. Control results are separate
RPC acknowledgments, without implying model consumption or terminal interruption.
Starting/settled/cross-connection targets fail before sending; a final admission
check also rejects settlement during encoding. Native rejection or malformed control
acknowledgment does not fail/restart the turn or invoke host termination. Late replies
retain the original target identity even after a new turn begins. There is no queue
fallback. A bounded Babashka Claude interrupt/settlement/reuse probe now passes;
Bounded JVM Codex steer/reuse and Babashka Codex interrupt/settlement/reuse probes
also pass. Approvals, queues, remaining runtime coverage and broader provider behavior
remain separate validation.

Explicit internal Codex command approval replies now accept four native decision
strings for exact observed, active server RPC IDs. Numeric/string identities stay
distinct; duplicate, stale and cross-connection replies fail. Bounded tracking
expires on terminal/closure, with encoding and queue admission race checks. Reply
results describe local flush, separately from native policy and turn completion.
Policy amendments and other approval methods remain separate work.
Internal queue-add now requires an explicit experimental initialization opt-in and
uses the same owned endpoint plus its thread reference. Text submissions have
separate write/queue receipt promises; no turn start or model delivery is inferred.
Waits never retry, and foreign/closed endpoints and rejected outbound writes cannot
send a submission. Internal one-page queue listing
now preserves explicit cursors/defaults and raw ordered submission metadata, with
selected response checks. Change hints remain caller/turn-side messages; pages do
not become an automatic queue mirror. Explicit queue-delete now retains native
deleted true/false separately from active-turn cancellation, with captured IDs,
closure and backpressure checks. Explicit queued-turn start now shares the
managed consumer, observed turn identity, controls/approvals and scoped terminal
projection. Start intent, acknowledgment and completion remain distinct; no queued
input consumption is inferred. Queued-text replacement now validates the
exact selected submission in its receipt and preserves returned metadata separately
from active steering or consumption. Explicit queue reordering now preserves the requested vector and object
acknowledgment separately from later listed order. All six installed queue methods
have internal mappings for the supported text-input subset; structured queue inputs
and native provider validation remain separate work. See
[the app-server reference](docs/CODEX-APP-SERVER.md) for the API and fixture limits.

Claude now has an internal stream-json duplex connection foundation with pinned
launch flags and open stdin. It shares owned process/queue machinery with Codex,
while strictly decoding Claude's event/control envelopes. All incoming messages,
including permission requests and orphan responses, remain in a bounded caller
queue without an automatic reply. Local ready/write facts do not prove provider
readiness, turn completion or permission delivery. One internal managed text turn
now claims the consumer, binds observed root init/session evidence, ignores child/
foreign completion and keeps final text separate from narration. Sequential sends
release ownership before result publication. Pre-admission orphans and bounded
known UUID replays remain side messages; the envelopes do not provide general
expected-turn correlation for novel late same-session results. Raw writes are
rejected during managed ownership. Correlated Claude interrupt now returns separate
write/reply/result promises and blocks managed/raw handover until a pending control
response settles. Unknown matching response subtypes leave reuse uncertain; native
errors never trigger host-kill or retry fallback. Interrupt acknowledgment does not
relabel the native terminal or prove tool termination. Typed deferred permission responses
now validate exact observed IDs and allow/deny payloads, preserve original object
input, and expire on terminal/closure. Responses report local flush only; there is
no automatic policy or tool-execution claim. Duplex launch now accepts model,
system/appended-system prompts, tools, permission patterns/mode and native budget
limits, effort/fallback-model selection, additional directories, MCP configuration,
settings/source selection, hermetic/exclusion presets, agent definitions and prompt
files, appended-subagent prompts, snapshot/persistence settings, resource/plugin/beta
options, debug settings, event flags and safety/skill booleans through shared
print-option validation, with advisor/autocompact extensions based on installed CLI
evidence. Session label/worktree forms reuse shared literal validation and remain
separate from observed identity and initial process cwd. Explicit fresh session IDs
now require a matching observed root identity, without substituting requested IDs.
Exact duplex resume uses the same target/observation separation. A bounded Babashka
live probe now verifies token recall after closing and resuming on a new process. Requested launch budgets stay separate from host timeout and observed accounting. Tool availability and stdio permission exposure
remain separate from native enforcement. The pinned
wrappers reject active user sends and expose no steer/queue contract, so managed
append/raw steer remain busy; this is a reference/current-path boundary. Broader
duplex settings remain next work. See
[the duplex reference](docs/CLAUDE-DUPLEX.md) for fixture evidence and limits.

The existing workspace JVM REPL can now load the internal duplex runner after a
narrow helper refresh. A pre-refresh synthetic handle retained its marker and
snapshot/cancel behavior; new duplex turns completed and closed their child. This
is bounded compatibility evidence, without migrating older loaded common API formats
or promising general process-namespace reload safety.

## Lifecycle limits

One worker owns each invocation; stream draining and stdin writing use separate
daemon threads. Per-invocation files are deleted on completion, and cleanup
failures become diagnostics. There is no global run registry. Snapshots retain
compact progress; partial text is capped at 8 KiB, stderr at 16 KiB, and callback
diagnostics at the last 16 entries. Stdout frames and Codex final-message files
have separate raw-byte caps as described below.

Handles use built-in promises in both runtimes. Their metadata and delivery are
private implementation details: use only deref, timed deref, `realized?`,
`snapshot`, and `cancel!`. Use `snapshot` for a bounded printable view; printing a
realized promise directly can print its full result.

Callbacks run on one separate daemon observer thread per invocation, in admitted
FIFO order. A fixed queue holds at most 64 events; overflow drops the new callback
event while authoritative parsing continues. Keep callbacks quick when complete
observation matters. After execution/stream draining, quick callbacks get at most
100 ms of delivery grace (shortened by the invocation deadline); the queue then
closes and discards remaining unstarted events. Cancellation or failure skips this
extra grace. Backlog alone never fails or times out completed execution.

With a callback, snapshots expose `:observer` and terminal results retain the same
facts under `:native :observer` (native facades expose `:observer` directly):
`:capacity`, `:enqueued-count`, `:started-count`, `:completed-count`,
`:overflow-count`, `:discarded-count`, `:in-flight?` and `:closed?`. Started means
admitted under the closure gate; an admitted callback can enter or return after
closure. Final in-flight means unresolved at closure, not a later liveness probe.
Completed includes callbacks that threw; exceptions observed before closure add
bounded diagnostics and progress error counts. Later callback returns/errors
cannot mutate final results, diagnostics or snapshots. No new admission occurs
after closure. Queue capacity counts events, not heap bytes; stdout frames also
have the wire-byte limit below. Parsed values can use more memory than raw bytes.
An indefinitely blocked callback can leave its daemon observer alive after the
handle resolves. Clajent cannot revoke it or undo its external effects.

`:retain-events N` (a positive integer up to 10,000) keeps a bounded copy of the
turn's item events in the terminal result, independent of any callback. Codex
retains `item.completed` and `error` events: agent messages, reasoning, command
executions, file changes, MCP and other tool calls, as the CLI reports them.
Claude retains `assistant` and `user` records, which carry `tool_use` and
`tool_result` content, including subagent records tagged `parent_tool_use_id`.
Session start, streaming deltas, and the terminal event are not retained; the
terminal is already under `:native :terminal`. Retained events are the original
string-keyed maps with every string longer than 4096 characters cut to its first
4096. Retention keeps the first N qualifying events and counts the rest:

```clojure
(:native result)
;; => {... :events [{"type" "item.completed" "item" {...}} ...]
;;     :event-retention {:limit 200 :retained 12 :dropped 0
;;                       :truncated 1 :string-limit 4096}}
```

`:truncated` counts retained events with at least one cut string. Without
`:retain-events`, results have neither key. Native facades expose both keys at
the top level. This covers the CLI runners (`core`, `claude`, `codex`), not
owned app-server or duplex sessions.

Stdout frames are limited to 1 MiB (1,048,576 raw payload bytes), excluding LF,
CR or CRLF delimiters. The reader checks before growing beyond that limit, so it
can reject an oversized unterminated frame without waiting for EOF or a newline.
Frames exactly at the limit remain valid; UTF-8 multibyte characters count by
encoded bytes. Empty frames and final unterminated frames retain the earlier
line-reader behavior and still go through strict JSON parsing.

An excess frame fails with `:kind :output-limit`, `:reason :frame-too-large`,
`:stream :stdout`, `:limit-bytes` and `:observed-bytes` (the first excess byte,
not a claimed total frame size). Oversized payloads are not copied into error data
or silently truncated into success. Previously accepted session/progress evidence
is preserved and the existing stop policy reaps the owned direct child. This is a
fixed host policy, not a native provider option. The fixed input buffer can read
ahead by up to 8 KiB; the cap bounds raw frame accumulation, not total JSON parser
heap, aggregate event volume or final-message artifact size. UTF-8 decoding behavior
is unchanged; JSON syntax/envelope validation follows bounded framing.

Codex final-message files also have a fixed 1 MiB raw-byte limit, applied during
reading before answer decoding. Unlike frame delimiters, every file byte counts.
A growing file cannot bypass the cap through a stale size check. The first excess
byte fails with `:kind :output-limit`, `:reason :artifact-too-large`,
`:artifact :last-message`, `:limit-bytes` and `:observed-bytes`; no oversized or
truncated answer becomes `:text`, `:data` or native `:last-message`. Native terminal,
observed session and earlier partial output remain available, and owned artifacts
are still cleaned. Plain and structured files exactly at the limit are accepted.

Only regular, non-symlink answer artifacts are read; the open also uses
`NOFOLLOW_LINKS`. Missing files, directories and preexisting symlinks supply no
answer and fail the existing completion contract. An I/O error while opening or
reading is a transport failure marked `:artifact :last-message`. Cleanup deletes
owned paths without following links. This is a read cap, not an atomic content
snapshot or a total parser-heap/aggregate-output bound. UTF-8 decoding stays as
before; structured JSON must still pass its separate decoding contract.

Fatal parsing, protocol-evidence or stream I/O failures now signal the supervisor
immediately, stop the owned child and wait for its exit. The first failure
is retained under `:native :process-error`; earlier cancellation/deadline requests
keep their primary status. Accepted stdout evidence stops changing after the
failure. In-flight callbacks and descendant containment retain the limits above.

Deadlines cover the invocation, including draining, with small termination/drain
grace rather than hard real-time guarantees. Cancellation requests resolve once
and request normal host termination of the process and currently visible
descendants. The direct child gets 500 ms to exit, followed by forced termination
and at most a further 1,000 ms wait. Descendants observed at stop time are handled
best effort; this is not process-group containment, recovery, or durable supervision.
`Process.destroy` is host termination, not native SIGINT or a protocol interrupt.
The grace is a fixed library policy, not a provider parameter. Detached descendants and abrupt runtime process loss are outside the guarantee.

Snapshots expose live `:elapsed-ms`, transient `:stopping` status, and a compact
`:process` map: PID, lifecycle phase, last observed liveness, stop reason and exit
code where available. Terminal results retain the same process facts under
`:native :process` (native facades expose `:process` directly); final snapshots
freeze elapsed time to result duration. Stop outcomes are `:already-exited`,
`:exited-after-terminate`, `:forced` (force was requested), or `:still-alive`.
The latter also produces a cleanup diagnostic and `:stop-failed` phase. An exit
following normal termination does not prove provider-tool cleanup. Descendant
counts describe one enumeration, with nil for unavailable and zero for an empty
observed set. PID and liveness are facts, not evidence that a turn is busy or stuck.
Normal exit has no termination outcome; failed launch has a nil PID and
`:not-started` phase. Host termination may close stdio before cleanup output drains.

No library retry, automatic model/provider fallback, output coercion or repair
occurs. An explicit Claude `:fallback-model` delegates fallback to the native CLI.

Smallest next experiment: use this REPL against another fixed diff and add one
caller-owned acceptance check against observable evidence. Keep execution status,
local contract outcome, and human review quality as separate observations.

Native queue validation now covers BB automatic idle consumption and JVM sole-item
mid-turn enqueue/interruption/explicit selected consumption. Final answer markers,
matching terminals and fresh empty queue pages are checked separately from receipts.
See [live test limits and evidence](docs/LIVE-TESTS.md); BB mutation effects now also pass; JVM mutation parity, BB non-head selection parity and remaining runtime coverage stay separate. JVM
two-item non-head selection and automatic remaining marker now also pass.

Managed internal Codex turns also accept optional model, effort and summary overrides.
Omission and explicit null remain distinct on the wire; retained start parameters are
requested intent. See [managed parameter contracts](docs/CODEX-APP-SERVER.md) for domains
and limits. The existing three-argument call and public core API remain available.

Managed Codex turns accept `:output-schema` as literal JSON data, preserving null and
boolean schema values. It uses the existing frame limits and retains requested intent;
local final-answer validation remains a separate caller step.

Managed turn cwd and sticky/per-turn service tiers now have separate nullable mappings.
Requested native cwd remains separate from the connection's process cwd; no local path
resolution or inferred tier/cost effects are introduced.

Turn approval policy and reviewer overrides reuse thread policy validation, retaining
nullable turn intent and exact granular flags. These settings do not send approval
responses; pending requests still require explicit scoped decisions and expire normally.
