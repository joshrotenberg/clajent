(ns clajent.run
  "Portable workflow ownership, observations and explicit human gates.
  A run is process-local; a saved journal is evidence, not a resumable VM."
  (:refer-clojure :exclude [run! await])
  (:require [clajent.internal.runner :as runner]
            [clajent.internal.toolkit :as t]))

(defn start!
  "Start f(ctx) on an owned daemon thread. Required :name; optional plain :input
  and absolute :journal-dir. Return a derefable handle. Collect before a script
  exits; the library does not create a daemon service or start providers."
  [options f] (runner/start! options f))

(defn run! "Start and collect a workflow, returning its terminal record."
  [options f] @(start! options f))

(defn snapshot "Return plain current facts, including task/approval/artifact records."
  [handle] (runner/snapshot handle))

(defn await
  "Wait at most timeout-ms. A :pending receipt neither cancels nor completes work."
  [handle timeout-ms]
  (runner/snapshot handle)
  (t/integer! timeout-ms 0 Long/MAX_VALUE :timeout-ms)
  (deref handle timeout-ms {:id (:id (snapshot handle)) :status :pending}))

(defn cancel!
  "Request cooperative cancellation and call registered hooks. Does not kill
  arbitrary host functions. Hooks must return promptly. True on first request."
  [handle] (runner/cancel! handle))

(defn check! "Throw if cancellation was requested or this execution scope ended."
  [ctx] (runner/check! ctx))

(defn on-cancel!
  "Register an operation's cancellation hook; return its deregistration function.
  If cancellation raced registration, invoke immediately. A hook is ordinary host code."
  [ctx hook] (runner/on-cancel! ctx hook))

(defn emit! "Append a plain data event attributed to the current task."
  [ctx type value] (runner/emit! ctx type value))

(defn events
  "Read a stable page of events after a cursor; cursors start at zero."
  ([handle] (events handle 0 100))
  ([handle after limit] (runner/events handle after limit)))

(defn read-events
  "Read an append-only EDN journal, rejecting malformed/truncated or reordered
  records. This reads evidence; it never replays effects or resumes execution."
  [path]
  (let [events (t/read-values path)]
    (when-not (and (seq events)
                   (string? (:run-id (first events)))
                   (= :run/started (:type (first events)))
                   (= :clajent/run-v1 (get-in (first events) [:data :format]))
                   (every? (fn [[index event]]
                             (and (map? event) (= (inc index) (:cursor event))
                                  (= (:run-id (first events)) (:run-id event))
                                  (keyword? (:type event)) (string? (:at event))))
                           (map-indexed vector events)))
      (t/invalid! "Expected a contiguous single-run journal" {}))
    events))

(defn artifact!
  "Save named plain EDN, with an opaque file name under this run's journal
  directory when configured. Without persistence, retain it in run memory."
  [ctx name value] (runner/artifact! ctx name value))

(defn gate!
  "Wait for an exact choice from a :message/:choices workflow gate. Inspect
  snapshot and call respond! from another evaluation/controller. These gates do
  not automatically answer or replace provider-native permission requests."
  [ctx request] (runner/gate! ctx request))

(defn respond!
  "Answer a pending gate once. Invalid choices throw; stale/unknown IDs return nil."
  [handle approval-id choice] (runner/respond! handle approval-id choice))
