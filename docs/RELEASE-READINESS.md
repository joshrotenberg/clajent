# Clajent release direction and readiness

Status: pre-release planning, not a release announcement or permission to publish.
The user intends a library release and now selected the full BB/Clajent headless product. The
meta-managed30-minute cadence advances the environment and relevant library work. The frontend is
paused; product work is separate in explicitly authorized work/agent-environment. No app integration/
restart occurs here. See [AGENT-ENVIRONMENT.md](AGENT-ENVIRONMENT.md) for the latest track. Tags, visibility changes, uploads and
publication remain unauthorized.

## Direction

Clajent is an agent tooling layer for Clojure and Babashka. Programs use ordinary Lisp functions,
data, composition and REPL state to plan/run/observe/control installed agent CLIs and assess results.
Clojure supplies the language, collections, JVM ecosystem and development model; Clajent supplies
execution tooling. It does not need a new language, embedded interpreter or workflow DSL to fulfill
that role. This leaves a direct path from a small function to a reusable tool or composed program.

As described by the user, Squero pursues a new general-purpose/agent Lisp targeting the BEAM through
Erlang AST; Finnochio pursues a Fennel-derived language and agent harness. Clajent explores the mature
language/tooling path. These descriptions are user-provided positioning, not independent audits or
comparisons of implementation maturity. Their runtime/dependency paths are not Clajent release scope.

## Accepted first release boundary

The candidate product is the portable library, with four execution interfaces:

| Surface | Intended contract |
| --- | --- |
| clajent.claude/query! | Native Claude print options, events and terminal evidence |
| clajent.codex/exec! | Native Codex exec options, events and terminal evidence |
| clajent.core | Common one-shot planning/execution/result/snapshot/host cancellation |
| clajent.session | Owned connection/turn lifecycle, explicit waits, visibility and native controls |

The owner accepted round1's support boundary:18 supported operations and9 experimental operations
in [API-AUDIT.md](API-AUDIT.md). Not every current public function or native parameter is stable. Internal namespaces ship as needed implementation
code, but callers should not depend on them. Native-only steering/queues/permission replies retain
experimental/version/capability boundaries; do not turn them into release promises by implication.

Optional clajent.work and structured session APIs are already implemented in part. They are
experimental for the first release; their outstanding validation/review remains explicit.
Do not add structured preparation or another feature simply to complete the backlog. The common
text lifecycle has scoped native evidence; structured branch preparation/native efficacy/review is
unfinished. No generic JSONSchema validation, durable session recovery or descendant containment
claim should appear in release material without corresponding implementation and evidence.

App code and private state remain preserved; dashboard-code-work89ade79 and readinessde7401d
belong to the separate app/integration chat. The frontend is now paused under the accepted portfolio; saved code/evidence and initial live-task
prerequisites remain separate. The app is not part of the portable library artifact or a
release dependency. No app action is performed by this library cadence.

## Current evidence and missing infrastructure

