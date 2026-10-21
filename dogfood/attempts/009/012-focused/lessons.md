# Pure reconciliation and structural identity order repaired

BB/JVM each pass27tests/178assertions, zero failures/errors, on committed75edf87.
Reconcile validates plain workflow format/summary/name/input directly without
wrapping a new history envelope or reading the wall clock. Checkpoint order uses
keyword namespace/name or string identity data, independent of caller printing.
Both specific failures from011 are now green. Prior010 remains an earlier tested
candidate, not final acceptance. schedulev1 stays byte-for-byte retained; publish
v2 for these verified usage lessons and select it in fresh controlled restart
proofs before current full verification and independent review.
