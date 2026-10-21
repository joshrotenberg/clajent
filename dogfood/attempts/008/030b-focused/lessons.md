# Empty supported arrays and all review repairs verified

BB and JVM each passed47tests/219assertions, zero failures/errors, with unchanged
candidate, untruncated EOF/completed cleanup and exact terminal history.030a's
repair regression is fixed: supported empty vectors add neither item nor diagnostic;
unknown-only vectors count omissions without offsets, while missing/scalar malformed
content retains diagnostics. Existing mixed-root/native-child, accounting/throw,
custom memory, tied-cap, Unicode and prefix-loss tests still pass.

The width seam uses with-redefs on the private fold-point under the tested default
BB/non-direct-linked JVM; no direct-linking test claim is made. Whole-capture UTF8
loss remains a documented/tested boundary, not a silently repaired proc feature.
Retain030a and all earlier failed drafts/regressions separately.028/025 lessons
and v4 guidance are pinned. Commit, repeat final codec proofs, full suites and
independent review before admission; provider completion never admits source.
