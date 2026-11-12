# Working on clajent

clajent is a Clojure/Babashka library that runs the `claude` and `codex` CLIs
and returns their results as EDN. Read [README.md](README.md) for the library
and [docs/DEVELOPMENT.md](docs/DEVELOPMENT.md) for layout, workflow, and checks.

- Work on a branch and open a PR; do not commit to `main`.
- Run `bb check` from the repository root before pushing; it must report
  `:ok? true`. It runs the suite on Babashka and the JVM, clj-kondo (no errors
  or warnings), and the link, em dash and commit message checks.
- Public namespaces are `clajent.core`, `clajent.session`, `clajent.claude`,
  `clajent.codex`, `clajent.recall`, `clajent.mcp` and `clajent.mcp.*`.
  `src/clajent/internal/` is private. `clajent.mcp*` need presa, which clajent
  does not declare; `bb.edn` and the `:test` alias add it for the tests.
  `clajent.mcp.recipe/run!` parses command lines with babashka.cli, built
  into Babashka; the `:test` alias adds `org.babashka/cli` for the JVM, and
  `babashka/fs`, which the kit's tasks use, for `kit_test`.
- `kit/` is the user-level toolkit over the library. Its recipes load no user
  settings, and all but `implement`, which commits in its own worktree, are
  read-only; `kit/README.md` says why and how to add one.
- Keep library functions explicit: absolute `:cwd`, plain data in and out,
  nothing started on require.
- Output and configuration are EDN. JSON appears only where a provider defines
  it (its streams, JSON Schema for structured output).
- Tests must not start real providers. Live tests are opt-in.
- cj, the kernel stack and the toolkit namespaces live on the `stack` branch;
  application work is on `apps-paused`. Keep both out of `main`.
