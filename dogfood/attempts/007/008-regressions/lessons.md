# Settlement and reader failure reproduced

Both runtimes ran17focused tests/136assertions with seven failures, zero errors.
The synthetic close-worker creation Error left the old handle pending; its
direct child had exited, so no unknown native mutation was retried. A reader
Error surfaced only as generic cleanup failure without stream attribution.
Raw failed outputs, source patch, selected guidance and terminal history remain.

Caller adds a no-thread/no-native-retry settlement fallback that records failed
cleanup and unknown facts honestly, preserving renderable prefixes and explicit
capture-error if rendering fails. Reader workers catch Throwable and retain the
stream execution error. Post-launch status/phase now share the stop lock. These
follow review007's low findings; its provider approval was never caller acceptance.
Fresh full source verification and independent review are still required.
