# Owned subprocesses

`clajent.proc` runs one direct child with explicit intent and bounded output on
Babashka and JVM Clojure. `plan` validates without launching anything. `start!`
returns an opaque derefable handle; `run!` starts and collects the result.

```clojure
(require '[clajent.proc :as proc])
(def intent {:argv ["bb" "-e" "(println (+ 2 3))"]
             :cwd "/absolute/caller-chosen/directory"
             :stdout-limit-bytes 4096 :stderr-limit-bytes 4096
             :deadline-ms 10000})
(proc/plan intent)
(def check (proc/start! intent))
(proc/snapshot check)
(proc/await check 20) ;; :pending means only that this wait expired
@check
```

Arguments are a nonempty vector: executable first, then literal strings. No shell
is inserted. Callers may explicitly select a shell as an executable. Cwd must be
an absolute existing directory and is used as supplied. Optional `:env` overlays
inherited variables with strings; only the supplied overlay is retained in the
request. Executable search follows Java/platform behavior; an absolute executable
selects a particular binary. Stdin closes immediately; interactive input is
outside this boundary. Unknown options and malformed values fail before launch.

## Results and ownership

Each handle owns a particular native Process object, not a PID lookup or global
name. Snapshots/results are plain data: ID, validated request, timestamps,
elapsed/duration, status/error, process facts, bounded streams and cleanup facts.
Process facts include observed PID/start instant (when available), phase,
liveness, exit code and any stop/termination facts. These describe direct-child
observations, not current ownership of arbitrary processes with the same PID.
The handle cannot be persisted or reattached through a recorded PID.

| Observation | Meaning |
| --- | --- |
| `await` returns `:pending` | This local wait expired; execution continues. |
| `:completed`, exit 0 | Direct child exited successfully and capture/cleanup completed. |
| `:failed`, `:nonzero-exit` | Child exit failed; actual exit and bounded output remain. |
| `:failed`, `:executable` | Launch failed; no owned child PID is reported. |
| `:cancelled`, error `:cancelled` | An explicit stop was accepted; inspect cleanup and actual exit. |
| `:timed-out`, error `:deadline` | Execution deadline requested a stop; inspect cleanup and exit. |
| `:failed`, `:cleanup` | Child may have exited 0, but capture/cleanup was incomplete. |

`cancel!` requests stopping without waiting for native cleanup and returns true
once. An active snapshot copies/decodes capture under the control lock; snapshot
cost and its lock hold scale with retained bytes and can delay stop/deadline
admission. Polling `await` avoids that rendering cost. `cancel!` returns false after
a prior stop, collection beginning, settlement or observed direct-child exit.
The supervisor marks collection under the stop lock when a launch/execution
failure is recorded, so later cancellation cannot relabel that known failure.
The first accepted stop
reason wins. Native exit may race a request. Accepted cancellation is intent,
not proof of termination or application-level rollback. Deadline uses monotonic
launch/running time from `start!`; it does not replace bounded waiting. Once the
direct child exits, separate drain/cleanup budgets apply. Cancellation observed
before atomic launch admission suppresses launch. Admission sets process phase
`:launching` under the same lock as stop requests; native launch runs outside
that lock. A stop racing an admitted launch can start and then stop/collect the
child. There is no claim that such a race prevented child effects or launch.
There is no automatic retry.

## Byte limits and decoding

Stdout/stderr each default to 1,048,576 retained source bytes, supported 0 through
16,777,216 per stream. Independent readers keep draining after these limits,
discarding excess bytes rather than blocking the child. Returned stream maps:

- `:text`: UTF-8 rendering of the retained byte prefix.
- `:bytes-seen`, `:bytes-retained`, `:limit-bytes`, `:truncated?`: source-byte facts.
- `:eof?`: whether EOF was actually observed; optional `:read-error`.
- `:decode-loss?`: true when the prefix cannot decode strictly as UTF-8.

A byte cut can split a Unicode character. Rendering uses U+FFFD for incomplete
or malformed UTF-8 and reports decode loss; it does not pretend the text is a
byte-exact copy. Re-encoding `:text` may exceed the retained source-byte limit.
This API captures text diagnostics, not a lossless binary artifact. Truncation
alone leaves command status unchanged. `:capture-complete?` means EOF was observed
on both streams without a drain timeout, even when only prefixes were retained;
no-child outcomes require no stream capture. A settlement fallback reports false
instead of asserting capture completeness. Callers choose whether truncated
output satisfies their assignment. Reader errors are failures with partial data.

