(ns clajent.durable
  "Runs that survive their host process. A durable run is a clajent.run run plus
  an append-only EDN journal under a caller-chosen root. Keyed task steps record
  :started and then :completed with their value; on a rerun with the same :id a
  completed step returns its stored value without running again. Code between
  steps runs again on every rerun and must be safe to repeat."
  (:refer-clojure :exclude [run!])
  (:require [clajent.internal.durable :as durable]))

(def default-restart-limit
  "Interrupted starts a step may be restarted after, unless overridden."
  durable/default-restart-limit)

(def resume-note
  "Prompt sent when :on-interrupt :resume-session continues a native session."
  durable/resume-note)

(defn run!
  "Run f(ctx) as attempt N of the durable run :id, journaled at
  ROOT/ID/journal.edn (absolute :root; :id is letters, digits, '.', '_', '-').
  Required :name; optional plain :input. Under ctx, task/run!, task/map! items,
  task/process! and task/agent! are memoized by task path, and gate! survives a
  restart. A step started by an attempt that died applies :on-interrupt
  (:retry, the default, :resume-session or :fail); agent steps resume their
  recorded native session, other steps rerun. A step interrupted more than
  :restart-limit times (default 3) throws :durable-restart-limit. Per-step
  :on-interrupt and :restart-limit may be passed in the task options.
  Return status with :run, the underlying run's terminal record. Status is
  :completed, :failed, :cancelled or :waiting (stopped at an unanswered gate).
  Throws :durable-running when a live process already owns the run."
  [options f] (durable/run! options f))

(defn gate!
  "Ask a :key'd :message/:choices question that survives a restart. A gate
  answered with respond! returns its choice. Otherwise poll for an answer up to
  :wait-ms (default 0), then stop the run with status :waiting; respond! and
  run! again to continue. Requires a durable run context."
  [ctx request] (durable/gate! ctx request))

(defn respond!
  "Answer a pending gate of the durable run {:root :id} from any process. path is
  the gate's key under its task path, as listed in (:gates (status ...)). Return
  true when recorded; nil when the gate is unknown or already answered. Throws
  when choice is not one of the offered choices."
  [options path choice] (durable/respond! options path choice))

(defn status
  "Plain summary of the durable run {:root :id}, or nil when it has no journal:
  :status (:running, :interrupted, :waiting, :completed, :failed, :cancelled),
  :attempts, :steps by path (:status, :starts, :interrupted, :session) and
  :gates by path. :interrupted means the last owner process is gone."
  [options] (durable/status options))

(defn runs
  "Status of every durable run journal directly under absolute root, by id."
  [root] (durable/runs root))

(defn journal
  "The parsed records of the durable run {:root :id}, in append order."
  [options] (durable/journal options))
