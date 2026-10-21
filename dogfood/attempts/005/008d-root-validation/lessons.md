# Same probe, repaired contract

Repeating the exact saved Clajent probe against the repair returned the original
record through both exact lookup and query. The source stayed unchanged during
the check. The original failing probe and fixture remain untouched.

The cursor now binds the original validated store root string and per-record
limit. Publication, lookup and enumeration therefore agree even through a
symlink followed by `..`; a differently spelled alias needs a fresh query.
