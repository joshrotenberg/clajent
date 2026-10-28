# Working on clajent

clajent is a Clojure/Babashka library for running Claude and Codex as subagents,
plus the `cj` CLI over it. Read [README.md](README.md) for what exists and
[docs/DEVELOPMENT.md](docs/DEVELOPMENT.md) for layout, workflow, and checks.

- Work on a branch and open a PR; do not commit to `main`.
- Run `bb test` and `clojure -Srepro -M:test` before pushing; both must pass.
- Public namespaces are `src/clajent/*.clj`. `src/clajent/internal/` is private.
- Keep library functions explicit: absolute `:cwd`, caller-chosen storage roots,
  plain data in and out, nothing started on require.
- Output and configuration are EDN. JSON appears only where a host or tool
  defines it (provider streams, `gh --json`, JSON Schema, plugin manifests).
- Tests must not start real providers or contact GitHub. Live tests are opt-in.
- Application work is on `apps-paused`; keep it out of `main`.
