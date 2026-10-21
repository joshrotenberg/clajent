# Post-repair reproduction

The same caller-owned reproduction now rejects Instant, the whitespace keyword
and Float before publication; Date still publishes and reads equal. This is a
new directory with the repaired source hash, leaving the original BB/JVM failure
evidence intact. The full suites independently exercise the same boundary in
both runtimes.
