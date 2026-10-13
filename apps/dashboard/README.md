# Clajent dashboard

Clajent is the frontend and backend. This Electric application lives alongside
its portable Clojure/Babashka library in the same repository.

From the repository root:

```sh
bb dashboard:test
bb dashboard:build
bb dashboard:serve
```

Open http://127.0.0.1:4313/. Set `CLAJENT_PORT` for a separate candidate server.
The app binds to loopback and has no authentication. `CLAJENT_REPO_ROOT` overrides
the library source snapshot root; the default is the repository containing this app.
`CLAJENT_DASHBOARD_STATE` overrides only the local EDN state file; new artifacts
remain relative to the app cwd in `.local/lead-artifacts`. Every candidate server
must use its own state file with scheduling off. Never point two servers at the
same state. An empty state starts with scheduling disabled. Build/test do not
launch providers. Serving honors persisted schedules; preserve and inspect state
before starting a migrated instance. The original document trial stays paused at 3/3. Historical session IDs and
absolute artifact references are retained as evidence. Cross-directory native
session resumption is not verified; do not try to resume the archived trial from
this new cwd. A future code-work trial starts fresh and has separate accounting.

Run the product from the primary `main` checkout. Develop in separate worktrees,
run relevant checks and review the exact candidate, then integrate at an idle
boundary. Build the paired client/server on main and restart. Do not hot-reload
lifecycle namespaces under active handles. Unknown turns require inspection.

The existing dashboard is a document-work experiment. Code work is the next
milestone described in `plans/self-development.edn`; it is not implemented yet.
See `DEMO.md` for behavior and `OPERATOR-GUIDE.md` for the initial trial guide.
The original demo and private evidence remain outside this checkout as archives.
Local state, artifacts and generated builds must never be committed.

Based on the Electric v3 starter (MIT-0, retained in LICENSE). Electric itself
has its own upstream license. This app owns JVM/browser dependencies; the root
library remains usable from JVM Clojure and Babashka without Electric.

The deterministic code-work sequence is documented in [CODE-WORK.md](CODE-WORK.md).
Worker/check/review coordination and explicit acceptance are fixture-tested; the serialized server runtime and UI are next. No live self-development trial has run.
