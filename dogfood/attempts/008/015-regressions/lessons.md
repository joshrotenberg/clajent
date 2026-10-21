# Two findings reproduced; the NUL finding was independently disproved

BB/JVM each ran25tests/114assertions with three failures/zero errors: two Greek
sigma literal misses and an exact-provider lookup with no configured coverage.
The NUL case passed before repairs because the existing shared text validator
already checks it before native Path construction. Do not claim a NUL fix.

Caller repairs context-free Unicode simple folding and requires an explicit root
for exact lookup's provider. Existing folded/original-coordinate mapping remains
as a width-change fallback. Fresh016 verifies the changed source; earlier013
results are not current-candidate evidence.
