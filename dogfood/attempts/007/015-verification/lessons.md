# Final consistency candidate verified through the product boundary

Committeda02561c passed752tests/13858assertions on BB1.13.226 and JVM
Clojure1.12.5, zero failures/errors. Both examples and the JVM native Throwable
message-conversion probe passed. All five commands used task/process! with
explicit limits/cwd/deadline, exit0, untruncated EOF and completed cleanup.
Fingerprints remained unchanged; exact terminal history roundtrip is retained.

The final consistency tests cover cheap await, Error-consistent force sequence,
rejection of cancellation during known-failure collection, and live-child fallback
with preserved stop/execution/unknown cleanup facts. Reader error/seal ordering
and post-seal primary reads are synchronized. The JVM proxy proves an actual
throwing getMessage cannot recursively prevent failure reporting; no subject
process was launched in that probe. Fatal host resource limits remain explicit.

Process skillv3 is archived unchanged; v4 promotes these verified patterns.
Taskv4 unchanged. The failed012/013 drafts and014 semantic regressions remain
distinct evidence. Independent016 is required for this actual source; earlier
approvals do not establish acceptance or integration. No native mutation retries,
recursive model workers, original app/runtime changes or Due execution occurred.
