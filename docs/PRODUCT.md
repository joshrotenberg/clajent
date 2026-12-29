# Direction

clajent is the layer between Clojure and the agent CLIs: it runs `claude` and
`codex` turns and sessions with explicit requests and returns their results,
events and evidence as plain data. Provider identity, permissions, context and
process lifecycle stay explicit, and the CLIs keep their own login,
configuration and loop.

The library stays that narrow: provider access, one turn and sessions. Product
behavior belongs in the layer above. Runs a lead can await, named agents,
tasks, review workflows, MCP tools and session history are built in
[banco](https://github.com/joshrotenberg/banco), which wraps clajent. The
`clajent.mcp*` and `clajent.recall` namespaces that once offered some of that
here are kept on the `mcp-recall` branch, and cj, the resident kernel and the
toolkit namespaces on `stack`; see [PARKED-APPS.md](PARKED-APPS.md). They come
back only when they are part of running the CLIs themselves.

New providers that expose a headless or session mode fit the same contract: a
turn request in, a turn result out.

Output and configuration are EDN. JSON appears only where a provider defines it.
