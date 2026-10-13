# Structured work intent

The internal `clajent.internal.structured-request/plan` inspects schema-stage intent
without any provider activity. It does not open a session, render a prompt, send a
request, extract output or run a JSON Schema validator. Existing text-work preparation
and checking still explicitly reject schema intent. This is not a public structured
work API or an executable managed turn request.

```clojure
(structured/plan {:provider :codex :output-schema false})
;; :status :planned, :stage :turn-start,
;; :provider-options {:output-schema false}; original intent in :request
(structured/plan {:provider :claude :output-schema {"type" "object"}})
;; :status :unsupported, :stage :opening,
;; :reason :managed-schema-opening-unsupported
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

| Managed transport | Current client schema stage | Intent outcome | Output boundary still to implement |
| --- | --- | --- | --- |
| Codex app-server | turn/start literal outputSchema | planned fragment | Explicit whole JSON document from matching completed final answer, trailing data rejection and local checking |
| Claude duplex | launch-time schema option absent in current opener | unsupported | Typed launch support, then scoped terminal structured_output with presence preserved |

A Codex fragment must later be combined with an owned session's request and pass its
actual native mapping/admission. The plan has no thread/connection/session IDs, readiness,
permission, capability, completion or effective setting facts. No automatic experimental
opt-in or fallback. A Claude unsupported plan reflects this client implementation, not
provider inability; it is not a silently skipped successful structured request.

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
- Clajent Claude duplex argv currently rejects json-schema; its managed projector requires
  terminal result text. Raw terminal structured_output remains native evidence only. One-shot
  evidence projection already handles structured_output presence and strict Codex JSON documents;
  those semantics must be reviewed before managed extraction, not automatically reused as proof.

No structured answer is extracted here, JSON-looking text remains text, and no model/settings/
usage/permission claims follow from request intent. Future integration must distinguish terminal
success from local decode/schema/check acceptance and preserve the original owned root identity.
