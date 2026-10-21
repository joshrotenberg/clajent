# Exact bounds and current source pass on both runtimes

BB/JVM each pass25tests/175assertions, zero failures/errors, including exact100000
nodes/1024schedules/10000collection/depth32 with one-over rejection and all prior
restore/identity/persistence/resume/storage cases. Core source is committedb93d448;
no protected source changed since this attempt. The only pending changes correct
the caller child fixture's self-PID assumption, independently covered by retained
native process receipts. Actual child restart proof remains required, then full
candidate checks/example and independent other-provider review.
