# BB reproduction

The caller-owned Clajent workflow reproduced all three review claims against
the captured pre-repair source hash. `checks.edn` records unreadable Instant and
whitespace-keyword records, changed Float equality, and an unchanged Date control.
Broken published records remain in local `raw/`; they were not overwritten or
silently repaired. The independent JVM attempt repeated these observations.

A delimiter error in the caller's initial reproduction script was fixed before
its entrypoint could create an attempt or perform effects. The captured workflow
is the exact version that actually ran.
