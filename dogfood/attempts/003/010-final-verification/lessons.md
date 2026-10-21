# Test the committed follow-up candidate

The target was committed and pushed as 11dfedc before these checks. Saved Clajent
run/task execution ran the full BB and JVM suites sequentially. Both passed
644 tests / 12,939 assertions, zero failures/errors, including all ten assertions
that failed in 009. Each child reports its own runtime and command ID; the raw
outputs and separate timing receipts remain local.

This receipt's real GitHub read observes the same exact 11dfedc head, mergeable
with no reported checks and an empty check-runs list. It is not a hosted CI pass.
The before/after source fingerprint map is stable; checked-commit.edn separately
compares all 155 tested files against exact Git blobs at 11dfedc. Later docs and
trial curation must not silently change those checked source files.

Git diff output is root-relative with rename detection despite display settings;
log output is explicitly UTF-8. Completed gh pagination with blank/non-array
slurped output now raises invalid-command-output with actual argv/cwd/exit/output,
so a caller cannot infer that no request was sent. Typed -F/file reads and literal
raw-fields are documented as native gh semantics. Final review remains separate
from these caller-owned checks and from integration.
