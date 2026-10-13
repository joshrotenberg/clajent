# Implementation checklist

- [x] Record the POC specification and scope.
- [x] Verify installed native CLI mappings and local runtime.
- [x] Implement strict validation and pure plans.
- [x] Implement shared native evidence/parser and process lifecycle.
- [x] Implement work preparation and separate contract reports.
- [x] Add synthetic fixtures and behavioral tests.
- [x] Add README and runnable REPL demonstration.
- [x] Run tests and bounded live validation; record evidence and limits.

Initial delivery: 52 tests / 626 assertions passing; Claude and Codex fresh structured
turns completed with accepted local contracts; explicit Codex continuation
completed with the same session. See VALIDATION.md for scope and limitations.


## JVM and Babashka workbench update

- [x] Make portability an explicit target while preserving the public API.
- [x] Probe installed Babashka and identify unsupported custom handle interfaces.
- [x] Replace custom handle machinery with shared native promises, without a registry.
- [x] Run planning, contracts, JSON and process/lifecycle behavior tests on both runtimes.
- [x] Add deterministic pinned review context and discoverable bb.edn tasks.
- [x] Exercise toolbox artifacts through one-shot tasks and document persistent REPL semantics.
- [x] Record exact compatibility findings and refresh the source bundle; no new live calls.

Current verification: **546 tests / 10,980 assertions passing on each runtime**
(JVM Clojure 1.12.5/JDK 21 and Babashka 1.13.225). All four toolbox tasks were
executed; a second worker discovered and reused fixture/collect tasks. See
PORTABILITY.md and TOOLBOX.md. Descendant process enumeration was sandbox-denied;
direct-child cancellation is verified, broader tree cleanup remains best effort.


## Claude parameter expansion

- [x] Inventory both reference wrappers and compare against installed Claude 2.1.296.
- [x] Add typed print-mode parameters with stable argv and explicit conflict errors.
- [x] Preserve the common request shape and native/common execution parity.
- [x] Keep alternate transports and interactive-only session selection explicit errors.
- [x] Preserve root evidence when forwarding child-agent events and partial messages.
- [x] Cover native mappings, boundaries and actual fixture execution on both runtimes.
- [x] Document every exposed option and refresh the source bundle without new live calls.


## Codex checkpoints and recurring work

