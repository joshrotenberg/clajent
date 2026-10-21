# Final approved source and caller disposition

Claude approved the actual015 candidate with no executed checks. Caller
independently compared protected source paths/blobs/modes against committed
a02561c and inspected the receipts. All required repair paths and regression
coverage are accepted; no library/test/example/config change follows final checks.

Two low findings use the reviewer's documented-limit alternatives: live snapshot
copy/decode holds the control lock proportionally to retained bytes and may delay
stop/deadline admission; an exceptional termination Error may bypass ordinary
stream closing, while the no-retry fallback reports failed/unknown cleanup.
PROCESSES.md now states those limits explicitly. This does not claim hard-time
latency, closed streams or descendant containment. await polling remains cheap.

All sixteen attempts, failed drafts/semantic regressions, raw provider/history
material and exact selected guidance/builders remain. Processv1/v2/v3 archives
are unchanged; currentv4 and taskv4 are explicit selected guidance. Fresh remote
head/base/reviews/checks and complete-tree gates still precede integration.
