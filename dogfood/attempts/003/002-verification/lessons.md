# Verify the combined source and inspect native GitHub outcomes

Both full suites ran through Clajent task/map! with concurrency two, against the
target checkout's own source at `0a312ab`. BB 1.13.226 and JVM Clojure 1.12.5 each
passed 639 tests / 12,915 assertions, with zero failures/errors. The target's
tracked source, tests, examples and dependency/task files were fingerprinted
before and after; they were unchanged. Raw stdout/stderr and the terminal root
record remain local. The root was also published/read back through history.

The same saved workflow used gh/pr-view, gh/pr-checks and gh/api against the real
private repository. The remote head matched `0a312ab`, the PR was mergeable, and
both the native check summary and check-runs endpoint reported no checks. Native
exit 1 with the exact no-checks message became `:state :none`, not a claimed CI
pass. The caller separately inspected the receipt; the helper's checks-passed
label covers its local suite/tree checks, not independent review or integration.

The GitHub helper calls are synchronous and lack timeout/output bounds, as
documented. This successful bounded use does not establish process supervision.
Selected prior lessons: 015/005's failure/provenance checks, and 003/001's explicit
conflict outcome. No library implementation changed after these passing suites.
