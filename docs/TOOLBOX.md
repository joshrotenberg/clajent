# A small Babashka workbench

`bb tasks` lists four ordinary review tasks alongside the test, contract and
opt-in live-test tasks. The functions
are in `examples/clajent/toolbox.clj`; the reusable work definition and fixed diff
remain in `examples/clajent/repl.clj`. These are examples you can call, compose,
and change directly. There is no task registry inside Clajent or workflow engine.

The examples work with Babashka 1.13.225 and JVM Clojure. Babashka includes
`clojure.spec.alpha`, so the tiny `partial s/explain-data` example is reusable in
both runtimes. Git is needed only for repository context; Python 3 is needed only
for the synthetic CLI fixture. None of these tasks launches a real provider.

## Discover and exercise the task library

Run from the Clajent repository:

```sh
bb tasks
bb review:fixture /tmp/clajent-toolbox-demo
bb review:collect /tmp/clajent-toolbox-demo/results.edn /tmp/clajent-toolbox-demo/collected.edn
```

`review:fixture` exercises both common provider adapters using the existing
**synthetic** Python CLI double. It uses the same captured fixed input, schema,
shape checker, and revision check for Claude and Codex. The provider directories,
session IDs, output files, and run IDs are separate. No Claude or Codex binary is
started, and the resulting findings explicitly identify themselves as invented.

The task prints the paths it wrote:

| Artifact | Contents |
| --- | --- |
| `context.edn` | Shared input and labeled source facts |
| `plans.edn` | Shared context, both requests, and inspectable invocation plans |
| `results.edn` | Shared context, requests, and both terminal execution results |
| `findings.edn` | Separate local contract reports, execution summaries, and accepted findings |

`review:collect` reads saved results in a **new process** and checks them again.
It collects findings only from providers whose local contract report is
`:accepted`. Rejected output remains available in `results.edn`, and every
provider's report is retained in the findings artifact. Acceptance checks shape
and revision correspondence; it does not establish review quality. Rechecking
uses the current local `review-work` checker code. EDN artifacts do not preserve
a version of checker functions across code edits.

Output files are explicit arguments. Tasks create parent directories and replace
an existing file at the supplied path. No latest-run lookup, hidden state, or
implicit continuation is involved.

## Collect pinned repository context

Use an explicit absolute repository path, base, revision, and focus:

```sh
bb review:context /absolute/path/to/repo HEAD~1 HEAD \
  'Check the percentage arithmetic' /tmp/clajent-review/context.edn
bb review:plans /tmp/clajent-review/context.edn /absolute/existing/provider-cwd \
  /tmp/clajent-review/plans.edn
```

`review:context` resolves the two refs to full commit IDs first. It then gathers
the diff between those exact commits, their subjects, and changed file names.
Dirty working files are excluded. The artifact's input has the original review
shape `{:revision string :diff string :focus string}`. The toolbox appends its
captured facts as EDN to the work definition's ordinary prompt function, so both
providers receive the exact same diff, focus, revision, and facts.

The Git commands are read-only, use argv rather than a shell command string,
disable external diff/text-conversion helpers, and request full blob IDs plus
explicit common diff rendering settings. This is a pinned committed-content
example, not a hermetic Git implementation: repository attributes and other Git
settings can still affect classification or rendering. Keep the saved context
artifact to reuse identical input even after refs, working files, or settings
change. Diffs above 64,000 characters fail explicitly rather than being silently
truncated. Binary changes can appear as Git's binary-change notice and require a
different review input if their actual contents matter.

`review:plans` reads that artifact, captures the work definition/input, and
prepares both requests and plans without launching a provider. It retains the
existing example's explicit native settings:

- Claude: no tools, `dontAsk`, and at most three turns.
- Codex: `read-only` sandbox and `never` approval policy.

The invocation deadline is 120 seconds. These are separate native controls with
different semantics. Plans do not prove authentication or model/schema support.
The provider working directory must exist. For actual Codex calls, its native
Git trust check also applies; initialize a disposable Git directory if needed.

## Reuse functions in a persistent REPL

You can require the same namespace in an existing Babashka nREPL session or in a
JVM REPL (`clojure -M:repl`), or start one with `cj nrepl` (`--jvm` for the JVM).
This project does not start or configure an MCP server. An existing manager can
evaluate these forms successively:

```clojure
(require '[clajent.toolbox :as toolbox]
         '[clajent.repl :as demo]
         '[clajent.core :as core])

(def context (toolbox/read-edn "/tmp/clajent-review/context.edn"))
(def prepared (toolbox/prepare context "/absolute/existing/provider-cwd"))
(:requests prepared)
(:plans prepared)
```

The following forms **launch real Claude and Codex processes**. Evaluate them
only when you intend to make those calls and local provider authentication is
ready. They are ordinary API composition, not an automatic `bb` task:

```clojure
(def experiment (demo/start-experiment! prepared))
(demo/snapshots experiment)                       ; returns immediately
(def experiment (demo/collect experiment 20))     ; wait only, per provider
(:results experiment)                            ; may still contain ::waiting
(def experiment (demo/collect experiment 130000))
(:reports experiment)                            ; separate from provider results

;; Saving rejects still-running values. Keep only EDN terminal evidence on disk.
(toolbox/write-edn! "/tmp/clajent-review/results.edn"
                    (toolbox/results-artifact experiment))

;; Cancellation is explicit; timed deref never requests it.
;; (core/cancel! (get-in experiment [:runs :claude]))
```

`prepared` and `experiment` retain the captured work definition and input in the
current process. Redefining the original work var does not alter that captured
contract. Handles, checker functions, and callbacks remain in memory. They are
not serialized to EDN and do not survive REPL/process loss. A later standalone
`bb` invocation must read explicit artifacts; it cannot look up those handles.
Events and completed runs do not automatically wake a manager conversation.

To continue one provider conversation, use the original in-memory experiment
and its returned session explicitly:

```clojure
;; Pick one successful provider, then make one deliberate follow-up call.
;; (def follow-up (demo/continue! experiment :codex))
```

That helper uses the selected provider's original execution settings and new
literal prompt. It does not carry the review schema or contract into the new
task. A session reference identifies a native conversation; it is not a live
connection or a durable running handle.

## Extend without adding a framework

`review-context`, `prepare`, `plans-artifact`, `results-artifact`, and `findings`
are ordinary functions. Add one small `bb.edn` task that calls your own function
to gather a different bounded input, then reuse `work/prepare`, `core/plan`,
`core/start!`, timed deref, and `work/check`. Contract checkers and any deliberate
verification I/O are ordinary caller-controlled host code. EDN is data: the
artifact reader never evaluates forms and rejects custom tags and trailing
forms.
