# Full suites passed; executable example correctly blocked acceptance

Both BB/JVM suites passed768tests/13954assertions, zero failures/errors, but the
example failed in both runtimes before starting its run: the caller supplied a
keyword name to the existing string-only run API. The attempt is failed, with
all four process results, source fingerprints and terminal history retained.

Caller repaired the example to use a string and added a test executing the actual
search-to-reference example. Fresh checks on that changed example/test candidate
are required; these earlier green suites are not evidence for the repair. All
commands still used task/process!, with untruncated EOF and completed cleanup.
