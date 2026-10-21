# Approval retained; caller defers acceptance for settlement guards

Claude approved the three004 repairs, with no executed checks. Caller agrees
that those defects are repaired, but its low settlement finding is meaningful:
a Throwable in finally can prevent completion delivery. Reader Throwables also
lose stream attribution. Acceptance is deferred for targeted regressions/fixes.

The caller will guard cleanup collection with a no-thread fallback that freezes
a failed result, retains stop/execution/cleanup facts and preserves output where
renderable. If rendering itself fails, unavailable capture must be explicit.
Reader workers must record Throwable as stream failure. Post-launch phase/status
will share the control lock. These are lifecycle fixes; new source needs fresh
checks and independent review. No unbounded worker deadline or hidden retry.

The exact approved supplied-source review/config/builders and original result
remain immutable evidence. Provider approval is not caller acceptance or merge.
