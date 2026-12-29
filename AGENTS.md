# Working on clajent

clajent is a Clojure/Babashka library that runs the `claude` and `codex` CLIs
and returns their results as EDN. Read [README.md](README.md) for the library
and [docs/DEVELOPMENT.md](docs/DEVELOPMENT.md) for layout, workflow, and checks.

- Work on a branch and open a PR; do not commit to `main`.
- Run `bb check` from the repository root before pushing; it must report
  `:ok? true`. It runs the suite on Babashka and the JVM, clj-kondo (no errors
  or warnings), and the link, em dash and commit message checks.
- Public namespaces are `clajent.core`, `clajent.session`, `clajent.claude`
  and `clajent.codex`. `src/clajent/internal/` is private.
- clajent is provider access only: one turn and sessions. Product behavior
  (runs to await, named agents, tasks, MCP tools, history) belongs in banco,
  which wraps clajent, not here.
- Keep library functions explicit: absolute `:cwd`, plain data in and out,
  nothing started on require.
- Output and configuration are EDN. JSON appears only where a provider defines
  it (its streams, JSON Schema for structured output).
- Tests must not start real providers. Live tests are opt-in.
- `clajent.mcp*` and `clajent.recall` live on the `mcp-recall` branch; cj, the
  kernel stack and the toolkit namespaces on `stack`; application work on
  `apps-paused`. Keep all three out of `main`.
