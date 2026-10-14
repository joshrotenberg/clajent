# Local lifecycle review packet

Status: prepared by the caller, **not independently reviewed or merge-ready**.
This packet schedules no worker and authorizes no retry, provider call, integration,
restart, license/build adoption or publication. Its machine-readable facts are in
[REVIEW-HANDOFF.edn](REVIEW-HANDOFF.edn).

## Pinned scope

- Comparison base: `20de90e8457296803e9b5dc77eef89522ff34e4f`, before the first managed-wait
  interrupt fix. This is a library comparison base, not a proposed main merge base.
- Review candidate: `85ace0923201fbf60d61a4220e14af289d07db4e`.
- Candidate tree: `a2146f76c3cdb91ff337381fff2dfee565e36123`.
- Latest full-tested code checkpoint: `e76dfb39e1940f5971c93b428570962f7835805c`.
  Git comparison with the candidate is empty for `src`, `test`, `examples`, `deps.edn`
  and `bb.edn`. Documentation changed afterward; this is source equality, not a new run.

The lifecycle focus is seven production files: the two native facades, `core`, public
`session`, and internal `session`, `process`, `owned_stdio`. The full `src`/`test`
delta has23 paths, including the separate internal history prototype and its tests.
The manifest lists every path and hashes both full and focused source diffs.
The focus is not a claim that other shipping code has been reviewed. Earlier structured
work already exists in the base; reviewing this delta is not a whole-library or artifact audit.

New packet commits do not silently retarget this candidate. A later review must name
the revision/tree it actually inspected and distinguish unreviewed later changes.

## Reproduce the source view

Use the assigned library checkout and pinned revisions. These are read-only Git commands;
they neither run providers nor prove that tests passed:

```sh
git diff --name-only 20de90e 85ace09 -- src test
git diff --exit-code e76dfb3 85ace09 -- src test examples deps.edn bb.edn
git diff 20de90e 85ace09 -- src/clajent/core.clj \
  src/clajent/internal/process.clj src/clajent/internal/owned_stdio.clj \
  src/clajent/internal/session.clj
```

Local ignored review artifacts contain the complete source/test patch and the seven-file
focus patch, without app files, raw provider evidence or credentials. They are not staged,
uploaded or included in the source bundle. Rebuild them from Git when needed; the manifest
records deterministic diff options, byte sizes and SHA256 values. The local fetch/ref issue
remains unresolved, so review should use verified available objects rather than repair metadata.

## Changes and recorded evidence

All numbers below are **reused checkpoint evidence**, not fresh execution in packet preparation.
Detailed red runs, fixture corrections and exact limits remain in [VALIDATION.md](VALIDATION.md).

| Checkpoint | Change/review question | Recorded checks |
| --- | --- | --- |
| `281c7cc` | Managed root/receipt/experimental structured waits: same exception and caller flag, original promise/native operation untouched | New2/79; final affected JVM-BB9/225; full BB649/14,062. JVM full649/14,062 preceded caller-thread-only queue-guard refinement, with focused JVM afterward. |
| `5b3e633` | Synchronous `run!`/`query!`/`exec!`: catch begins after start, no implicit cancellation or recovery handle | New JVM-BB2/86; full each666/14,598. |
| `418612f` | Interrupted cleanup: retain first wait exception, force/exit attempt against one shrinking budget, restore flag | New2/42; affected each61/1,921; full each668/14,640. Repeated-wait Process double is JVM-only, not stopped-child or BB proof. |
| `65ab8e3` | Original owned closure delivery after cleanup rethrow/drain interruption; once-per-task waits | New3/74; affected each62/1,909; full each671/14,714. |
| `1c14085` | Early supervisor interruption closes admission, keeps first cause, cleans original child and settles original done | New2/82; affected each64/1,991; full each673/14,796. |
| `946d86f` | Caller close/failed-open cleanup wait returns existing failure map and preserves flag | New2/99; affected each26/737; full each675/14,895. |
| `6a9a00e` | Codex common setup wait preserves stage/error/no handle; temporarily clears restored flag for bounded cleanup | New1/124; affected each32/861; full each676/15,019. Native-only initializer is unchanged. |
| `e76dfb3` | Stored local callback message keeps2048UTF-16-unit suffix, without changing original Throwable/native root/counters | New1/156; observer group each8/263; full each677/15,175. No general diagnostic/memory/redaction guarantee. |

