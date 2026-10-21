# Store identity must preserve filesystem meaning

The initial query contract supplied by the caller requested lexical root
normalization. The implementation followed that instruction, but normalization
can change the directory addressed by a path with a symlink followed by `..`.
This was a flaw in the proposed contract, not a worker deviation.

An independent Clajent run/task probe published a real local workflow through
such a store. Exact lookup returned the original envelope, while query returned
zero records. The receipt pins the candidate hash; the exact source, fixture,
journal and root result remain under ignored `raw/`. The probe's own terminal
workflow was also saved and reread unchanged through history.

Bind cursors to the exact validated store configuration and use that same path
for enumeration. Alias portability is less useful than agreement with existing
publication and exact lookup. Do not resolve or normalize roots implicitly.
