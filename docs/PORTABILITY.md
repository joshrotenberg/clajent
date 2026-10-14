# JVM and Babashka compatibility

The portable library shares production source, parsing and execution paths across
JVM Clojure and Babashka. The accepted public inventory is the same on both:
27 exports, 18 supported and 9 experimental operations. See [API-AUDIT.md](API-AUDIT.md)
for the boundary and [PUBLIC-API.md](PUBLIC-API.md) for the two CLI-specific runners,
common one-shot interface and owned sessions. Equal public operations do not imply
identical runtime classes or support for every Java test double.

## Concrete findings

Test environment on October 11, 2026 (America/Los_Angeles): JVM Clojure 1.12.5
on JDK 21, and Babashka 1.13.225 (build
`bc4a20d114ab369ee1acaeaee31ef791e61cd1b1`, reporting Clojure 1.12.6-SCI and
Substrate VM Java 25.0.4). `bb.edn` sets the tested baseline to 1.13.225; earlier
versions have not been tested. These are local macOS checks, not a claim about
every OS or future runtime version. README's JDK17+ requirement is an intended
minimum, not evidence of a JDK17 run; the recorded JVM checks use JDK21. Linux,
Windows, other JDK/BB versions and packaged fresh consumers remain unverified here.
CLI evidence records Claude2.1.296 and Codex0.162.0, not current installed-version
or universal compatibility guarantees. [NATIVE-COVERAGE.md](NATIVE-COVERAGE.md)
separates each native group from shared synthetic runtime checks.

The latest full library evidence is checkpoint `e76dfb3`: JVM and Babashka each
**677 tests / 15,175 assertions**, zero failures/errors. Optional Malli's separate
**11 tests / 1,091 assertions** retain their earlier descriptor scope. This guide
refresh reuses those results; it does not rerun them or establish artifact consumer
verification. Exact chronology and failures remain in [VALIDATION.md](VALIDATION.md).

