# Preserved attempts

Create `<issue>/<unique-attempt-id>/` before each actual execution. Start from the
[attempt template](../templates/attempt.edn) and follow the
[working loop](../README.md). Do not create a completed attempt from a plan or a
synthetic validation check. Integration attempts are under 015, 003, 004, 012 and
013. The [run-history attempts](005/README.md) retain actual implementation/review
turns and independent caller reproductions.

An attempt may remain failed, partial, rejected, cancelled or unknown. Preserve
its script, selected inputs and evidence, then link a new directory for the next
experiment. Keep raw outputs under that attempt's ignored `raw/` directory.
