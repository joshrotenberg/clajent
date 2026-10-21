# Repaired full candidate verified through owned processes

Fresh BB1.13.226 and JVM Clojure1.12.5 each passed745tests/13825assertions,
zero failures/errors, on committed7a2ae9c. Both synthetic examples passed. All
four commands used task/process!, preserving actual exit0, EOF/untruncated
bounded output, independent runtime/command IDs and completed cleanup. Target
fingerprints remained unchanged; the terminal run/history round-tripped.

The six failing assertions from005 now pass. Execution-error is retained even
when cancellation/deadline determines primary status. Supervisor Throwable cannot
become false success. Launch admission is atomic and visible as launching, while
native launch remains outside the stop lock; an admitted launch race is honestly
described as possible effects followed by stop/collection. No hidden retry.

Process skillv1 is archived unchanged and v2 promotes these verified findings.
Taskv4 remains unchanged. Final independent review is pending; provider completion
does not establish caller acceptance or integration. Raw evidence and all failed
attempts remain retained; no old app/runtime/ref or paused trial was modified.
