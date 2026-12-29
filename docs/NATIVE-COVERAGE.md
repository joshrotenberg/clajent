# Native runner coverage

This is a map of which native behaviors have been exercised against the real
Claude and Codex CLIs, not a promise that every parameter or tool works. Default
synthetic checks exercise the shared JVM/Babashka implementation. How to run each
opt-in live group, and what it requests, is in [LIVE-TESTS.md](LIVE-TESTS.md).
A receipt or requested setting alone is not a completed root or verified effect.

Live checks were run against Claude Code 2.1.296 and Codex CLI 0.162.0.

| Native behavior | JVM | Babashka | Remaining limit |
| --- | --- | --- | --- |
| Common managed opening/turn/result/snapshot/cleanup (`test:live:common`) | Passed, Claude + Codex, with common observation polling and turn snapshot | Passed, Claude + Codex, on an earlier diagnostic capture path | Basic roots only; no interruption in this group |
| Basic owned managed turns (`test:live:managed`) | Passed, Claude sequential + Codex marker | Not run separately; later provider control groups verify owned starts | Full parameter effects remain separate |
| Claude close/resume token recall (`test:live:continuation`) | Passed | Passed | Immediate toy recall; durability and broad persistence unverified |
| Claude interrupt/settlement/reuse (`test:live:controls`) | Passed | Passed | No tool interruption or general mid-turn steering proof |
| Codex steer/exact final effect/reuse (`test:live:codex:steer`) | Passed | Passed | Native input acknowledgment is separate from observed marker effect |
| Codex interrupt/matching interrupted root/reuse (`test:live:codex:interrupt`) | Passed | Passed | No descendant/tool termination proof |
| Codex structured final JSON (`test:live:codex:structured`) | Not run | Passed | Exact nonce/integer probe; not every schema/model/setting |
| Codex idle automatic queued turn (`test:live:codex:queue:observe`) | Automatic remainder passed within the selection group; idle-only group not run | Passed | No general submission-to-turn echo/adoption API |
| Codex active enqueue/interrupt/pending/exact-ID start (`test:live:codex:queue:control`) | Passed, sole item | Not run | Version-bound experimental native behavior |
| Codex queue update/reorder/delete/list effects (`test:live:codex:queue:mutation`) | Not run | Passed | Bounded interrupted-idle observation, not permanent inactivity |
| Codex non-head selection + automatic remainder (`test:live:codex:queue:selection`) | Passed | Not run | Two owned toy submissions; arbitrary concurrency unverified |
| Public common interrupt/receipt/root/reuse (`test:live:common:controls`) | Passed, Claude and Codex | Passed, Claude and Codex | Text turns only; no tool, approval or descendant proof |
| Codex idle explicit queued start (`test:live:codex:queue`) | Failed: the native queue auto-starts an idle thread's input, so the expected pre-start listing was empty | Not run | The group's listing assumption does not hold for idle threads; see LIVE-TESTS.md |

All 27 native Codex turn fields are accounted for in the text API: 24 optional
typed mappings, 2 owned thread/input fields and 1 unsupported alternate toolOutput
boundary. Experimental opt-in gates are checked locally; fixtures do not establish
server entitlement/adoption. The optional Malli pilot and semantic/state checks
remain separate from native effects.

## Gemini CLI

Gemini is a one-turn provider (`clajent.core` only). There is no opt-in live
group for it yet. It was checked by hand against Gemini CLI 0.74.1 through
`clajent.core` on Babashka: a fresh turn, a second turn that resumed the first
one's session and recalled its answer, and a turn in an untrusted directory
that failed with `:reason :untrusted-directory`. The JVM was not run live.
[GEMINI-OPTIONS.md](GEMINI-OPTIONS.md) lists what else was observed from the
CLI directly.

## Limits that apply across groups

- Native approvals, complete parameter effects, Claude queue/steer semantics and
  full descendant containment remain explicit capabilities or unsupported
  boundaries rather than inferred parity.
- Requested settings (for example a Codex reviewer of `user` or a Claude `haiku`
  model) are retained separately from what the native side reports. A reported
  thread setting is not evidence that a reviewer executed or a permission took
  effect. Effective generation model, usage and cost stay unknown unless the
  native side reports them, and are not normalized.
- Claude reports interruption as a failed root with `error_during_execution` and
  `is_error` true and an opaque diagnostic, not a dedicated interrupted state or a
  verified cause. An interrupted Claude terminal can report zero usage and cost
  despite partial generation; this does not mean the generation was free.
- Claude resume can report aggregate `modelUsage` that differs from the per-result
  `usage`; Clajent does not sum them or claim billing equivalence.
- Codex `thread/tokenUsage/updated` notifications are kept as raw native reports;
  common report accounting fields remain unknown.
- Action detection covers managed request/control-request frames, tool-use blocks
  and non-text tool items, not every kind of CLI activity. Native hooks (such as a
  user `sessionStart` hook) and MCP startup notifications can appear; their effects
  are not investigated, and no detected action is not proof of global inactivity.
- Direct-child cleanup is confirmed; a Claude child can exit 137 during cleanup
  after a successful root because the common view does not record the
  termination stage. That is not a model root failure.
