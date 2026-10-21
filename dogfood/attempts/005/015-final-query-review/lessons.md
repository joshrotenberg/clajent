# Final approval and scoped follow-up

Claude approved the repaired API, explicitly selecting history skill v4 and
receipts that bind the uncommitted candidate by source hashes. It executed no
checks; caller-owned BB/JVM suites, isolated probes and real-history queries
remain the actual validation evidence.

One low-priority documentation point was addressed afterward: exact lookup
follows filesystem case rules, while query detects noncanonical directory-entry
spellings. This changed only documentation, leaving tested runtime/test/example/
guidance/workflow files unchanged.

The reviewer optionally suggested pinning the exact exception class for a real
deep-nesting parse in the suite. The caller kept that test focused on the portable
contract (candidate ID/cause preservation): JVM stack size/parser changes can
alter the underlying error. An injected StackOverflowError regression explicitly
tests that wrapping on both runtimes, and isolated probes preserve the actual
JVM-versus-BB behavior observed here. No extra runtime change or broad test repeat
was warranted for that optional suggestion.