- [x] Activate the requested 15-minute heartbeat in this chat.
- [x] Inventory Rust/Elixir exec-family and host parameters, plus installed mappings.
- [x] Implement the first 15 Codex options with explicit fresh/resume restrictions.
- [x] Verify pure behavior and real fixture processes on both JVM and Babashka.
- [x] Audit lifecycle/visibility/control gaps and record the next bounded checkpoint.
- [x] Require exact UUID continuation and verify observed identity at completion.
- [x] Preserve evidence/error precedence and verify native/common sync/async behavior.
- [x] Add typed reasoning effort, summary, verbosity and search across fresh/resume.
- [x] Verify custom config-string encoding with both runtimes and an independent TOML parser.
- [x] Add profile/OSS/provider/directories/color with verified parent placement on resume.
- [x] Reject ignored selections and preserve custom providers and directory argument boundaries.
- [x] Add automatic approval review and full-auto compatibility with explicit conflicts and resume parity.
- [x] Add typed rollout budgets with nested validation, preserved feature config and independent TOML checks.
- [x] Add ordered raw config with indexed ownership/overlap errors and native/common fresh/resume parity.
- [x] Add UUID-targeted exec fork with distinct observed child identity and fork-to-resume fixture parity.
- [x] Stop/reap direct children promptly on fatal stream failures; preserve first errors and gate later evidence.
- [x] Add bounded normal termination/forced escalation and observed process/elapsed snapshot facts.
- [x] Isolate bounded callback delivery from parsing; count overflow/discards and freeze final publication.
- [x] Bound stdout frames before parsing; reject complete/unterminated excess with retained evidence and child cleanup.
- [x] Bound Codex final-message reads during streaming; preserve terminal/partial evidence, symlink refusal and cleanup.
- [x] Add internal strict app-server envelopes and bounded reply correlation/closure, without provider turns.
- [x] Add internal owned stdio initialization and serialized write/reply/closure semantics, verified with synthetic child processes.
- [x] Verify outbound backpressure/overflow, exact/oversized frames, wait-only timeouts and responsive close during write/encoding.
- [x] Add typed internal thread/start with strict response UUID and local connection binding; preserve interleaved notifications and native errors.
- [x] Add one internal managed text turn with bounded early/side events, strict identity, sequential reuse, EOF and terminal evidence.
- [x] Add internal active-turn steer/interrupt with strict target guards, separate acknowledgment and late-response/encoding-race checks.
- [x] Extract shared bounded owned stdio; add Claude duplex launch/envelopes/raw IO with both-runtime Codex regression checks.
- [x] Add one managed Claude root text turn with observed session, isolated child/foreign evidence, sequential reuse and bounded replay handling.
- [x] Add correlated Claude interrupt with root response routing, separate outcomes, pending/uncertain handover and encoding-race checks.
- [x] Add typed deferred Claude permission responses with preserved input, exact IDs, bounded tracking and terminal/close expiry.
- [x] Add explicit Codex command approval replies with native string decisions, exact scoped IDs and expiry/race checks.
- [x] Add experimental owned text queue submission with explicit opt-in, separate receipt and rejection/closure/backpressure checks.
- [x] Add one-page owned queue listing with explicit pagination, raw metadata and active-turn visibility checks.
- [x] Add explicit queued-work removal with native true/false receipts, active-turn separation and closure/backpressure checks.
- [x] Bind explicit queue-start to managed observed turn identity, controls/approvals, early events and separate terminal completion.
- [x] Add typed queued-text replacement with exact receipt ID, active-turn separation and rejection/backpressure checks.
- [x] Add explicit queue reorder with preserved vector intent, independent later order and closure/backpressure checks.
- [x] Audit Claude active-send rejection in both pinned wrappers; add typed duplex model/system-prompt launch options and no-write overlap checks.
- [x] Add duplex tools/patterns/permission mode with shared print validation, explicit empty tools and permission/control regression.
- [x] Add duplex turn/spend/legacy thinking budget flags with numeric boundaries, nil accounting and cap-terminal projection checks.
- [x] Add duplex effort/fallback-model with shared validation, exact argv, nil observed settings/accounting and no local retry on native failure.
- [x] Add duplex directory/MCP launch options with literal/JSON/empty/strict semantics, validation before launch and sequential fixture checks.
- [x] Add duplex settings/source selection with opaque/JSON values, explicit empty sources, exact enums and sequential fixture checks.
- [x] Add duplex hermetic/exclusion presets with shared conflict semantics, literal argv, no implied bare/auth selection and sequential fixture checks.
- [x] Add duplex agent/definition options with opaque/JSON encoding, alias-conflict rejection, exact argv and sequential fixture checks.
- [x] Add duplex replacement/appended prompt files with literal paths, exclusion conflicts, inline/file argv and sequential fixture checks.
- [x] Add duplex appended-subagent inline/file prompts with empty-text/conflict semantics, exact argv and unchanged sequential root-input checks.
- [x] Add duplex snapshot/persistence launch options with exact enums, omission semantics and preserved observed-session sequential checks.
- [x] Add duplex file/plugin/beta options with repeated literal values, empty omission, validation before launch and sequential fixture checks.
- [x] Add duplex debug/filter/file options with enabling/conflict rules, exact argv and bounded synthetic stderr/sequential lifecycle checks.
- [x] Add duplex partial/hook/forwarded-child event flags with default audit, exact argv and gated root/side-message separation checks.
- [x] Repair workspace REPL helper visibility/cleanup-arity compatibility, preserve an older active handle and verify new synthetic duplex turns/cleanup.
- [x] Add duplex safety/skill booleans with shared restricted/bypass conflicts, exact argv, explicit synthetic permission replies and sequential reuse.
- [x] Audit remaining duplex launch-field ownership; add advisor/autocompact with shared validation, exact units/argv and synthetic compaction observation/root separation.
- [x] Add duplex session name/worktree launch forms with exact argv, independent startup cwd, opaque workspace observations and sequential root/cleanup checks.
- [x] Add explicit duplex bare mode without preset implication; pilot optional Malli work-checker/schema parity and preserve existing Spec composition.
- [x] Add exact opt-in live one-shot smoke tests, local merge gate, standing periodic authorization, bounded selection/cleanup and both-runtime evidence with initial failure retained.
- [x] Add duplex fresh session UUID mapping with requested/observed separation, case matching, child isolation, mismatch closure and explicit delivery limitation.
- [x] Add separately gated managed smoke, fixture timeout/cleanup checks and JVM native Claude sequential/Codex owned-turn identity evidence.
- [x] Add exact duplex resume UUID selection with shared syntax/conflicts, observed identity, sequential fixture reuse and mismatch/closure checks.
- [ ] Finish remaining Codex config/exec-family options and runner lifecycle work.
- [ ] Add tested live-control transports, then harden unified contracts.

- [x] Verify Claude close/resume token recall on Babashka with two distinct stopped children and separately gated fixture-tested probe.

- [x] Verify Claude native interrupt acknowledgment, original root error terminal and same-connection marker reuse on Babashka; Codex controls remain separate.

- [x] Verify JVM native Codex steer acknowledgment, scoped exact-marker effect and same-thread/new-turn reuse; native interrupt/queues remain separate.

- [x] Verify BB native Codex interrupted terminal after correlated acknowledgment and same-thread/new-turn marker reuse; experimental queue consumption remains separate.

- [x] Add stage-aware opt-in owned queue probe and raw notification retention; record native ephemeral rejection/receipt-then-empty-list failures without claiming consumption.

- [x] Verify BB owned automatic idle queue start/scoped marker completion/removal using version-aligned source and retained native notifications; mid-turn/selected start remains separate.

- [x] Verify JVM native active queue listing, interruption, retained pending item and exact-ID selected completed marker/empty queue; multiple-item selection and mutations remain separate.

- [x] Verify BB native interrupted-thread queue replacement/reorder through fresh listings and three true deletes/empty final page; JVM parity and non-head consumption remain separate.

- [x] Verify JVM native second-of-two selected marker followed by distinct automatic first marker/empty queue; BB parity and arbitrary concurrent queues remain separate.

- [x] Add managed turn/start model/effort/summary overrides with exact nil/presence/wire and preserved legacy wrappers; native setting effectiveness remains separate.

- [x] Add managed outputSchema literal JSON mapping with false/null/absence, pre-admission validation and exact frame/encoding-close fixture checks; native constraint enforcement remains separate.

- [x] Add managed cwd/sticky tier/per-turn tier mappings with exact null/absence, independent native names and synthetic unchanged child cwd/PID checks; native effects remain separate.

- [x] Add managed nullable approval policy/reviewer with shared thread validation, exact flag/spelling wire and pending response/terminal expiry separation; native reviewer effects remain separate.
