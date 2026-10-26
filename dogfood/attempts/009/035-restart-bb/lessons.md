# Updated Babashka owner-exit proof covers the entire skip window

Two actual child processes write and restore on21ea345; the old owner exits
before the new process. Both completed/failed native history records match exact
latest UUIDs; the failed record retains10001data entries. The run/start! guard now
covers restore, both ticks, acknowledgement/skip and final assertions, recording
zero handler/start calls throughout that window. Passive restoration, preserved
unknown state, bounded diagnostics, EOF/cleanup and source/history checks pass.
Selected v3/task/proc/skills guidance and029/032/034lessons are pinned. No original
app/runtime/provider was stopped. An input-preparation expression had an extra
closing delimiter after its forms executed; both prepared inputs were inspected
rather than replayed. The proofs themselves completed normally and are retained.
