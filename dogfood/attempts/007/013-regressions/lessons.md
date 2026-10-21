# Second load-only failure; rejected formatter repair

Both child checks failed reading the remaining missing delimiter in the signal
fixture test; no tests/assertions ran. The caller also attempted parinfer repair,
which guessed several map boundaries incorrectly. Its modified trial file was
retained locally and rejected after the loader reported an odd map form count.

Caller restored only its own staged test draft, fixed the two missing closes,
and required a successful load before fresh014. Earlier failed drafts/results
remain unchanged. This is source-edit/tooling friction, not a process-runtime
reproduction or successful check; avoid proceeding after a failed load guard.
