# Preserved attempts

Create `<issue>/<unique-attempt-id>/` before each actual execution. Start from the
[attempt template](../templates/attempt.edn) and follow the
[working loop](../README.md). Do not create a completed attempt from a plan or a
synthetic validation check. The [run-history attempts](005/README.md) include real
implementation/review turns, caller-owned integration and independent reproductions.

An attempt may remain failed, partial, rejected, cancelled or unknown. Preserve
its script, selected inputs and evidence, then link a new directory for the next
experiment. Keep raw outputs under that attempt's ignored `raw/` directory.
