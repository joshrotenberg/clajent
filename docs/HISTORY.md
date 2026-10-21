# Immutable terminal history

`clajent.history` saves existing terminal results at an explicit caller-owned
location. Requiring the namespace, creating a store, and constructing envelopes
do not create files or launch work. Saving is always an explicit `publish!` call.

```clojure
(require '[clajent.history :as history])
(def store (history/store {:root "/absolute/caller-owned/history"}))
(def record (history/agent-record existing-terminal-agent-result))
(history/publish! store record)                  ; returns this exact record
(history/read-record store (:id record))         ; full envelope, or nil if missing
;; For a collected clajent.run result:
(history/publish! store (history/run-record existing-terminal-workflow-result))
```

`store` returns a plain map containing `:root` and `:max-record-bytes`. The root
must be an absolute string; it need not exist yet. The default byte limit is
1,048,576, and supported limits are positive integers through 16,777,216.
Publication creates missing root directories. There is no global/default state
directory, configuration layer, background worker or automatic recording hook.

## Sources and identity

An envelope contains exactly these fields:

```clojure
{:format :clajent.history/v1
 :id "12345678-1234-1234-1234-123456789abc"
 :kind :agent                         ; or :workflow
 :status :completed
 :recorded-at "2026-10-20T17:00:00Z"
 :result original-result}
```

`agent-record` accepts common `clajent.core` results from `:claude` or `:codex`
with terminal status `:completed`, `:failed`, `:cancelled` or `:timed-out`. Its
history ID is the source `:run-id`. A non-nil common `:session` must identify the
same provider and have a nonblank string ID; provider-native session IDs are
retained as supplied and need not be UUIDs.

`run-record` accepts terminal `clajent.run` results with root format
`:clajent/run-v1` and status `:completed`, `:failed` or `:cancelled`. Its history
ID is the source `:id`. Running snapshots and pending wait receipts are rejected.

Both adapters preserve the result map unchanged, including unknown native fields,
provider/session identities, failed child tasks and errors. They check the source
type, identity and terminal status; they do not establish the result's provenance
or independently accept its answer. Host workflow completion can contain failed
provider work. Callers still own assignment checks and acceptance policy.

Envelope status and ID must match the source. IDs must be full, canonical,
lowercase, hyphenated UUID strings. Lookup is exact: prefixes, UUID objects,
uppercase strings and path fragments are invalid. Each record occupies
`<root>/<id>.edn`; the stored ID must match that filename.

All values must be plain EDN. Runtime objects, functions, lazy sequences, records
and runtime/function-bearing metadata are rejected, including nested metadata.
Ordinary data metadata is allowed but is not serialized, following the library's
plain-data encoding convention. Source data fields are preserved without
projection or provider normalization. Serialization ignores REPL print limits.
Admitted plain data must also survive strict UTF-8 encoding and EDN decoding
unchanged under `=` before publication. `java.util.Date` values use the supported
EDN `#inst` literal; `java.time.Instant` is not an EDN literal here. Unreadable
keywords/symbols and numbers whose printed form changes their value are rejected
rather than normalized or coerced.

The read-back guarantee is Clojure `=` equality, not concrete JVM class or
collection implementation identity. Numeric widths can canonicalize (for example
Integer to Long or an exactly representable Float to Double), and sorted
collections can return as ordinary maps/sets without preserving iteration order.
The adapters and successful `publish!` still return the original in-memory value.

## Publication and reading guarantees

Publication writes UTF-8 bytes to a unique temporary file in the destination
directory, closes it, then creates the final name using an atomic hard link.
The final name is never replaced. Concurrent valid publishers for one ID have
exactly one winner; every duplicate, including an identical record, throws an
exception with `:kind :record-exists`. Temporary names are removed on success
and failure. A filesystem that cannot create the required hard link fails
explicitly; there is no rename fallback. Validation, strict encoding, byte size
checks and strict decoding/record validation precede directory or temporary-file
creation. A decoding failure or unequal decoded record throws `ExceptionInfo`
with `:kind :invalid-input` and `:reason :not-roundtrippable`, retaining the
decoding cause when present. Native I/O errors propagate.

Writes and reads enforce the configured limit in UTF-8 bytes. Reads check file
attributes and also bound the actual bytes consumed before decoding, even if a
file grows after the attribute check. Malformed UTF-8 and source strings with
unpaired surrogates fail explicitly rather than substituting characters. Strict
encoding failures propagate `java.nio.charset.CharacterCodingException` before
creating any files; the separate decode/equality failures use the validation
error described above. Decoding requires
exactly one EDN value, with no evaluation, inherited/custom tag readers or trailing
forms; ordinary trailing whitespace and comments are permitted. Standard EDN
UUID and instant data remain supported. Reads revalidate the format, source,
terminal status, envelope consistency and filename identity.

