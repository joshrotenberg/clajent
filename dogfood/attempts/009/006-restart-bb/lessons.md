# Controlled owner-process exit and passive fresh-process restoration

The old-owner child exited with a captured active synthetic run. A distinct
new-owner process read the same checkpoint and restored all entries paused,
without invoking a handler or run. It preserved active/terminal/never-started
classification and refused unknown resume without acknowledgement. Explicit skip
advanced the future cursor to110 at clock100 without replay. A second checkpoint
kept the old unknown outcome. Native PID/start/exit, complete EOF/cleanup and raw
before/after manifests are retained; original apps/providers were untouched.

BB/JVM proofs agree on11284 rendered characters and exact guidance hash, with
raw/canonical/operation pins matched by namespace rather than vector position.
Core sourcee5dd122 is unchanged; root history round-tripped exactly. These are
synthetic controlled owner-exit proofs, not arbitrary interpreter continuation
or real provider reconnection. Next tighten the fixture to explicitly publish/read
known terminal history as well as its retained checkpoint summary, then run full
candidate suites/example and independent review.
