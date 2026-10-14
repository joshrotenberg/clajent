(ns clajent.core
  "Common CLI execution. Requests and results are plain data; handles own one turn."
  (:refer-clojure :exclude [run!])
  (:require [clajent.internal.request :as request]
            [clajent.internal.process :as process]))

(defn plan
  "Validate and inspect an invocation without launching or creating temp artifacts."
  ([request] (plan request {}))
  ([request execution-options] (request/plan request execution-options)))

(defn start!
  "Validate synchronously, then return a derefable turn. Callback delivery is bounded
  and asynchronous; inspect snapshot/result observer facts for loss or unresolved work.
  Timed deref limits waiting only; use cancel! to request cancellation."
  ([request] (start! request {}))
  ([request execution-options]
   (let [plan (plan request execution-options)]
     (process/start! request execution-options plan))))

(defn run!
  "Run one turn through start!, returning terminal data. Caller wait interruption
  restores the thread flag and rethrows the original exception, without cancelling
  native work. Use start! to retain a handle for explicit later collection/cancel."
  ([request] (run! request {}))
  ([request execution-options]
   (let [handle (start! request execution-options)]
     (try @handle
          (catch InterruptedException error
            (.interrupt (Thread/currentThread))
            (throw error))))))

(defn snapshot
  "Return compact process/progress facts and live elapsed-ms; final views freeze."
  [handle]
  (process/snapshot handle))

(defn cancel!
  "Request host termination with bounded grace then force; this is no native interrupt.
  True for the first request; false if already stopping/finished."
  [handle] (process/cancel! handle))
