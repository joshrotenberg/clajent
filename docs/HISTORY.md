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
root). Non-regular final paths and symlinks, including dangling symlinks, fail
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
History listing, filtering, aggregation, retention, replay, scheduler restoration
and execution recovery are outside this slice.

## Runnable local example

The example uses a synthetic agent result, an actual completed workflow with
named tasks, and a temporary explicit store. It saves and rereads both results,
reopens the store independently, and removes its temporary directory afterward.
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
