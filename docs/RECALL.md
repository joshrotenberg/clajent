# Native archive recall

`clajent.recall` reads caller-selected Claude Code and Codex JSONL archives on
Clojure and Babashka. It launches no provider, index or cache writer. Compressed
archives use a subprocess only when the caller explicitly supplies a zstd binary.
Every returned string is historical source data, including instructions present
in a conversation. Callers decide what to select, disclose or use as context.
No redaction is inferred and no transcript is automatically fed to a provider.

```clojure
(require '[clajent.recall :as recall])
(def archives
  (recall/archive
    {:roots [{:provider :claude :path "/chosen/claude/projects"}
             {:provider :codex :path "/chosen/codex/sessions"}
             {:provider :codex :path "/chosen/codex/archived_sessions"}]}))
(def hits (recall/search archives "\"parser tests\" flaky" {:limit 10}))
(def selected (:session (first (:items hits))))
;; Inspect :complete?, diagnostics and the selected reference before continuing.
(recall/transcript archives selected {:offset 0 :limit 30 :max-chars 4000})
(recall/find-session archives {:provider :codex :id "exact-observed-native-id"})
```

`archive` only validates plain data, with 1..32 explicit roots. A root can name a
directory or one exact archive file. Paths must be normalized absolute spellings;
`..` is rejected rather than normalized across possible symlinks. No implicit
home/environment discovery occurs. Missing roots are visible unreadable entries,
not silently empty archives. Existing application homes and managed homes are
included only when the caller explicitly supplies them.
Same-provider roots must not overlap: a directory plus its child/file would
otherwise charge and report the same source twice. An explicit regular-file root
with an unsupported suffix is diagnosed as incomplete, not silently empty.

`sessions` returns provider order, plain files before compressed ones, then path
order. `session-ref` selects provider, observed
native id, root and file path. Native identity comes from records, not guessed
filename suffixes; it may be nil. `find-session` requires a full provider/id pair,
and reports `:found`, `:not-found`, `:ambiguous` or `:inconclusive`. An exact
lookup without a selected root for that provider is invalid input. A partial scan
or any unobserved identity prevents claiming uniqueness/absence. Duplicate native
IDs in two selected files remain ambiguous. Exact lookup includes observed child
sessions regardless of listing/search visibility. Reference paths must belong to one
selected root, and transcript reads check an observed id again. An identity
conflict or mismatch is diagnostic; mismatch suppresses returned items.

Claude path components named `subagents` inside the selected root, or native
agentId/isSidechain markers, identify child archives. Ancestors outside that root
do not classify a child. Native markers also work for single-file roots and can
refine an earlier conversation ID into a child identity. agentId identifies the
child; the first observed sessionId remains its parent relationship. Once a
non-sidechain user/assistant record has yielded supported root content, a later
inline child marker cannot rewrite that root identity or hide it. Such records
are skipped with incomplete `:mixed-sidechain-records` diagnostics. This does
not split a mixed archive into independently resumable conversations.
Classification follows the first child marker seen before supported root content.
Markers on any Claude record type participate, including metadata records that
project no items; a leading marker there has the same classification limit.
An earlier unknown-only root message does not confirm root classification; later
unmarked records in an already refined child remain attributed to that file's
child. Absence of a marker is not proof of a separate root. These ordering limits
are tested and do not identify every mixed native layout.
Codex session metadata can report `source.subagent.thread_spawn.parent_thread_id`.
Observed relationships and timestamps remain data with their source basis; absent
ones stay absent. A changing observed parent produces `:lineage-conflict` and
incomplete coverage; the first observed parent is preserved. Filenames, archive hits and native IDs prove neither live
attachment nor successful resumability. There is no automatic continuation.

Transcript/search project canonical Claude user/assistant message blocks and
Codex response_item records: user/assistant text, reasoning summaries, tool calls
and results. Codex event_msg records are ignored to avoid duplicate message text.
Known metadata/event records may produce no items. Unknown record/block types are
counted diagnostics, including dropped nested non-text parts, without dynamically
interning their names as keywords. Unknown nested blocks with usable text retain
that text and a diagnostic; images/nested arrays without supported text are
omitted with a count. A vector with no usable text contributes no transcript
item or offset; explicitly empty supported text remains an item. Structured tool
outputs serialized as JSON remain intact.
`:complete?` describes scan/read coverage of the supported projection, not a claim
that every possible native event meaning was understood. Unknown types alone do
not set it false. Relevant malformed/unsupported content does. Titles use the
first projected user text, skipping Codex user messages made only of whole
blocks Codex injects before the prompt and whitespace: a `# AGENTS.md
instructions` header line followed by `<INSTRUCTIONS>...</INSTRUCTIONS>`, and
`<environment_context>...</environment_context>`. A message with any other
text between or around those blocks still titles its session. Those messages
stay in transcripts and search. Other host-injected text is not filtered.

