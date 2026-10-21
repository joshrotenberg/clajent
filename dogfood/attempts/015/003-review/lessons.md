# Review the complete candidate, not only tracked diffs

The read-only Claude review requested changes. Its high-severity concern was
missing new files in the supplied `git diff HEAD --stat`: untracked files were
present on disk and supplied individually, but absent from that summary. Staging
the full intended deliverable makes inclusion concrete and reviewable before
acceptance. This was a context/commit-readiness gap, not lost files.

The review also found stale primary-checkout guidance, session-specific cadence
wording and preservation claims broader than the first workflow's receipt. The
caller corrected guidance and added a separate exact-ref check for the documented
dashboard checkpoint and all three backups. The first attempt remains unchanged.

Git skill v1 listed status without observing that operation in the cited trial.
The follow-up deliberately exercised the public status API, retained its output,
and produced v2 with new provenance and the untracked-file context lesson. V1 and
its actual selected context remain unchanged. The reviewer ran no tests.
