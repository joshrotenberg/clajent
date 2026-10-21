# Final approval and caller admission

Claude approved the final source with six low notes, executed no checks, and
retained 135 observer events. The completed Clajent root round-tripped through
history. The human's session-wide Claude-send authorization is recorded in the
development notes. Original denials, findings, failed tests and checked receipts
remain unchanged; provider completion is separate from caller acceptance/merge.

The first three notes concern remaining GitHub output normalization: malformed
successful check output is command-failed, strict JSON decoder exceptions omit
command evidence, and blank failed-command stdout has present :body nil. The
caller documents these bounded limits and records them for the Git/GitHub adapter
follow-up to issue #7. No additional library change follows the approved source.

For evidence note four, bind-final-head.clj takes a fresh output path and refuses
overwrite. Before merge it compares the final head's full source path set, all
155 tested file contents, and tree/blob identities including modes against the
exact tested commit 11dfedc. It leaves 010's original receipt untouched. The
caller also re-observes final remote head/base/check state before merging.

For preparation note five, the exact 011 wrapper and the shared builder from
11dfedc are retained, with hashes and full raw input. The current shared builder
now checks completed verification, source fingerprint equality and the selected
driver revision; its hosted-check statement is derived from the receipt. These
new guards are caller tooling, not a claim that they ran in the earlier review.

For note six, future verifier manifests put local state under :verification and
leave :acceptance pending. Existing manifests are not rewritten. Their historical
:acceptance :checks-passed/:checks-failed/:needs-resolution values mean local
verification outcomes only; the separately recorded caller verdict controls
acceptance. No new API, daemon, frontend or runtime restart is introduced.
