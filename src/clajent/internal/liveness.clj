(ns clajent.internal.liveness
  "Whether a process recorded as an owner is still running, by pid and, when
  the OS reports it, start instant, so a reused pid does not read as the owner.
  clajent.durable run owners and clajent.worktree claims use it."
  (:import (java.lang ProcessHandle)))

(defn started-at
  "The start instant of a process as text, or nil when the OS does not report it."
  [^ProcessHandle handle]
  (some-> (.orElse (.startInstant (.info handle)) nil) str))

(defn current
  "{:pid :started} of this process; :started is nil when the OS does not report it."
  []
  (let [handle (ProcessHandle/current)]
    {:pid (.pid handle) :started (started-at handle)}))

(defn alive?
  "True when pid is a live process that started at started (when recorded), so
  a reused PID does not read as the owner."
  [pid started]
  (let [^ProcessHandle handle (.orElse (ProcessHandle/of pid) nil)]
    (boolean (and handle (.isAlive handle)
                  (or (nil? started) (nil? (started-at handle))
                      (= started (started-at handle)))))))