`read-record` returns nil only when the exact path is missing (including a missing
root). Exact lookup follows the filesystem's own case rules, so a lowercase
ID may resolve a differently cased entry on a case-insensitive filesystem;
`query` detects and rejects noncanonical directory-entry spellings.
Non-regular final paths and symlinks, including dangling symlinks, fail
with `:kind :invalid-record-path`. Oversized reads/writes fail with
`:kind :record-too-large`; unsupported history/workflow versions fail with
`:kind :unsupported-format`. Invalid inputs/schema raise validation errors;
malformed EDN and filesystem failures remain explicit exceptions. Corruption
is never treated as absence.

These guarantees assume a caller-owned local filesystem. They do not provide
fsync/power-loss durability, hostile multi-user filesystem protection, or a
transaction across several records. External edits/removals remain possible;
an I/O failure requires inspection rather than an automatic retry. A process
crash can leave temporary names; ordinary API completion cleans them up.
Aggregation, retention, replay, scheduler restoration and execution recovery are
outside this slice.

## Bounded queries

`query` returns an eager plain map with summaries, a continuation cursor or nil,
and actual scan counts. Full payloads remain available through `read-record`.

```clojure
(history/query store) ; defaults, no filters
(def options {:kind :agent :provider :codex :status :completed
              :session {:provider :codex :id "native-session-id"}
              :since "2026-10-20T00:00:00Z" :until "2026-10-21T00:00:00Z"
              :limit 10 :max-entries 1000 :max-scan-bytes 16777216})
(def page (history/query store options))
;; {:items [{:id "..." :kind :agent :status :completed :recorded-at "..."
;;           :provider :codex :session {:provider :codex :id "native-session-id"}}]
;;  :next-cursor cursor-or-nil
;;  :scanned {:entries 42 :records 40 :bytes 120000}}
(when-let [cursor (:next-cursor page)]
  (history/query store (assoc options :cursor cursor :limit 20)))
```

Workflow summaries have exactly `:id`, `:kind`, `:status`, `:recorded-at`.
Agent summaries additionally have `:provider` and `:session`; session is nil when
absent, otherwise exactly `{:provider p :id native-id}`. Result bodies and other
session fields are excluded. Stored `:recorded-at` spelling is preserved.

Options are closed; unknown keys, supplied nils, runtime objects and executable
metadata are invalid. All options and cursor fields are validated before any
filesystem access. The only supported options are:

| Option | Default | Valid values |
| --- | --- | --- |
| `:limit` | 20 | Integer 1..100 |
| `:max-entries` | 1,000 | Integer 1..10,000 |
| `:max-scan-bytes` | 16,777,216 | Integer 1..67,108,864 |
| `:kind` | No condition | `:agent`, `:workflow` |
| `:status` | No condition | `:completed`, `:failed`, `:cancelled`, `:timed-out` |
| `:provider` | No condition | `:claude`, `:codex` |
| `:session` | No condition | Exact map `{:provider :claude\|:codex :id nonblank-string}` |
| `:since`, `:until` | No condition | Inclusive UTC instant strings ending in `Z` |
| `:cursor` | Start of results | Cursor returned by `query` |

Filters AND together. Provider/session filters match agent records only, with
exact provider/native ID equality. Contradictory valid filters yield no matches.
When both times are supplied, `:since` must be no later than `:until`.

Ordering is recorded-at **instant descending**, then canonical UUID **ascending**,
including ID ties between different fractional spellings of the same instant.
Each cursor is plain EDN and may be EDN-roundtripped:

```clojure
{:format :clajent.history.cursor/v1
 :store {:root "/absolute/caller-owned/link/../history" :max-record-bytes 1048576}
 :filters {:kind :agent :since "2026-10-20T00:00:00Z"}
 :after {:recorded-at "2026-10-20T17:00:00Z"
         :id "12345678-1234-1234-1234-123456789abc"}}
```

Cursor fields are closed and required. Cursor times and time filters must use
canonical `java.time.Instant` UTC spelling; request time filters are canonicalized
automatically. Store identity is the exact validated configuration: the original
`:root` string and the configured `:max-record-bytes`. Query enumerates using that
same root as publication and `read-record`. A different root string requires a
fresh query, even if it is an alias for the same directory. No implicit lexical
normalization, canonicalization or realpath resolution occurs: `symlink/../history`
can address a different directory from its lexically normalized path. Input and
cursor validation neither read the filesystem nor create directories.
The cursor must match the store configuration and the request's filters. Limit
and scan budgets may change between pages. Invalid or mismatched cursors raise
`:invalid-input`; unsupported cursor
formats raise `:unsupported-format`. Cursors have no checksum or security claim.

A next cursor exists **only when another matching item exists**, and continues
strictly after the timestamp-descending/ID-ascending anchor. Every page performs
a fresh full scan. New records ahead of the anchor are excluded from later pages;
records published behind it may appear. External edits and removals can change
later pages. There is no snapshot isolation or cross-page transaction.

