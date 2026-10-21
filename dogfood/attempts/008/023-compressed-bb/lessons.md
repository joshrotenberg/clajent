# Real zstd rejected the ambiguous memory argument

The saved Clajent workflow compressed both selected prior native Claude data and
an invented Codex record using actual zstd1.5.7. Its first recall lookup failed
inconclusively with :decompression-failed, exit11 and zero expanded bytes. The
original fixed argument -M64 was rejected as out of bound; explicit -M64MiB
successfully yielded681914bytes in a caller diagnosis without archive writes.
Native help describes megabytes but its CLI parser requires an explicit suffix
for this intended bound. The fixture had only checked a -M prefix and missed it.

This is a caller implementation/fixture defect, not Due or proc failure. Tighten
the fixture to the exact default -M64MiB and rerun both focused checks and real
codec proofs in fresh directories. Root failure, artifacts, selected skills/
lessons and exact terminal history remain retained; provider not invoked.
This attempt does not establish compressed identity/provenance acceptance.
