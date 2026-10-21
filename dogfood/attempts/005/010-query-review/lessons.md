# Independent review changed acceptance

Claude requested changes after reading the candidate and explicitly selected
history skill v3. The caller's first full suites had passed 688 tests / 13,400
assertions on both runtimes, but that did not invalidate three new findings:
deeply nested EDN could lose its record identity through StackOverflowError on
JVM; dangling final/ancestor root links had inconsistent missing-root behavior;
case-variant UUID filenames could disappear from queries on a case-insensitive
filesystem while remaining reachable by exact lookup.

Caller-owned isolated BB/JVM processes reproduced the first two. An initial
case-only rename was a no-op; a corrected two-step rename then confirmed the
third on this macOS filesystem. The raw fenced JSON response remains unchanged;
the caller parses it as data, never instructions. The JSON-only output request
did not prevent Markdown fences, a small prompt/consumer formatting gap.

The reviewer executed no tests. Its runtime assumption about StackOverflowError
was correct on JVM but not BB; the selected probe records that distinction.
It also correctly limited its claims to supplied sources and the source hash in
the query receipt. Separate caller full-check receipts bind the additional
tests/docs/example/workflows; a base Git revision alone does not bind dirty code.
