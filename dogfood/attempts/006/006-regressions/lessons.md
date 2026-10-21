# Reproduce before repairing

Two focused tests executed 21 assertions: 10 passed, 11 failed, zero errors.
They reproduce scope layout collisions in both publication orders, quoted-term
parsing beside a word, and phrases crossing fields. The exact failed test patch,
raw outputs, ordinary Clajent workflow/history and selected context skillv1 are
retained. This is a real failing regression, not an old green-suite claim.

Caller repaired kind-directory separation with @records/@briefs, outside the
allowed scope alphabet, and made quoted terms delimit correctly within fields.
An intermediate focused run of 19 tests/163 assertions found one wrong expected
result in the new test: separate terms may match different fields, so both
observations should match parser plus the quoted phrase tests are. The caller
corrected that expectation; the initial11 failures remain unchanged here.

Earlier context raw stores use the unreleased original layout and remain intact
as historical evidence. A fresh later reuse attempt will use the repaired layout
and select an exact version anew; it must not pretend old stores were migrated.
