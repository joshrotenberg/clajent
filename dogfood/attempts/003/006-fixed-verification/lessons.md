# Fresh verification after the reproduced fixes

The saved Clajent workflow ran the actual target BB and JVM suites sequentially.
Each passed 641 tests / 12,927 assertions with zero failures/errors, including
the regressions that failed five assertions in 005. Higher-level Git readers
now avoid optional index writes, status overrides hiding display settings, and
GitHub check errors retain canonical cwd plus parsed body.

BB reported runtime1.13.226/Java25.0.4 with command-id003-006-bb, from
10:34:40.774138Z to10:35:54.556701Z (73781ms). JVM reported Clojure1.12.5/Java21
with command-id003-006-jvm, from10:35:54.557837Z to10:37:08.873464Z (74315ms).
These identities come from each child, not the BB workflow host. Original 002
timings remain unchanged and are not used to compare runtime performance.

The fingerprint map in checks.edn covers tracked src/test/examples/dependency/
task files before and after these checks. Docs and trial curation are separate.
The external execution driver remains30903a2. Raw outputs, failed evidence and
terminal history remain local; the completed root round-tripped through history.
Real GitHub metadata still reported no checks, not a hosted test pass. Final
independent acceptance remains separate from these caller-owned checks.
