# Integration and history reuse

- **Checked:** distinct example naming fixed the JVM namespace collision. Normal
  BB/JVM entrypoints and both broad suites passed; see `checks.edn` and its local
  per-command output references.
- **Checked:** new history adapters/publish/read preserved the first attempt's
  real agent and workflow results, plus this integration run's result. The
  manifest identifies those round trips; records remain under `raw/history/`.
- **Checked:** two separate publisher processes had one winner and one collision,
  and a fresh reader returned the winner. This adds process-isolation evidence
  to the implementation's thread-concurrency tests.
- **Important limit:** later review found admissible values that did not survive
  serialization unchanged. These green checks remain true for the captured
  candidate; they do not justify accepting it after the new defect was confirmed.
- **Bootstrap gap:** manifests, selected skill rendering and command capture
  still use small explicit host operations. History storage already replaces
  manual persistence for completed results. Future process/skills APIs can replace
  the remaining operations in new attempts without rewriting this evidence.
