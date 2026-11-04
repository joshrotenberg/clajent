# clajent

clajent is a Clojure library for running the `claude` and `codex` CLIs as
subagents, with Git, GitHub, HTTP, subprocesses, tasks, and history as plain data. It
runs on Babashka and on the JVM. `cj` is its command-line entry point: it runs
recipes (Clojure programs over the library) and serves skills (guidance for
agents), and installs a plugin so Claude Code and Codex can use both.

Reasoning and agent tools stay in the installed CLIs. clajent starts them,
passes explicit requests, and returns their results as EDN; it does not change
their login, configuration, or permissions.

## cj

`cj`, the command line over this library, is a subproject in [cj/](cj/README.md).
It runs recipes (single-file Clojure programs over the library), serves skills
for agents, documents recipes and library vars with `cj doc`, and installs a
plugin so Claude Code and Codex can use them. Its README covers installing and
using it.

A project that uses only the library depends on this repository; the root
`deps.edn` holds the library alone, without cj:

```clojure
{:deps {io.github.joshrotenberg/clajent {:git/url "https://github.com/joshrotenberg/clajent.git"
                                         :git/sha "SHA"}}}
```

## The library

Every namespace takes explicit inputs (an absolute `:cwd`, a store root, a
request map) and returns plain data. Requiring a namespace starts nothing.

### Agent turns

`clajent.core` runs one turn of `claude` or `codex` and returns a terminal map.

```clojure
(require '[clajent.core :as agent])

(def request
  {:provider :claude
   :cwd "/absolute/existing/directory"
   :prompt "Answer in one sentence. What is 2 + 2? Do not use tools."
   :timeout-ms 120000
   :provider-options {:tools [] :permission-mode "dontAsk" :max-turns 3}})

(agent/plan request)               ; validate and inspect; launches nothing
(def turn (agent/start! request))  ; derefable handle
(agent/snapshot turn)              ; small printable progress map
(agent/events turn)                ; the turn's events so far, no callback needed
@turn                              ; terminal result
;; (agent/cancel! turn)
;; (agent/run! request)            ; start and wait in one call

(def chat (agent/conversation (dissoc request :prompt)))
@(agent/turn! chat "Pick a number.")  ; each turn resumes the previous turn's session
@(agent/turn! chat "Double it.")
```

For Codex use `:provider :codex` with native options such as
`{:sandbox "read-only" :approval-policy "never"}`. `:context {:mode :hermetic
:house-rules [...] :instructions [...]}` runs the turn without ambient context
from the machine and with those files given explicitly; see
[CONTEXT-HERMETICITY.md](docs/CONTEXT-HERMETICITY.md). Results carry `:status`
(`:completed`, `:failed`, `:cancelled`, `:timed-out`), `:text`, `:data` (when
`:output-schema` was given), `:session`, `:usage`, `:cost-usd`, and `:error`.
`:completed` means the provider finished the turn, not that the work is correct.
Request fields, events, errors, and limits are in [docs/API.md](docs/API.md);
provider options are in [CLAUDE-OPTIONS.md](docs/CLAUDE-OPTIONS.md) and
[CODEX-OPTIONS.md](docs/CODEX-OPTIONS.md).

### Owned sessions

`clajent.session` keeps a Claude duplex or Codex app-server connection open for
several turns, with native interrupts and explicit cleanup.

```clojure
(require '[clajent.session :as session])

(let [opened (session/open! {:provider :claude :cwd "/absolute/existing/directory"
                             :provider-options {:tools [] :permission-mode "dontAsk" :max-turns 3}}
                            5000)]
  (when (= :opened (:status opened))
    (let [handle (:handle opened)]
      (try
        (session/await-turn (session/start-turn! handle {:prompt "Reply exactly FOUR."}) 90000)
        (finally (session/close! handle))))))
```

With `:follow-up-limit n` in the opening request, `start-turn!` on a busy session
queues up to n follow-up turns that start in order as the turn ahead settles;
`cancel-turn!` removes one before it starts. Codex openings also need
`:initialization` and `:thread-timeout-ms`; see
[UNIFIED-SESSIONS.md](docs/UNIFIED-SESSIONS.md),
[CLAUDE-DUPLEX.md](docs/CLAUDE-DUPLEX.md), and
[CODEX-APP-SERVER.md](docs/CODEX-APP-SERVER.md).

