# Scoped context records and versioned briefs

`clajent.context` stores caller-selected observations and curated brief versions.
It works without a task context on Babashka and JVM Clojure. Every call takes an
explicit store config; requiring the namespace, creating a store and constructing
records/briefs start no work and create no files.

```clojure
(require '[clajent.context :as context])
(def store (context/store {:root "/absolute/caller-owned/context"}))
(def observation
  (context/record {:scope "project/example"
                   :text "A failed publication can still have an observable effect."
                   :source "selected-attempt/lessons.md"
                   :tags ["publication"]
                   :provenance {:run "explicit-run" :revision "selected-revision"}}))
(context/publish! store observation)
(context/read-record store "project/example" (:id observation))
(context/query store {:scope "project/example" :query "\"failed publication\"" :limit 5})
(def selected
  (context/brief {:scope "project/example" :version 1
                  :text "Inspect exact identity before deciding whether to retry."
                  :record-ids [(:id observation)] :provenance {:curated-by "caller"}}))
(context/publish-brief! store selected)
(context/read-brief (context/store store) "project/example" 1)
```

Stored text and provenance are historical source material. The caller interprets
them and explicitly chooses whether/how to supply a particular brief to later
work. No automatic injection, instruction execution, summarizer, discovery,
provider call or trust promotion occurs. A saved record does not establish current
liveness, source truth, ownership or acceptance of an agent's work.

## Data and exact selection

`record` requires `:scope` and nonblank `:text`. Optional `:source` is a nonblank
string when supplied, `:provenance` is a plain map or nil, and `:tags` is a vector
of nonblank strings (default `[]`). Missing source/provenance remain nil. The
library generates only the record UUID and recording time; it does not infer
cwd, agent, session, run, depth or ownership from the environment.

The closed record envelope has `:format :clajent.context.record/v1`, `:id`,
`:scope`, `:text`, `:source`, `:provenance`, `:tags` and UTC `:recorded-at`.
Unicode text and caller-supplied plain provenance are preserved. Unknown fields,
functions, runtime objects and function-bearing metadata are rejected. Publication
also requires strict UTF-8/EDN round-trip equality, not concrete JVM class identity.

Scopes are exact lowercase, alphanumeric-leading segments separated by `/`, with
`._-` allowed inside a segment. Empty segments, `.`, `..`, absolute paths,
backslashes and traversal are invalid. Scope isolation is exact, not a prefix
match. Record IDs are full lowercase hyphenated UUID strings, never prefixes or
paths. Store roots are absolute strings used as supplied; lexical normalization
of symlink/`..` paths could change filesystem meaning and is not performed.

`brief` requires `:scope`, `:text` and a caller-chosen positive integer `:version`
through `Long/MAX_VALUE`. Optional `:record-ids` is a vector of canonical UUIDs
(default `[]`); provenance remains caller-supplied or nil. Its closed envelope
uses `:format :clajent.context.brief/v1`, `:scope`, `:version`, `:text`,
`:record-ids`, `:provenance` and `:recorded-at`. References identify source records;
they are not automatically loaded or proof those records exist. Publishing
version 2 leaves version 1 unchanged. `read-brief` always takes the exact version;
there is no inferred next version, current pointer or latest-version selection.

## Publication and reads

The store has `:root` and `:max-record-bytes`, default 1,048,576 with supported
positive bounds through 16,777,216. Records live at
`<root>/scopes/<scope>/@records/<UUID>.edn`; briefs at
`<root>/scopes/<scope>/@briefs/<version>.edn`. The `@` prefix cannot appear in a
scope segment, so valid nested scopes cannot occupy another scope's kind or
entry paths, including scopes containing `records`, `briefs` or EDN-like names.

Publication validates the envelope, strict Unicode encoding, byte limit and EDN
equality before creating directories or temporary files. It writes and closes a
unique same-directory temporary file, then publishes with a no-replace hard link.
Concurrent publishers have one winner per record ID or brief version; duplicates
raise `:record-exists` or `:brief-exists`, including identical data. There is no
rename fallback, automatic retry or race-prone next-version allocation.

`read-record`/`read-brief` return nil only for an initially missing exact path.
They reject symlinks/nonregular final paths (`:invalid-record-path`), oversized
entries (`:record-too-large`), unsupported formats (`:unsupported-format`),
scope/identity inconsistencies and malformed UTF-8/EDN. Exactly one EDN value is
required; custom/inherited readers are never invoked. Standard EDN UUID/instant
data remain supported. Corruption never becomes a missing result.

The byte limit also bounds actual bytes read if a file grows after stat. Encoding
errors propagate; decode/equality failure before publication is
`:invalid-input` with `:reason :not-roundtrippable`. Native I/O failures remain
explicit. A temporary cleanup failure is suppressed on an existing primary
failure, or reported as `:publication-cleanup-failed` with `:published? true`
after successful publication. Inspect the exact identity before choosing a new
attempt. Native temporary-file permissions are inherited by the final hard link.

These guarantees assume caller-owned local storage with hard-link support. No
fsync/power-loss durability, hostile filesystem protection, multi-record
transaction, depth/CPU bound, service access control or replay is claimed.
Crashes can leave temporary names. Runtime text/provenance may be sensitive;
storage location, payload selection and retention remain caller choices.

## Bounded text queries

`query` requires an exact `:scope` and accepts:

| Option | Default | Supported bound |
| --- | --- | --- |
| `:query` | `""` | String; all words/quoted phrases must match |
| `:limit` | 20 | 1..100 returned full records |
| `:max-entries` | 1000 | 1..10,000 observed direct names |
| `:max-scan-bytes` | 16 MiB | 1..64 MiB actual candidate bytes |

Each term can match text, source or any single tag using locale-independent
lowercase matching. A quoted phrase must fit inside one field; different terms
may match different fields. Quotes delimit phrases even beside a word; there is
no quote-escape language, and unclosed quotes fail. Empty queries list newest records. Ordering compares recording
instants descending, then UUID strings ascending, including equal instants with
different fractional precision. Brief files and other scopes are not scanned.

Every query is a full scan of that scope's direct record directory. All names
count toward the entry budget, including ignored/temporary names. Canonical UUID
`.edn` candidates are validated even when they do not match the query. Case-variant
candidate names fail as `:invalid-record-name`. Results contain eager `:items`
and `:scanned {:entries :records :bytes}`; no cursor or cross-scope discovery is
provided in this slice. Limit truncates the results, never the validation scan.

Budget exhaustion raises `:query-budget-exceeded` with `:budget :entries` or
`:bytes`; per-record size violation takes precedence when the limits coincide.
Candidate failures retain the offending `:id`, scope and cause class. Missing
scopes return zero counts without creating storage. Other filesystem failures
remain errors. Enumeration/byte budgets do not bound filesystem latency, provide
snapshot isolation or protect against hostile entry replacement.

## Synthetic workflow

```sh
bb -m clajent.context-example
clojure -Srepro -M:repl -m clajent.context-example
```

Three ordinary tasks save an observation, publish caller-curated brief version 1,
and reopen/read that exact version in a later phase. The temporary store is
removed afterward. No provider or network call occurs.
