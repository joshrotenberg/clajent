# Independent source review found a real parser-boundary defect

Tools-disabled Sonnet requested changes with one medium/four low findings. New
032 reproduces seven failures on both runtimes. A CR-terminated comment bypassed
the lexical preflight; checks count EDN-reader calls, so rejection after parsing
cannot masquerade as rejection before parsing. Re-checkpointed diagnostic markers
also invented data omission; non-text fields lost data without a marker.

Fix the CR/LF terminator mismatch, translate reader stack exhaustion, preserve
summary idempotence and make non-text omission explicit. Broaden the actual
restart fixture's start-interception scope through acknowledged skip and final
assertions. Remove obsolete private enable code without broad API changes.
The unknown-schedule error kind remains invalid-input; message text is not a
promised stable API. Keep all five dispositions and require new source evidence.

033 had only a caller fault-injection fixture failure on BB: its native image
cannot reflectively construct StackOverflowError. Corrected034 executes real
5000-depth preflight checks on both runtimes and reserves artificial constructor
injection for JVM;35tests/224assertions BB and35/226JVM pass. No earlier green
verification or this rejected review admits the changed protected source.