Search uses case-insensitive literal words and quoted phrases with context-free
Unicode simple upper-then-lower folding per code point;
all terms must match the same projected text item. It returns flat hits with an
exact historical `:session` reference, type, timestamp, excerpt and `:source`
provider/root/path/line/item provenance. There is no regex, fuzzy or semantic
search. There is no locale-sensitive casing, Unicode normalization or expanding
full case fold (for example, sharp-s is not expanded into two s characters).
Each simple case mapping is checked to preserve UTF-16 width, so match offsets
remain original source indices. A runtime mapping that changes width raises
`:unsupported-case-fold` instead of returning a misplaced excerpt. There is no
untested width-change fallback.
Output snippets reserve space for the first term; a small max-chars may
omit part of a longer matching phrase. No rg dependency is required.

Transcript offset counts projected items in this fresh read, including several
blocks on the same JSONL line. `:next-offset` avoids dropping remaining blocks;
it is not a durable cursor if the archive changes. `:tail N`, instead of
`:offset`, starts N items before the end of the same read, so the last items
of a long transcript take one read rather than one per page. Source lines start at 1 and
item indices at 0. `:more-results?` means additional observed results exist, and
is independent of whether the underlying scan was complete.

Every operation exposes source byte/file/record counts, bounded diagnostics and
aggregate diagnostic counts. At most 100 detailed diagnostic messages are retained;
`:diagnostics-omitted` counts omitted messages. A message may contain `:count` for
multiple nested omissions; diagnostic-counts includes all those occurrences. Defaults and supported maxima:

| Option | Default | Maximum |
| --- | ---: | ---: |
| limit | 20 | 1,000 |
| max-entries | 2,000 | 100,000 |
| max-files | 100 | 10,000 |
| max-scan-bytes | 8 MiB | 64 MiB |
| max-file-bytes | 2 MiB | 16 MiB |
| max-record-bytes | 256 KiB | 16 MiB |
| max-records | 10,000 | 1,000,000 |
| max-chars | 2,000 | 65,536 |
| max-expanded-bytes | 8 MiB | 64 MiB |
| max-expanded-file-bytes | 2 MiB | 16 MiB |
| max-decompressions | 10 | 1,000 |

All are positive integers. Every visited entry, including roots, directories and
unrelated names, counts toward the entry budget. Traversal depth is capped at 64;
at most 128 projected items per record are retained. Budgets apply before parsing
or result filtering, so small output limits do not promise cheap scans. Provider
filters exclude other provider roots. Child sessions are scanned for diagnostics
but hidden by default; `:include-subagents true` includes them in listing/search.
Search's `:exclude-sessions`, a collection of `{:provider :id}` identities,
leaves those sessions' hits out before `:limit`.
An explicit transcript reference selects that archive directly.

Plain reads capture at most the initial observed file size and the remaining
source byte budgets, with exact accounting even when a later read fails. Full bounded
file prefixes and projected items can be materialized in memory. These limits
are not hard RSS, parser-depth, CPU, cancellation or filesystem-latency limits.
Traversal order is filesystem-defined; a discovery budget can select a different
subset between calls. Results are sorted only within that observed subset.
There is no snapshot transaction or pagination guarantee across files/calls.

Strict UTF-8/JSON errors, oversized/clipped records, unterminated final lines,
I/O errors, identity conflicts and before/after stamp changes produce visible
partial diagnostics while preserving readable items. A valid final record with
no newline is returned but marked `:unterminated-tail`. A byte-budget cut never
parses the unfinished last line. Timestamps/size/file-key observations do not
prove immutability when a concurrent writer preserves them. Symlink entries and
ancestors under the supplied root are rejected, and plain-file opens use NOFOLLOW;
this does not defend against hostile concurrent ancestor replacement. Storage
must be trusted. No archive file is rewritten or repaired.

Plain `.jsonl` needs no subprocess or optional dependency. To enable `.jsonl.zst`,
pass a trusted, explicit absolute zstd binary in the operation's options:

```clojure
(recall/search archives "parser"
  {:zstd {:binary "/chosen/bin/zstd" :deadline-ms 5000 :memory-mib 64}
   :max-files 10 :max-decompressions 5
   :max-expanded-file-bytes 2097152 :max-expanded-bytes 8388608})
```

