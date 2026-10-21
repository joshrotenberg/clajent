# Final diagnostic noise reproduced; classification and stderr limits probed

Both runtimes ran48tests/236assertions with two failures/zero errors. Exact
unknown-accounting and thrown-call diagnostic sets contain extra capture/encoding
errors despite no observed mismatch/loss. Other new assertions passed: noisy
archive stderr retains exactly8192bytes with truncation diagnostic, dash-leading
space-containing archive paths work, and both classification-order limits match
observations. Document first-marker/unknown-only/reverse-order behavior explicitly
rather than claiming every mixed layout is split or recognized. Caller removes
only unobserved diagnostic claims and requires present decoded capture facts for
native success. Preserve this failed source snapshot and selected036 lessons.
