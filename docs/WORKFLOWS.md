# Portable task execution and scheduling

Clajent's `run`, `task` and `schedule` namespaces compose ordinary Clojure
functions on JVM Clojure and Babashka. They load no BBA configuration, discover
no tasks and register no CLI commands. Requiring a namespace, creating a
scheduler or adding a schedule starts no work. The caller owns lifecycle and
chooses when an agent, command or scheduled function executes.

## Runs and tasks

```clojure
(require '[clajent.run :as run] '[clajent.task :as task])
(defn batch [ctx issues]
  (task/map! ctx {:concurrency 3}
    (fn [ctx issue]
      (task/run! ctx {:key [:issue issue] :input {:number issue}}
        (fn [ctx]
          (let [plan (task/run! ctx {:key :plan} (fn [_] {:steps ["change" "test"]}))]
            (run/emit! ctx :planned plan)
            {:issue issue :plan plan}))))
    issues))
(def handle (run/start! {:name "issue-batch" :input [101 102 103]}
                       #(batch % [101 102 103])))
(run/snapshot handle)
(run/await handle 1000)
(run/events handle 0 100)
```

`run/start!` invokes `f(ctx)` on an owned daemon thread and returns an opaque
derefable handle. `run/run!` starts and collects the same execution. `run/await`
limits waiting only, returning a `:pending` receipt when needed. Keep the original
handle. A one-shot script must collect its work before exiting.

`task/run!` records a named child and returns the function's value. `:key` is
required; `:name` and plain `:input` are optional. `:path` follows the caller's
nested keys; every invocation has a fresh task ID. A phase is just a named task.
Exceptions are recorded and rethrown; ordinary `try`/`catch` controls recovery.
If a caller catches a child failure and returns normally, the enclosing run can
complete while preserving that failed child in its records.

`task/map!` accepts a vector and a function of context/item. `:concurrency`
defaults to 1 and is bounded to 1..256. Results preserve input order. A failure
stops new admission and joins already admitted calls before throwing. Dynamic
Clojure bindings are conveyed to the workflow and its map workers.

Run/task values and event payloads must be plain EDN. Functions, runtime handles
and execution contexts are not result data. Materialize lazy sequences, for
example with `mapv`, before returning them. Snapshots expose data; private handle
metadata is not an extension API. Task contexts are valid only inside their
scope. Keep concurrency inside joined library calls: a root returning with
tracked tasks still running fails with `:unjoined-tasks`, marks them `:unknown`,
and freezes its observations. This does not stop arbitrary unjoined host threads.

## Agent work and acceptance

```clojure
(task/agent! ctx {:key :implement}
  {:provider :codex :cwd "/absolute/worktree" :prompt "Implement the approved plan."
   :timeout-ms 120000
   :provider-options {:sandbox "workspace-write" :approval-policy "never"}})
```

This explicitly starts one existing `clajent.core` turn. The four-argument form
accepts the existing execution-options map. It wires workflow cancellation to
`core/cancel!` and deregisters its hook after settlement. It adds no model,
permission, budget or retry policy. Existing managed native sessions remain
available separately through `clajent.session`.

The provider result is returned unchanged, including a native `:failed` result.
A task completing means its host function returned; the workflow must inspect
provider status, run checks or apply `clajent.work` acceptance rules. A handler
that simply returns a failed provider result has still returned normally. To
stop a workflow or pause its schedule, make that policy explicit, for example
by throwing with the rejected result retained as exception data.

## Cancellation and input gates

`run/cancel!` requests cooperative cancellation, closes task admission and invokes
registered hooks. Repeated requests return false. `run/check!` is a cancellation
and scope boundary for ordinary host functions. Cancellation does not kill a
blocked/CPU-bound host function or establish provider-native interruption.
The run remains active until its body settles.

`run/on-cancel!` returns a deregistration function; use it in `finally` for
operations you own. Registration racing cancellation invokes the hook immediately.
Hooks are ordinary host code and must return promptly. One hook failure does not
prevent others from being invoked. Terminal snapshots do not acquire late events.
If a task's body returned before cancellation was observed, its actual value is
retained under the cancellation error's `:data :body-value`.

```clojure
(def handle (run/start! {:name "publication-gate"}
             #(run/gate! % {:message "Publish this candidate?"
                            :choices ["publish" "keep-draft"]
                            :data {:revision "captured-commit-id"}})))
;; From another evaluation/controller, inspect :approvals in snapshot:
(run/respond! handle approval-id "keep-draft")
```

A response must match an offered string exactly. An accepted response is recorded
once; stale/unknown IDs return nil. Cancellation settles a pending gate. These
are workflow-level gates and do not automatically answer provider permissions.

## Events, journals and artifacts

Pass absolute `:journal-dir` to `run/start!`/`run/run!` to create an owned UUID run
directory containing `events.edn` and optional artifacts. With no directory,
records stay in memory. Events have ordered cursors; `run/events` reads a page
after a cursor with `:next-cursor` and `:more?`. `run/emit!` attributes explicit
domain events to their task. Provider token streams are not automatically copied.

`run/artifact!` saves named plain EDN; human labels never become file paths.
`run/read-events` reads a contiguous, versioned single-run EDN journal without
evaluation or custom tags. Serialization is independent of REPL print limits.
Malformed/truncated records fail explicitly. Journal I/O errors remain visible,
and a final write failure still settles the original run handle as failed (or
:cancelled when cancellation was requested), with :journal-error. Cancellation
hooks and in-memory task/gate cleanup still run when journal writes fail; no
missing journal event is presented as persisted. Task values/errors are retained.
A :journal-error always indicates incomplete persistence; host completion alone
does not accept the journal as complete.

