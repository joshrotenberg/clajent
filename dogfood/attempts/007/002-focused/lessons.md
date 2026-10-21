# Focused behavior verified in both runtimes

BB1.13.226 and JVM Clojure1.12.5 each passed12tests/112assertions, zero
failures/errors, using proc/task-owned child commands with complete untruncated
capture, exit0 and visible cleanup. The ordinary workflow and terminal history
round-tripped; exact skills/context, lessons and dirty source patch are pinned.

Prelaunch cancellation/deadline probes created no child. A simulated failed force
termination reported the still-live child and failed cleanup after exactly one
destroy/force sequence; the fixture caller then explicitly cleaned up its known
native handle. This is evidence against hidden mutation retry, not containment.

The pipe-holder fixture showed a direct-child exit can leave a live descendant
and incomplete stream cleanup. Follow-up fixture cleanup now waits for its own
release acknowledgment, so removing the temporary directory cannot race the
descendant's marker read. Settled elapsed time now uses the same captured value
as duration. Full suites/examples are required for that final candidate.

No process namespace skill existed during these first checks: taskv3/contextv2
were deliberate caller guidance. Promote new process/task guidance only from
the verified source and actual effects. Existing wrappers, scheduler semantics,
Git/GitHub adapters and original app/trial state remain unchanged.
