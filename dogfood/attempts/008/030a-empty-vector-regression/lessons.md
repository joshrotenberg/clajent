# Caller caught an empty-vector projection repair regression

Both runtimes ran47tests/219assertions, two failures/zero errors. Removing empty
unknown-only items had made valid empty Codex content/summary vectors contribute
:unsupported-content and incomplete coverage. This is a caller-introduced repair
regression, distinct from028's findings. Preserve empty supported arrays as an
explicit internal omission with no item and no diagnostic; keep missing/malformed
scalar content diagnostics. New focused030b verifies that branch and all prior
findings. Source snapshot, v4 guidance/028 lessons and exact history are retained.
