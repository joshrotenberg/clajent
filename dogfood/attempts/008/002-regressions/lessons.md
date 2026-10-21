# Real boundary failures reproduced on both runtimes

BB/JVM each ran14tests/85assertions with six failures, zero errors. They exposed
an unchecked symlinked parent in direct transcript reads, an unpaired-surrogate
clip, missing conflicting/malformed identity-content diagnostics, and a false
not-found claim when a scanned archive had no observed native identity.

Caller checks every ancestor under the chosen root, preserves conflicting native
identity facts, normalizes unexpected text/name fields with diagnostics, clips at
Unicode surrogate boundaries and makes unobserved identities inconclusive. An
additional caller inspection found that partial I/O errors must charge bytes as
they are consumed, not only on successful file return. Added fault/append probes
cover both that accounting and changing-archive observations. No cache, provider,
rg/zstd invocation, hidden home scan or recursive worker was introduced.
