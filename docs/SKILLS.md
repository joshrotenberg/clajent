# Namespace-aligned skills

Design proposal for [issue #11](https://github.com/joshrotenberg/clajent/issues/11).
`clajent.skills` now implements explicit validation, file/catalog reading,
namespace/operation selection and bounded deterministic rendering. The pinned
first-runtime contract below fixes the API and compatibility interpretation.
Current runv1/taskv5 seeds and Gitv4 use complete canonical records; earlier
selected definitions remain unchanged. Loading the namespace starts no work.

## Shape and alignment

A skill captures how to use one namespace, including intent, operation-specific
arguments/results/invariants, ordinary Clojure example references, pitfalls,
related namespaces and provenance. Mirror the namespace in the catalog path:
`<catalog-root>/clajent/task.edn` targets the symbol `clajent.task`.

```clojure
{:format :clajent.skill/v1
 :id :clajent.task/overview
 :version 1
 :namespace clajent.task
 :summary "Compose named phases and bounded work."
 :when ["Several items or phases need observable execution."]
 :operations
 {clajent.task/map!
  {:purpose "Bounded concurrent mapping with ordered results."
   :arguments ["ctx" "options" "f(ctx,item)" "items vector"]
   :returns "Result vector in input order."
   :invariants ["Join admitted work before returning."]
   :examples [{:path "examples/clajent/workflow.clj"
               :var clajent.workflow/batch}]}}
 :pitfalls ["A completed agent turn still needs local acceptance."]
 :related [clajent.run clajent.core]
 :provenance {:status :proposed :library-revision "captured-revision"
              :sources [] :verified-attempts []}}
```

`:format` versions the schema; `:version` versions the individual skill. All
operation keys must be qualified symbols in `:namespace`. References to other
namespaces belong under `:related` or in an example reference. Symbols are data;
loading a definition neither requires a namespace nor resolves or invokes a var.
Arguments describe existing APIs rather than introducing a second call language.
Executable workflows and examples remain ordinary `.clj` files.

Start with one skill per namespace. Add focused recipes only when actual attempts
show a need; keep their target namespace and identity explicit. Provider-native
skill/plugin adapters are separate consumers of this data.

## Proposed library surface

The initial sketch below is retained for context; the pinned runtime contract
below defines the implemented receipts and required options:

```clojure
(skills/validate definition)                  ; pure structured report
(skills/read-file path {:max-bytes 65536})    ; one EDN value, explicit file
(skills/select definitions
  {:namespaces '[clajent.task]
   :operations '[clajent.task/map!]})          ; deterministic data selection
(skills/render selected {:max-chars 12000})   ; text plus size/omission facts
```

No hidden catalog or home-directory discovery. A caller explicitly supplies
definitions/files, requested namespaces/operations and size limits. Incompatible,
duplicate or ambiguous identities must be reported, not silently replaced.
The public namespace should work without a task context or provider connection.

The reader must reject trailing forms, executable/custom tags and unsupported
versions, and enforce the byte limit before unbounded decoding. Selection and
rendering must be deterministic. Rendering returns a structured receipt with
the exact text, selected IDs/versions, counts and omission diagnostics; it must
not silently clip an invariant mid-sentence. Exact schema and budget behavior
will be fixed by implementation tests on both JVM Clojure and Babashka.

Optional API checks use an explicit caller-provided API index. Report stale or
missing operation/example references without implicitly requiring namespaces or
loading example source. Skills cannot grant permissions, budgets or capability.

## Learning from attempts

Every [dogfooding attempt](../dogfood/README.md) records the exact selected skill
IDs, versions and content hashes, plus the rendered-context hash. Keep copies
under its ignored `raw/` directory when needed to reconstruct the actual input.
Mutable catalog paths alone cannot establish what an earlier model received.

A lesson should identify its claim, status, evidence references and applicability
to an API/library revision. Review the evidence before promoting an observation
into a skill invariant. Preserve superseded versions and their provenance;
revising a skill never rewrites a past attempt's inputs. Unknown or stale findings
stay visible rather than silently becoming authoritative instructions.

Skills can be useful before the full skills namespace exists: explicitly read
and select a versioned definition by path/content hash in each current attempt, record that manual
rendering is a bootstrap gap, then repeat with `clajent.skills` once implemented.

Provenance currently uses :proposed for guidance design and :observed for guidance
grounded in actual API usage. :library-revision identifies the API source being
described. :observed-usage-attempts identifies API use, without claiming that those
turns selected or verified this guidance text; consult each attempt's :library for
the actual execution checkout/revision. In task v3, the API is main 74ad17f while
the observed workflow driver is clajent-agent-work 30903a2. :verified-attempts is
reserved for selection and testing of the rendered guidance. Those were pre-runtime
proposal semantics; the pinned runtime contract below now defines validation and
its explicit compatibility rules without rewriting earlier selected records.

Earlier history skill versions retain their original provenance vocabulary:
:reviewed refers to reviewed API behavior/lessons, and :verified-attempts includes
API checks as well as guidance selection. Consult each attempt's pinned skill
list before claiming that a version was sent to a provider. Those immutable
versions are not silently rewritten to the newer task-v3 distinction; #11 must
make any accepted schema/compatibility interpretation explicit.

## Issue11 first runtime contract (pinned before implementation)

The v1 runtime uses these ordinary standalone calls. No call requires a task,
provider, namespace load or hook. Definitions are guidance data, not authority.

```clojure
(skills/validate definition {:api-index '#{clajent.task/map!}})
;; {:valid? boolean :definition canonical-or-nil :diagnostics [...]}
(skills/read-file "/chosen/task.edn" {:max-bytes 65536})
;; {:definition ... :path ... :bytes n :sha256 exact-file-byte-hash :diagnostics [...]}
(skills/read-catalog "/chosen/catalog" 'clajent.task {})
;; reads exactly catalog/clajent/task.edn, no directory scan or fallback
(skills/select [(:definition loaded)]
  {:namespaces '[clajent.task] :operations '[clajent.task/map!]})
;; {:format :clajent.skills.selection/v1 :items [full canonical definitions]
;;  :pins [{:id ... :version ... :namespace ... :sha256 canonical-definition-hash
;;          :operations [sorted selected symbols]}]}
(skills/render selected {:max-chars 12000})
;; {:text ... :sha256 exact-text-hash :chars ... :max-chars ... :complete? ...
;;  :included [pins] :omitted [pins] :diagnostics [...] :counts {...}}
```

Canonical operation keys are qualified **symbols**, matching the original design.
Several pre-runtime catalog definitions use qualified keyword keys; the original
task definition already uses symbols (including its namespaced map syntax).
They remain immutable. An explicit `:legacy-operations? true` option to validation
or reading accepts and converts those keys, with a compatibility
warning. Symbol/keyword aliases of the same operation are rejected as ambiguous.
New run/task seeds use symbols; no older selected version is silently rewritten.
Legacy conversion does not fill missing schema fields: incomplete old Git skill
versions stay rejected, while an explicit new version fills empty invariant lists.
Selection accepts canonical definitions, not a legacy-conversion flag; explicitly
read/validate and inspect compatibility diagnostics before passing the definition.
Raw file hashes and canonical definition hashes are separate identities, especially
when compatibility conversion occurs. Version integers normalize to longs.

The closed top-level schema requires format/id/version/namespace/summary/operations/
provenance; optional when/pitfalls/related/examples are vectors. IDs are qualified
keywords whose namespace matches the target. Target namespaces use dot-separated
identifier segments; catalog paths replace dots with slashes and hyphens with
underscores. Operations (1..128) belong to the target namespace and contain purpose,
arguments (vector), returns and invariants (vector), with optional example vectors.
Examples require a path and optionally a qualified var, section, phase keyword,
requires-local-retained-evidence boolean and runnable-standalone? boolean. Examples
and provenance paths are references, never read or executed by validation/rendering.

Provenance requires explicit status/library-revision/sources. Supported historical
statuses proposed/observed/reviewed/caller-reviewed retain their original meaning;
validation does not endorse the guidance. A present nil library-revision remains
unknown, with an unrecorded-library-revision warning; it is never fabricated.
Canonical values must round-trip the same strict EDN subset. Optional library-base/target-revision,
source-sha256, observed-usage-attempts, verified-attempts and guidance-verification
remain explicit facts. Unknown keys, unsupported formats, bad field types and
namespace mismatches are errors. Optional API validation uses only a supplied set
of qualified symbols (maximum4096); missing operation/example vars are errors,
without var resolution or implicit require. No filesystem existence is inferred.

Every definition is limited to32 nested levels,10000 data nodes,262144 aggregate
string/name characters,8192 characters per string,128 per vector/map/set, and no
metadata/runtime objects. These are validation/work bounds, not hard RSS/CPU limits.
Files use strict UTF8 and at most max-bytes+1 raw bytes (default65536, max1048576).
A lexical depth/reader-macro check precedes EDN parsing: comments, ordinary EDN and
namespaced maps are allowed; executable/custom/built-in tags, discard/conditional
macros, metadata and character literals are unsupported by this skill schema.
The preflight is intentionally conservative: `^` and backslash are rejected
anywhere outside strings/comments, including inside symbol or keyword tokens.
A comment ends at LF or CR, as in the EDN reader. Outside strings/comments, `#` is
accepted only immediately before `{` for EDN sets, or as a direct namespaced-map
header: `#:`, optional EDN whitespace/comma/comments, one ASCII namespace token of at most 256 characters (letters, digits,
`_`, `-`, `.`, shaped like a target namespace), optional EDN whitespace or comma, then `{`. Prefix comments end only at LF or CR;
comments between the namespace token and `{` are unsupported, matching the reader. The header counts as one nesting level. Repeated, recursive or
otherwise malformed `#:` headers are unsupported before the EDN reader runs. The
same rule applies to pure validation's canonical roundtrip.
Exactly one form is required; trailing forms and unsupported versions fail.
Read paths must be normalized absolute spellings. Symlink entries/ancestors are
rejected and final opens use NOFOLLOW, with before/after stamp checks. Trusted
storage is required; hostile concurrent swaps, parser CPU and FS latency are not
hard-bounded. No writes, catalogs, homes or dependencies are discovered implicitly.

Selection accepts at most32 validated definitions, one unambiguous skill per
namespace and ID (multiple versions are an explicit error, never latest-wins).
Namespaces are a required nonempty explicit vector. An optional operation vector
must name at least one existing operation in every selected namespace and nothing
outside that namespace selection. Missing/duplicate filters or identities fail
visibly. Results and pins sort by namespace then ID; operation names sort by str.
Full definitions stay in the receipt so rendering can revalidate each pin/hash.

Rendering requires max-chars (1..1048576), measured in UTF16 code units like
Clojure count. Each selected skill, including all selected operations/invariants,
is one atomic canonical EDN block with a data-only label. A block that does not fit
is omitted whole with required/remaining character diagnostics; later smaller
blocks may fit. No invariant or Unicode sequence is clipped. Empty text is valid
when no block fits; its exact hash/count and incomplete receipt remain visible.
Output limits bound returned text, not already supplied data/serialization work.
