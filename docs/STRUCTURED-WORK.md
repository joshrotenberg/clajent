# Structured work intent

The internal `clajent.internal.structured-request/plan` inspects schema-stage intent
without any provider activity. It does not open a session, render a prompt, send a
request, extract output or run a JSON Schema validator. Existing text-work preparation
and checking still explicitly reject schema intent. This planner is not an executable managed turn request. The separately named public
structured result checker below does not add structured preparation.

```clojure
(structured/plan {:provider :codex :output-schema false})
;; :status :planned, :stage :turn-start,
;; :provider-options {:output-schema false}; original intent in :request
(structured/plan {:provider :claude :output-schema {"type" "object"}})
;; :status :planned, :stage :opening,
;; :provider-options {:json-schema {"type" "object"}}
```

The closed plain intent requires exactly `:provider` and `:output-schema`. Its supported
schema root is an object with string keys and JSON-compatible values, or a boolean.
Absence is missing-value; explicit null is invalid-value. False, true, empty objects,
future extension fields and literal nested null/NUL/Unicode are retained exactly. No
coercion, encoding, type injection, normalization, file loading or reference resolution.
Malformed/records/resources/nonfinite values/keyword object keys reject with a bounded
first path/reason; opaque unknown keys never appear in diagnostics. The same descriptors
and predicates supply nil-pass checking and optional Malli shape/explainer parity.

`internal.data/json-schema?` factors the existing one-shot root predicate without changing
its accepted domain or error payload. Codex native `outputSchema` intentionally accepts a
wider raw JSON domain (including null/scalars/arrays); that native authority is unchanged.
The stricter structured-intent subset is local and is not universal native validation or
semantic JSON Schema verification. Local shape success is not provider schema adoption.

| Managed transport | Current client schema stage | Intent outcome | Current output boundary |
| --- | --- | --- | --- |
| Codex app-server | turn/start literal outputSchema | planned fragment | Explicit whole JSON document from matching completed final answer with trailing data rejection; caller-owned work checking implemented below |
| Claude duplex | launch-time encoded --json-schema | planned opening fragment | Scoped terminal structured_output with presence preserved; native requested structured projection implemented; common text waiter stays text-only |

A Codex fragment must later be combined with an owned session's request and pass its
actual native mapping/admission. The plan has no thread/connection/session IDs, readiness,
permission, capability, completion or effective setting facts. No automatic experimental
opt-in or fallback. The Claude fragment belongs to opening, not an existing connection or per-turn option map.
Its launch mapping and scoped structured waiter are implemented; planning alone establishes neither returned data nor native schema effectiveness.
No automatic close/reopen to change a schema or claim that native constraints took effect.

## Source evidence inspected read-only

- Claude Rust c65e12ac14df95a0aa1b381ab8b19ecb9ef541b8, clean: SharedSpawnArgs emits
  --json-schema with exact string data. Elixir150c1502d7533b9f314968f7d71ab22199d7a363,
  clean: Query.spawn_args preserves json_schema while removing print/input/output transport
  flags; its Result helper filters structured_output to objects/lists, dropping scalar,
  false and null presence. That filtering is not adopted.
- Codex Rust8af7cfbd54d87a5812f33196ece369160caee9d2, clean: app-server output_schema
  accepts serde_json::Value; exec setter is a schema file path. Elixir5a886b560cc0509294d179562ec31b5516ca2e7d,
  clean: exec output_schema also emits a path. Those file transports are not copied.
- Previously saved version-aligned0.162.0 TurnStartParams declares Option<JsonValue>;
  turn processor passes it to final_output_json_schema. Generated stable schema describes
  final-answer constraint without a narrower value type. No CLI/provider probe this interval.
- Clajent Claude duplex argv now encodes a validated object/boolean json-schema; its schema-requested managed projector now accepts scoped structured_output presence. Raw terminal structured_output remains native evidence only. One-shot
  evidence projection already handles structured_output presence and strict Codex JSON documents;
  those semantics must be reviewed before managed extraction, not automatically reused as proof.

No structured answer is extracted here, JSON-looking text remains text, and no model/settings/
usage/permission claims follow from request intent. Future integration must distinguish terminal
success from local decode/schema/check acceptance and preserve the original owned root identity.


## Claude launch mapping

Duplex `:json-schema` uses the shared supported root predicate before launch. Omitted means
no flag; present false/true/empty object each emits exactly one encoded JSON argument.
Explicit null, preencoded strings/file paths, records/non-JSON/nonfinite numeric values reject
with `:path [:json-schema]`; common opening errors prefix provider-options. Existing shared
spawn settings and one-shot schema ownership are unchanged. Encoding also happens before
process creation; an encoding exception cannot create a child on this path.

A common opening plan may now combine this fragment with existing caller options and encode
argv; the schema-only intent planner itself still does no encoding. Opening creates only the
same owned process as before, not a native structured turn or observed session. Claude turn
options remain unsupported, so the opening option cannot mutate an active turn. Tests verify
synthetic exact argv, no user input from opening and stopped direct-child cleanup, not native
schema effects or structured-only completion. The separate public waiter/checker below does not make this opening fixture a native efficacy probe.


## Native Claude structured terminal projection

