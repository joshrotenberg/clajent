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

Synchronous `run!`, `query!` and `exec!` restore the caller thread's interrupt flag and rethrow the
same InterruptedException if waiting is interrupted. This does not cancel, restart or replace the
already started invocation. Validation/start precedes that wait, so interruption does not prove
absence of native effects. Use `start!` and retain the handle if explicit later collection/cancel is
needed. Calling `run!` again starts new work. Direct deref of the original handle/promise retains
runtime promise behavior; there is no wrapper, recovery registry or new handle-retrieval API.

Common results retain status/text/data-presence/session/error/native evidence. Completed means
provider-root success, not accepted work. JSON null is present `:data nil`; missing data is absent.
A returned session ID supports explicit same-provider continuation via a new invocation; it is not
an active handle or a durable recovery guarantee. One-shot callbacks are bounded; inspect loss facts.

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

If the caller is interrupted while close! awaits cleanup, it retains the existing failed cleanup
report and restores the caller's interrupt flag. Owned cleanup continues independently; retain
the handle for explicit later snapshot/closure collection. This does not resend native control
or recreate the session. Failed-opening cleanup waits use the same rule, without changing the
original setup error or returning a failed opening handle.

Interruption of open!'s setup wait retains its failed stage/error report, attempts cleanup with
the requested budget, then restores the caller flag. It returns no handle and does not retry
setup. An already-sent initialize/thread-start can still have remote effects; stopped local
child is not proof that remote setup never happened.

An interrupted internal supervisor closes transport admission and runs owned-child cleanup.
It does not send a native interrupt or recreate the session. Inspect the snapshot/cleanup report;
a transport cleanup failure is distinct from caller wait interruption and native root settlement.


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


Managed await-turn, await-control and await-structured-turn propagate caller InterruptedException
with that thread's interrupt flag preserved. Interrupting a local waiting thread does not send a
native interrupt, close a session, resend a control or resolve the original native promise. Another
caller may explicitly collect that same operation later. Use interrupt! for a native control request.


A [history/recall design](HISTORY-DESIGN.md) proposes provider-native historical access composed
through a common historical view. It is not implemented/exported and changes no support tier.
Historical metadata/transcripts are distinct from owned live handles and explicit continuation.
