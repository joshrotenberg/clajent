# JVM and Babashka compatibility

Portability is now a design target, replacing the original "Babashka later"
position. Requests, results, events, work definitions and public functions have
the same API in both runtimes. The implementation uses the same source files,
parser and execution path; no reader conditionals or runtime-specific adapter
have been needed.

## Concrete findings

Test environment on October 11, 2026 (America/Los_Angeles): JVM Clojure 1.12.5
on JDK 21, and Babashka 1.13.225 (build
`bc4a20d114ab369ee1acaeaee31ef791e61cd1b1`, reporting Clojure 1.12.6-SCI and
Substrate VM Java 25.0.4). `bb.edn` sets the tested baseline to 1.13.225; earlier
versions have not been tested. These are local macOS checks, not a claim about
every OS or future runtime version.

| Concern | Finding and decision |
| --- | --- |
| Dependencies | Babashka includes data.json 2.5.2. JVM now pins 2.5.2 too. No additional dependency is needed for Babashka. |
| Custom handles | The original `deftype Turn` failed on `IBlockingDeref`; combining the three interfaces with `reify` also failed. Native promises support metadata and all required deref/pending behavior on both runtimes. |
| Per-run state | A native promise with private per-handle metadata carries state, control and lock. No global run registry or replacement public protocol. |
| Process APIs | ProcessBuilder, UTF-8 streams, direct-child termination, Files/Path temp artifacts and daemon Threads work in the tested Babashka. A direct descendant-enumeration probe was denied by the local sandbox (`Operation not permitted (sysctl failed)`); process-tree cleanup remains best effort and unverified here. |
| Observer dispatch | Shared ArrayBlockingQueue offer/poll/clear, one daemon observer, bounded delivery grace, blocked-callback/flood/cancel and stable final facts passed both runtimes. The 64-entry bound counts events rather than bytes. |
| Stop policy / visibility | Process.pid, normal Process.destroy with 500 ms grace, forced escalation, and frozen terminal process/elapsed facts pass JVM and Babashka macOS fixtures. Normal termination reaches a Python SIGTERM handler here; other platforms are unverified. |
| Concurrency | Actual concurrent fixtures, independent stdin/stdout/stderr, timed waits, timeout and cancellation were exercised; not inferred from namespace loading. |
| Thread creation | Shared typed parameter mapping and promise projection bind observed UUIDs to a local connection ID on both runtimes. Real synthetic peers cover interleaved notifications, connection reuse, malformed IDs, RPC errors and EOF; no native thread/model turn was started. |
| Outbound lifecycle | Paused real fixture peers produce blocked writers and 64 queued frames; closing resolves 65 writes and pending replies on both runtimes. Gated encoding confirms close/snapshot lock responsiveness; exact-limit JSON frames and late replies after timed waits pass without retry. |
| RPC connection | Shared ProcessBuilder, queue offer/poll, streams, promises and host-stop helpers pass real synthetic stdio initialization/concurrent-write/EOF/malformed/broken-pipe/overflow/closure tests in JVM and Babashka. No provider process or thread/turn was launched. |
| RPC foundation | Shared strict decoder, native promises, locks and atoms preserve app-server envelope IDs/nulls and bounded reply correlation on both runtimes. In-memory newline fixtures and concurrent registration/close races pass; no actual connection/handshake behavior is claimed yet. |
| Answer artifacts | Files regular-file checks and NOFOLLOW_LINKS opens, streaming byte limits, post-open growth and outside-target symlink preservation passed both runtimes. Native/common sync/async Codex paths passed exact/oversized plain and structured Unicode fixtures. |
| Stdout framing | Shared BufferedInputStream/ByteArrayOutputStream and UTF-8 decoding enforce a 1 MiB raw frame limit on both runtimes. CR/LF/CRLF, split buffer/multibyte boundaries, exact-limit frames and unterminated excess were tested with real fixture processes. |
| JSON | Same strict parser; string keys, null versus absence, single-document enforcement, malformed controls, BigDecimal precision and large numbers were tested on both. |
| Work functions | Plain functions and Vars work; nil-pass/problem-data rejection, assertion failures and spec.alpha explain-data composition behave identically. |
| Printing | Native promise printing can include the full terminal value. `snapshot` remains the small printable interface. |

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

