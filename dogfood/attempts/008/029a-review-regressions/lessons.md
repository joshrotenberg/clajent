# Review regressions observed; UTF8-cut draft setup needs repair

Both runtimes ran46tests/213assertions with11failures and one error. Failures
reproduce mixed-root reclassification, missing tied-cap label, unknown-only empty
projection, non-default synthetic argv rejection and accepted out-of-range memory.
Unknown accounting reservation and thrown-call blocking tests already passed.
The error is caller test setup: the JSON writer escaped the intended é, so its
literal byte position was absent. Replace only the invented escaped spelling with
literal UTF8 and rerun the unchanged library in fresh029b. This is distinct from
a recall encoding defect. Preserve exact failed draft, source snapshot, selected
028 lessons/v4 guidance, all process results and terminal history.
