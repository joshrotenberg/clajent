# Valid regressions for final consistency follow-ups

Both runtimes ran22tests/161assertions with seven failures and one error. The
await probe proves polling materialized capture; the signal Error aborted force;
and cancellation after a known launch failure relabeled the error. The new live
child fallback checks passed, covering cancellation, retained transport error,
still-live/stop-failed facts and nil pending counts. Raw effects/output/history,
selected guidance and exact source patch remain retained.

Caller now guards message conversion, catches signal Throwable while continuing
the same force sequence, reads await identity without capture, marks collection
under the stop lock, and records reader errors/CAS under the capture lock before
sealing. Fallback reads primary only after sealing both captures. No new native
retry/thread/framework is introduced. Fresh full verification and review follow.