| Concern | Finding and decision |
| --- | --- |
| Dependencies | Babashka includes data.json 2.5.2. JVM now pins 2.5.2 too. No additional dependency is needed for Babashka. |
| One-shot handles | The original `deftype Turn` failed on `IBlockingDeref`; combining the three interfaces with `reify` also failed. Original native promises support the required metadata/deref/pending behavior on both runtimes. This history does not prohibit other opaque types that implement no custom deref protocol. |
| Per-invocation state | One-shot promises carry private state/control/lock metadata. Managed sessions/turns/controls use opaque owned handles with explicit public waits and snapshots. No global recovery registry or public handle-metadata protocol. |
| Process APIs | ProcessBuilder, UTF-8 streams, direct-child termination, Files/Path temp artifacts and daemon Threads work in the tested Babashka. A direct descendant-enumeration probe was denied by the local sandbox (`Operation not permitted (sysctl failed)`); process-tree cleanup remains best effort and unverified here. |
| Observer dispatch | Shared ArrayBlockingQueue offer/poll/clear, one daemon observer, blocked-callback/flood/cancel and frozen facts pass both runtimes. Queue capacity is64 events; local callback-error text separately keeps a2,048 UTF-16-unit suffix. Neither is a global memory bound or redaction. |
| Stop policy / visibility | Process.pid, normal Process.destroy with 500 ms grace, forced escalation, and frozen terminal process/elapsed facts pass JVM and Babashka macOS fixtures. Normal termination reaches a Python SIGTERM handler here; other platforms are unverified. |
| Concurrency | Actual concurrent fixtures, independent stdin/stdout/stderr, timed waits, timeout and cancellation were exercised; not inferred from namespace loading. |
| Thread creation | Shared typed mapping and original promise projection bind observed UUIDs to a local connection on both runtimes. Synthetic peers cover interleaved notifications/reuse/malformed IDs/RPC errors/EOF. Actual Codex thread/turn creation has separately dated native evidence; fixture identity checks alone do not prove native effects. |
| Outbound lifecycle | Paused real fixture peers produce blocked writers and 64 queued frames; closing resolves 65 writes and pending replies on both runtimes. Gated encoding confirms close/snapshot lock responsiveness; exact-limit JSON frames and late replies after timed waits pass without retry. |
| RPC connection | Shared ProcessBuilder/queues/streams/promises/host-stop pass actual synthetic stdio initialization/write/EOF/malformed/broken-pipe/overflow/closure tests in both runtimes. These tests launch toy children. Real provider connections are separate native groups, not an inference from these fixtures. |
| RPC foundation | Shared strict decoder/promises/locks/atoms preserve app-server envelope IDs/nulls and bounded reply correlation. Pure registration/close races, actual synthetic stdio handshakes and real provider runs have distinct proof scopes. |
| Interruption | Synthetic caller-wait/cleanup/setup and supervising-worker regressions pass both runtimes with original promises/resources. Returned setup/cleanup reports differ from thrown root/receipt waits. See the [lifecycle reference](PUBLIC-API.md#lifecycle-and-interruption); caller interruption is not native turn interruption. |
| Answer artifacts | Files regular-file checks and NOFOLLOW_LINKS opens, streaming byte limits, post-open growth and outside-target symlink preservation passed both runtimes. Native/common sync/async Codex paths passed exact/oversized plain and structured Unicode fixtures. |
| Stdout framing | Shared BufferedInputStream/ByteArrayOutputStream and UTF-8 decoding enforce a 1 MiB raw frame limit on both runtimes. CR/LF/CRLF, split buffer/multibyte boundaries, exact-limit frames and unterminated excess were tested with real fixture processes. |
| JSON | Same strict parser; string keys, null versus absence, single-document enforcement, malformed controls, BigDecimal precision and large numbers were tested on both. |
| Work functions | Plain functions and Vars work; nil-pass/problem-data rejection, assertion failures and spec.alpha explain-data composition behave identically. |
| Printing | Native promise printing can include the full terminal value. `snapshot` remains the small printable interface. |

Some fault-injection coverage is JVM-only: the repeated-interruption `Process` double
is not available through Babashka's proxy support. Actual disposable child termination
tests pass both runtimes, but that does not relabel the JVM double as BB proof. Some
NIO exception subclasses also cannot be directly imported in BB; the internal metadata
prototype uses actual class ancestry for classification. Its disposable-file checks
do not establish universal filesystem behavior or authorize private history reads.

Only public handle operations are supported. Callers must not modify handle
metadata or deliver values into its promise. Treating these internals as private
preserves the original opaque-handle contract without manufacturing runtime
interfaces Babashka cannot implement.

The [Babashka differences reference](https://book.babashka.org/#differences-with-clojure)
documents restricted Java classes and custom type/interface support. Those
constraints motivated the direct probes. The
[babashka.process library](https://github.com/babashka/process) offers process
and stream helpers, but the existing interop passed the required behavior tests;
adding a second process abstraction was unnecessary for this bounded change.

## Reproduce

```sh
clojure -Srepro -M:test
bb test
bb tasks
bb review:fixture /absolute/temporary/artifact-directory
```

These commands are reproduction instructions, not a record of a fresh run during
this documentation update. Root tests use pure request/work/parser cases, actual
Python toy processes and portable handles; they never launch Claude or Codex.
`bb tasks` lists commands, including app tasks, without running them. The toolbox
fixture command writes artifacts only to the caller-selected disposable directory.
See [TOOLBOX.md](TOOLBOX.md) for its scope and [VALIDATION.md](VALIDATION.md) for
the earlier four-task discovery/recollection evidence; no new delegated worker,
toolbox run or live handoff is claimed here. Root defaults exclude paid groups.

Native probes are separately selected, gated and bounded in [LIVE-TESTS.md](LIVE-TESTS.md).
Time elapsed alone is not a reason to repeat a paid baseline. Historical full
647/13,983 results remain dated in validation; they are not the current full total.

## One-shot tasks and persistent REPLs

The [Babashka task runner](https://book.babashka.org/#task-runner) provides
discoverable documented commands in `bb.edn`. A one-shot task loads saved source
and exchanges explicit EDN files with later tasks. Running handles, atoms and
function values cannot be serialized into those files as a continuation of the
runtime. Tasks that launch work must collect it before exiting.

In a persistent Babashka REPL or nREPL, ordinary bindings can retain captured work
definitions, inputs and active handles across evaluations. The same functions
and data can be used there. Earlier workspace JVM nREPL checks used Clojure MCP:
a narrow shared-helper refresh preserved an older handle marker and snapshot/cancel
roots, cancelled a pre-refresh synthetic handle, then loaded that checkpoint's duplex
code and completed two synthetic turns
with child cleanup. This is bounded REPL compatibility evidence, not a full migration
of older loaded common APIs or general whole-namespace reload safety. Fresh JVM and
Babashka checks cover the same source; no Babashka nREPL server was configured.
Those earlier observations are not a reload of this library candidate into the
primary runtime. The library worktree uses separate processes; primary nREPL64642
belongs to the integration session and is not refreshed by this cadence.

## Native evidence and remaining limits

The original three one-shot calls are dated initial evidence, not the total native
history. Later groups include common ordinary roots (BB13:54Z old diagnostic path;
JVM14:38Z observation/snapshot path) and public common control counterparts for both
providers/runtimes: BB Codex15:30Z, BB Claude15:40Z, JVM Codex15:53Z, JVM Claude16:08Z
on October13. Each group retains its original source/harness scope. The latest paid
library native harness remains the16:08Z JVM Claude group; the later failed Due review
is distinct and did not produce an independent review answer.

These groups do not prove every setting, schema, approval, tool/descendant effect,
durable continuation or normalized billing/model identity. Codex structured-final
native evidence is BB-only; JVM structured native efficacy remains open. Common
managed structured extraction/work is experimental, with broader integration
unfinished. See the [coverage ledger](NATIVE-COVERAGE.md) and
[release gates](RELEASE-READINESS.md), including the unexplained initial JVM Codex
exec failure, independent review and package/consumer checks. No new native call or
platform matrix is claimed by this guide refresh.
