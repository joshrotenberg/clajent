# Direction

clajent is the layer between Clojure and the agent CLIs: it runs `claude` and
`codex` turns and sessions with explicit requests and returns their results,
events and evidence as plain data. Provider identity, permissions, context and
process lifecycle stay explicit, and the CLIs keep their own login,
configuration and loop.

The library stays that narrow. Two layers over it live here too: the
`clajent.mcp*` and `clajent.recall` namespaces, which offer subagent runs,
recipes and session history as plain functions and MCP tools, and the
[kit](../kit/README.md), a user-level toolkit built from them: a few
general-purpose recipes, read-only except for `implement`, which commits in
its own git worktree, delegation and recall, and guidance for adding recipes. The kit succeeds cj with less: no workflows, no merging, no
resident kernel. Workflows, Git and GitHub helpers, a resident kernel and
frontends are built elsewhere (the `stack` branch holds what used to live
here) and come back only when they are part of running the CLIs themselves.

New providers that expose a headless or session mode fit the same contract: a
turn request in, a turn result out.

Output and configuration are EDN. JSON appears only where a provider defines it.
