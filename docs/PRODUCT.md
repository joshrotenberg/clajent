# Direction

clajent is the layer between Clojure and the agent CLIs: it runs `claude` and
`codex` turns and sessions with explicit requests and returns their results,
events and evidence as plain data. Provider identity, permissions, context and
process lifecycle stay explicit, and the CLIs keep their own login,
configuration and loop.

The library stays that narrow. The `clajent.mcp*` and `clajent.recall`
namespaces live here too: they offer subagent runs, recipes and session
history as plain functions and MCP tools. A user-level toolkit (mozzo) is built
from them in a separate repository. It succeeds cj with less: no workflows, no
merging, no resident kernel. Workflows, Git and GitHub helpers, a resident kernel and
frontends are built elsewhere (the `stack` branch holds what used to live
here) and come back only when they are part of running the CLIs themselves.

Subagent runs can be detached: a worker process of its own runs the turn, owned
by that worker and reachable through the shared store (wait, inspect, interrupt
from any server), so it outlives the server that started it. The library records
the run and hands a launcher references only; the application supplies the
launcher (a POSIX reference one is included). Detaching does not make a run
durable against a machine reboot or a killed worker: such a run reads as lost and
is never replayed, because rerunning a provider turn is not safe to do silently.

New providers that expose a headless or session mode fit the same contract: a
turn request in, a turn result out. Each is an entry in the provider registry
([DEVELOPMENT.md](DEVELOPMENT.md#providers)); the Gemini CLI is the first one
added that way, for one turn.

Output and configuration are EDN. JSON appears only where a provider defines it.
