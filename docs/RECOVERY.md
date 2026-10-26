# Passive scheduler restoration: issue #9 contract

The initial contract was pinned before implementation; the amended contract below
includes findings from actual review and verification. This slice adds ordinary
functions to clajent.schedule, with the existing process-local scheduler as the
only execution owner. It does not restore a VM, provider session or active handle.

`checkpoint scheduler` collects terminal observations and returns
`{:format :clajent.schedule/v1 :schedules [...]}`. The vector is deterministically
ordered by schedule identity. Each entry preserves the task identity/plain input,
original cadence, next-occurrence cursor, enabled/active observations, launch/skip
counts and available latest-run identity/terminal summary/attention diagnostics.
Handler functions, clocks, timers, handles and journal-directory configuration
stay outside the checkpoint. Captured :error/:journal-error diagnostics are
checkpoint summaries: class/message text is capped at1024 UTF16 units per field,
with truncation/encoding-loss markers; arbitrary exception data or non-text class/message fields are omitted with
:data-omitted :checkpoint-summary. Existing loss/truncation markers do not invent
a new omission on repeated checkpoint/restore cycles. Full errors remain in original run results/
caller-retained history. Diagnostic summarization never changes host status.
Zero launches is never-started only in the absence
of a retained launch error. A saved cursor is an observation, not a transaction
with handler effects.

`save! checkpoint absolute-path [options]` publishes an immutable exact file;
`read-file absolute-path [options]` validates and returns one checkpoint. Options
allow only :max-bytes (default1MiB, maximum16MiB). Reads admit at most limit+1 bytes,
strict UTF8 and exactly one EDN form with no evaluation/custom readers. Ordinary
EDN UUID/instant/character values are data. Before parsing, a lexical nesting
check caps matched bracket depth32 and recognizes LF/CR comments, string escapes
and EDN character-token terminators. The supported reader subset rejects metadata,
discard and custom tags before parsing. UUID/instant tags require a direct string
payload; symbolic numbers require a direct Inf/-Inf/NaN literal. Namespace maps
require a direct ASCII header matching [A-Za-z_][A-Za-z0-9_.-]* and a map. Symbols
may contain embedded #, as EDN permits. These restrictions prevent recursive
prefix chains; arbitrary EDN reader syntax is not supported. Reader
stack exhaustion is translated into an invalid-checkpoint encoding error. In-memory validation caps100000 data nodes, collection sizes
10000 and schedules1024; rejects runtime objects/metadata and invalid schema,
format/identities/counters/cursors. Native add! intentionally accepts broader
plain data for local work. Inputs with metadata or beyond checkpoint limits can
register but cannot be checkpointed: register paused and checkpoint/save before
enabling when persistence is required. Saved values must round-trip unchanged. Paths
are normalized absolute spellings; links in ancestors/final entries are rejected.
Parents must already exist. Same-directory hard-link publication never replaces
an existing target. Native filesystem errors remain errors; cleanup failure after
publication reports whether the target was published. There is no fsync, hostile
filesystem-race, hard CPU/RSS/latency or crash-transaction guarantee.

`reconcile checkpoint [options]` is pure. Optional :results maps exact schedule IDs
to caller-selected terminal :clajent/run-v1 records/summaries (for example :result
from an explicitly read history envelope). Only :format/:id/:name/:input/:status/
:finished-at/:error/:journal/:journal-error participate: unrelated :value/:tasks/
artifacts are ignored before limits. Diagnostics are summarized as above; consumed
fields remain bounded by the same node/depth/collection limits. This validates
summary evidence, not the full unrelated result. Every supplied summary must match the latest
run UUID, workflow name and input. Unknown schedule keys, malformed records or
identity mismatches fail; no history root scan, journal read or provider lookup
occurs. A matching retained terminal summary or supplied result means :terminal;
no run/error means :never-started; other previously launched/failed-launch work
means :unknown. A terminal host outcome is not acceptance or proof that its
journal/effects are complete. Retained :journal-error remains :incomplete
persistence and requires attention. Old terminal summaries do not settle a newer
run ID. Reports preserve the distinction between absent evidence and success.

`restore checkpoint options` takes fresh explicit :handlers and optional :clock,
:journal-dir and :results. It validates the entire checkpoint/evidence/handler map
before returning a new scheduler. All restored schedules are disabled and inactive,
with empty owned handles, no timer and per-schedule :recovery facts. The pure
report is also retained as snapshot :reconciliation. Load/reconcile/restore never
starts work or invokes a handler; ticking/starting a timer cannot admit paused
restored schedules. Checkpointing a restored unknown schedule must not erase its
unknown outcome.

`resume! scheduler id options` explicitly enables a remaining occurrence. For
restored records, :missed must be :coalesce (retain the cursor; next tick admits
at most once using existing cadence) or :skip (advance beyond the injected clock,
count skipped occurrences; an overdue one-shot becomes exhausted). Unknown work
also requires :acknowledge-unknown? true. This acknowledgement allows future
occurrences; it is not evidence the old work succeeded or a request to replay it.
Exhausted one-shots require a new schedule identity, as before. Native two-argument
resume preserves the existing coalescing behavior. A newer owned launch supersedes
the old live :recovery admission flags; the original snapshot :reconciliation
remains historical. Checkpoints retain the latest run only, not a ledger of
acknowledged old unknowns. Keep original immutable checkpoints/history: admitting
a new run never establishes an earlier unknown outcome. Per-schedule overlap handling
continues under the scheduler lock.

Strict in-memory node admission also accounts for the pending frontier before
pushing children; repeated references are counted as repeated data.

The caller must stop the prior controller and establish single ownership before
resuming restored schedules. There is no distributed lease, persistent daemon,
automatic retry/reconnection, arbitrary journal replay or exactly-once guarantee.
Incomplete/crashed checkpoint publication and transitions after a captured cursor
remain outside the evidence. Keep original collected results/history when needed.

Acceptance uses injected-clock fixtures for passive restore, latest identity
matching, unknown/persistence diagnostics, explicit resume policies and overlap;
strict malformed/oversize storage on BB/JVM; plus an actual controlled two-process
restart through saved Clajent task/process workflows. Retain before/after manifests,
all attempts and selected skill/lesson hashes. An independent runtime-guided Claude
review, caller checks and exact source admission precede merge.
