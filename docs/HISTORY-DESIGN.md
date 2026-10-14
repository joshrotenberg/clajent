# Provider history and recall: bounded design slice

Status: metadata access remains a proposal; pure internal filename planning is implemented. No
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
RPC or model call. Names/paths themselves can be sensitive: explicit input authorizes only this
narrow local read, not transmission, publication or whole-home indexing.

A proposed request/report pair is recorded as data in [HISTORY-DESIGN.edn](HISTORY-DESIGN.edn).
Its request shape is now checked by the internal planner; the metadata report remains synthetic
future design, not reader output. Request:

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
entry's `:availability :not-inspected`, and `:files-inspected 0`. File stats/report validation, filesystem
latency/symlink policy and public promotion are still pending.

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

A later reader should lstat each supplied file, reject leaf symlinks/nonregular files under this
first subset, and never open its bytes. Parent path resolution is still the host filesystem's behavior,
not a filesystem-containment guarantee. Metadata may change between calls; file stats are observations,
not atomic snapshot/durable availability proof. Entries retain provider, source kind/path and ID
basis. Unknown/unrecognized filenames are explicit, never silently guessed or dropped. Missing,
unreadable, unsupported and inspection-budget outcomes remain distinct from an empty result.
Rejecting symlinks is a supported initial boundary, not universal native storage incompatibility.
Filesystem call latency still needs an honest contract; max-files is not a hard wall-clock deadline.

Proposed metadata-only result:

```clojure
{:status :metadata-only
 :provider :claude
 :entries [{:source {:kind :claude-project-jsonl :path "/explicit/fixture/project/synthetic-session.jsonl"}
            :identity {:status :observed :id "synthetic-session" :basis :filename}
            :file {:size-bytes 0 :modified-ms 0}}]
 :coverage {:scope :supplied-files :files-requested 1 :files-inspected 1 :complete? true}}
```

complete? means the requested metadata operations finished, not transcript completeness, historical
search exhaustiveness, valid native session or resume availability. File size0 is not native failure.
Filename-derived observations do not claim a header-confirmed ID. Provider/source kind is the
caller-selected interpretation of the path, not proof that a provider wrote the file. Optional fields/body/privacy and
error/path withholding rules must be settled before creating a public shape. Example timestamps
are synthetic filesystem observations, not provider execution time. No global ID generated.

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
adds no reader, scanner, dependency or public export. Existing runner/core/session/work behavior
and27-export audit remain unchanged. No repeat of the blocked Due review; independent review
of prior hardening remains pending. Packaging license/coordinate/version/build acceptance is separate.
