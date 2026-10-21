# Settlement fallback and stream attribution verified

Fresh BB/JVM focused checks each passed18tests/141assertions, zero failures or
errors. The outer workflow again used task/process!, with full EOF/untruncated
capture, exit0, completed cleanup and exact terminal-history roundtrip.

The guarded supervisor now catches failures from cleanup collection and settles
without starting another thread or repeating a native mutation. Stop intent,
execution errors, observable native exit and renderable bounded prefixes survive;
unknown pending facts stay nil. A second rendering failure yields nil text and
capture-error instead of fabricated empty output. Reader Throwables retain stream
attribution. Post-launch status/phase share the control lock.

The failed008 regression remains intact. Full suites/examples and independent
review are required for this changed lifecycle source before caller acceptance.
Fatal host resource exhaustion can still prevent recording when no host code
can run or allocate; no absolute VM-survival or process-tree guarantee is claimed.
