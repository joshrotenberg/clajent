# Check the actual filename after mutation

Renaming through an intermediate name produced an actually uppercase UUID.edn
directory entry. Exact lookup with the original lowercase UUID still returned
the record on this case-insensitive filesystem, while query silently omitted it.
Both BB and JVM reproduced the omission. The probe also reconfirmed the other
review observations; source stayed unchanged during both processes.

The chosen repair rejects UUID-shaped case variants explicitly on every
filesystem. Unrelated names remain ignored but counted. This avoids a silent
filesystem-dependent gap without inventing renames or deduplication policy.
