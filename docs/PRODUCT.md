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

Review and merge the existing toolkit stack before expanding it. Work one bounded
issue per 45-minute interval, with meaningful caller checks and independent review.
The queue lives in [ISSUE-CADENCE.edn](ISSUE-CADENCE.edn).

Use the toolkit to build itself. Preserve exact trial code, selected inputs,
native outcomes, caller acceptance and failed attempts. Reuse historical evidence
deliberately, never as implicit instructions or automatic replay. Derive versioned
namespace EDN skills from checked usage patterns and retain selected old versions.

Historical results are evidence, not current process liveness or interpreter
recovery. A saved journal does not imply restart restoration. Add recovery,
persistent services, frontend attach/detach and broader orchestration only through
their own verified contracts after the underlying library pieces are useful.