The test runner includes pure request/work/parser cases, actual Python fixture
processes, and explicit portable handle tests. The toolbox adds pinned Git
context and explicit artifact checks. Test fixtures never launch Claude or Codex.
Both complete test runs passed **617 tests / 12,794 assertions**, zero failures or
errors. All four toolbox tasks were exercised through their real `bb.edn` entry
points. A separate worker discovered the tasks with `bb tasks`, ran the synthetic
fixture, and recollected identical findings in another invocation. This is task
discovery/reuse evidence, not a new live Claude-to-Codex handoff experiment.
See VALIDATION.md for evidence and TOOLBOX.md for task commands.

## Agent-tool extraction — October 20, 2026

`clajent.git` and `clajent.gh` use the same source and existing dependencies on
both runtimes. Explicit cwd validation, literal argv/environment, NUL-delimited
Git paths/history, strict GitHub JSON, check-status handling and native errors
passed real local Git/synthetic gh tests. Complete suites passed on Babashka
1.13.226 and JVM Clojure 1.12.5: **631 tests / 12,873 assertions** each, zero
failures/errors. No live GitHub/provider call. The new helpers are synchronous
and do not add a timeout, output-size bound or process-tree supervision contract.
See [AGENT-TOOLS.md](AGENT-TOOLS.md). This does not expand prior native-provider
validation or establish testing on other OSes/Babashka versions.

The reconciled app-free candidate 0a312ab passed **639 tests / 12,915 assertions**
on both runtimes. Its subsequent review fixes passed **641 tests / 12,927 assertions**
on BB 1.13.226 and JVM Clojure 1.12.5, zero failures/errors. Fresh sequential
receipts include child runtime/command identity and independent timestamps;
original equal-duration receipts are retained without performance claims.
Git 2.54.0 (Apple Git-157) and gh 2.102.0 were observed. Git 2.39.0 upstream source
already supports rev-parse --end-of-options; no older Git binary was executed.
Pagination needs gh 2.48.0+ for --slurp. JSON check state comes from buckets even
when native exit is zero. UTF-8 byte-path and inherited Git environment limits
are explicit in AGENT-TOOLS.md. Hosted checks were absent; independent acceptance
review 008 approved that repaired candidate. Its low-note follow-ups have their
own verification at committed 11dfedc: **644 tests / 12,939 assertions** pass on
each runtime, with exact commit-blob correspondence and matching remote head.
Final acceptance and integration are separate; see dogfood/attempts/003/.

## One-shot tasks and persistent REPLs

The October 20 task/scheduling addition uses the same source and native
promise/metadata/thread primitives on both runtimes. Final full suites passed
**659 tests / 13,025 assertions** (historical pre-reconciliation branch evidence) each on Babashka 1.13.226/JVM Clojure 1.12.5;
the synthetic three-issue example completed on each with twelve nested tasks.
Tests exercise dynamic binding conveyance, cancellation, journal serialization,
original provider result retention, scheduler ticks and timer shutdown. This
establishes process-local library behavior, not scheduler recovery or a persistent
service. See [WORKFLOWS.md](WORKFLOWS.md) for the execution contracts.

