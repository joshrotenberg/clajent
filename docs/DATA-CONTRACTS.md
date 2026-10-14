# Data contract direction

Decision: pilot Malli for shared request/result/event data schemas in the upcoming
unified interface. Keep Spec-compatible work checkers. The pilot is optional; core
runner dependencies and current validation/error contracts remain unchanged.

Malli provides schemas as data, closed maps, reusable validators/explainers and JSON
Schema transformation, with Babashka support. These match the project's need for
inspectable contracts and structured output. [Pinned Malli documentation](https://github.com/metosin/malli/blob/0.20.1/README.md).
Spec already fits the nil-pass work-checker contract and can support targeted function
argument instrumentation during development. Instrumentation is not full return/state
validation. [Official Spec guide](https://clojure.org/guides/spec).

## Placement and boundaries

- Common request, session reference, result, event and error shapes: central Malli
  schemas when the interactive public API is designed. Keep owned outer maps closed;
  preserve raw native extension data inside designated open fields.
- Work definitions: accept ordinary checker functions. Existing Spec explain-data
  checkers remain supported. The optional Malli example converts explanations to
  plain problem data, removing runtime schema objects and original values.
- Provider parameters: retain existing typed descriptors, exact key/presence rules,
  cross-field conflicts and native ownership validation. Migrate shape rules only
  when it removes duplication without changing behavior or diagnostics.
- Protocol/lifecycle: retain explicit identity, correlation, admission, queue bounds,
  resource limits and state-transition checks. A schema-valid map is not permission,
  native acceptance, delivery or completion evidence.
- Structured model output: generate JSON Schema only from a tested compatible subset,
  then validate decoded output locally with the corresponding checker. JSON Schema
  conversion does not encode arbitrary predicates or prove provider compliance.
- Function instrumentation: optional development/test use; no automatic global Var
  wrapping or instrumentation of existing live handles.

Validation must preserve absence versus nil, false versus omission and exact native
string/number identity. Do not coerce malformed input, insert defaults or silently
strip unknown fields at these boundaries. Local input errors retain current indexed
paths/kinds. Future output contract failures must remain distinct from native execution
failure. Preserve bounded diagnostics and avoid retaining sensitive original values.

## Optional proof of fit

`examples/clajent/malli_example.clj` pins Malli 0.20.1 through the optional JVM
`:contracts` alias / Babashka task. It defines closed input/output shapes, compiles
an explainer once, adapts errors to the existing nil-pass checker contract and converts
generated JSON Schema to the string-keyed data expected by Clajent. It is an example,
not the final unified request schema or a general JSON Schema validator.

```clojure
(def Input [:map {:closed true} [:revision :string]])
(def Output [:map {:closed true} ["revision" :string] ["answer" :string]])
```

Run without a provider:

```sh
clojure -Srepro -M:contracts
bb contracts:test
```

Both runtimes passed two tests / 21 assertions for valid input/output, generated
required/closed properties, missing/nil/unknown-key rejection, plain explanations
and skipped checking of failed execution. Existing Spec tests continue in the default
suite. Optional tests are separate and must not be counted as core suite assertions.
The pin is a verified pilot version, not a claim about the latest release.

## Adoption gate

Before a production dependency, define the first public interactive shapes and prove
JVM/Babashka parity against current requests, results, errors, unknown keys and nil
semantics. Compile schemas once; measure any hot-path impact when relevant. Add one
boundary at a time and avoid maintaining two authoritative validators for the same
shape. Keep compatibility tests and explicit semantic/state validation. Generative
boundary testing is a later candidate, not evidence supplied by this pilot.


## First managed envelope slice

Internal `session-request/envelope-schema` now supplies optional Malli shape data from
the opening-envelope descriptors/shared predicates. Default pure validation and compiled
Malli validator/explainer agree on required keys, closed maps, plain-map records, nil,
provider and lexical cwd domains. Existing native authorities validate option semantics;
the optional schema is not a second native validator. Core dependencies/public one-shot
API unchanged. Optional suite now5tests/300assertions on JVM/BB; default counts separate.
This is not portable JSON Schema export for arbitrary predicates. See
[managed contract scope](UNIFIED-SESSIONS.md) before implementing a common opener.

The initialization intent uses the same nested closed shape descriptors on both runtimes.
Native client/capability semantics remain in one extracted pure authority reused by the
real initializer and the common plan. Shape-valid client maps can still fail native
input validation; native input-valid extension data can still fail encoding or server
validation. No second Malli native validator or runtime dependency is added.

Executable/thread-wait envelope fields reuse descriptor predicates in the optional
schema. Provider-specific and complete-opening requirements remain semantic checks:
shape validation can accept a Claude request carrying a bounded Codex wait, while plan
rejects it; open-plan rejects incomplete Codex setup without changing partial plan.

The internal session opener returns an opaque resource handle alongside plain opening
facts; the handle is not a serialized reference or JSON Schema payload. Current setup
failure and cleanup summaries omit raw native exceptions/resources/requests. Shared snapshot/identity/opening/cleanup shapes now exist internally; text-turn/result
contracts remain separate before public API promotion. Optional shape counts are
5tests/300assertions; native state validation is
explicit and is not replaced by the pilot schema.

`internal.session-data` is one descriptor/predicate authority for closed plain shared
facts, a Spec-compatible nil-pass bounded checker and optional Malli shape data. Runtime
projection validates opening/cleanup/snapshots without a production Malli dependency.
Native temporal/correlation/ownership semantics remain in native authorities; output
shape acceptance does not establish those facts. Identity observations over1024characters
are explicitly withheld, never truncated or rejected by changing native ID domains.
Opaque handles/raw requests/config/stderr are outside these plain fact schemas.

`internal.turn-request/envelope-schema` supplies the minimal closed literal prompt/native
options shape from shared descriptors. Optional shape acceptance does not validate native
24-field semantics or provider-specific ownership: a shape-valid Claude option container
still rejects at planning. Current availability/experimental/thread/raw-write authorities
are shared with native transport admission; planning does not reserve or mutate resources.
Optional suite5tests/300assertions remains separate from default tests and adds no core
Malli dependency or duplicate native parameter validator.

The internal native turn adapter returns an opaque operation and an explicitly native
view of original promises. Those resources/raw native outcomes are not plain shared fact
schemas or serialized references. Common normalized terminal result/event/control contracts
remain separate; context/start acknowledgment must never satisfy a terminal checker.
Optional shape suite remains5tests/300assertions, separate from adapter/native behavior tests.


`internal.session-data/turn-result` now describes plain terminal/pending outcomes from the
same predicates used at runtime. Completed answer/error domains differ from noncompleted
partial/error output; pending wait expiry contains no fabricated result/identity. Observed
session/thread and native-turn-ID versus local index stay explicit/bounded. Raw metadata
stays in native signal views outside this shape; native correlation authority is unchanged.
Six new behavior tests plus16 shape cases check this boundary; optional Malli suite now
5tests/364assertions on each runtime, separate from559tests/11312default assertions. No new
production dependency, native semantic validator, resource serialization or portable JSON
schema claim. Existing Spec-compatible nil-pass work checkers remain unchanged.


The common interrupt adapter retains original native control promises under an explicit
native view; opaque controls/raw receipts are not plain fact schema data. Admission and
correlation remain native; receipt acknowledgment is distinct from terminal settlement.
The shared diagnostic authority now permits turn-not-active/wrong-connection/local-close
reasons and interrupt-stage failure classification without messages/payloads/resources.
Optional Malli counts remain5tests/364assertions, separate from566tests/11463default assertions.
A bounded plain receipt projection/checker follows separately, without duplicating native
correlation semantics or serializing resources.


`session-data/control-receipt` supplies the plain acknowledged/failed/closed/pending receipt
shape and Spec-compatible checker plus optional Malli schema. Request observations retain
string/integer domains, bounded identity withholding and historical provider scope; receipt
is not root completion/causality proof. Optional suite now5tests/410assertions each runtime,
separate from573tests/11622default assertions. Native semantic/state authorities are unchanged.
Raw promises/handles/provider metadata remain outside shared shape serialization.


`session-data/side-observation` closes the common observed/empty wrapper and explicit native
container, while leaving raw frame fields open under reused ordinary EDN-data/resource guards.
No universal event type/native meaning validator is added. Source managed-side and local
owner connection are distinct from each raw frame's native scope; empty is not terminal proof.
Fourteen new cases prove compiled Malli/checker parity, including future fields and nested
resource/record rejection. Optional suite now5tests/472assertions each runtime, separate from
579tests/11797default assertions; no production Malli dependency or duplicate protocol schema.


The common smoke harness consumes the existing side-observation envelope without new shape
validators/native event normalization. Headers and raw frames stay separate in ignored diagnostics;
failure summaries preserve root availability explicitly. Optional Malli remains5tests/472assertions;
default synthetic suite now583tests/11847assertions each runtime. No production API/shape changes.


`session-data/turn-snapshot` defines bounded read-only local phase/preview/counters/identity/
callback statistics, current process facts and independent result realization. Phase and
realization are not collapsed into completion proof. Twenty shape cases support optional
Malli/checker parity without revalidating provider causality/admission. Optional suite now
5tests/550assertions each runtime, separate from589tests/12037default assertions. No production
Malli dependency/resource serialization or normalized cross-provider accounting contract.


The capability descriptor uses `session-data/literal-contract`: recursively closed plain maps
and exact literal leaves produce the Spec-compatible bounded checker and optional Malli schema
from one static authority. Provider variants reject transport/status/opt-in/version substitution
and extra keys, with no raw offending value in diagnostics. Fifteen cases prove compiled shape/
explainer parity, not negotiated server support. Optional suite6tests/595assertions; default
592tests/12090assertions per runtime. No production dependency or new native validation layer.


Public `clajent.session` adds no shape validator or dependency: it delegates to the same pure
opening/native authorities and common projections. Static descriptor surface changes deliberately
from internal to public and includes pure plan; same optional6tests/595assertions check the
updated exact schemas. Default596tests/12244assertions per runtime. Public opaque handles/raw
native promise views remain outside plain shared schemas and serialization claims.


Public control harness adds no production shape/validator/dependency; native/common authorities
still own correlation and plain projections. Synthetic six-test169assertion group brings defaults
to602tests12413assertions; optional Malli remains6tests595assertions. Receipt and actual native
terminal/reuse are independently checked by the harness, not equated by shape acceptance.


The Claude control harness enriches diagnostic reports only, reusing actual native/common identity
without new production validation. Requested and exposed init facts remain separate; terminal
metadata is raw per-provider/per-result with absence/null/zero preserved, no cross-turn sums or
accounting schema. Default604tests12429assertions each runtime; optional Malli6tests595assertions
unchanged. Public shared shapes/native admission/correlation authorities unchanged.


`work/check-session` reuses the existing session-data/turn-result descriptor and nil-pass
work checker engine, adding no shape validator or production Malli dependency. Native result
and separate local acceptance report remain distinct. Exact answer/original result identity
is retained; malformed/receipt/resource shapes reject before checkers and structured decoding
is intentionally unsupported here. A new Spec-alpha checker fixture verifies compatibility.
Existing optional Malli6tests595assertions still pass; default610tests12563assertions each runtime.


Managed text preparation reuses turn-request field descriptors through validate-options!
(closed optional container) and validate-envelope! (rendered request), plus existing work
input/render helpers. No parallel native option validator or new fact shape/dependency:
provider option semantics remain in the session/native authority. Local work provenance
is outside the request. Schema presence explicitly rejects before host callbacks, which
are ordinary code rather than a purity/security contract. Legacy preparation is unchanged.


Structured schema intent now has one closed internal descriptor in structured-request, using
shared data/json-schema? factored from one-shot request's object-or-boolean root domain. Nil-pass
bounded checker and optional Malli schema share predicates; no JSON Schema semantics/dependency
introduced. Planned Codex fragment versus unsupported current Claude launch boundary are semantic
plan outcomes, not installed capability/adoption/readiness/completion facts. Native raw JSON turn
option domain unchanged. See STRUCTURED-WORK.md; extraction and public work integration separate.


Claude duplex launch schema now reuses data/json-schema? with one JSON argv encoding, so the
structured intent's Claude opening fragment is planned rather than unsupported. No shape change:
opening provider-options remains an open native container and existing optional shape baseline
7tests662assertions is unchanged. Native provider semantics are not duplicated in Malli. Current
text projector/work rejection and native result boundaries unchanged; no JSON answer extraction.


The bounded shared error-reason domain now includes missing-structured-output, with one additional
shape parity case. Native structured values remain under native result :data, not the closed common
text result. Text wait rejects structured-only completion explicitly; no empty-text invention/data
promotion. Exact native presence/root correlation stays native authority, no parallel JSONSchema
validator. Optional Malli final7tests665assertions passed JVM/BB; no production dependency.


Internal structured-turn-result report now uses separate settled root and local output tags,
with pending expiry distinct. Historical turn-identity fact descriptor shared with existing text
result (accepted shape unchanged). Decoded JSON data preserves null/false presence; closed report
pairing requires completed root for decoded/error and noncompleted root for not-evaluated. Native
correlation remains provider authority, no grant/schema validation proof or production dependency.
Optional Malli schema/explainer parity final8tests713assertions each runtime; public structured waiter now promoted; work adapter pending.


Public capability closed-literal descriptors now include await-structured-turn plus provider-specific
structured-result format/schema stage/required original object-or-boolean intent/no schema-validation.
Optional compiled shape/explainer cases reject removed operation, wrong format/stage or invented local
validation. No native validator changes or production dependency; report descriptors remain unchanged.

Current optional capability/report shape and explainer parity: JVM/BB8tests725assertions passed.


Named structured-work checking reuses existing structured-turn-result plain descriptor and work
nil-pass/Spec-compatible output then acceptance machinery. No new fact descriptor/Malli dependency/
native causality validator. Original input/report/exact decoded nil/false data retained, callbacks
skipped for noncompleted/nondecoded/no-checks. Optional schema root intent checked with shared
object-or-boolean predicate before callbacks, not a generic schema validator or provider adoption
proof. New checker errors omit exception messages/data and bound class label; legacy diagnostics
unchanged. Optional report/capability8tests725assertions baseline unchanged, no schema change/repeat.

## Pure historical request slice

Internal `history-request/schema` uses the same plain-map, path and explicit-budget
predicates as the nil-pass default checker. Optional compiled Malli validation and
plain explanations agree on closed keys, records/nil, lexical path bounds and the
file-count/max-files cross-field constraint. No production Malli dependency.
Filename interpretation happens only after validation and establishes a candidate
from supplied text; it is not native ownership, observed file metadata, continuation
permission or a serialized live reference. Metadata readers/report shapes and public
history promotion remain separate. The plan retains exact supplied paths; bounded
error diagnostics do not make the plan a redacted publication payload.


## Supplied historical report slice

Internal `history-data/contract` checks closed plain report/outcome maps plus provider/source/filename
and count/coverage consistency through one authority. Optional Malli compiles that same predicate;
its generic explanation is not the indexed default checker path or a portable JSON Schema. No core
dependency or parallel native validator. `:evidence :supplied-outcomes` establishes input provenance,
not a filesystem observation. Original outcome/report values remain exact; file stats inspection and
native history access are not performed by the pure constructor/checker.


## Internal metadata reader operation

`history-metadata/contract` wraps the existing supplied report in a closed returned/stopped operation
with explicit stat method. Returned requires all attempts accounted for and no interrupted outcome;
stopped requires caller-interrupted plus unfinished/interrupted input. Actual I/O and caller state
stay in the reader implementation; a schema-valid wrapper is not proof of filesystem execution,
freshness, containment, provider origin or live ownership. Same-predicate optional Malli explanations
and indexed nil-pass checker remain distinct views, no new dependency/native validator. The only
new supplied-report failure label is local interrupted, with no CLI-root interruption implication.


Known NIO path-interpretation failures now use the supplied-report failure label `:invalid-path`.
This expands an internal outcome enum only; lexical request/CLI path domains, caller interruption,
public exports and supported/experimental tiers stay unchanged. Actual exception ancestry determines
the label, never message text; exact source paths/candidates remain caller data. Report checking is
not proof of native filename/header identity, path readability or a filesystem containment boundary.
