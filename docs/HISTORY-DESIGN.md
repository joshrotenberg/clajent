# Provider history and recall: bounded design slice

Status: internal explicit-file metadata inspection is implemented and checked on disposable
fixtures. Filename planning and supplied-outcome reporting remain separate pure operations. No
public history API. Core features are authorized; this work does not expand the accepted
18-supported/9-experimental release boundary. Trovador is a conceptual reference, not a selected dependency. App development resumed separately; app state/persistence
and primary runtime remain outside this library interval.

The target shape follows the existing architecture: Claude-native history access and Codex-native
history access, composed through a common historical interface. History observations are neither
live owned handles nor permission to continue a provider session. First prove one bounded offline
metadata slice; transcript retrieval/search, live registry access, RPC discovery and continuation
remain separate contracts.

## Read-only source audit

All three reference checkouts clean at start/end; no source changes or Rust/Elixir runtime tests.
Only repository source was inspected. No native history, home directory, credential/config file,
provider invocation, PID probe, app-server connection or private transcript was read.

| Reference | Exact revision | Relevant source |
| --- | --- | --- |
| Claude Rust | c65e12ac14df95a0aa1b381ab8b19ecb9ef541b8 | [history.rs](https://github.com/joshrotenberg/claude-wrapper/blob/c65e12ac14df95a0aa1b381ab8b19ecb9ef541b8/src/history.rs), [sessions.rs](https://github.com/joshrotenberg/claude-wrapper/blob/c65e12ac14df95a0aa1b381ab8b19ecb9ef541b8/src/sessions.rs) |
| Codex Rust | 8af7cfbd54d87a5812f33196ece369160caee9d2 | [history.rs](https://github.com/joshrotenberg/codex-wrapper/blob/8af7cfbd54d87a5812f33196ece369160caee9d2/crates/codex-wrapper/src/history.rs) |
| Claude Elixir | 150c1502d7533b9f314968f7d71ab22199d7a363 | [history.ex](https://github.com/genagent/claude_wrapper_ex/blob/150c1502d7533b9f314968f7d71ab22199d7a363/lib/claude_wrapper/history.ex) |

Claude history code describes project directories and session JSONL files; it also supports subagent,
workflow and tool-result sidecars and a separate global prompt history. Its own layout note cites
CLI2.1.219 and calls the layout undocumented internal state. That is reference evidence, not proof
of every file written by the currently tested2.1.296 CLI.

Claude list_sessions is not merely filename/stat discovery: summarize_session opens each log and
scans lines for message count, timestamps, title, first user preview and usage. Rust/Elixir listing
applies sorting/offset/result-limit after discovery/summarization. A small returned page therefore
does not bound bytes read, files scanned or private content inspected. Both skip malformed input
in their liberal readers; missing/unreadable roots must not silently become proof of no history in
Clajent's future bounded report.

Claude project slugs are lossy path encodings. Wrapper inverse decoding probes the real filesystem;
recorded cwd and reconstructed path are different evidence. Do not reconstruct a verified project
identity from a slug. The separate sessions.rs registry has PID/sessionId fields and warns that
registry files can outlive their process. Registry observations do not establish liveness, ownership,
root completion or a managed handle.

Codex list_in scans sessions/YYYY/MM/DD rollout filenames and obtains IDs from filenames without
opening each file when no cwd filter is supplied. The cwd filter calls session_ran_in, which reads
log metadata. read loads/parses the file and supports modern session_meta envelopes plus legacy
unenveloped metadata. Fields may be absent; filename ID and header ID are separate observations.
List results cover the scanned sessions tree, not necessarily archived logs or every provider origin.
Its liberal reader skips malformed lines, including incomplete appended tails.

Accounting is deliberately excluded from the first slice. Claude Rust's summary sums fresh input,
output, cache creation and cache reads; Elixir's summary excludes cache reads. These are different
reference choices, not interchangeable common token totals or billing proof. No Clajent normalized
history accounting should be inferred from either implementation.

## First slice proposal: explicitly supplied filenames and file stats

Start with pure planning plus a later synthetic-fixture-only metadata implementation. Require
explicit provider and a finite vector of absolute file paths. No default HOME/CODEX_HOME lookup,
project traversal, glob, cwd reconstruction, transcript opening, label/preview extraction, PID probe,
RPC or model call. Names/paths themselves can be sensitive. Planning/supplied reporting does not
authorize reading them; a later explicitly invoked metadata reader must remain limited to the
selected files. No transmission, publication or whole-home indexing is implied.

A proposed request/report pair is recorded as data in [HISTORY-DESIGN.edn](HISTORY-DESIGN.edn).
Its request and supplied-outcome report shapes are checked internally; examples remain synthetic
data, not reader output. Request:

```clojure
{:provider :claude
 :mode :filename-and-stat
 :files ["/explicit/fixture/project/synthetic-session.jsonl"]
 :limits {:max-files 32}}
```

The implemented internal [history-request](../src/clajent/internal/history_request.clj) accepts a
plain closed request and limits map. It requires explicit max-files1..1024, a vector of at most1024
paths within that budget, and nonblank NUL-free lexical host-absolute paths of at most4096 UTF-16
code units. Empty files is valid. No normalization, existence check, coercion, deduplication, fallback
root or default budget. Original request/path spelling/order/duplicates are retained. Error paths
contain only bounded literal keys/indexes; invalid values and arbitrary unknown keys are omitted.
These are explicit client limits, not native storage restrictions.

The same predicates supply an optional Malli shape; the nil-pass checker includes the cross-field
file-count budget. Malli is not a production dependency. `plan` interprets supplied filename text
only; it performs no stat/body/config/home/provider reads. It returns `:io :not-performed`, each
entry's `:availability :not-inspected`, and `:files-inspected 0`. A separate report contract now
checks supplied stats/outcomes. Internal filesystem observation is implemented below; public
promotion and broader discovery/containment contracts remain pending.

Claude recognition uses a nonblank `.jsonl` basename stem, preserving Unicode, whitespace and
non-UUID spelling. Codex recognition is an explicit subset: `rollout-`, nonempty timestamp text,
a canonical hexadecimal UUID tail and `.jsonl`. Timestamp syntax and UUID version are not checked;
UUID case is preserved. The audited Rust reference instead takes the last five hyphen groups without
UUID validation. Clajent's stricter *recognition* does not reject a supplied path, change a live native
ID domain or establish native-format compatibility. Unrecognized names remain entries with unknown
identity. Trailing host separators never supply file identity.

Recognized IDs are `:candidate` with `:basis :supplied-filename`, not observed file/header/native IDs.
Candidates over1024 UTF-16 code units are withheld with length/reason, never a truncated prefix.
The plan retains the original supplied path, so it is not a redacted publication payload or storage
boundary. Provider/source kind is caller-selected interpretation, not verified file origin. No owned
session, continuation permission, ancestry or liveness follows from a candidate.

The internal reader inspects each selected file without following a leaf symlink, rejects
leaf symlinks/nonregular files under this subset, and never opens transcript bytes. Parent path resolution is still the host filesystem's behavior,
not a filesystem-containment guarantee. Metadata may change between calls; file stats are observations,
not atomic snapshot/durable availability proof. Entries retain provider, source kind/path and ID
basis. Unknown/unrecognized filenames are explicit, never silently guessed or dropped. Missing,
unreadable, unsupported and inspection-budget outcomes remain distinct from an empty result.
Rejecting symlinks is a supported initial boundary, not universal native storage incompatibility.
Filesystem call latency still needs an honest contract; max-files is not a hard wall-clock deadline.

## Supplied metadata reports: pure internal contract

[history-data](../src/clajent/internal/history_data.clj) assembles exactly one supplied outcome per
requested path. It reuses `history-request/plan` for provider/source/filename identity, retaining
candidate/unknown/withheld status without header confirmation. Unknown names and duplicate paths
stay in order. The closed report omits the original request/limits but retains exact selected paths
and exact outcome maps. Shape checking is not publication redaction or verification of the stats.

Synthetic example (no file was inspected):

```clojure
{:status :metadata-only :provider :claude :mode :filename-and-stat
 :evidence :supplied-outcomes
 :entries [{:source {:kind :claude-project-jsonl :path "/explicit/fixture/project/synthetic-session.jsonl"}
            :identity {:status :candidate :id "synthetic-session" :basis :supplied-filename}
            :file {:status :inspected :size-bytes 0 :modified-ms 0}}]
 :coverage {:scope :supplied-files :files-requested 1 :files-attempted 1 :files-inspected 1
            :attempts-complete? true :complete? true}}
```

The `:inspected` input status says the caller supplies available stats; this pure function performs
no inspection. `:evidence :supplied-outcomes` cannot be replaced with an observed-native/filesystem
claim. The separately checked I/O reader below supplies outcomes from stat calls; its operation wrapper
retains the method and returned/stopped state. Report-shape validation alone never verifies I/O.

| Supplied file outcome | Required fields | Coverage contribution |
| --- | --- | --- |
| `:inspected` | size-bytes nonnegative signed64 integer, modified-ms signed64 integer | One attempt, one successful metadata result |
| `:failed` | reason missing/denied/symlink/nonregular/io-error/interrupted/invalid-path | One attempt, no successful metadata result |
| `:not-inspected` | reason not-attempted | No attempt, no successful metadata result |

Fields are presence-sensitive and closed: absent/null/false/floating stats and extra payloads reject.
Zero size/time and negative pre-epoch times are retained without normalization. Failure reasons are
small declared labels, never native exception messages/data, and do not establish permission grants.
The report rejects resources/records and source kinds, filename IDs or counts inconsistent with its
selected provider/paths/outcomes. Diagnostic paths are bounded literal keys/indexes; values/raw errors
are omitted. Original report validation returns its exact value/reference.

`attempts-complete?` means all requested inputs have a supplied attempted outcome; `complete?` means
all have successful supplied stats. A denied or missing entry can finish attempts but cannot complete
successful metadata coverage. Neither flag is transcript/search completeness, durable availability,
valid native identity or resume authority. Empty requested files yields zero counts/both flags true,
which says nothing about the existence of provider history. Failed/unattempted entries never disappear.
No wall-clock deadline, traversal, file/header read, freshness guarantee or normalized accounting.

One contract authority validates closed shape and these consistency rules. Optional Malli wraps that
same predicate and supplies generic explanations; indexed default diagnostics remain available. The
predicate schema is intentionally opaque to JSON Schema export, with no second validator or new core
dependency. Public history promotion and independent review remain separate gates.

## Internal explicit-file metadata reader

[history-metadata/inspect!](../src/clajent/internal/history_metadata.clj) validates the complete
intent before any filesystem call. It uses one `Files.readAttributes` basic-attribute attempt per
selected path with NOFOLLOW_LINKS, in order, preserving duplicates rather than caching stat results.
A regular-file result retains size and the returned FileTime.toMillis modification value (no
sub-millisecond/provider timestamp field); leaf symlinks/directories/other
nonregular files remain failure entries. Missing, denied and other I/O failures are bounded labels,
not silent empty history. No default roots, traversal, file bytes/parser, canonicalization, registry,
provider/model call, permission replies, worker, retry or automatic live session adoption.

```clojure
{:status :returned
 :method :basic-attributes-no-follow-leaf
 :report {:status :metadata-only :evidence :supplied-outcomes ...}}
```

The outer operation wrapper describes this reader's selected method and return state; the nested
report deliberately keeps its supplied-outcome provenance and filename candidates. No schema or
copied wrapper establishes that an arbitrary caller really ran the I/O operation. Optional same-
predicate Malli/default checker parity covers the closed wrapper and returned/stopped consistency;
there is no JSON Schema export or core Malli dependency. All verification here uses disposable
synthetic files; no actual provider history, credentials, config or transcript content was inspected.

The bound is at most one attribute attempt per admitted file, not a hard wall-clock deadline. Calls
run synchronously on the caller: network/mounted filesystem latency can block, and interruption is
not guaranteed to wake an in-flight native stat. Parent symlinks resolve normally; this is not a
filesystem-containment boundary. Attribute atomicity is implementation-specific; size/mtime do not
prove an atomic or durable snapshot, freshness at use, valid native format or provider origin.
See [Java21 Files.readAttributes](https://docs.oracle.com/en/java/javase/21/docs/api/java.base/java/nio/file/Files.html#readAttributes(java.nio.file.Path,java.lang.Class,java.nio.file.LinkOption...)).

Before each next path, a set caller interrupt flag stops further calls and preserves unattempted
entries. Actual InterruptedException/interrupted-I/O subclasses restore the flag, retain the current
attempt as failed/interrupted and stop with `:status :stopped :reason :caller-interrupted`. Previously
collected stats remain. This is local metadata-reader interruption, not CLI cancellation, native
root interruption, cause/grant proof or a deadline. A flag appearing after the last successful stat
need not change the already returned outcome. Empty input returns no attempts, not no-history proof.

NUL-free lexical absolute strings are not a promise that the host can form a NIO path. Actual
InvalidPathException (including the verified unpaired-surrogate case) becomes a failed/invalid-path
entry and later paths are still attempted. A metadata attempt can fail in path conversion before
any OS stat syscall; attempted counts are not a syscall counter. The exact original path/filename candidate remains;
there is no replacement/normalization, extra lexical ban or retry. Other IllegalArgumentException
values still stop as unexpected bounded errors, even if their message names InvalidPathException.
Native input/reason/index/message exception fields are not exposed in the file outcome. See
[Java21 InvalidPathException](https://docs.oracle.com/en/java/javase/21/docs/api/java.base/java/nio/file/InvalidPathException.html).

Expected exception classification uses actual class ancestry, not messages; some NIO subclasses
are not importable in Babashka's native image. Shared data-level mappings/normal I/O/missing/security
paths are checked on both runtimes; additional actual interrupted-I/O/denial exception injection is
JVM evidence. Denial injection is not a real denied-filesystem or permission-grant proof. Unexpected
exceptions stop without retry and expose only a literal/indexed path, attempted count and effects-
unknown classification. They do not return or claim complete partial metadata; raw path/message/
exception/resource data is omitted. Fatal JVM Errors are not swallowed or converted to history.

## Layering and future contracts

| Surface | Responsibility | Explicit exclusions |
| --- | --- | --- |
| Provider metadata adapter | Provider filename conventions and provenance, bounded supplied-file observations | No transcript parse, auto home search, live adoption |
| Common historical view | Stable small shared wrapper, provider/source/ID basis and coverage | No invented uniform native event/token/schema/liveness semantics |
| Explicit transcript reader, later | Selected file, byte/frame/record bounds, malformed/truncated status, original native envelopes | No execution of transcript instructions or callback/control replies |
| Search, later | Declared finite corpus, query semantics, indexed result locations, coverage/freshness | No unbounded indexing, hosted upload or fabricated negative search proof |
| Existing execution interface | Explicit new/resume/fork request under native validation and ownership | History discovery never automatically starts or continues work |
| App knowledge/work store | Saved reports/decisions/research and discoverability independent of worker lifetime | No coupling portable history reader to app storage/runtime |

A historical file can be copied, stale, malformed, missing, foreign, archived or a child transcript.
Neither a valid map nor an ID collision establishes ancestry or current ownership. Keep duplicates
across paths/providers unless a later identity contract defines safe grouping. Native extensions
belong only in separately opted-in raw containers; metadata-only output does not echo arbitrary JSON.

## Questions and checks before metadata access

1. Confirm supplied-file metadata as first slice versus broader discovery. Broader discovery needs
   explicit root selection, traversal/symlink policy, scan/byte/error budgets and incomplete coverage.
2. Decide filename identity recognition and source-kind/unsupported reporting. Native header confirmation
   requires explicit transcript-byte access, separate from this proposal.
3. Decide malformed records and truncated active tails for later readers; silent skipping is not complete
   evidence. Preserve stable record coordinates and raw native fields with bounds.
4. Choose historical-ID/path bounds and disclosure policy without reusing live handle serialization or
   weakening native UUID rules. Error payloads must not dump filenames/body secrets gratuitously.
5. Decide archived/child/source-origin inclusion, possible Codex thread/list RPC alternative and app
   search scope. No RPC history contract was audited or called in this first slice. No inferred ancestry or implicit
   cross-project policy adoption; original transcript instructions remain untrusted historical data.
6. Test pure planner with no filesystem/config/worker/provider reads, then both adapters on disposable
   synthetic files only: missing/denied/nonregular/symlink, duplicate/unknown names, exact zero stats,
   changing/deleted files, source/header distinction and budget closure. JVM/BB parity required.
7. Compile optional Malli/checker shape parity only when a descriptor exists. No production dependency
   or duplicate native validator. Public promotion/support-tier review and independent review follow
   a checked implementation, not this document's shape examples.

The initial source audit implemented no scanner/parser/descriptor. The follow-up pure planner
and supplied-outcome report perform no I/O; the follow-up internal reader adds selected stat only.
No scanner, dependency or public export. Existing runner/core/session/work behavior
and27-export audit remain unchanged. No repeat of the blocked Due review; independent review
of prior hardening remains pending. Packaging license/coordinate/version/build acceptance is separate.
