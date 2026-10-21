# Clajent product direction

Clajent means the frontend and backend together. It is the intended successor
to Custode for now: one place to direct work, track outcomes, make decisions and
use Claude/Codex as interchangeable workers where their capabilities permit.
Useful results must justify added complexity. Bring proven Custode ideas across
as concrete needs arise.

## Reusable agent-work toolkit

The portable library also supports ordinary Clojure/Babashka scripts and REPLs
independently of the dashboard. Extract general-purpose tools and their tests
from Babagent into Clajent, starting with Git and GitHub data APIs. Keep BBA CLI
commands, configuration layers and CLI task dispatch in Babagent. Clajent owns
reusable task execution and scheduling as library capabilities. Library calls take
explicit inputs and storage/execution context rather than inheriting BBA state.
Preserve full Babashka compatibility alongside the existing JVM API. See
[AGENT-TOOLS.md](AGENT-TOOLS.md) for the implemented slice and next extractions.

## One-off work

Research, reviews and Clajent-wide memory work are first-class uses alongside
ongoing projects. A one-off request can belong to a project or the workspace.
The desired result and its destination matter more than maintaining a session.

Proposed minimal flow:

1. Submit a question/task, desired deliverable and destination.
2. A fresh worker does the work; progress appears while it runs.
3. Save the report, review or memory note with its scope, provenance, source
   references, status and enough context for a follow-up. Distinguish generated
   findings from settled decisions.
4. Release the worker and clear it from active work. Keep the result discoverable
   in its destination and work history. Preserve execution evidence according to
   the existing retention policy; completion does not imply deleting native history.
5. Follow up from the result. A fresh worker can receive bounded saved context;
   an available native continuation reference is an optional convenience. Neither
   discoverability nor follow-up should require an idle process or session card.

Persistent project leads can request the same one-off work. Project-scoped and
workspace-scoped results should use the same basic work/result flow. A memory
note is a scoped saved result; storage technology can change independently.

This is product direction, not an implemented feature. The immediate build
sequence remains candidate verification and the first code-work loop. Keep that
shape useful for research/review/memory outcomes too, then add the small one-off
flow. The dashboard's existing local state and artifacts are sufficient for the
first experiment; Datomic remains optional until actual use earns it.
