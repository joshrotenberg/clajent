# Negative verification is evidence too

The caller deliberately substituted one read-only ref-resolution result with an
incorrect SHA. The actual host run failed, its saved history remained readable,
and the selected manifest correctly reported checks-failed. No Git ref or source
was changed by the probe. This independently exercises the corrected failure
labeling rather than inferring it from a green run.

The exact injection wrapper is the primary captured workflow; the verifier source
it invoked is retained and hashed locally. The deliberate failure is a successful
probe, not a failed implementation or permission to replay mutations.