### Work contracts

`clajent.work` pairs a prompt with checks. `work/prepare` renders a request from
a definition and input without I/O; `work/check` checks a finished result and
returns an accepted, rejected, error, or not-evaluated report. A checker returns
nil to pass or plain problem data to reject.

```clojure
(require '[clajent.work :as work])
(def text-work {:id :literal/reply
                :prompt (constantly "Reply exactly FOUR. Do not use tools.")
                :output {:check #(when-not (= "FOUR" %) {:expected "FOUR"})}})
(def prepared (work/prepare-session text-work {} {}))
;; send (:request prepared) with session/start-turn!, then:
;; (work/check-session text-work {} result)
```

`bb -m clajent.managed-work` prints a prepared request without starting a provider.

### Git and GitHub as data

```clojure
(require '[clajent.git :as git] '[clajent.gh :as gh])
(git/status "/absolute/project")
(git/log "/absolute/project" {:n 5})
(git/diff-stat "/absolute/project" "HEAD~1")
(gh/issue-view 101 {:cwd "/absolute/project"})
(gh/pr-checks 42 {:cwd "/absolute/project"})
```

Git calls take an absolute directory; GitHub calls take `:cwd` and use `gh`'s
existing authentication. GitHub JSON keeps string keys; check summaries use
keywords. `clajent.worktree` creates, lists, claims and removes git worktrees,
so that each agent that writes has its own checkout:

```clojure
(require '[clajent.worktree :as worktree])
(worktree/with-worktree "/absolute/project" {:branch "fix-17" :what "my job"}
  (fn [{:keys [path]}] (git/status path)))
(worktree/list "/absolute/project")
```

See [AGENT-TOOLS.md](docs/AGENT-TOOLS.md).

### Tasks and scheduling

`clajent.run` owns a workflow with named tasks, events, cancellation, and input
gates; `clajent.task` runs and fans out steps; `clajent.schedule` repeats them.

```clojure
(require '[clajent.run :as run] '[clajent.task :as task])
(defn batch [ctx issues]
  (task/map! ctx {:concurrency 3}
             (fn [ctx issue] (task/run! ctx {:key [:issue issue]} (fn [_] {:issue issue})))
             issues))
(def handle (run/start! {:name "issues"} #(batch % [101 102 103])))
(run/await handle 1000)
(run/events handle)
```

`clajent.durable` journals a run's steps under a root you choose, so a rerun
after a crash skips completed steps and human gates can be answered later.

Schedules prevent overlap, coalesce missed occurrences, and pause after a
failure. See [WORKFLOWS.md](docs/WORKFLOWS.md) and [RECOVERY.md](docs/RECOVERY.md);
`bb -m clajent.workflow` runs a three-issue example without providers or GitHub.

### Subprocesses

`clajent.proc` owns one direct child with explicit argv and cwd, bounded output,
deadlines, and cancellation. `task/process!` wires one into a workflow. See
[PROCESSES.md](docs/PROCESSES.md) and `bb -m clajent.process-example "$PWD"`.

### HTTP

`clajent.http` makes bounded HTTP requests and serves HTTP, as plain data over
http-kit.

```clojure
(require '[clajent.http :as http])
(def page (http/request {:url "https://example.com/" :timeout-ms 10000}))
(http/html-text (:body page))
(def server (http/serve! {:handler (fn [request] {:status 200 :body (:path request)})}))
(http/stop! server)
```

`request` returns `{:status :headers :body :bytes :truncated? :url :redirects
:elapsed-ms}` for every status and throws `ex-info` with `:kind` for refusals,
timeouts and transport errors. It has connect and total timeouts, a response
byte cap and a redirect limit, and by default reaches only `https` URLs whose
hosts resolve to public addresses, checking each redirect target again.
`serve!` binds to 127.0.0.1 by default, bounds request bodies, and streams
server-sent events. See [HTTP.md](docs/HTTP.md).

### Direct API turns

`clajent.rest/run!` runs one turn as a request to the Anthropic Messages API
(`:claude`) or the OpenAI Responses API (`:codex`), with no tools, no system
prompt and no session, and returns a result shaped like `clajent.core/run!`'s.