The [Babashka task runner](https://book.babashka.org/#task-runner) provides
discoverable documented commands in `bb.edn`. A one-shot task loads saved source
and exchanges explicit EDN files with later tasks. Running handles, atoms and
function values cannot be serialized into those files as a continuation of the
runtime. Tasks that launch work must collect it before exiting.

In a persistent Babashka REPL or nREPL, ordinary bindings can retain captured work
definitions, inputs and active handles across evaluations. The same functions
and data can be used there. No server was started/configured by this POC. The existing
workspace JVM nREPL was exercised through Clojure MCP: a narrow shared-helper refresh
preserved an older handle marker and snapshot/cancel roots, cancelled a pre-refresh
synthetic handle, then loaded current duplex code and completed two synthetic turns
with child cleanup. This is bounded REPL compatibility evidence, not a full migration
of older loaded common APIs or general whole-namespace reload safety. Fresh JVM and
Babashka checks cover the same source; no Babashka nREPL server was configured.

The original three live calls remain the only real provider calls. This change
does not claim new live Babashka/provider validation. The original launch syntax remains supported; expanded Claude parameters use
the same shared path. Babashka validation uses real processes running synthetic
fixtures. See CLAUDE-OPTIONS.md for native parameter and transport boundaries.

## Immutable history and product dogfooding — October 20, 2026

The explicit terminal-history store uses the same source on Babashka 1.13.226 and
JVM Clojure 1.12.5. Historical pre-integration full suites each passed **675 tests / 13,209 assertions**;
history contributes 16 tests / 184 assertions. Both local examples passed and
independent publisher processes verified one winner, one collision and a fresh
reader. Hard-link publication was exercised on this local macOS filesystem;
unsupported filesystems, power-loss durability and other OSes are not established.

The user requested actual Clajent product workflows for this slice. Two Codex
implementation/repair turns and two independent Claude review turns ran through
the existing public task/agent APIs (codex-cli 0.163.0, Claude Code 2.1.305).
Eight saved model/host attempts retain workflow hashes, native results locally,
caller checks, rejected candidates and lessons. This is new scoped product
evidence, separate from the older wrapper POC evidence above. There was no
provider/model A/B comparison. See [attempts](../dogfood/attempts/005/README.md)
and [HISTORY.md](HISTORY.md).

Historical pre-integration query checks passed 688 tests / 13,400 assertions, then independent
review found additional edge cases. The repaired bounded-query completion adds
17 tests / 228 assertions over the first history slice; final full BB/JVM
suites each passed **692 tests / 13,437 assertions**, zero failures/errors. Both
examples and the independent publisher-process check passed. Caller-owned Clajent
acceptance queried 28 actual saved agent/workflow records over ten pages and
resumed an identical cursor page in fresh BB and JVM processes. Actual source-byte
boundaries, all-entry bounds, nonmatching corruption and concurrent pagination
were checked. Every page is a bounded full scan, without snapshot isolation.

Three additional Codex implementation/repair turns and two read-only Claude reviews
used the public task adapter. BB/JVM probes independently exposed and verified
a correction to the caller's root-normalization requirement: exact path identity
preserves symlink/`..` semantics shared with publication and lookup. Fourteen further
attempts retain failed contracts/candidates, reviews, reproductions, repairs and
validation. Additional findings covered nested EDN diagnostics, dangling roots
and case-variant names; probes preserve their BB/JVM/filesystem distinctions.
History skill v4 incorporates verified lessons while v1/v2/v3 remain unchanged. No new dependency,
other-platform evidence, provider A/B ranking or main/runtime integration is claimed.

Pre-history workflow-slice evidence, October 21: Babashka 1.13.226 and JVM Clojure
1.12.5 each passed 678 tests / 13,122 assertions, zero failures/errors, after
review-driven journal/cancellation repairs. Both workflow examples passed.
Receipts: `dogfood/attempts/004/006-fixed-verification/`. No hosted checks reported.

October 21 combined-main verification: BB 1.13.226 and JVM Clojure 1.12.5 each
passed **694 tests / 13,306 assertions**, zero failures/errors. Both history
examples passed. Receipts: dogfood/attempts/013/002-verification. No hosted checks.

October 21 full-stack combined candidate: BB 1.13.226 and JVM Clojure 1.12.5 each
passed 711 tests / 13,534 assertions, zero failures/errors; both examples passed.
Current-source real-record reuse and BB/JVM cursor readers passed under 014/004.
No hosted checks reported.