The owned connection retains only a local schema-requested boolean using key presence: false
schema is requested. The raw schema is not exposed by connection/turn snapshots. With that
intent, the original successful matching session/root terminal must contain structured_output;
nil/false/scalars/objects/arrays are preserved exactly as native result :data, including field
presence. No text JSON parsing, coercion, shape filtering or schema semantics validation.
A structured-only terminal has native :text nil; actual terminal text, when present, stays exact.
An explicitly present nonstring result remains malformed. Missing requested structured field
fails with :missing-structured-output, even when result looks like JSON; provider failures never
get normalized data. Without schema intent, legacy missing-final/text behavior is preserved and
unexpected structured_output stays raw only. Session/local index/connection are original owned
observations; orphan/child/foreign/replayed terminals do not substitute for the selected root.

The common text await-turn cannot invent text from structured-only completion: it raises bounded
:unsupported-configuration/:structured-only-result while the original native promise remains
completed with data. Text alongside data still projects exact text without adding common :data.
Current public text result shape and work guards unchanged; the explicit structured waiter below is separate from text and work checking. Existing native frame byte bounds and stopped-child handling apply.
This synthetic support is not a live schema effectiveness, model/usage/permission/causality proof.


## Public explicit structured waiter

`clajent.session/await-structured-turn` takes `[owned-turn format wait-ms]`, using only the
original native result promise and explicit positive1..Integer/MAX_VALUE local wait. Format
must be :native-structured-output for Claude or :json-document for Codex; other provider/format
combinations reject before waiting. Original local schema intent is required: Claude launch
presence, or Codex original start-params outputSchema object/boolean. Wider raw native JSON
null/scalar/array overrides remain allowed by native APIs but do not qualify for this waiter.
The public fixed three-arity facade delegates once to the original internal waiter; work preparation/checking remains text-only.

```clojure
(require '[clajent.session :as managed])
(managed/await-structured-turn turn :json-document 90000)
;; {:status :settled :provider :codex :format :json-document ...
;;  :root {:status :completed :identity original-observations :partial-text ... :error nil}
;;  :output {:status :decoded :data false}}
```

A local wait expiry returns pending/expired, with no output or identity/completion claim.
Settled reports separate root status/identity/error from local output. Noncompleted roots
are not-evaluated/no decoding. Claude consumes only native normalized data presence, retaining
its exact value/reference; Codex invokes strict single-document JSON only under explicit format
and schema intent. Trailing documents/garbage/raw controls/invalid JSON return local output error
invalid-json-document while root status and original native result remain completed. No source
text/exception payload in error diagnostics. Native success is not schema validation/local acceptance.

Closed shared descriptors use the existing historical identity shape and bounded root errors,
with exact JSON data/presence in decoded output. Report shape also prohibits decoded output for
noncompleted roots, without revalidating native causality. Nil-pass checker and optional Malli
schema/explainer share predicates. Wrong handles/formats/waits/missing supported intent reject
before waiting. No send/lease/queue/control promise/worker/cancel/retry/default/schema semantics
or automatic JSON-looking text parse. Repeated waits after reuse/close retain original scope;
Codex local decoding repeats pure computation, not provider work or replay. Public text await and
work schema guards unchanged. App-owned memory/report/result storage is outside this portable layer.


Static capabilities now list await-structured-turn as implemented and expose provider-specific
structured-result format/schema stage/required object-or-boolean intent/schema-validation not-performed.
This is implemented client scope, not current admission, native schema effectiveness or model/grant
support. Public promotion adds no worker/promise copies, schema mutation or automatic work conversion.


## Local structured work checking

`work/check-structured-session` takes `[work-definition original-input structured-report]`.
It validates the existing closed structured-turn-result authority before callbacks and checks only
settled, completed, decoded data. Exact nil/false/scalars/arrays/objects/string data is preserved;
JSON-looking strings are never parsed. Acceptance gets {:input original-input :result original-report
:value exact-data}; no current session, newer identity or fabricated root status is substituted.
Output checking precedes acceptance with existing nil-pass semantics. Non-nil finite plain EDN
problems reject, exceptions/malformed/infinite returns error. Rejection never changes the native
completed root or output. Pending/noncompleted skip as execution-not-completed; local decode errors
skip as structured-output-not-decoded; no-checks skip. Input checking and rendering are not rerun.

```clojure
(require '[clajent.work :as work])
(work/check-structured-session
 {:id :local/flag :prompt (constantly "unused at checking")
  :output {:check #(when-not (boolean? %) {:expected :boolean})}}
 original-input structured-report)
;; Separate {:work-id :local/flag :status :accepted :checks [...]}
```

Schema policy: an optional work output :json-schema is supported object-or-boolean JSON intent,
validated with the existing shared root predicate before any callbacks, including skipped reports.
Explicit null/string/array/resource/nonfinite/malformed roots reject. Absence is allowed. This does
not compare work intent to the requested native schema, run a generic JSONSchema validator, insert
constraints into prompts, prove native schema adherence or make false schema automatically reject.
Caller output/acceptance functions are the explicit local validation authority. Shape checking is
not independently established native completion, ownership, permission or grant evidence.

Caller checkers remain ordinary host code and may deliberately perform caller-authorized I/O; no
sandbox/purity guarantee. The library adds no launch/wait/parse/write/worker/control/retry. New
structured checker exception reports omit arbitrary message/data and retain kind plus a bounded
240-code-unit class label. Malformed-return diagnostics remain fixed/bounded; finite caller problem
data retains existing work semantics/traversal budget. Legacy text/one-shot checker diagnostics,
ordering and prepared schema domains are unchanged. Structured preparation/native efficacy probes
and independent review remain separate before complete milestone integration.
