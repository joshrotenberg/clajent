# Opt-in native integration checks

The user granted standing authorization on October 12, 2026 for testing both Claude
and Codex runners, including periodic paid provider calls. This supersedes the earlier
three-call limit for testing. It does not authorize unrelated model delegation or
unbounded runs. Use existing authentication; retain requested and observed settings
as separate evidence. Do not automatically retry failures or switch models/providers.

GitHub Actions hours are exhausted for the month. Local JVM/Babashka synthetic checks
are the merge gate; an Actions quota failure is separate from a local test failure.
No Actions workflow is configured in this repository. Avoid automatic paid CI checks.

```sh
# Disabled by default; no binary/auth/network probe occurs without exact opt-in.
clojure -Srepro -M:live
bb test:live

# Two fresh paid turns per invocation, one for each provider:
CLAJENT_LIVE_TESTS=1 clojure -Srepro -M:live
CLAJENT_LIVE_TESTS=1 bb test:live

# A deliberate single-provider diagnostic check (one call):
CLAJENT_LIVE_TESTS=1 clojure -Srepro -M:live codex
CLAJENT_LIVE_TESTS=1 bb test:live claude
```

Only the exact environment value `1` enables the runner and direct helper. The default
synthetic suite never includes the live test runner, even when the flag is set.
It tests the gate and validates the smoke plans without provider execution.

The initial group exercises Claude print and Codex exec through core/start!, so it
checks the native adapters plus common result, callback and process projection.
Each fresh turn asks for one fixed structured marker in a disposable empty cwd;
assert completed status, exact decoded marker, observed session, exit0, observed
events, stopped child and no cwd files. Results print curated evidence only, without
raw prompts/events/stderr/auth. Failed native results retain diagnostics under ignored
work/live-runs for local investigation; never stage or upload these raw files. Cleanup
deletes fixture symlinks without following them into other directories. A failed assertion remains a failure, not a skip.

Each turn has 90s host timeout and bounded cleanup, no automatic retry or continuation.
Claude uses tools[], dontAsk, safe-mode, strict MCP selection, three native turns,
no session persistence and requested 1 USD budget; model defaults to haiku for this
smoke only. Native budget is not a guaranteed hard billing ceiling. Codex requests
read-only sandbox, never approval, ephemeral mode, disabled web search/multi-agent
and low effort. The synthetic prompt asks for no tools, file access or delegation.
The harness does not enforce all native policy/model behavior. Optional explicit
model overrides: CLAJENT_LIVE_CLAUDE_MODEL / CLAJENT_LIVE_CODEX_MODEL. Do not set bare
mode or rewrite authentication for these probes.

## Cadence and evidence

Use the existing 15-minute heartbeat to run this two-turn group approximately hourly
when useful, alternating JVM and Babashka; also run a bounded relevant group after
transport/lifecycle changes or before a milestone merge. Record the last batch time,
runtime, count, actual outcomes and limits in WORK-LOG/VALIDATION so each interval does
not repeat paid work. First establishment may run both runtimes (four total calls).
Do not run unchanged paid tests every 15 minutes. A timeout/error ends that attempt;
investigate before a later deliberate test. The standing authorization remains valid.

Future opt-in groups should exercise managed Claude duplex and Codex app-server
turns, interrupt/steer/permissions and queue consumption with exact identities and
separate acknowledgment/terminal assertions. This first group proves one-shot smoke
behavior only. It does not establish native interactive or descendant cleanup.


## First established batch — October 12, 2026, 19:43 PDT

Installed versions: Claude2.1.296, Codex0.162.0. Five total fresh calls:

| Runtime/provider | Outcome | Observed duration |
| --- | --- | --- |
| JVM Claude print | Completed; all seven checks passed | 2,618 ms |
| JVM Codex exec, initial | Provider exit1; three assertions failed | 5,176 ms |
| Babashka Claude print | Completed; all seven checks passed | 2,374 ms |
| Babashka Codex exec | Completed; all seven checks passed | 6,246 ms |
| JVM Codex exec, deliberate diagnostic rerun | Completed; all seven checks passed | 6,451 ms |

Every call stopped its child and left the cwd empty. Initial JVM Codex failure cause
is unknown: the first harness projection omitted diagnostics. Subsequent harness
now retains failures locally, but the original evidence cannot be reconstructed.
This is an unresolved intermittent native failure, not proof of a fixed defect or
runtime incompatibility. No automatic retry. Last batch reference:2026-10-13T02:43Z;
next unchanged periodic batch should be no earlier than approximately03:43Z.
Claude reported0.000698 and0.00013446USD; Codex cost was unavailable. Token counters
are provider-native observations, not comparable billing units. These are one-shot
checks; managed duplex/app-server controls remain unverified live.
