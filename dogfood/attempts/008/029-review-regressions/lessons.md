# Caller test-draft delimiter failure retained

BB and JVM failed while loading the newly added review-regression draft, before
running assertions: an extra closing delimiter in the final UTF8-cut test. This
is a caller test-authoring failure, not evidence of a library regression. Source
snapshot, selected v4 guidance/028 lessons, process results and exact terminal
history remain retained. Repair only the draft's delimiters, then use a fresh
029a attempt against the same unchanged library before applying review fixes.
