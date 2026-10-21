# Implementation observations

- **Observed:** the public run/task/agent APIs drove a real bounded implementation.
  `workflow.clj` and `attempt.edn` pin the code, inputs, library and selected skill;
  the original native output and journals remain under local `raw/`.
- **Checked integration defect:** assigning the example the library's resource
  path made JVM aliases load the example first. Source-first focused checks passed
  without proving supported default entrypoints worked. The failed command is
  retained in `raw/observer-events.edn`, and the final report in `raw/provider.edn`
  explicitly retained this concern. Assign distinct example paths in future prompts.
- **Acceptance:** host/provider completion produced a candidate requiring
  integration. [The next attempt](../002-integration/attempt.edn) supplies that
  integration and exact import of this attempt's original results.
- **Later finding:** the independent review and BB/JVM reproductions rejected
  the original persistence guarantee for some printable values. Preserve this
  candidate as evidence; its green checks did not make the finding disappear.

This was one implementation assignment, not a model comparison. Native usage
counters remain as reported; missing cost/model identity is not inferred.
