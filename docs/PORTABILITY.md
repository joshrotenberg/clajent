# JVM and Babashka compatibility

Portability is now a design target, replacing the original "Babashka later"
position. Requests, results, events, work definitions and public functions have
the same API in both runtimes. The implementation uses the same source files,
parser and execution path; no reader conditionals or runtime-specific adapter
have been needed.

## Concrete findings

Tested environment: JVM Clojure 1.12.5
on JDK 21, and Babashka 1.13.225 (build
`bc4a20d114ab369ee1acaeaee31ef791e61cd1b1`, reporting Clojure 1.12.6-SCI and
Substrate VM Java 25.0.4). `bb.edn` sets the tested baseline to 1.13.225; earlier
versions have not been tested. These are local macOS checks, not a claim about
every OS or future runtime version.

| Concern | Finding and decision |
| --- | --- |
| Dependencies | Babashka includes data.json 2.5.2. JVM now pins 2.5.2 too. No additional dependency is needed for Babashka. http-kit is covered under [HTTP](#http). |
| Custom handles | The original `deftype Turn` failed on `IBlockingDeref`; combining the three interfaces with `reify` also failed. Native promises support metadata and all required deref/pending behavior on both runtimes. |
| Per-run state | A native promise with private per-handle metadata carries state, control and lock. No global run registry or replacement public protocol. |
| Process APIs | ProcessBuilder, UTF-8 streams, direct-child termination, Files/Path temp artifacts and daemon Threads work in the tested Babashka. A direct descendant-enumeration probe was denied by the local sandbox (`Operation not permitted (sysctl failed)`); process-tree cleanup remains best effort and unverified here. |
| Observer dispatch | Shared ArrayBlockingQueue offer/poll/clear, one daemon observer, bounded delivery grace, blocked-callback/flood/cancel and stable final facts passed both runtimes. The 64-entry bound counts events rather than bytes. |
| Stop policy / visibility | Provider turns: SIGINT (through `kill -INT`) with a 2,000 ms default grace, a second descendant listing, then Process.destroy with 500 ms grace and forced escalation. Owned stdio sessions skip SIGINT and start at Process.destroy. Process.pid and frozen terminal process/elapsed facts pass JVM and Babashka macOS fixtures. Normal termination reaches a Python SIGTERM handler here; other platforms are unverified. |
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
See TOOLBOX.md for task commands and [LIVE-TESTS.md](LIVE-TESTS.md) for the
opt-in checks that do launch providers.

## Git and GitHub helpers

`clajent.git` and `clajent.gh` use the same source and existing dependencies on
both runtimes. Explicit cwd validation, literal argv/environment, NUL-delimited
Git paths/history, strict GitHub JSON, check-status handling and native errors
are covered by real local Git and synthetic gh tests on both runtimes. The helpers
are synchronous and do not add a timeout, output-size bound or process-tree
supervision contract. Pagination needs gh 2.48.0+ for `--slurp`. UTF-8 byte-path
and inherited Git environment limits are explicit in [AGENT-TOOLS.md](AGENT-TOOLS.md).

## HTTP

`clajent.http` ([HTTP.md](HTTP.md)) uses http-kit, which Babashka bundles as
`org.httpkit.client` and `org.httpkit.server`. It was chosen over
babashka.http-client, which Babashka also bundles, because it brings a server
as well as a client: `cj mcp` over Streamable HTTP and dashboards need one. The
address guard and byte caps are clajent's own code, and JSON stays on
`clajent.internal.strict-json`.

`clajent.http` needs Babashka 1.13.229 or later, the version it was tested on.
That release bundles http-kit 2.9.0-beta4 (its stack traces match that
release's source line for line), and `deps.edn` pins the same version for the
JVM. Earlier Babashka releases have not been tested.

Findings in Babashka 1.13.229 that shaped the code:

- http-kit's client calls its address finder on the thread that starts the
  request, so a dynamic binding hands it the address the guard checked. A
  Clojure function works as `:address-finder` because http-kit's own compiled
  `reify` wraps it.
- `reify` of `org.httpkit.client.IFilter` is not available, and http-kit's
  `max-body-filter` aborts the connection and delivers no status, headers or
  body. A body whose bytes on the wire pass the cap therefore throws
  `:too-large`; only a gzip body, which clajent decodes itself, can come back
  as a truncated prefix.
- `org.httpkit.client.TimeoutException` and `AbortException` do not resolve as
  classes, so errors are matched by class name.
- `InetAddress` predicates such as `isSiteLocalAddress` fail without a type
  hint (no reflection registration), and the JDK predicates miss ranges such
  as 100.64/10 and fc00::/7, so addresses are classified from their bytes.
- http-kit sends string bodies as UTF-8 whatever the Content-Type says, so
  clajent encodes request and response bodies in the declared charset itself.

The tests run local http-kit servers on 127.0.0.1 with the guard's opt-outs;
guard tests use IP literals and `localhost`, so no test contacts the network.
TLS is not exercised by the suite.

## One-shot tasks and persistent REPLs

Tasks and scheduling use the same source and native promise/metadata/thread
primitives on both runtimes. Tests exercise dynamic binding conveyance,
cancellation, journal serialization, original provider result retention,
scheduler ticks and timer shutdown. This establishes process-local library
behavior, not a persistent service. See [WORKFLOWS.md](WORKFLOWS.md) for the
execution contracts and [RECOVERY.md](RECOVERY.md) for scheduler restoration.

The [Babashka task runner](https://book.babashka.org/#task-runner) provides
discoverable documented commands in `bb.edn`. A one-shot task loads saved source
and exchanges explicit EDN files with later tasks. Running handles, atoms and
function values cannot be serialized into those files as a continuation of the
runtime. Tasks that launch work must collect it before exiting.

In a persistent Babashka REPL or nREPL, ordinary bindings can retain captured work
definitions, inputs and active handles across evaluations. The same functions
and data can be used there. A JVM nREPL refresh of shared helpers has been checked
to preserve older handles and complete new synthetic turns with child cleanup;
this is not a guarantee of general whole-namespace reload safety. `cj nrepl`
starts a Babashka nREPL server, or with `--jvm` a JVM one; on the JVM it adds
the user and project source roots to the class loader of the thread that
starts the server, which the server's session threads inherit.

Expanded Claude parameters use the same shared launch path on both runtimes.
Babashka validation uses real processes running synthetic fixtures. See
CLAUDE-OPTIONS.md for native parameter and transport boundaries.

## History store

The explicit terminal-history store uses the same source on both runtimes.
Independent publisher processes are tested to produce one winner, one collision
and a fresh reader. Hard-link publication has been exercised on a local macOS
filesystem; unsupported filesystems, power-loss durability and other OSes are not
established. Every query page is a bounded full scan, without snapshot isolation.
Exact path identity preserves symlink and `..` semantics shared with publication
and lookup. See [HISTORY.md](HISTORY.md).
