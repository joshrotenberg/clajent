(ns clajent.session
  "Owned Claude/Codex managed sessions. Opaque handles are local resources;
  plain observations retain provider scope. All waits are explicit and local."
  (:require [clajent.internal.session :as managed]
            [clajent.internal.session-request :as request]))

(defn plan
  "Pure opening intent inspection, without launch/files/config/credential lookup.
  A partial Codex plan is permitted; open! requires explicit initialization and
  thread-timeout-ms. Planning proves neither executable availability nor readiness."
  [opening-request] (request/plan opening-request))

(defn open!
  "Validate complete opening intent and explicit positive cleanup wait, then own
  one native connection. Claude opening proves local process ownership only;
  Codex adds initialization and created owned thread, not a completed model turn.
  Setup failure includes bounded cleanup evidence; no retry or automatic turn.
  Caller setup-wait interruption restores flag after the bounded cleanup attempt,
  retaining the failed setup report rather than rethrowing or returning a handle."
  [opening-request cleanup-timeout-ms]
  (managed/open! opening-request cleanup-timeout-ms))

(defn close!
  "Close admission and await the stored cleanup budget; repeatable. :closed
  confirms stopped direct child, not native interrupt or descendant termination.
  Caller cleanup-wait interruption returns the existing failed cleanup report with
  the caller flag restored; original owned cleanup continues independently."
  [handle] (managed/close! handle))

(defn capabilities
  "Static implemented client surface, including native-only/unexposed boundaries.
  Not negotiated support, current admission, model entitlement or a permission grant."
  [handle] (managed/capabilities handle))

(defn snapshot
  "Read bounded current connection facts and separately observed historical identity.
  Requested identity is never observed readiness, liveness or persistence proof."
  [handle] (managed/snapshot handle))

(defn turn-plan
  "Review exact text request/native option intent on the owned context, with no
  lease/write/worker. Execution rechecks admission; planning reserves no turn."
  [handle turn-request] (managed/turn-plan handle turn-request))

(defn start-turn!
  "Start exactly one native managed text turn, returning an opaque operation.
  Claude options container is unsupported; Codex uses its typed native authority.
  No automatic retry/queue/steer fallback, timeout termination or fabricated ID."
  [handle turn-request] (managed/start-turn! handle turn-request))

(defn turn-signals
  "Original provider promises under :native: written/result plus Claude
  session-context or Codex start-ack/observed-turn. Raw values remain native;
  a context or start acknowledgment is never root completion."
  [turn] (managed/turn-signals turn))

(defn await-turn
  "Wait only for the original root result, with explicit positive bounded ms.
  Caller InterruptedException preserves the thread flag and does not cancel native work.
  Pending/expired does not cancel. Completed carries exact answer; noncompleted
  carries nil answer and separate partial/error text, retaining historical scope.
  Structured-only native completion raises :structured-only-result; use
  await-structured-turn with explicit format and original schema intent for data."
  [turn timeout-ms] (managed/await-turn turn timeout-ms))

(defn await-structured-turn
  "Wait only for the original owned root with explicit provider format and positive
  bounded ms. Requires original object/boolean schema intent: Claude launch presence
  with :native-structured-output, Codex turn outputSchema with :json-document.
  Caller InterruptedException preserves the thread flag without cancelling native work.
  Pending/expired never cancels. Settled reports separate native root status/identity
  from local decoded/error/not-evaluated output. Exact nil/false data is retained;
  JSON decode failure never rewrites native success. No schema validation or retry."
  [turn format timeout-ms] (managed/await-structured-turn turn format timeout-ms))

(defn turn-snapshot
  "Read local phase/partial preview/counters/result realization separately from
  current process facts and original operation identity. No queue consumption;
  preview or completed phase alone is not final answer or terminal proof."
  [turn] (managed/turn-snapshot turn))

(defn next-observation!
  "Poll once from the original native side queue with explicit nonnegative ms.
  Observed wraps an exact :native/:frame; empty means no observation returned.
  Owner identifies queue, not each frame's ancestry. Not full wire/root streaming."
  [turn timeout-ms] (managed/next-observation! turn timeout-ms))

(defn interrupt!
  "Request one native interrupt for the actual owned active turn. Returns opaque
  control operation, not root settlement, permission grant or host termination."
  [turn] (managed/interrupt! turn))

(defn control-signals
  "Original written/reply/acknowledgment promises under :native. Provider-native
  control receipts and root results remain separate; no universal interruption cause."
  [control] (managed/control-signals control))

(defn await-control
  "Wait only for original projected native receipt with explicit positive ms.
  Acknowledged/failed/closed/pending-expired never proves root completion or cause.
  Caller InterruptedException preserves the thread flag, without resending or cancellation."
  [control timeout-ms] (managed/await-control control timeout-ms))
