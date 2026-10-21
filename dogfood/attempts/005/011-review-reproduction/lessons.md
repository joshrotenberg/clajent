# Reproduce assumptions in isolated runtimes

The saved Clajent workflow launched separate BB/JVM processes with caller-owned
fixtures. JVM raised an unwrapped StackOverflowError for deeply nested EDN; BB
returned an ordinary invalid-input error with the candidate ID. Both reproduced
the dangling final-versus-ancestor root inconsistency.

The case-only Files.move did not change the enumerated filename on this
case-insensitive filesystem, so that part of the initial probe did not establish
or refute the review finding. The subsequent probe uses an intermediate name
and inspects the actual directory entry. Preserve unsuccessful reproductions as
well as successful ones; validate the probe's mutation, not only its return code.