Journals are execution evidence, not serialized functions or a resumable VM.
They are append-only application records without fsync/transaction guarantees;
artifact writes and event appends are not one transaction. Event/result retention
is currently in memory for the life of the handle, without an eviction policy.
No effect is automatically replayed after restart or an unknown outcome.

## Schedules

```clojure
(require '[clajent.schedule :as schedule])
(def scheduler
  (schedule/create {:handlers {:issues (fn [ctx input] (batch ctx input))}
                    :journal-dir "/absolute/run-records"}))
(schedule/add! scheduler {:id :hourly :task :issues :input [101 102 103]
                         :at-ms (System/currentTimeMillis) :every-ms 3600000})
(schedule/tick! scheduler)                 ; deterministic manual admission
(schedule/run-handle scheduler :hourly)    ; original run for results/gates/events
(schedule/snapshot scheduler)
;; Optional process-local timer; not needed when an application calls tick!:
(schedule/start! scheduler {:poll-ms 1000})
(schedule/pause! scheduler :hourly)
(schedule/resume! scheduler :hourly)
(schedule/stop! scheduler)                 ; stop timer; manual ticks still work
(schedule/close! scheduler {:cancel? true}) ; close admission, request cancellation
```

Handlers are an explicit map of task identities to `(fn [ctx input] ...)`, with
no discovery/configuration layer. Schedule IDs/task IDs are keywords or strings.
Definitions and inputs are data; handler functions stay local to the owner.
`:at-ms` is an epoch-millisecond first occurrence; omit `:every-ms` for one shot.
An optional injected `:clock` makes ticks reproducible without sleeping.

Concurrent ticks serialize admission. Each due idle schedule starts at most once
per tick. Intervals retain their original cadence: missed occurrences coalesce
into one run, and occurrences while busy are skipped. Snapshot records launch and
skip counts. Runs for different schedules can overlap; one schedule never overlaps
itself. Terminal runs are collected by `tick!` or `snapshot`.

Workflow failure/cancellation pauses recurrence for attention. Launch errors also
pause and are retained without an implicit retry. Resume is an explicit action
for a remaining occurrence. A finished one-shot needs a new schedule identity
for another attempt. Pausing affects future admission, not an active run.

Creation/addition is passive; only `tick!` or an explicitly started timer admits
work. Timer errors stop its ticks and remain in snapshot. `close!` stops the timer
and future admission; by default active runs keep running. The optional cancel
flag requests cancellation on the first close, without waiting or killing host
code. Cancellation failures are retained as :cancel-errors in snapshot while
every owned handle is attempted. Keep original handles to collect or cancel work
after closure. A successful launch clears a prior launch :error; installing a
new timer clears :timer-error.

These are process-local interval/one-shot schedules. Calendar/cron/time-zone
expressions, distributed leases, checkpoint re-execution and a persistent service
are not implemented. Explicit passive checkpoint restoration is documented in
[RECOVERY.md](RECOVERY.md); it starts no work and does not resume a VM. The dashboard's live
scheduler/state is not migrated or restarted by this addition.

## Runnable example

```sh
bb -m clajent.workflow
clojure -Srepro -M:repl -m clajent.workflow
# Optionally append an absolute directory to save the run's journal/artifacts.
```

The example runs three invented issues concurrently, each with plan/implement/
review tasks and a saved review artifact. It makes no agent/network call. Replace
the synthetic operations with explicit agent/check/Git calls in your own function.

## Verification

Historical pre-reconciliation branch evidence, October 20, 2026: `bb test` and `clojure -Srepro -M:test` each passed **659 tests /
13,025 assertions**, zero failures/errors, on Babashka 1.13.226 and JVM Clojure
1.12.5. The new run/scheduling cases contribute 28 tests / 152 assertions.
Coverage includes concurrency barriers, joined failures, cancellation races,
one response per gate, journal failure settlement, stale scopes, preserved
provider failures, synthetic-turn cancellation, interval coalescing, concurrent
ticks, explicit resume, timer failures and close semantics. Both example entry
points completed with three results and twelve tasks. No live provider or GitHub
request was made; no dashboard runtime or native session was restarted.

October 21 combined-candidate verification: Babashka 1.13.226 and JVM Clojure
1.12.5 each passed 678 tests / 13,122 assertions, zero failures/errors, after
review-driven journal/cancellation repairs. Both workflow examples passed.
Receipts: `dogfood/attempts/004/006-fixed-verification/`. No hosted checks reported.

Known diagnostic limits after a transient journal error: the collected snapshot
retains :journal-error, but a later successful terminal append does not include
that earlier diagnostic. A journal alone therefore cannot establish complete
transition persistence. Host status can be :completed and scheduler recurrence
currently follows that status despite a retained journal error. Retain and inspect
the collected result when persistence matters. Cancellation-hook failure events
are best effort if the journal is broken or the run has already finished. Passive recovery now reports a retained :journal-error as :incomplete with
attention (RECOVERY.md); native recurrence following host :completed remains an
intentional existing limitation, not a replay/recovery guarantee. There is no
active automatic-repair item for that diagnostic. Keep collected results and
original checkpoint/history evidence; no automatic replay is safe.


For persisted scheduling, register paused and checkpoint/save before enabling:
add! retains the broader local-work plain-data input contract, while checkpoints
reject metadata and enforce node/depth/collection bounds. Captured diagnostics are
summarized separately so implicit exception data cannot block checkpoint creation.
Full diagnostics remain in original run results/history. See RECOVERY.md for
explicit evidence projection, latest-run lineage and single-owner limits.
