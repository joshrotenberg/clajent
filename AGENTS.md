# Working on clajent

clajent is a Clojure/Babashka library for running Claude and Codex as subagents.
The `cj` CLI over it is a subproject in [cj/](cj/README.md). Read
[README.md](README.md) for the library and
[docs/DEVELOPMENT.md](docs/DEVELOPMENT.md) for layout, workflow, and checks;
[cj/DEVELOPMENT.md](cj/DEVELOPMENT.md) covers working on cj.

- Work on a branch and open a PR; do not commit to `main`.
- Run `cj run check --require-pod` from the repository root before pushing
  (`cj/bin/cj` when cj is not on PATH); it must report `:ok? true`. It runs the
  library and cj suites, the suites of the kernel subprojects (`protocol/`,
  `kernel/`, `client/`, `tui/`, `mcp/`) and the repository checks. The flag fails the check
  when no pod-sqlite binary is found instead of skipping the recall-index
  tests. `bb check` runs the library's checks alone, without cj.
- Public namespaces are `src/clajent/*.clj`. `src/clajent/internal/` is private.
  The library does not require `clajent.cli`; cj code and tests live under `cj/`.
- Keep library functions explicit: absolute `:cwd`, caller-chosen storage roots,
  plain data in and out, nothing started on require.
- Output and configuration are EDN. JSON appears only where a host or tool
  defines it (provider streams, `gh --json`, JSON Schema, plugin manifests).
- Tests must not start real providers or contact GitHub. Live tests are opt-in.
- Application work is on `apps-paused`; keep it out of `main`.
