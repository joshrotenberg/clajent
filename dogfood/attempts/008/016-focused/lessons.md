# Unicode membership and provider coverage verified

BB/JVM each passed25tests/114assertions, zero failures/errors. The Greek full
term and lone sigma regressions now match, provider coverage is explicit, and
the pre-existing NUL rejection remains verified. Earlier expansion/surrogate,
lineage, exact-ID, roots, bounds and changed-archive tests still pass.

The search contract now specifies per-code-point simple upper-then-lower Unicode
folding. It has no locale/context dependency, normalization or expanding full
case fold. Native source correspondence, full suites/examples and another
independent review are still required before acceptance/integration.
