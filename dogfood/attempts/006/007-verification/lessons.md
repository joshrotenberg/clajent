# Repaired candidate: fresh verification, no replay

BB and JVM full suites each passed 730 tests/13697 assertions, zero failures or
errors. Both context examples passed. The completed Clajent root/history and
all command runtime/timing receipts are retained. Source fingerprints remained
unchanged from before to after the checks.

The caller's preceding commit command stopped at a README trailing-blank-line
check, so this verification truthfully pins a dirty candidate at ab1a470 rather
than claiming that commit contained the repairs. Acceptance must bind these
actual content hashes to a later clean committed candidate before the final
blob/path/mode tree gate; the original source snapshot remains unchanged.

The outer one-off bb launcher had an extra trailing closing delimiter, parsed
only after the completed workflow returned. Outer exit was1; all four child
commands and the root completed successfully. The caller inspected actual
effects/receipts and did not rerun or relabel that launcher as successful. Future
launches use a saved input and a simple load-file/-main call. This is bootstrap
launcher friction, not a library/provider failure or permission bypass.
