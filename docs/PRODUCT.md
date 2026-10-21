# Clajent product direction

Clajent is the general-purpose, portable Clojure/Babashka library for composing
agent work. Wrappers, sessions, jobs/tasks, scheduling, Git/GitHub, historical
results, context and namespace skills should compose through ordinary functions,
data and language control flow. Keep provider-native identity and permissions
visible and make storage, effects and lifecycle ownership explicit.

Main focuses on the library. Application frontends and application defaults are
parked on `apps-paused`; [PARKED-APPS.md](PARKED-APPS.md) records preserved work.
This keeps the prior dashboard experiments available without requiring a frontend
or daemon to use the toolkit. Babagent remains a separate consumer; ciurma and
the Fennel exploration remain independent.

Extract reusable tools and their behavior tests from Babagent, starting with Git
and GitHub data APIs. Keep BBA commands, configuration layers and task dispatch
in Babagent. Preserve Babashka compatibility alongside JVM Clojure, with explicit
execution inputs rather than inherited BBA state. See [AGENT-TOOLS.md](AGENT-TOOLS.md)
for the implemented slice and remaining extraction work. Clajent owns reusable
task execution and scheduling, with explicit execution/storage context.

Review and merge the existing toolkit stack before expanding it. Josh requested continuous integration of the existing PR stack on October 21.
Review and verify each PR sequentially without waiting for the heartbeat; resume
the 45-minute target cadence for later issues.
The queue lives in [ISSUE-CADENCE.edn](ISSUE-CADENCE.edn).

Use the toolkit to build itself. Preserve exact trial code, selected inputs,
native outcomes, caller acceptance and failed attempts. Reuse historical evidence
deliberately, never as implicit instructions or automatic replay. Derive versioned
namespace EDN skills from checked usage patterns and retain selected old versions.

Historical results are evidence, not current process liveness or interpreter
recovery. A saved journal does not imply restart restoration. Add recovery,
persistent services, frontend attach/detach and broader orchestration only through
their own verified contracts after the underlying library pieces are useful.
