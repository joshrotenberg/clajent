# Clajent release direction and readiness

Status: pre-release planning, not a release announcement or permission to publish.
The user intends a release after a few more rounds. Schedule remains paused; no new features,
app work, tags, repository visibility changes, uploads or deployments are authorized by this plan.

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

## Proposed first release boundary

The candidate product is the portable library, with four execution interfaces:

| Surface | Intended contract |
| --- | --- |
| clajent.claude/query! | Native Claude print options, events and terminal evidence |
| clajent.codex/exec! | Native Codex exec options, events and terminal evidence |
| clajent.core | Common one-shot planning/execution/result/snapshot/host cancellation |
| clajent.session | Owned connection/turn lifecycle, explicit waits, visibility and native controls |

This is a proposed compatibility boundary to settle in round1, not a declaration that every current
public function or native parameter is stable. Internal namespaces ship as needed implementation
code, but callers should not depend on them. Native-only steering/queues/permission replies retain
experimental/version/capability boundaries; do not turn them into release promises by implication.

Optional clajent.work and structured session APIs are already implemented in part. Decide whether
to label them experimental for the first release or require their outstanding validation/review.
Do not add structured preparation or another feature simply to complete the backlog. The common
text lifecycle has scoped native evidence; structured branch preparation/native efficacy/review is
unfinished. No generic JSONSchema validation, durable session recovery or descendant containment
claim should appear in release material without corresponding implementation and evidence.

App code and its private state remain preserved; dashboard-code-work89ade79 is saved remotely.
It is not part of the portable library artifact or a release dependency. No app merge/restart/removal.

## Current evidence and missing infrastructure

Audited baseline: library e9762d9 on unified-session-structured-contracts, mainba5f3e0 separately.
Last full local tests: JVM and Babashka each647tests13983assertions, zero failures/errors; optional
contracts prior8/725. Canonical CLI example prints equivalent plans on both runtimes and launches
nothing by require/default main. These are recorded checks, not rerun for this planning document.

The local runtime evidence is macOS/Clojure1.12.5/JDK21/Babashka1.13.225. CLI native evidence records
Claude2.1.296 and Codex0.162.0, not universal or newest-version compatibility. README's JDK17+
requirement is not a tested multi-JDK/platform matrix. See [PORTABILITY.md](PORTABILITY.md) and
[NATIVE-COVERAGE.md](NATIVE-COVERAGE.md) for exact scope and gaps. Native acknowledgments, partial
text, requested settings and empty accounting fields are not completion, grants or billing proof.

Present: src-only production deps.edn paths, shared JVM/BB implementation, synthetic process fixtures,
public guide, plan-only canonical example, bounded execution/evidence/cleanup and explicit failures.
Production dependencies are Clojure and data.json; optional Malli and app dependencies stay separate.

Missing from tracked portable root at audit: library LICENSE, CHANGELOG, artifact coordinate/version
and library JAR/POM build/release workflow. The app's LICENSE/build are app files, not library release
metadata. The ignored curated source ZIP is a local reference bundle, not a released consumable JAR.
No license choice, package name or version is inferred here. Known malformed local tracking-ref/fetch
issue is preserved; specific pushes work, fresh-consumer checks must not depend on that checkout.

## Round1: public contract and support policy

Audit/proposal completed in [API-AUDIT.md](API-AUDIT.md), with complete public arity/classification
inventory in [API-AUDIT.edn](API-AUDIT.edn). Owner acceptance of the proposed boundary remains pending;
no versioned support promise or runtime metadata change is declared.

- [ ] Choose the initial supported vs experimental namespace/operation boundary; freeze additions.
- [x] Audit fixed arities, optional omission/null rules, native option ownership, result/error shapes,
      handle opacity and callback behavior against the canonical guide and actual source.
- [x] Document request deadline versus local timed wait, host cancellation versus native interrupt,
      receipt versus root terminal, direct-child cleanup versus descendants, decoding versus acceptance.
- [ ] Define tested runtime/OS/CLI baseline and how unsupported/new CLI versions are handled. Prefer
      honest compatibility policy over claiming every exposed parameter is natively effective.
- [x] Review clean setup/launch/failed/pending/interrupted/closed examples, resource ownership and
      bounded evidence/loss behavior. Keep no-launch default examples and explicit live selection.
- [x] Propose compatibility rules; final candidate release notes remain later work. Do not retrofit
      silent normalization/defaults.

Exit: a reviewable public compatibility/support policy with no hidden feature requirement.

## Round2: consumable package and clean consumer

- [ ] Owner chooses a root library license, artifact coordinate and initial version policy.
- [ ] Add a local build/package workflow when explicitly selected: runtime source/resources plus
      appropriate license/POM metadata, no app/tests/private traces/auth/ignored scratch or build output.
- [ ] Define example/docs distribution. Repository example namespaces require the examples classpath;
      a consuming project should be able to use the four production namespaces directly.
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
- [ ] Finalize changelog, support/gap notes and package content checks. Actions quota exhaustion means
      local evidence must be retained; neither pretend CI passed nor mistake quota for a code defect.
- [ ] Coordinate any main integration with its owner and check the combined tree; app candidate stays
      parked. Obtain an explicit publication decision for tagging/upload/public visibility.

Exit: release decision based on an exact candidate and checked artifact, not on test counts alone.
Publication/tagging/uploads remain separate authorized actions. Rounds are gates, not promised dates.

## Current next step

Review/accept round1's proposed compatibility boundary and release packaging choices. Proposals
and focused verification exist; tested support baseline remains a proposal pending acceptance. Maintain the feature
hold and paused schedule. This planning checkpoint changes no runner/dependency/handle behavior and
executes no provider. Preserve all saved branch work, native failures/limits and the original3/3 trial.
