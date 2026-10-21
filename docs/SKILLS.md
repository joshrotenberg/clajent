# Namespace-aligned skills

Design proposal for [issue #11](https://github.com/joshrotenberg/clajent/issues/11).
`clajent.skills` is planned, not implemented by this document. The current
[task skill](../dogfood/skills/clajent/task.edn) is versioned EDN guidance that can be read
explicitly with ordinary EDN tools today. Version 3 distinguishes observed API usage
from verification of guidance; versions 1 and 2 are archived unchanged. It is not
automatically loaded.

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

These signatures are proposals to validate in the first library PR:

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
reserved for selection and testing of the rendered guidance. These are proposed
schema semantics for #11; no implemented validator or new status is implied.

Earlier history skill versions retain their original provenance vocabulary:
:reviewed refers to reviewed API behavior/lessons, and :verified-attempts includes
API checks as well as guidance selection. Consult each attempt's pinned skill
list before claiming that a version was sent to a provider. Those immutable
versions are not silently rewritten to the newer task-v3 distinction; #11 must
make any accepted schema/compatibility interpretation explicit.
