# Reproduced all independent review findings

Both BB/JVM ran15focused tests/128assertions: six failed, zero errors. The
regressions demonstrate that cancelled transport failure lost its details,
a synthetic non-Exception launch Throwable became false success, and launch
admission had no visible/atomic marker. Actual failed output/status/cleanup and
terminal history were retained through task/process!, with current taskv4 and
contextv2 explicit guidance. This does not relabel earlier003 as verification.

Caller repairs those exact paths: preserve execution-error independently of
stop intent, catch Throwable in the supervisor, and atomically mark launch
admission while keeping native launch outside the control lock. The contract
explicitly describes a stop racing an admitted launch as stop/collection of a
possibly started child. No claim that cancellation undoes native effects.

Original review004 remains changes-requested. Next candidate requires fresh
full BB/JVM checks/examples and final independent review. Earlier skills/attempts
remain immutable; new guidance versions follow verified repaired usage.
