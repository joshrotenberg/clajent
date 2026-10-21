# Independent review requests changes: captured diagnostics need a checkpoint boundary

Tools-disabled Claude requested changes with one medium and eight low findings;
it executed no checks. The actual request used runtime-rendered schedulev2 at6150
characters, with raw/canonical/operation/rendered pins. Provider success is not
acceptance; no review acceptance or merge exists.

The medium is availability: automatically captured handler/launch error data can
carry metadata or exceed checkpoint limits, blocking the entire checkpoint.
Preserve full errors in original live results/history but serialize explicit
bounded diagnostic summaries in checkpoints. Add failures before repair. Also
cover structural tick ordering, superseding live recovery flags after a new
launch, and projection of irrelevant full-result fields before evidence limits.
Keep native add! input compatibility and document its stricter checkpoint
boundary. Clarify latest-run-only checkpoints and acknowledgement/older immutable
evidence rather than silently claiming an old unknown run settled. Tighten pending
node-budget accounting and clarify that the review's billion-push example is not
a reproduced measurement (the existing depth/DFS bounds also constrain work).
Update stale status and retained journal/recurrence limits. The title typography
note is editorial, not a runtime defect. Retain all earlier source and skill pins;
current source needs new verification and independent review after fixes.
