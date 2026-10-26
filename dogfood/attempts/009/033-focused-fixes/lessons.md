# Product fixes passed JVM; BB fault-injection fixture was invalid

JVM35tests/226assertions passes; BB35/226has2failures from attempting a reflective
StackOverflowError constructor unavailable in its native image. Actual CR/LF
preflight rejection and diagnostic fixes already pass. Preserve this failure and
the original test draft.034 narrows only that artificial injection to JVM; real
5000-level nesting and zero-reader-admission assertions remain on both runtimes.