Optional Malli11/1,091 belongs to the earlier descriptor checkpoint `02924f5`; it is not
a fresh contract run at this candidate. The final full suite covers synthetic library cases,
not paid provider efficacy, other platforms or consumable artifact installation.

## Reviewer checklist

- Check caller versus supervising-worker flag ownership at each catch/finally boundary.
  Managed root/receipt waits throw the original exception; opening/cleanup waits return
  failure data. Raw promise deref retains runtime semantics.
- Check that the first close/stop cause, original child, root/receipt/done promises and
  admission decisions remain authoritative. No replacement worker, retry, resend, reopen
  or lease theft is introduced by local interruption handling.
- Check500ms normal grace, one1000ms forced-stage deadline, existing1000ms fallback and
  once-per-task100ms drains. These are timed waits, not hard bounds on syscalls/callbacks.
  A stopped direct child is not descendant containment, remote rollback or root success.
- Check the setup failure path with already-restored and consumed flags, pending native
  replies and actual original done. Sent setup may have effects despite no returned handle.
- Check callback closure/counters/native payload separation. Clipping only a stored local
  message must not change diagnostic kind, original exception or native terminal data;
  admitted caller code can still outlive result delivery and have effects.
- Check public inventory/arities and18-supported/9-experimental boundaries against
  [API-AUDIT.edn](API-AUDIT.edn). Treat claimed test coverage as scoped observations,
  and identify untested branches rather than inferring them from overall counts.

Relevant tests: `runner_wait_test`, `cleanup_wait_test`, `supervisor_wait_test`,
`session_wait_test`, the callback regression in `process_test`, and the caller-thread
guard refinement in `session_turn_test`. Python changes are opt-in toy hold/marker
behavior; unchanged defaults must remain inspectable. Test-runner changes also include
the separate history lane and must not conceal it.

## Exclusions and remaining gates

The first release boundary supports the two CLI-specific runners/common one-shot/owned
text lifecycle. Structured waiting, work contracts, raw signals/capability details and
advanced native options remain experimental. Native-only queue/steer/permission replies
are outside the supported facade. Internal history request/report/stat work has no public
discovery/recall export; only disposable synthetic files were inspected. Shipping internal
code does not create a public support promise or permission to read private history.

See [NATIVE-COVERAGE.md](NATIVE-COVERAGE.md) and [PORTABILITY.md](PORTABILITY.md) for
the four scoped public-control native groups and remaining schema/JVM, parameter,
approval, descendant, persistence/accounting and runtime gaps. Keep the initial unclassified
JVM Codex exec failure; later success did not establish its cause/fix.

Independent review is pending. The previous Due0.1.0 Claude supplied-facts attempt for
`281c7cc` failed before review with provider error/exit1/absent answer; it did not review this
candidate. Its sanitized evidence is [Due issue11](https://github.com/joshrotenberg/due/issues/11#issuecomment-6160225109).
No auth read/change/retry/substitute or A/B outcome is authorized by this packet.
Reconsider a bounded Due review only after a relevant external change or explicit decision;
record the actual reviewed revision, source/binary/settings evidence and missing metadata.

Future review must remain read-only and bounded to supplied source/facts or explicitly allowed
library paths. No recursive delegation, primary/app/private-history/auth access, live tests,
mutation, issue publication or new comparisons by the worker. Return concrete findings with
file/line, trigger, impact, evidence and proposed verification; distinguish observations from
inferences and list unreviewed scope. The outer caller validates findings and reports sanitized
Due findings under the caller policy; preparation here produces no Due finding or review verdict.

Packaging choices in [PACKAGING.md](PACKAGING.md), exact artifact/consumer verification,
JDK/platform policy, independent candidate review, coordinator-owned integration and explicit
publication decision remain open [release gates](RELEASE-READINESS.md). Local tests are not
remote CI. App code/runtime, primary REPL/evidence and the exhausted3/3 trial stay separate.