Audited baseline: library e9762d9 on unified-session-structured-contracts, mainba5f3e0 separately.
Initial round1 local tests: JVM and Babashka each647tests13983assertions, optional8/725. Current
common setup-wait interruption hardening checkpoint: JVM and Babashka each676tests15019assertions;
later local callback-message hardening: each677tests15175assertions. Optional11/1091 retains its prior descriptor scope,
zero failures/errors. See [VALIDATION.md](VALIDATION.md) for exact per-checkpoint scope. Canonical CLI
example prints equivalent plans on both runtimes and launches nothing by require/default main.
Example evidence retains its recorded scope; no provider repeats accompany this status update.
The [public lifecycle reference](PUBLIC-API.md#lifecycle-and-interruption) consolidates caller
exceptions versus returned failure reports, retained ownership, explicit waits and native controls.
Its documentation verification is separate from the reused full-suite evidence above.
The [public callback reference](PUBLIC-API.md#one-shot-callbacks-and-event-loss) records payload
ownership, observation loss and callback effects separately from authoritative invocation results.
Local callback-error messages now have a separately tested2,048 UTF-16-unit suffix limit;
short messages/class-name fallbacks remain exact. This is compatible supported-interface
hardening, not redaction or a blanket cap on all diagnostic messages/caller allocations.

The local runtime evidence is macOS/Clojure1.12.5/JDK21/Babashka1.13.225. CLI native evidence records
Claude2.1.296 and Codex0.162.0, not universal or newest-version compatibility. README's intended
JDK17+ minimum is unverified on17; recorded JVM checks use21, not a multi-JDK/platform matrix.
See [PORTABILITY.md](PORTABILITY.md) and
[NATIVE-COVERAGE.md](NATIVE-COVERAGE.md) for exact scope and gaps. Native acknowledgments, partial
text, requested settings and empty accounting fields are not completion, grants or billing proof.
The [dated UTF-8 audit](EXECUTION-REFERENCE.md#utf-8-decoding-audit) retains prior replacement
behavior. Current bounded stdout/answer readers reject malformed bytes locally; valid Unicode/
literal U+FFFD/BOM/NUL remain exact. This deliberately narrows pre-release admission without new
exports/arities/support tiers or normalized provider failure. [UTF8-DESIGN.md](UTF8-DESIGN.md)
records reader/one-shot and both-provider managed opening/root/control fixture coverage, including
original promises/first cause and a prior acknowledged receipt surviving later root closure.
These controlled synthetic orderings do not establish arbitrary races or native efficacy.
Pure helper baseline680/15291 remains dated; current wiring evidence is separate in VALIDATION.
No native schema/encoding/platform efficacy or independent review is inferred from toy fixtures.

Present: src-only production deps.edn paths, shared JVM/BB implementation, synthetic process fixtures,
public guide, plan-only canonical example, bounded execution/evidence/cleanup and explicit failures.
Production dependencies are Clojure and data.json; optional Malli and app dependencies stay separate.

Missing from tracked portable root at audit: library LICENSE, CHANGELOG, artifact coordinate/version
and library JAR/POM build/release workflow. The app's LICENSE/build are app files, not library release
metadata. The ignored curated source ZIP is a local reference bundle, not a released consumable JAR.
License, coordinates, versions and build setup are now proposed in [PACKAGING.md](PACKAGING.md),
not adopted or installed. Known malformed local tracking-ref/fetch
issue is preserved; specific pushes work, fresh-consumer checks must not depend on that checkout.

## Round1: public contract and support policy

Audit and accepted policy recorded in [API-AUDIT.md](API-AUDIT.md), with complete public arity/classification
inventory in [API-AUDIT.edn](API-AUDIT.edn). Owner acceptance recorded October13,2026;
no published versioned guarantee or runtime metadata change is declared.

- [x] Choose the initial supported vs experimental boundary; review later additions against it.
- [x] Audit fixed arities, optional omission/null rules, native option ownership, result/error shapes,
      handle opacity and callback behavior against the canonical guide and actual source.
- [x] Document request deadline versus local timed wait, host cancellation versus native interrupt,
      receipt versus root terminal, direct-child cleanup versus descendants, decoding versus acceptance.
- [x] Define tested runtime/OS/CLI baseline and how unsupported/new CLI versions are handled. Prefer
      honest compatibility policy over claiming every exposed parameter is natively effective.
- [x] Review clean setup/launch/failed/pending/interrupted/closed examples, resource ownership and
      bounded evidence/loss behavior. Keep no-launch default examples and explicit live selection.
- [x] Propose compatibility rules; final candidate release notes remain later work. Do not retrofit
      silent normalization/defaults.

Exit: a reviewable public compatibility/support policy with no hidden feature requirement.

## Round2: consumable package and clean consumer

Proposal prepared in [PACKAGING.md](PACKAGING.md): Apache-2.0,
io.github.joshrotenberg/clajent, target0.1.0 with alpha candidates, tools.build source JAR/POM.
Choices await owner acceptance; no LICENSE/build/dependency/artifact/tag has been installed or created.

- [ ] Owner chooses a root library license, artifact coordinate and initial version policy.
- [ ] Add a local build/package workflow when explicitly selected: runtime source/resources plus
      appropriate license/POM metadata, no app/tests/private traces/auth/ignored scratch or build output.
- [x] Propose example/docs distribution: repository docs/examples separate from the source JAR.
      Repository example namespaces require the examples classpath;
      a consuming project should be able to use all five public namespaces directly, including
      experimental clajent.work, without the examples classpath.
- [ ] Exercise the built artifact from a fresh JVM consumer outside this repo, with no app dependencies.
- [ ] Exercise the chosen Babashka distribution path from a fresh consumer, not merely bb test here.
- [ ] Check artifact contents/checksum and optional dependency separation; document installation and
      required user-managed CLI/auth/config without changing login/config during setup.

Exit: locally built consumable artifact and reproducible installation/examples. No public publish yet.

## Round3: candidate evidence, review and release decision

- [ ] Run meaningful full JVM/BB checks for the exact candidate; resolve failures with scoped evidence.
- [ ] Verify the declared minimum/runtime/platform policy or narrow it to actually checked platforms.
- [ ] Select bounded native smoke only to close a concrete release promise, using existing exact live
      gate/scopes/budgets/no retry; do not repeat unchanged paid groups just because time elapsed.
- [ ] Obtain independent exact-candidate review through Due under the standing policy; validate review
      observations and close or explicitly defer findings. Current structured review remains pending.
      [REVIEW-HANDOFF.md](REVIEW-HANDOFF.md) prepares a pinned lifecycle-delta packet; preparation is
      not review approval or a whole-library/artifact audit, and does not authorize a blocked retry.
- [ ] Finalize changelog, support/gap notes and package content checks. Actions quota exhaustion means
      local evidence must be retained; neither pretend CI passed nor mistake quota for a code defect.
- [ ] Coordinate any main integration with its owner and check the combined tree; app candidate stays
      parked. Obtain an explicit publication decision for tagging/upload/public visibility.

Exit: release decision based on an exact candidate and checked artifact, not on test counts alone.
Publication/tagging/uploads remain separate authorized actions. Rounds are gates, not promised dates.

## Current next step

Review round2's license/coordinate/version/build proposal. After acceptance, install the chosen root
license and local build metadata, then build/inspect one candidate and check isolated JVM/BB consumers.
No publication yet. Meanwhile continue bounded core features/hardening and release checks on the
active cadence. Preserve saved branch work,
native failures/limits, app isolation and the original3/3 trial. Exact candidate review remains pending.
