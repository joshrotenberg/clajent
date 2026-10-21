# First test draft failed to load

Both BB and JVM rejected the draft before assertions ran: an extra close ended
an exact-lookup test's local binding too early. Caller repaired the actual
parentheses by inspecting the forms; no formatter or provider ran. An intermediate
load-only repair was incomplete and then corrected before allocating fresh002.
These are test-draft failures, not library behavior regressions. All original
source/dirty patch, process results and terminal history remain in001/raw.

A separate caller preparation typo passed relative cwd to git/resolve-commit;
the existing validator rejected it before input/attempt creation. The corrected
preparer uses an explicit canonical absolute cwd. Process-owned checks themselves
still ran through task/process!, retaining both failures. No native provider or
Due process was invoked. A comparison remains deferred: this is deterministic
source/fixture work and the denied implementation-worker boundary is preserved.