```clojure
(require '[clajent.rest :as rest])
(rest/run! {:provider :claude :model "MODEL" :api-key (System/getenv "ANTHROPIC_API_KEY")
            :prompt "Name the capital of France."
            :output-schema {"type" "object" "additionalProperties" false
                            "required" ["city"] "properties" {"city" {"type" "string"}}}
            :price {:input 3 :output 15}})
;; => {:status :completed :data {"city" "Paris"} :usage {:input-tokens 410 :output-tokens 20}
;;     :cost-usd 0.00153 :context {:mode :api} ...}
```

`price`, `cost` and `budget-max-tokens` price a turn and cap its output at
what a budget can pay for; `prices` is the built-in table, Claude models only,
as of `prices-as-of`. An OpenAI model's price is the caller's to give, with
`:input`, `:output` and `:cached-input`. The `run!` docstring lists the
options and error kinds.

### Project checks

`clajent.checks` has the steps a project's `cj run check` recipe needs: run a
command and keep the tail of its output plus the lines naming failures
(`clojure-test-failures`, `cargo-failures`), find the repository root, scan
tracked files for em dashes, check commit subjects and attribution lines, and
check relative Markdown links. `run-steps` runs them in order and returns
`{:ok? :failed :skipped :steps}`. `summary` cuts that report down for reading:
a passing step keeps `:ok?` and its test `:counts` (from clojure.test's and
cargo test's summary lines), and a failing step keeps its `:failures` and the
last 2000 characters of its output.

```clojure
(require '[clajent.checks :as checks])
(let [root (checks/repo-root "/absolute/project")]
  (checks/run-steps
   [[:test #(checks/command root ["bb" "test"] {:failures checks/clojure-test-failures})]
    [:links #(checks/broken-links root)]
    [:commits #(checks/commit-messages root {:base "origin/main"})]]))
```

`cj skills examples` has a complete check recipe.

### History, recall, and context

- `clajent.history` saves finished agent or workflow results under a root you
  choose and queries them by kind, status, provider, session, and time.
  [HISTORY.md](docs/HISTORY.md), `bb -m clajent.history-example`.
- `clajent.recall` reads Claude and Codex session archives: list, look up by ID,
  read a window, search text. [RECALL.md](docs/RECALL.md),
  `bb -m clajent.recall-example "$PWD"`.
- `clajent.recall-index` keeps a SQLite FTS5 index of those archives through
  pod-sqlite: incremental refresh, ranked search, session listing.
  [RECALL.md](docs/RECALL.md#index).
- `clajent.context` stores selected observations and versioned briefs and
  queries them by scope and text. [CONTEXT.md](docs/CONTEXT.md),
  `bb -m clajent.context-example`.

## Development

Requirements: Babashka 1.13.225 or later, or JDK 17+ with the Clojure CLI;
Python 3 for the synthetic CLI doubles used by tests; `git`; pod-sqlite for the
recall-index tests that `cj run check --require-pod` runs
([RECALL.md](docs/RECALL.md#cj-recall) gives the install command). Live runs
need `claude` and/or `codex` on PATH and logged in.

```sh
bb test                    # the library suite, Babashka
clojure -Srepro -M:test    # the library suite, JVM
bb check                   # the library's checks, without cj
bb tasks                   # other tasks, including opt-in live tests
```

The cj suite runs from `cj/` (`bb test`, `clojure -Srepro -M:test`), and
`cj run check --require-pod` from the root runs everything before a push.

Tests never start a real provider: provider and `gh` tests use Python doubles
and temporary repositories. Live tests are opt-in and spend provider usage; see
[LIVE-TESTS.md](docs/LIVE-TESTS.md). [DEVELOPMENT.md](docs/DEVELOPMENT.md) covers
the workflow, [cj/DEVELOPMENT.md](cj/DEVELOPMENT.md) working on cj, and [PORTABILITY.md](docs/PORTABILITY.md) the JVM and Babashka
differences. [TOOLBOX.md](docs/TOOLBOX.md) describes the `bb review:*` tasks, and
`examples/clajent/repl.clj` runs the same review with both providers.

Application work (a dashboard) is parked on the `apps-paused` branch; see
[PARKED-APPS.md](docs/PARKED-APPS.md).
