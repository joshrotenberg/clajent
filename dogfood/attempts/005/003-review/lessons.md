# Review finding

The read-only reviewer requested changes: the existing plain-data predicate
accepted some values whose printed representation was not strictly readable or
did not retain equality. The result could claim publication success and occupy
its immutable ID permanently while becoming unreadable or changed.

The caller confirmed all three examples independently in BB and JVM attempts:
Java Instant emitted an unsupported object tag, a whitespace keyword produced
invalid map syntax, and Float lost equality after decoding. Java Date was a
successful control. See the subsequent reproduction manifests/checks; the
original full review remains local in `raw/provider.edn`.

The lesson is broader than these types: storage admission must verify the actual
strict encoding/decoding boundary before exposing a final name. A green suite
and an agent's completion are evidence, while independently checked acceptance
remains a separate decision. Native review thinking/progress events and reported
model metadata were retained without claiming they were tool executions.