## Termination, pipes and cleanup

Stop asks only the owned direct child to terminate, waits `:termination-grace-ms`
(default 500), requests force if needed, and waits `:force-wait-ms` (1000).
Each supports 0..60,000 ms. `:force-requested?` and `:termination :forced` record
that force was requested and the child was observed exited; they do not prove
which signal caused exit. Errors and an observed still-live child remain visible.
One termination sequence runs; cleanup does not silently repeat a failed kill.

After child exit, readers get a shared `:drain-ms` window (default 500,
0..60,000). Capture is then sealed, and closing streams gets another shared
window of that size. A descendant may keep inherited pipes open. This can leave
`:cleanup :status :incomplete`, `:drain-timed-out?`, `:pending-readers` or
`:pending-closes`. Blocking native close/read workers are daemon threads and may
outlive the result until native I/O unblocks; sealed capture stops changing.
Settled snapshots are frozen. Cleanup status can be `:completed`, `:incomplete`
or `:failed`, with bounded diagnostic count. Stop intent, recorded execution
failures, native exit codes and cleanup diagnostics remain separately observable.
Signal Throwables are diagnostic failures within the same grace/force sequence;
diagnostic message conversion is guarded. Polling `await` reads identity directly
without copying/decoding retained output. Reader-error recording and sealing
share the capture lock, so post-seal errors are ignored.
`:execution-error` preserves any supervisor/stream failure even when the primary
`:error` is cancellation or deadline. Non-Exception supervisor throwables also
produce failed results; a failed launch cannot become a no-child success.

If cleanup collection itself throws, a fallback starts no additional threads and
repeats no native mutations. It seals capture and delivers a failed cleanup
record with `:settlement-failed? true`; unknown pending/observation facts remain
nil. A termination-time Error can bypass ordinary stream closing; the fallback
performs no closing, so open streams may remain until native release or GC.
Stop intent, execution-error, native observations and renderable output are
retained. A rendering failure uses nil `:text` with `:capture-error`, not invented
empty output. Without an earlier stop/execution error, the fallback's primary
error is cleanup; the actual child exit code remains in process facts. As with
ordinary JVM host code, fatal resource exhaustion can
prevent even fallback recording when the host cannot execute/allocate further.

Deadline/cleanup budgets bound library waits; native launch, signal/close calls,
scheduling and filesystem operations are not hard real-time guarantees. Direct
child ownership does not contain a process tree or stop detached descendants.
No process-group control, service persistence, application registry, reattachment
or hidden parent/child work policy is supplied.

Provider turns (`clajent.core/start!` and the facades over it) stop their child
differently: SIGINT, a grace, SIGTERM, then SIGKILL, plus a JVM shutdown hook; see
the cancellation section of [API.md](API.md). Both runners share one limit.
`ProcessBuilder` cannot create a process group (`setsid`), so signals go to
individual pids. Descendant enumeration through `ProcessHandle` is best effort,
and children that daemonize or are orphaned before enumeration can escape.

## Ordinary workflow composition

```clojure
(require '[clajent.run :as run] '[clajent.task :as task])
(run/run! {:name "verify"}
  (fn [ctx]
    (let [result (task/process! ctx {:key :tests} intent)]
      (when-not (= :completed (:status result))
        (throw (ex-info "Check failed" {:result result})))
      result)))
```

`task/process!` explicitly registers workflow cancellation, collects the owned
child, and deregisters its hook in settlement paths. Process failure is returned
as data; callers apply acceptance. Existing task cancellation checks still throw
after cancellation, preserving the collected process result in error `:body-value`.
Ordinary functions can combine computation, agent calls and external checks;
the requested outcome and evidence determine acceptance. Execution records are
evidence, not permission to replay effects.

The synthetic example uses an explicitly supplied cwd and installed Babashka:

```sh
bb -m clajent.process-example /absolute/checkout
clojure -Srepro -M:repl -m clajent.process-example /absolute/checkout
```

Tests use local Python fixtures and Unix signal/fork behavior under BB/JVM on
macOS. Platform behavior beyond that is not claimed. Provider transports and the
Git/GitHub helpers do not use this boundary; they manage their own processes.