Queries use a closable DirectoryStream over direct root entries, never recurse,
and count every name, including unrelated files, directories and temporary names.
At most `max-entries + 1` entries are observed to detect overflow. Only after
enumeration finishes within budget, full UUID filenames are checked
case-insensitively, including extension case. Any spelling other than exact
lowercase `<UUID>.edn` throws `ExceptionInfo` with `:kind :invalid-record-name`,
`:id` containing the lowercase UUID and `:name` containing the actual enumerated
filename. Name checks precede all record reads and use lowercase UUID order,
then actual filename order to break ties. This makes error selection deterministic
even with several invalid names. Entry-budget overflow takes precedence over
name errors; name errors take precedence over record-read and byte-budget errors.
No names are renamed or deduplicated. Unrelated names are ignored after being
counted. Canonical candidates are read in UUID order, so directory iteration
order cannot change byte-budget or record-error order. Each is read and strictly
validated even when filters or the cursor would exclude it. A complete scan is
required even with `:limit 1` or no matches; there is no partial-scan cursor.

Aggregate actual UTF-8 source bytes are bounded by `:max-scan-bytes`, with at most
one lookahead byte. Allowed trailing whitespace/comments count toward that limit;
reserialized size is irrelevant. Reads also retain `:max-record-bytes` checks and
stay bounded if a file grows after stat. Entry/aggregate-byte overflow throws
`:kind :query-budget-exceeded` with `:budget :entries` or `:bytes`, never a partial
page. Per-record overflow remains `:record-too-large` (including when both byte
limits coincide). Any corrupt, unsupported, symlink or nonregular canonical path
fails explicitly with its `:id`, retaining the underlying cause and classification
(`:cause-class` identifies its underlying class). This wrapping also covers
`StackOverflowError`, including failures from deeply nested EDN; it does not
catch other JVM errors such as `OutOfMemoryError` or `ThreadDeath`. Publication
and exact-read error handling are unchanged. A candidate disappearing after
enumeration also fails explicitly; it is not silently omitted.

A root whose directory cannot be opened because of `NoSuchFileException` returns
`{:items [] :next-cursor nil :scanned {:entries 0 :records 0 :bytes 0}}` without
creating it. This includes absent roots, absent ancestors and dangling symlinks
in either the final root component or an ancestor, consistent with `read-record`
returning nil through these roots. No extra normalization or path resolution is
performed. Not-directory, access and other I/O failures remain errors.
Successful counts report all observed direct entries, successfully
read canonical records, and their actual source bytes.

This small implementation trades repeated bounded full scans and in-memory
summary sorting for having no index, daemon or newest-first filesystem assumption.
Budgets bound library enumeration, consumed bytes and retained data, not wall-clock
filesystem latency. Large stores require explicit budgets within the caps or a
separate future storage design.

## Runnable local example

The example uses a synthetic agent result, an actual completed workflow with
named tasks, and a temporary explicit store. It saves and rereads both results,
reopens the store independently, queries filtered summaries and two cursor pages,
and removes its temporary directory afterward.
No provider or network call occurs. Its namespace is `clajent.history-example`,
with a distinct source path so it cannot shadow the library on either classpath.

```sh
bb -m clajent.history-example
clojure -Srepro -M:repl -m clajent.history-example
```

Focused checks can be run without changing or invoking the broad test runner:

```sh
bb -e '(require (quote clajent.history-test)) (let [r (clojure.test/run-tests (quote clajent.history-test))] (System/exit (if (zero? (+ (:fail r) (:error r))) 0 1)))'
clojure -Srepro -Sdeps '{:paths ["src" "test" "examples"]}' -M -e '(require (quote clajent.history-test)) (let [r (clojure.test/run-tests (quote clajent.history-test))] (System/exit (if (zero? (+ (:fail r) (:error r))) 0 1)))'
```

October 21 combined-main verification: BB 1.13.226 and JVM Clojure 1.12.5 each
passed **694 tests / 13,306 assertions**, zero failures/errors. Both history
examples passed. Receipts: dogfood/attempts/013/002-verification. No hosted checks.

A temporary-file cleanup failure may occur after the final hard link has already
been published, or may mask an earlier publication error. On any such I/O error,
inspect the exact ID with read-record before deciding on a new attempt; never
infer absence or blindly replay. Temporary files use JDK defaults and the final hard link inherits their
permissions. The retained macOS probe observed owner read/write only (0600);
permissions are not a portable sharing contract. Callers own filesystem access policy. Deeply nested values can
be expensive to validate and may raise StackOverflowError; record byte limits do
not establish a nesting-depth or validation-time bound.

October 21 full-stack candidate: BB/JVM each passed **711 tests / 13,534
assertions**, zero failures/errors, and both history examples passed. New actual
query reuse imported 28 saved records over ten pages and passed fresh-process
cursor, exact-budget, nonmatching-corruption and newer-publication checks.
See dogfood/attempts/014/002-verification and 014/004-real-history-reuse.
