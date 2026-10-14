# Core public API

This is the entry point for the existing JVM Clojure/Babashka library. A first release is being
prepared in deliberate rounds; [RELEASE-READINESS.md](RELEASE-READINESS.md) records the accepted support
boundary and packaging/evidence gates. Current implementation is not yet a versioned guarantee. See [API-AUDIT.md](API-AUDIT.md) for
the accepted first-release boundary:18 supported and9 experimental operations across all27 exports. Consolidation adds no
runner feature, dependency or new permission policy. Core development is focused on these four
interfaces; core features/hardening continue, with app development resumed separately. Native options use native strings; Clajent-owned
fields use keyword keys, arbitrary native JSON fields retain string keys.

| Interface | Choose it when | Options/results |
| --- | --- | --- |
| `clajent.claude/query!` | One Claude print invocation with native vocabulary | Flat Claude options; native terminal/exit fields |
| `clajent.codex/exec!` | One Codex exec invocation with native vocabulary | Flat Codex options; native last-message/thread/terminal fields |
| `clajent.core` | One invocation with shared lifecycle/result handling | Common request, nested provider options, derefable one-shot handle |
| `clajent.session` | An owned connection with sequential turns/native controls | Explicit opening/turn requests, opaque session/turn/control handles |

Internal provider transports are not additional supported public APIs. Their advanced steer,
queue and permission/approval reply contracts remain native-only and version/capability bounded.
The static session capability table describes implemented client operations, not current admission,
server entitlement, permissions or effective model settings.

## Canonical example

[public_api.clj](../examples/clajent/public_api.clj) covers both native runners, common one-shot,
and managed openings for both providers. Namespace require and `-main` never invoke a provider.
With no argument it prints usage; with an existing absolute cwd it prints plans only:

```sh
bb -m clajent.public-api
clojure -Srepro -M:repl -m clajent.public-api
bb -m clajent.public-api /absolute/existing/disposable-git-directory
```

A live call needs the installed authenticated CLI. The example's REPL forms use exact
CLAJENT_LIVE_TESTS=1 and explicit selection. There is no automatic two-provider run, continuation,
retry or cleanup-triggered replacement turn. Codex's native Git trust check still applies.

## Two native runners

```clojure
(require '[clajent.claude :as claude]
         '[clajent.codex :as codex])
(def cwd "/absolute/existing/disposable-git-directory")

;; Each call below starts a separate native invocation:
(claude/query! {:cwd cwd :prompt "Reply exactly FOUR. Do not use tools."
                :tools [] :permission-mode "dontAsk" :max-turns 3})
(codex/exec! {:cwd cwd :prompt "Reply exactly FOUR. Do not use tools."
             :sandbox "read-only" :approval-policy "never"})
```

Both calls have `[options]` and `[options execution-options]` arities. Host options are optional
`:binary` and `:on-event`; native callbacks receive provider JSON maps with string keys. Native
options/results retain provider names instead of pretending all fields have shared semantics.
See [Claude options](CLAUDE-OPTIONS.md) and [Codex options](CODEX-OPTIONS.md) for validated domains,
conflicts and resume restrictions. Explicit schema intent is `:json-schema` for Claude and
`:output-schema` for Codex. Settings request native behavior; they do not guarantee effectiveness.

## Common one-shot execution

```clojure
(require '[clajent.core :as core]
         '[clajent.public-api :as example])
(def request (example/one-shot-request :codex cwd))
(core/plan request) ; inspection, no launch or temporary artifacts
(def run (core/start! request))
(core/snapshot run)
(deref run 100 ::waiting) ; bounds waiting only
@run                    ; terminal common result
;; (core/cancel! run)   ; explicit host termination, not native interruption
;; (core/run! request)  ; a NEW invocation, not collection of run
```

`plan/start!/run!` accept `[request]` or `[request execution-options]`. `snapshot/cancel!` take one
handle. `run!` uses the same execution path as `start!` and blocks for its result. Common requests
require provider/prompt/absolute existing cwd; native settings go under `:provider-options`.
Optional model/session/output-schema/timeout-ms/metadata retain their documented domains. Omitted
model leaves native configuration; metadata is caller-owned and not sent. Unknown/conflicting keys
reject before launch. One-shot optional nil values generally must be omitted; do not apply managed
turn null rules to this request shape.

