# Validate the combined remote-main candidate

Caller-owned Clajent tasks ran both root synthetic suites in the fresh target
checkout, using actual remote main with retained-turn-events #1. Both exited zero.
The receipt pins changed guidance/task/workflow files and confirms they remained
unchanged during checks. Portable source/test/example/dependency content is
unchanged and no tracked apps remain.

The workflow's execution library was explicitly loaded from the verified toolkit
checkout while child test processes used the target's own bb/deps/source. This
does not imply the toolkit stack has already landed on main. App builds/previews
were deliberately not run; preserving app refs does not verify or accept their
known unaccepted candidate. The existing server was not restarted.
