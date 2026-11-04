# Direction

clajent is the layer between Clojure and the agent CLIs: it runs `claude` and
`codex` turns and sessions with explicit requests and returns their results,
events and evidence as plain data. Provider identity, permissions, context and
process lifecycle stay explicit, and the CLIs keep their own login,
configuration and loop.

The library stays that narrow. Workflows, Git and GitHub helpers, history,
recipes, a resident kernel and frontends are built over it elsewhere (the
`stack` branch holds what used to live here) and come back only when they are
part of running the CLIs themselves.

New providers that expose a headless or session mode fit the same contract: a
turn request in, a turn result out.

Output and configuration are EDN. JSON appears only where a provider defines it.
