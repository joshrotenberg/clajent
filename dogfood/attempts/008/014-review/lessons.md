# Independent review found contextual Unicode folding

Claude requested changes: whole-string ROOT lowercasing can miss an identical
Greek substring due to final-sigma context. Caller reproduced both Greek misses.
Caller also accepts rejecting exact lookup when no selected root covers the
requested provider, rather than an empty not-found observation.

The NUL-path finding is disproved for this actual source: absolute! already calls
t/text! before constructing File/Path, and that shared validator rejects NUL.
New015 regression passes this check on both runtimes without a NUL repair.
015 ran25tests/114assertions with three failures/zero errors (two Greek and one
provider-coverage). Raw JSON review/config/builder/events remain unchanged.

Caller uses context-free Unicode simple upper-then-lower per code point, with
original-source offset mapping retained. This is not full expanding Unicode case
folding or normalization; docs state the exact rule. No new framework/provider,
parser-depth promise or native archive mutation is introduced.