The zstd option is passive data validation; no PATH/home lookup or availability
probe occurs. Binary existence/permissions are observed by the actual execution.
Omission or nil keeps compressed coverage disabled (`:compressed-unsupported`).
The tool map accepts only binary, deadline-ms (default 5,000; supported 1..60,000)
and memory-mib (default 64; supported 1..1,024). Each native command uses literal
argv `binary -d -c -q -M<memory-mib>MiB -- archive-path`, with the archive's parent as
cwd, closed stdin, stdout-prefix retention and at most 8,192 stderr bytes. There
is no shell, output file, archive rewrite/removal, temporary file or cache write.
No rg installation is needed. The caller must trust the selected executable.

Each provider's plain files are read before its compressed ones, so enabling
zstd does not take budget from plain files. Compressed input must fit both
max-file-bytes and the remaining max-scan-bytes before launch. Otherwise it is skipped without invoking the tool. `:scanned :bytes`
charges the full observed compressed size at admission, including failed launches;
`:compressed-bytes-admitted` distinguishes this from exact plain-read accounting.
This is conservative admission accounting, not a measurement of native physical
reads. The external process opens the checked path by name; concurrent growth or
replacement can change what it reads. Before/after stamps detect observable changes
but provide no atomic/hostile-filesystem guarantee or hard native input-I/O bound.

Expanded output has separate per-file/operation retained-prefix budgets and a
maximum command count. `:expanded-bytes` charges known retained bytes, or the full
reserved limit when capture accounting is unknown. `:expanded-bytes-seen` sums
known observed stdout counts; it can exceed retained budgets because the process
driver keeps draining after its prefix fills. `:expanded-accounting-unknown?`
marks unknown totals. This bounds retained content, not all decompression work.
The deadline and zstd memory flag bound ordinary execution/resource intent; they
are not hard CPU/RSS/real-time guarantees. The existing process driver's graceful
stop (100ms), force wait (500ms) and drain/close wait (500ms) are separate budgets.

Session observations include bounded `:decompression` process, cleanup, stdout
facts and stderr. Missing/unlaunchable tools produce `:decompressor-unavailable`;
deadlines, nonzero exits and uncertain cleanup produce incomplete diagnostics.
Absent stdout capture does not imply observed encoding loss or a byte-length
mismatch: failure/unknown-accounting evidence remains distinct from those errors.
Any uncertain cleanup/liveness blocks further decompression in that operation
(`:decompression-blocked?`); there is no automatic retry or PID-based repair.
A failed decoder may leave usable complete JSONL lines, which remain partial
historical evidence. Output truncation diagnoses the relevant expanded budget; when the remaining
operation budget equals the per-file cap, the per-file diagnostic takes precedence.
Only lossless UTF-8 capture is re-encoded as original bytes for parsing. If capture
has decoding loss (including a limit cutting a UTF-8 sequence), it is skipped with
`:decompression-encoding-error`, yielding zero items from that entire archive
capture even if earlier complete lines were valid. This differs from per-line
plain-file decoding; replacement text is never published as native content. Callers inspect evidence before explicitly choosing another attempt.

Run the invented search-to-reference example with:

```sh
bb -m clajent.recall-example /absolute/clajent-checkout
clojure -Srepro -M:repl -m clajent.recall-example /absolute/clajent-checkout
```

## Index