Use `start!` and retain its handle when later collection or host cancellation may be needed.
Calling `run!` again starts new work; it does not collect an earlier invocation. See the
[lifecycle and interruption reference](#lifecycle-and-interruption) below for local wait behavior.

Common results retain status/text/data-presence/session/error/native evidence. Completed means
provider-root success, not accepted work. JSON null is present `:data nil`; missing data is absent.
A returned session ID supports explicit same-provider continuation via a new invocation; it is not
an active handle or a durable recovery guarantee. One-shot callbacks use the bounded observer
described below; result delivery does not establish that caller callback code has finished.
Stdout-frame and Codex answer-file readers now reject malformed UTF-8 after enforcing raw-byte
limits. This deliberately narrows pre-release admission; valid Unicode, literal U+FFFD, BOM and
NUL remain exact decoded text. A local failure reports :transport/:invalid-utf8 with stdout or
last-message context; it is not a provider failure or native identity proof. JSON parsing follows
byte decoding where requested. No original-byte capture, replacement fallback or retry is implied.
See the [dated audit and current wiring](EXECUTION-REFERENCE.md#utf-8-decoding-audit) and
[strict UTF-8 design](UTF8-DESIGN.md) for the scoped synthetic opening/root/control checks and remaining native/review gaps.
Earlier native evidence is not relabeled as malformed.

## One-shot callbacks and event loss

Host option `:on-event` observes execution; it is not part of authoritative stdout parsing or a
permission-response API. Common `core` callbacks receive an envelope containing `:run-id`,
`:provider`, `:type`, `:data` and original `:native` JSON. The native `query!`/`exec!` callbacks
receive only that native string-keyed JSON map. Common event types are loose correspondence
(`:run-state`, `:message`, `:tool`, `:unknown`), not a portable provider protocol or complete wire
capture. Native payloads remain version-bound. A terminal event can precede child exit; collect
the original handle's result for the library outcome.

One daemon observer per invocation executes admitted callbacks in FIFO order. Its queue holds
64 events, excluding the admitted in-flight callback; a full queue drops the incoming observer
event while parsing continues. Callback exceptions observed before observer closure add a
`:callback-error` diagnostic and increment snapshot `:progress :callback-error-count`; they do
not turn native success into failure. This separation does not constrain a callback's own effects:
it is ordinary host code and may block, throw, write files or explicitly call other APIs.

After execution and stream draining, observation gets at most100ms extra delivery grace,
shortened by the invocation deadline and skipped on cancellation/failure. Observer grace is
excluded from deadline accounting; result projection still counts toward the invocation deadline.
Backlog alone does not cause execution failure or timeout. Closure discards unstarted events and
freezes these facts in common snapshots at `:observer` and results at `:native :observer`;
native runner results expose them directly at `:observer`. Without a callback, these facts are absent.

| Observer fact | Meaning |
| --- | --- |
| `:capacity` | Queue event count limit, not a byte/heap-memory bound. |
| `:enqueued-count` | Successfully queued observer events. |
| `:started-count` | Callbacks admitted under the closure gate; admission may precede actual host-code entry. |
| `:completed-count` | Callbacks that returned or threw before closure; not a successful-callback count. |
| `:overflow-count` | Incoming observer events dropped when the queue was full. |
| `:discarded-count` | Enqueued events not admitted when the observer closed. |
| `:in-flight?` | An admitted callback is locally unresolved; frozen at closure, not a later liveness probe. |
| `:closed?` | Observer admission has closed; this does not mean every callback returned. |

An admitted callback may enter or return after closure. Later returns/errors cannot change the
final result, diagnostics or snapshot, and no later callback is admitted. A blocked callback can
leave its daemon alive after result delivery; host cancellation does not revoke caller code or
undo its external effects. There is no reliable-delivery or callback-join guarantee.

The diagnostic buffer retains the last16 entries, including other process/cleanup diagnostics.
Local `:callback-error` messages retain the final2,048 UTF-16 code units; messages within that
limit, including missing-message class-name fallbacks, remain exact. This clips only the stored local
message, without changing the original exception, native payloads, diagnostic kind or observer
counters. It is a string-unit limit, not a UTF-8 byte limit, redaction, or a bound on other diagnostic
messages or memory allocated by caller code. Do not treat diagnostics as safe publication.
For deeper resource limits
and the synthetic overflow/late-error evidence, see [EXECUTION-REFERENCE.md](EXECUTION-REFERENCE.md#lifecycle-limits)
and [VALIDATION.md](VALIDATION.md#bounded-callback-observation--october-12-2026).

## Common managed execution

```clojure
(require '[clajent.session :as session])
(def opened (session/open! (example/opening-request :claude cwd) 5000))
(if (= :opened (:status opened))
  (let [handle (:handle opened)]
    (try
      (let [turn (session/start-turn! handle {:prompt example/prompt})]
        (session/await-turn turn 90000))
      (finally (session/close! handle))))
  opened) ; bounded setup failure/cleanup evidence
```

Use `:codex` in opening-request for explicit initialization params/wait and separate thread-start
wait. Claude opening proves local process ownership; an observed session comes from managed init.
Codex adds initialized connection/created owned thread, not model completion. Cleanup budget belongs
to opening and close uses that budget. The example explicitly closes even on pending wait exit;
await itself never terminates the process. For later collection/reuse, retain the owned handle and
close only at your chosen boundary. Admit sequential turns after root settlement; no overlapping
turn or automatic replacement/retry. Claude has no per-turn options container; Codex uses typed
provider options on actual owned thread. Native experimental fields require explicit initialization.

The existing public managed operations are:

- Opening: `plan [request]`, `open! [request cleanup-ms]`, `close! [handle]`.
- Visibility: `capabilities [handle]`, `snapshot [handle]`, `turn-plan [handle request]`,
  `turn-snapshot [turn]`, `next-observation! [turn nonnegative-ms]`.
- Turns: `start-turn! [handle request]`, `turn-signals [turn]`, `await-turn [turn positive-ms]`.
- Structured: `await-structured-turn [turn explicit-format positive-ms]`.
- Native interruption: `interrupt! [turn]`, `control-signals [control]`,
  `await-control [control positive-ms]`.

Raw signals expose original provider promises, not universal start acknowledgments. Claude session
context differs from Codex start acknowledgment. Interrupt receipt and matching root terminal must
be awaited independently; a preview, receipt or locally completed phase is not root evidence.
Side observations are one consuming poll of bounded managed evidence, not a full wire/event journal.
A :closed cleanup report confirms a stopped direct child, not every descendant. Other reports
do not. See [UNIFIED-SESSIONS.md](UNIFIED-SESSIONS.md).

## Lifecycle and interruption

These rules describe the public calls above. A caller waiting on an operation and the internal
worker supervising its process are different threads. Interrupting either is not a native turn
interrupt. The table records caller behavior on a concrete `InterruptedException` during waiting;
it does not promise that arbitrary host callbacks, process launch or every native-only interface
have the same behavior.

| Call or wait | Caller outcome | What happens to the owned work |
| --- | --- | --- |
| `core/run!`, `claude/query!`, `codex/exec!` | Rethrows the same exception; restores the caller flag | Start precedes this wait. The invocation continues; no automatic cancellation or restart. Use `start!` and retain its handle when recovery is needed. |
| Direct `@handle` or timed `deref` of a handle/raw promise | Runtime promise semantics, without Clajent's interrupt-preserving wrapper | The original operation remains the collection target. There is no recovery registry or replacement handle. |
| `session/await-turn`, `await-control`, experimental `await-structured-turn` | Rethrows the same exception; restores the caller flag | No native cancellation, close or resend. Retain the original turn/control and explicitly await it later. |
| `session/open!` setup wait | Returns failed stage/error and separate cleanup report, no handle; restores the caller flag after the bounded cleanup attempt | The original owned connection is closed for cleanup. Sent initialize/thread-start requests may still have remote effects; local child termination is not remote rollback. |
| `session/close!` cleanup wait | Returns `{:status :failed :error {:kind :transport :reason :cleanup}}`; restores the caller flag | Admission is already closed. Owned cleanup continues independently; retain the same handle for later snapshot/closure collection. |
| Cleanup wait after failed opening | Retains the original setup error/no handle and failed cleanup report; restores the caller flag | Cleanup uses the original connection and budget; no automatic reopen. |

A synchronous call's thrown wait exception does not prove absence of native effects, and it may
leave the caller without a recovery handle. Raw deref deliberately retains runtime behavior;
the explicit managed await functions supply the interrupt-preserving behavior in the table.

| Budget or control | Meaning |
| --- | --- |
| One-shot request `:timeout-ms` | Invocation deadline that leads to host termination, distinct from a caller's timed wait. |
| Timed `deref`, managed root/receipt/structured await | Local wait budget. Expiry does not cancel native work; managed awaits return pending with expired wait status. |
| `next-observation!` wait | One local side-queue poll; zero is nonblocking. Empty does not establish root completion, closure or permanent exhaustion. |
| Codex opening initialization/thread waits and opening cleanup budget | Separate explicit local waits, not one overall setup deadline or remote rollback guarantee. |
| `core/cancel!` | Explicit host termination of a one-shot invocation; distinct from native turn interruption. |
| `session/interrupt!` | One native control request. A written/correlated receipt and matching root settlement are independent evidence; acknowledgment is not completion or proof of causality. |

Managed positive waits accept `1..Integer/MAX_VALUE`; side polling accepts
`0..Integer/MAX_VALUE`. One-shot request timeout accepts a positive signed64 integer.
Waiting budgets do not hard-bound process syscalls or caller callbacks. A `:closed` cleanup report
confirms a stopped direct child, not every descendant, remote inactivity or model success.

An interrupted internal supervisor closes transport admission and attempts owned-child cleanup,
retaining the first close cause and original closure promise. This is transport cleanup behavior,
not a public worker-interruption API or a native interrupt request. The verified helper, supervisor,
caller-wait and setup-wait scopes are recorded separately in [VALIDATION.md](VALIDATION.md).


## Optional contracts and advanced material

`clajent.work` prepares/checks caller-owned work without automatically launching it. Text managed
work uses `prepare-session/check-session`; the saved structured branch has `check-structured-session`
plus explicit structured waiting, but structured preparation and broader native efficacy remain
unfinished. No generic JSONSchema validator is implied; local acceptance is separate from native
success/decoding. Checkers are ordinary host functions, not sandboxed or automatically pure.

- [Managed text work](../examples/clajent/managed_work.clj): default main prepares only.
- [Two-provider comparison](../examples/clajent/repl.clj): advanced existing example; its main
  deliberately starts both providers and may continue one session. It is not the default quickstart.
- [Toolbox](TOOLBOX.md), [optional Malli pilot](DATA-CONTRACTS.md).
- [Extended runner/results reference](EXECUTION-REFERENCE.md), [native coverage ledger](NATIVE-COVERAGE.md).

Current saved library branch is unified-session-structured-contracts; main has the prior text API
baseline. Existing code is preserved, including unfinished structured work. No new features or paid
runs are part of consolidation. App candidate89ade79 is retained on dashboard-code-work; main is
not switched/merged/restarted and app files/private state are not removed. The core30-minute cadence
is active; publication and app restart remain separate decisions.


The accepted audit classification supplies documentation-only stability labels; no runtime option rejection,
function removal or changed capability metadata is introduced. Native recognized-key inventories
contain assertions/explicitly unsupported values too; do not interpret them as universal features.


A [history/recall design](HISTORY-DESIGN.md) proposes provider-native historical access composed
through a common historical view. There is no public discovery/recall API. Internal explicit-file
metadata planning/inspection is a prototype verified on disposable fixtures, not authorization to
read private native history. It changes no support tier. Historical metadata/transcripts are distinct
from owned live handles and explicit continuation.
