# Fresh candidate checks

Ordinary Clajent run/task verification on committed d7a4287 ran sequential BB
and JVM suites and the context example in both runtimes. All four commands
passed; source fingerprints remained unchanged. Full raw command output and
runtime identities are retained locally. Provider and caller acceptance are
separate: this attempt invoked no provider and does not accept or integrate code.

The optional-PR verifier now supports local pre-PR checks with an explicit
not-requested remote result. Fresh remote PR gates are still required for merge.