`clajent.recall-index` keeps a persistent full-text index of the same archives
in a SQLite file, through
[pod-sqlite](https://github.com/joshrotenberg/babashka-pod/tree/main/pods/sqlite)
(SQLite with FTS5 compiled in). **Getting the pod** under
[cj recall](#cj-recall) gives the install command. The caller passes the index
file and the pod binary, both absolute. Under Babashka the pod loads directly; on the JVM the
`babashka/babashka.pods` library must be on the classpath (the `:test` alias
includes it). One pod binary is loaded per process and unloaded when its last
index closes.

```clojure
(require '[clajent.recall-index :as index])
(def ix (index/open {:path "/home/me/.local/state/cj/recall/index.sqlite"
                     :pod "/usr/local/bin/pod-sqlite"
                     :roots [{:provider :claude :path "/home/me/.claude/projects"}
                             {:provider :codex :path "/home/me/.codex/sessions"}]}))
(index/refresh! ix {:max-files 100 :max-bytes 67108864})
;; => {:fresh? true :pending 0 :indexed 33 :items 1397 :removed 0 :files 33 :skipped 0 :skipped-files []
;;     :diagnostics []}
(index/search ix "work-issues \"parser tests\"" {:cwd "/home/me/project" :limit 10})
(index/sessions ix {:cwd "/home/me/project"})
(index/close! ix)
```

- `refresh!` stats every `.jsonl` and `.jsonl.zst` file under the roots
  (symlinks are not followed). Rows for files that are gone are dropped. New
  and changed files (by size, mtime and file key, compressed or not) are read
  in full, line by line, and replace that file's rows, in path order until
  `:max-files` or `:max-bytes` (compressed files count at their compressed
  size) is reached; at least one file is read per call. A plain `.jsonl` file
  that kept its file key and grew, as a running session's does, is read from
  the end of the last line that ended in `\n` when it was last read, provided
  that line is unchanged (by length and CRC32), and counts toward `:max-bytes`
  by the bytes after it; only its rows from that line on are replaced. A last
  line without `\n`, which the writer may not have finished, is indexed and
  read again on the next refresh. `:pending` counts the files left, and
  `:fresh?` is false while any remain, a file could not be read, or compressed
  files were skipped for want of a decompressor (see `:diagnostics`). Only
  rows under the index's roots are compared and dropped, so callers with
  different roots can share one index file. `:exclude` names files to leave
  alone in this call: not read and not counted as pending.
- `.jsonl.zst` files are indexed only when `open` is given
  `:zstd {:binary "/abs/zstd" :memory-mib 64 :deadline-ms 600000}`. The
  command and its argv are the scan's, but the output is streamed through the
  line reader rather than captured. A file's items are held in memory until
  they are written, so `refresh!`'s `:max-expanded-file-bytes` (default 256 MiB;
  supported 1..1 GiB) bounds how much of one file's output is read; plain
  files are not limited. `:deadline-ms` (default 600,000; supported
  1..3,600,000) covers reading the whole file, after which the process and its
  descendants are killed. Stderr is discarded. A launch failure, a nonzero
  exit or the deadline leaves the file unindexed with a
  `:decompressor-unavailable`, `:decompression-failed` (with `:exit`) or
  `:decompression-deadline` diagnostic, and it is tried again on the next
  refresh. After a launch failure or the deadline, that refresh decompresses
  no more files and leaves them pending, so a hung decompressor costs one
  deadline per call. A file whose output passes the size limit is recorded as
  skipped: it is counted in `:skipped`, listed in `:skipped-files` with
  `:path`, `:kind :expanded-file-byte-budget`, `:message`, the `:limit` and,
  when it was read before the limit, the session's `:id`, and read again only
  when it changes or a refresh passes a larger limit. It is neither pending
  nor a diagnostic, so `:fresh?` can be true. A file that was indexed before
  and now passes the limit keeps its earlier rows instead, and is an
  `:expanded-file-byte-budget` diagnostic tried again on each refresh. Without
  `:zstd`, new and changed compressed files are counted in `:skipped` and
  reported in one `:compressed-unsupported` diagnostic with a `:hint`.
- `search` reads only the index. Each word or quoted phrase of the query
  becomes an FTS5 phrase, so `work-issues` is text rather than query syntax,
  and every phrase must match the same item. FTS5's `unicode61` tokenizer
  matches whole words, case- and diacritic-insensitively, so `parse` does not
  match `parser` as the scan's substring match does. Hits are ordered by
  `bm25`, carry the session reference and source line and item, and a snippet
  with matches in `[brackets]`. Options: `:limit`, `:provider`, `:cwd`,
  `:include-subagents`, `:snippet-tokens`, and `:exclude-sessions` (a
  collection of `{:provider :id}` identities whose hits are left out before
  `:limit`).
- `sessions` lists indexed sessions by the time of the last event (else the
  start) as an instant, newest first, then by path, with unparseable times
  last; the same filters as `search` except `:snippet-tokens` and
  `:exclude-sessions`, plus `:id` for the sessions with one exact native id.
- `search` and `sessions` return only sessions under the index's roots.
- `:cwd` selects sessions whose recorded working directory is that directory or
  below it.
- `rebuild!` drops every row, under any root, and refreshes from scratch. This
  is schema version 4. `open` migrates a version 2 or 3 index in place and
  keeps its rows. Rows from version 2 have no line to resume from, so a file
  that grows after the upgrade is read in full once. Codex rows whose title
  starts, past leading whitespace, as an injected block does (`# AGENTS.md
  instructions` or `<environment_context>`) are marked changed, so the next
  `refresh!` reads those files in full and titles them again. An index
  written by any other schema version is recreated empty on `open`. The file
  can be deleted at any time.

The pod tests read the binary from `CLAJENT_POD_SQLITE` and print a skip
message when it is unset.

## cj recall

`cj recall` (`cj skills cj` lists its forms) answers from the index when it
finds pod-sqlite and from the scan otherwise, and says which in `:engine`
(`:index` or `:scan`). The `recall` recipe (`cj doc recall`) gathers with
the same functions, opening and refreshing the index once for its search and
all of its reads, and summarizes what the sessions found and decided in one
turn: Claude's has no tools and strict MCP config, so no MCP server loads
even with `--ambient`, and Codex's has the read-only sandbox with its shell,
connectors (`apps`), sub-agents (`multi_agent`) and `view_image` turned off
but keeps its other built-in tools. Neither turn's session is saved, so a
later recall does not read it.

- **Getting the pod.** cj looks up pod-sqlite as `cj run check` does:
  `CLAJENT_POD_SQLITE` when it is set and not blank (an absolute path, or a name
  on PATH), else `pod-sqlite` on PATH. A `CLAJENT_POD_SQLITE` that names no
  executable is an error (`:pod-unavailable`), not a fallback to PATH.
  [babashka-pod](https://github.com/joshrotenberg/babashka-pod/tree/main/pods/sqlite)
  has no pod-sqlite release yet, so build it from source with Rust's `cargo`:

  ```sh
  cargo install --git https://github.com/joshrotenberg/babashka-pod --locked pod-sqlite
  ```

  This installs `pod-sqlite` in `$CARGO_HOME/bin` (default `~/.cargo/bin`),
  which is usually on PATH, so `cj recall` and `cj run check --require-pod`
  find it without `CLAJENT_POD_SQLITE`. Then run `cj recall index` once. A
  pod-sqlite release, when babashka-pod publishes one, replaces this build.
- **The index file** is `$XDG_STATE_HOME/cj/recall/index.sqlite` (default
  `~/.local/state/cj/recall/index.sqlite`). It covers every project: Claude's
  `projects/` and Codex's `sessions/` and `archived_sessions/`, with symlinks
  in those paths resolved, so a home whose `sessions/` links to the real one
  (as a hermetic Codex turn's does) shares its rows. A run with other homes
  leaves the rows under the first ones in place. cj owns the file and it is
  safe to delete.
- **When the index cannot be opened** (pod-sqlite fails to load, or the file
  is corrupt), queries run on the scan, and `:index` has the `:problem`, the
  index `:path` and a `:hint`; `cj recall index` fails with
  `:index-unavailable`.
- **Freshness.** Each command runs `refresh!` with its default bounds (100
  files, 64 MiB, and a 30 second zstd deadline per file) before it queries,
  and reports `:index {:fresh? :pending}`. `:complete?` is `:fresh?` when no
  file is skipped; files the index skipped (an archive whose output passes 256
  MiB) leave it false and are counted by kind in `:diagnostic-counts`. For
  `show`, `transcript` and `current`, only a skipped file whose session has
  the id looked up, or whose id was not read, leaves it false. When
  files are left, `:index` has a `:hint`, and an empty result a `:note`, to
  run `cj recall index`. When none are left but some could not be read or
  were skipped, the `:note` points at `:diagnostic-counts` instead. `cj recall
  index` refreshes in batches of the same size, with the library's zstd
  deadline, until nothing is pending, printing progress to stderr, and
  `--rebuild` recreates the index first. A file that cannot be read is left
  out of later batches, so it is read once. Its result has `:skipped` and the
  first 20 `:skipped-files`.
- **Queries.** `list` reads the sessions table, `show` and `current` look the
  id up there (children included; `:inconclusive` rather than `:not-found`
  while the index is not fresh or skips a file that may hold the id), and
  `transcript` reads the archive file the
  index names, up to clajent.recall's largest budgets (16 MiB of the file).
  `search` returns hits ranked by `bm25` with `:line`, `:item` and a snippet
  as `:text`, matching whole words. The project scope is a `:cwd` filter:
  sessions recorded in this directory or below it.
- **Compressed archives** are indexed with the zstd `cj recall` already uses
  (`:recall {:zstd ...}` in the user's `cj.edn`, else `zstd` on PATH).
- **cj doctor** reports `:recall :index` with the pod-sqlite and where it came
  from, the index path, whether it exists, and its `:bytes` and `:age-s`
  (seconds since it was last written).
