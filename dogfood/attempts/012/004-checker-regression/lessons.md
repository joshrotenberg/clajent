# Failed checker revision retained

Both runtimes rejected the bootstrap checker: an over-broad text replacement
copied a :section check into a loop where section was unbound. Commit 8683584
retains that rejected draft; no history was rewritten. Caller removed the copied
block and the direct BB check passes with assertions disabled. Fresh 005 checks
both runtimes on the corrected committed script. Library runtime source unchanged.
