(ns clajent.durable
  "Runs that survive their host process. A durable run is a clajent.run run plus
  an append-only EDN journal under a caller-chosen root. Keyed task steps record
  :started and then :completed with their value; on a rerun with the same :id a
  completed step returns its stored value without running again. Code between
  steps runs again on every rerun and must be safe to repeat."
  (:refer-clojure :exclude [run!])
  (:require [clajent.internal.durable :as durable]))

(def default-restart-limit
  "How many times a step may run again after an interrupted start or a retried
  failure, counted together, unless :restart-limit overrides it."
  durable/default-restart-limit)

(def default-on-failure
  "Failed agent result statuses and error kinds a rerun retries unless
  :on-failure is given: #{:timed-out :cancelled :capacity :usage-limit :timeout
  :protocol}.
  Each retried result, including a cancelled or timed-out turn, counts against
  :restart-limit, except a :usage-limit failure: a rerun before the provider's
  limit resets fails the same way, and does not use up the step's restarts."
  durable/default-on-failure)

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
  recorded native session, other steps rerun. A step whose interrupted
  restarts and retried failures together exceed :restart-limit (default 3)
  throws :durable-restart-limit.
  An agent step whose provider result did not complete applies :on-failure:
  :keep stores it like a completed step; :retry journals it as :step/failed
  without storing it, so the next rerun runs the step again; a set retries
  when it contains the result's :status or its error :kind (default
  default-on-failure, so :invalid-schema, :max-turns, :max-budget and :provider
  failures are kept). Per-step :on-interrupt, :on-failure and :restart-limit may be
  passed in the task options.
  Return status with :run, the underlying run's terminal record. Status is
  :completed, :failed, :cancelled or :waiting (stopped at an unanswered gate).
  Throws :durable-running when a live process already owns the run.
  While the attempt runs, a JVM shutdown hook records a :durable/stopped
  journal record if this process begins to shut down (SIGINT, SIGTERM, SIGHUP
  or System/exit), so status can tell a deliberate stop (:stopped-at) from a
  crash. SIGKILL and power loss run no hook and record nothing."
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

(defn forget!
  "Clear the step at path of the durable run {:root :id}: its stored value, its
  restart counts, and every step and gate recorded under its path, so the next
  run! runs its body again in full and asks its gates again. Return true when
  recorded; nil when the run or step is unknown. Throws :durable-running while
  a live process owns the run."
  [options path] (durable/forget! options path))

(defn status
  "Plain summary of the durable run {:root :id}, or nil when it has no journal:
  :status (:running, :interrupted, :waiting, :completed, :failed, :cancelled),
  :attempts, :steps by path (:status, :starts, :interrupted, :failures,
  :session, and :error with :result-status for a failure) and
  :gates by path. :interrupted means the last owner process is gone.
  :stopped-at, when present, is when the owner of the latest attempt recorded
  that it was shutting down while the attempt ran (see run!): an
  :interrupted run with it was stopped on purpose, one without it died."
  [options] (durable/status options))

(defn runs
  "Status of every durable run journal directly under absolute root, by id."
  [root] (durable/runs root))

(defn journal
  "The parsed records of the durable run {:root :id}, in append order."
  [options] (durable/journal options))
