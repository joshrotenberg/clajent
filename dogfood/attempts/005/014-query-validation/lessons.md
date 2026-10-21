# Reuse the expanded history after review repairs

The next saved Clajent workflow imported 20 actual workflows and eight actual
agent results, now including the first query acceptance run, rejected review,
failed reproductions and repair. All 28 records (824,531 source bytes) traversed
ten pages in the independently expected order, with exact result preservation.
Fresh BB/JVM processes resumed the same cursor page; all filter, budget,
nonmatching-corruption and publication-ahead checks passed again.

The shared workflow now takes its identity from the fresh attempt directory and
records an explicit 16 MiB per-record limit, including for its own saved terminal
workflow. Earlier captured workflows/configurations remain unchanged. The larger
limit is caller policy, not a hidden default. This run selected v3; the verified
edge-case lessons were then added to v4 for final independent review.
