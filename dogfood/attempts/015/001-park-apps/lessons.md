# Preserve exact trees before removing a consumer

The caller first pushed complete current-main and later-dashboard snapshots,
then ran this saved Clajent run/task/Git workflow. It checked exact app tree IDs
before removing 71 tracked app files and exactly three root dashboard aliases.
EDN equality verified all other bb task data unchanged; portable src/test/examples/
deps.edn had no diff. The workflow saved and reread its own terminal result.

The old repository could report status but failed normal fetch because of malformed
duplicate refs. A fresh integration clone avoided changing that evidence. Import
of one explicitly named local candidate ref succeeded; it was separately preserved
as unaccepted app work rather than promoted. These are observed Git/host behaviors,
not a universal malformed-ref recovery guarantee.

Branch creation/push and root documentation edits were caller-owned bootstrap
operations. Original app checkouts, raw trial state, untracked work and runtime
were untouched. A new clajent.git skill records actual workflow patterns and
failure boundaries, not extra permissions.
