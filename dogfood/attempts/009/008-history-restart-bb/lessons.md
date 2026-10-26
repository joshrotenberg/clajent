# Known terminal history selected across a real owner-process boundary

Both owner phases completed in distinct native processes. Before exiting, the
old owner published its actually completed synthetic run to explicit immutable
history and captured another active run plus never-started work. The new owner
read exactly the finished schedule's retained UUID from that history, supplied
its result explicitly to reconcile/restore and verified matching identity/name/
input. The active run remained unknown; no handler or run was launched on restore.
Explicit skip/acknowledgement only advanced the cursor beyond the injected clock.

Raw before/after checkpoint/manifests, explicit terminal history, exact fixture,
process start/PID/exit/EOF/cleanup and selected guidance are retained. The root's
terminal envelope also round-tripped exactly. BB/JVM agree on11284 rendered
characters/context hash. The unchanged protected source is b93d448/e5dd122; the
fixture-only addition makes explicit-history evidence stronger than006/007's
retained summaries. These prior attempts did not consume the later schedule guide;
its provenance may name observed API use, not retroactively selected guidance.
