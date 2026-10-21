# First process-owned check attempt

The new ordinary Clajent workflow ran its own BB and JVM focused suites through
task/process! and clajent.proc, replacing synchronous host shell check execution.
Both child commands failed as data, preserving exit1, bounded stdout, empty
stderr, independent runtime/command IDs and completed cleanup. The workflow
retained its failed terminal root and exact history roundtrip; no provider ran.

Ten tests executed83assertions in each runtime: two failures and one fixture
arity error. The arity error was a caller test parenthesis mistake. Cancellation
assertions incorrectly looked for a root value: the existing task contract throws
after cancellation and preserves the completed process result in error data's
body-value. Caller corrects those assertions without altering run/task semantics.

Other exercised behaviors passed: dual-stream floods and byte/Unicode cuts,
literal argv and stdin EOF, failed executable/nonzero output, bounded waiting,
first-stop deadlines, graceful/forced termination, orphan-held pipes, cleanup
errors and hook removal. New probes will also cover prelaunch stops and ensure
failed force termination is not silently retried. Raw source patch/check outputs,
selected taskv3/contextv2 guidance and prior006 lessons are retained unchanged.
