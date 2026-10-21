# Review-driven availability and consistency fixes pass

BB/JVM each pass31tests/195assertions, zero failures/errors. All three metadata/
oversize/deep automatically captured error payload cases now checkpoint as terminal
with explicit :data-omitted summaries; original run error data stays unchanged.
A newer owned launch clears old live recovery flags, tick uses structural order,
and irrelevant large full-result fields no longer block evidence reconciliation.
Pending-node admission now rejects an already excessive frontier before pushing.
The review's billion-push estimate was not reproduced and ignores existing DFS/
depth constraints; the new budget guard still makes the frontier cap explicit.

Native registration input compatibility remains intentionally broader; validate a
paused checkpoint before enabling work when persistence is required. Checkpoints
retain the latest run, not an acknowledgement ledger; keep prior immutable unknown
evidence. New source/guide versions must be pinned in fresh restart/full/review
attempts. Prior016 changes-requested review remains unaccepted, not overwritten.

A later supplementary diagnostic-text test had a caller delimiter typo during
load, before a new saved attempt. Its failed draft is retained as raw/later-
diagnostic-draft.clj, distinct from what018 executed. The typo is corrected for
future checks; it is not represented as a scheduler or paid-provider failure.
