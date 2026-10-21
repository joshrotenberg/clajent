# Repair the contract without changing existing store behavior

A second real Codex task through the saved Clajent workflow removed implicit
root normalization, bound cursors to the exact validated store configuration,
and added a real symlink-parent/`..` pagination regression with safe cleanup.
The worker reported 29 focused tests / 375 assertions on BB and JVM and both
history examples passing. Caller-owned broad checks are recorded separately.

The original failed probe passed unchanged after repair on both runtimes, with
the same source hash. Exact path identity deliberately gives up cursor reuse
through differently spelled aliases, keeping query consistent with publication
and exact reads. This corrects the caller's initial design mistake.

The repair selected history skill v2 and the failed probe as explicit evidence.
Skill v3 then incorporated the query and exact-root lessons for independent review.
