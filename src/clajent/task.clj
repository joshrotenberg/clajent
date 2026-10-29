(ns clajent.task
  "Named, nestable ordinary functions. A phase is a task; every invocation has
  a fresh attempt ID, and caller-selected :key/:path provide stable identity."
  (:refer-clojure :exclude [run! map!])
  (:require [clajent.core :as core]
            [clajent.proc :as proc]
            [clajent.internal.durable :as durable]
            [clajent.internal.runner :as runner]))

(defn run!
  "Run f(child-context), record its plain EDN result and return that value.
  :key is required; :name/:input are optional. Exceptions are recorded and
  rethrown so ordinary Clojure control flow decides what happens next. Use the
  child context only during the task; return no handles, functions or lazy seqs.
  Under clajent.durable/run! the step is journaled and memoized by its path."
  [ctx options f]
  (if (durable/runtime ctx)
    (durable/step! ctx options (fn [child _] (f child)))
    (runner/task! ctx options f)))

(defn map!
  "Apply f(ctx,item) over a vector with :concurrency (default 1, maximum 256).
  Results preserve input order. On failure stop admitting work, join already
  admitted calls, then throw. No provider/process launches are implicit."
  [ctx options f items] (runner/map! ctx options f items))

(defn- turn!
  "Start one turn, forward cancellation, and report its native session to
  on-session (when given) as soon as the turn observes it."
  [child request execution-options on-session]
  (let [turn (core/start! request execution-options)]
    (try
      (let [remove-hook (runner/on-cancel! child #(core/cancel! turn))]
        (try
          (if on-session
            (loop [seen nil]
              (let [result (deref turn 25 ::pending)]
                (let [session (:session (if (= ::pending result) (core/snapshot turn) result))]
                  (when (and session (not= session seen)) (on-session session))
                  (if (= ::pending result) (recur (or session seen)) result))))
            @turn)
          (finally (remove-hook))))
      (catch Throwable error
        (core/cancel! turn)
        (throw error)))))

(defn agent!
  "Run one existing common CLI turn as a named task, forwarding workflow
  cancellation to core/cancel!. Return the provider result unchanged; a provider
  failure is data, not a local acceptance verdict. No retry or policy defaults.
  Under clajent.durable/run! the native session ID is journaled when observed,
  an interrupted step follows :on-interrupt, and a result that did not
  complete follows :on-failure."
  ([ctx task-options request] (agent! ctx task-options request {}))
  ([ctx task-options request execution-options]
   (if (durable/runtime ctx)
     (durable/step! ctx task-options
                    (fn [child session]
                      (turn! child (durable/resume-request request session) execution-options
                             #(durable/session! child %)))
                    durable/result-failure)
     (run! ctx task-options #(turn! % request execution-options nil)))))

(defn process!
  "Run a bounded subprocess as a named task. Explicitly forward cancellation,
  always remove its hook, and return the subprocess result unchanged. A nonzero
  exit is data, not an error. After workflow cancellation the collected result is
  kept in the error's :body-value."
  [ctx task-options request]
  (run! ctx task-options
    (fn [child]
      (let [handle (proc/start! request)]
        (try
          (let [remove-hook (runner/on-cancel! child #(proc/cancel! handle))]
            (try @handle (finally (remove-hook))))
          (catch Throwable error
            (proc/cancel! handle)
            @handle
            (throw error)))))))
