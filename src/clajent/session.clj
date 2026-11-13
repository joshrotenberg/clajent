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
  Setup failure includes bounded cleanup evidence; no retry or automatic turn."
  [opening-request cleanup-timeout-ms]
  (managed/open! opening-request cleanup-timeout-ms))

(defn close!
  "Close admission and await the stored cleanup budget; repeatable. :closed
  confirms stopped direct child, not native interrupt or descendant termination.
  Queued follow-up turns settle :not-started with :session-closed."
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
  With an opening :side-overflow :drop, side frames past the 64-entry side queue
  are dropped and counted (turn-snapshot :side-queue) rather than failing the turn.
  With an opening :follow-up-limit, a turn requested while one runs is queued and
  starts when the turns ahead settle; a full queue throws :busy/:queue-full.
  No automatic retry/steer fallback, timeout termination or fabricated ID."
  [handle turn-request] (managed/start-turn! handle turn-request))

(defn cancel-turn!
  "Remove a queued follow-up turn before it starts; it settles :not-started with
  :queue-cancelled. {:status :cancelled}, or {:status :not-queued} for a turn not
  waiting in the queue. A running turn needs interrupt! instead."
  [turn] (managed/cancel-turn! turn))

(defn turn-signals
  "Original provider promises under :native: written/result plus Claude
  session-context or Codex start-ack/observed-turn. Raw values remain native;
  a context or start acknowledgment is never root completion."
  [turn] (managed/turn-signals turn))

(defn await-turn
  "Wait only for the original root result, with explicit positive bounded ms.
  Pending/expired does not cancel. Completed carries exact answer; noncompleted
  carries nil answer and separate partial/error text, retaining historical scope."
  [turn timeout-ms] (managed/await-turn turn timeout-ms))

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

(defn next-root-observation!
  "Poll once for a copy of a frame the turn consumed as root evidence (Claude root
  assistant/stream_event/result, Codex scoped agent-message and terminal frames),
  with explicit nonnegative ms; :source :managed-root. Answer evidence and the
  side queue are unchanged. Bounded: frames past the limit are counted in
  turn-snapshot :root-queue :dropped-count, never queued, never fail the turn."
  [turn timeout-ms] (managed/next-root-observation! turn timeout-ms))

(defn pending-callbacks
  "Read the turn's still-pending permission (Claude can_use_tool) or command
  approval (Codex) requests as data, in observation order: :request-id plus
  :tool-name/:input or :method/:item-id/:command, and the exact :native request.
  Read-only; listing grants nothing and applies no policy."
  [turn] (managed/pending-callbacks turn))

(defn respond-callback!
  "Reply once to a pending request ID with an exact provider-native decision.
  Claude: {:behavior \"allow\"}, {:behavior \"allow\" :updated-input m} or
  {:behavior \"deny\" :message s}. Codex: \"accept\", \"acceptForSession\",
  \"decline\" or \"cancel\"; file changes take accept/decline, and manual unsupported
  requests take {:result json-data} or {:error json-error}. Returns an opaque control for await-control; its
  :written receipt is local flush, not acceptance or tool execution."
  [turn request-id decision] (managed/respond-callback! turn request-id decision))

(defn interrupt!
  "Request one native interrupt for the actual owned active turn. Returns opaque
  control operation, not root settlement, permission grant or host termination."
  [turn] (managed/interrupt! turn))

(defn control-signals
  "Original written/reply/acknowledgment promises under :native (written/result for
  a callback reply). Provider-native control receipts and root results remain
  separate; no universal interruption cause."
  [control] (managed/control-signals control))

(defn await-control
  "Wait only for original projected native receipt with explicit positive ms.
  Acknowledged/failed/closed/pending-expired never proves root completion or cause.
  A callback reply receipt is :written, :closed or :pending (expired wait)."
  [control timeout-ms] (managed/await-control control timeout-ms))
