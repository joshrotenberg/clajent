(ns clajent.cli.receipts
  "Opt-in lifecycle receipts for the provider turns a recipe runs through
  clajent.cli.hooks/run!, as every built-in recipe's turns do (those of
  clajent.cli.turn/run-turn! included). cj run NAME --receipts ARGS..., or cj
  resume ID --receipts, writes them on stderr while each turn runs, one per
  line: prefix (\"cj: receipt \") and then an EDN map. Other stderr lines,
  such as cj: durable run ID, do not start with prefix, and parse reads the
  receipts out of stderr text; stdout keeps the recipe's one EDN result. A
  parent process reads them to find the turns a recipe is running, where, and
  their native sessions, as they start, without reading provider session
  archives.

  Every receipt has:

    :cj/receipt  :start, :session, :status or :finish
    :at          when it was written, an ISO-8601 UTC instant
    :recipe      the recipe's name
    :run         the durable cj run's id (cj resume takes it), or nil
    :turn-id     the turn's clajent.core run id, which all its receipts share
                 and clajent.cli.turn/run-turn! reports in its :attempts
    :owner       {:pid :started}, the cj process that runs the turn, as a
                 worktree claim records its owner (cj worktree list)

  :start is written as the turn starts, with :cwd (the directory it runs in),
  :provider, :model (nil: the provider's default), :tier when the recipe runs
  the turn on a tier, and :envelope (see envelope), the cj source and provider
  CLI it runs with.

  :session {:provider :id} follows once the provider reports its native
  session, and again if it changes; a provider that reports none writes no
  :session receipt. While the turn runs, :status every status-interval-ms has
  :elapsed-ms, :events (the provider events observed) and :last-event (the
  latest one's type). :finish ends the turn's receipts, with the provider's
  :status, its :session (nil when it reported none), :error {:kind} (and
  :resets-at at a usage limit) when it failed, and :duration-ms. When waiting
  for a turn throws (an interrupted thread, for one), the turn is cancelled
  and its :finish has :status :failed and the exception's :kind, or
  :exception.

  A turn with no :finish receipt is still running only while :owner is a live
  process, by its :pid and :started (clajent.internal.liveness/alive?): a
  receipt says what the process that wrote it observed then, and a provider's
  session archive does not say whether a turn is running. Receipts hold no
  prompts, model output, error messages or credentials. A receipt that cannot
  be written is dropped; it never fails the turn."
  (:refer-clojure :exclude [run!])
  (:require [clajent.cli.config :as config]
            [clajent.cli.skills :as skills]
            [clajent.core :as agent]
            [clajent.git :as git]
            [clajent.internal.liveness :as liveness]
            [clajent.proc :as proc]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import (java.time Instant)))

(def prefix
  "What every receipt line starts with, before the receipt's EDN."
  "cj: receipt ")

(def ^:dynamic *receipts*
  "nil, or where this cj run's receipts go: {:out writer :owner {:pid
  :started}}, bound by with-receipts."
  nil)

(def ^:dynamic *recipe*
  "The name of the recipe this cj run runs, bound by with-recipe."
  nil)

(defn receipt-args
  "[receipts? args] for the argument strings of cj run NAME or cj resume:
  receipts? when they include --receipts, and args without it."
  [args]
  [(boolean (some #{"--receipts"} args)) (vec (remove #{"--receipts"} args))])

(defn- canonical [path]
  (.getCanonicalPath (io/file (str path))))

(defn source-revision
  "The Git commit of the cj source at root, {:revision SHA :dirty? bool},
  where :dirty? is whether that checkout has uncommitted changes, when root
  is the top of a Git checkout; {:revision :non-git} when it is not, a
  directory inside some other repository included; and {:revision :unknown}
  without a root. An interrupted thread's InterruptedException is rethrown."
  [root]
  (if-not root
    {:revision :unknown}
    (try (if (= (canonical root) (canonical (str/trim (git/git (str root) "rev-parse" "--show-toplevel"))))
           {:revision (str/trim (git/git (str root) "rev-parse" "HEAD"))
            :dirty? (not (str/blank? (git/git (str root) "status" "--porcelain")))}
           {:revision :non-git})
         (catch InterruptedException e (throw e))
         (catch Exception _ {:revision :non-git}))))

(def ^:private once (atom {}))

(defn- once!
  "(f), computed for key once per process: concurrent callers wait for the
  first, and a call that throws, an interrupted one included, keeps nothing,
  so the next caller computes it again."
  [key f]
  (locking once
    (if (contains? @once key)
      (get @once key)
      (get (swap! once assoc key (f)) key))))

(defn cj-source
  "source-revision of the cj running now, read the first time it is asked for
  in this process. clajent.cli.turn/run-turn! asks before its first turn, so
  a turn that edits cj's own checkout does not change it."
  []
  (once! ::cj-source #(source-revision (skills/source-root))))

(defn with-receipts
  "Call (f) with this run's receipts written to out."
  [out f]
  (binding [*receipts* {:out out :owner (liveness/current)}]
    (f)))

(defn with-recipe
  "Call (f) with recipe as the name receipts give."
  [recipe f]
  (binding [*recipe* recipe] (f)))

(defn context
  "Where the receipts of a turn started now go, {:out :owner :recipe}, or nil
  when receipts are off. Read it on the thread that starts the turn."
  []
  (when *receipts* (assoc *receipts* :recipe *recipe*)))

(def version-timeout-ms
  "The longest probe-version waits for EXECUTABLE --version to exit."
  5000)

(defn- executable-path [executable]
  (let [f (io/file executable)]
    (if (.isAbsolute f)
      (when (and (.isFile f) (.canExecute f)) (.getCanonicalPath f))
      (config/which executable (System/getenv "PATH")))))

(defn probe-version
  "{:executable :version} for the CLI executable, a name on PATH or a path:
  :executable is its canonical path, or executable as given when it is not
  found, and :version the first line `executable --version` prints in cwd, at
  most 200 characters, or :unknown when it is not found, does not start,
  exits nonzero, prints nothing or takes over version-timeout-ms. When the
  thread is interrupted while it waits, the probe is cancelled and the
  InterruptedException rethrown."
  [executable cwd]
  (let [path (executable-path executable)
        probe (when path
                (try (proc/start! {:argv [path "--version"] :cwd cwd
                                   :deadline-ms version-timeout-ms
                                   :stdout-limit-bytes 4096 :stderr-limit-bytes 4096})
                     (catch Exception _ nil)))
        r (when probe
            (try @probe
                 (catch InterruptedException e (proc/cancel! probe) (throw e))))
        line (some-> (get-in r [:stdout :text]) str/split-lines first str/trim not-empty)]
    {:executable (or path executable)
     :version (if (and (= :completed (:status r)) line)
                (subs line 0 (min 200 (count line)))
                :unknown)}))

(defn provider-version
  "probe-version of provider's CLI, claude or codex on PATH, probed once per
  process; concurrent callers wait for the one probe."
  [provider cwd]
  (let [executable (name provider)]
    (once! [::provider-version executable] #(probe-version executable cwd))))

(defn envelope
  "What turns ran with, to tell how to reproduce them: {:cj (cj-source)
  :providers {provider (provider-version provider cwd)}} for each of
  providers."
  [providers cwd]
  {:cj (cj-source)
   :providers (into {} (map (fn [provider] [provider (provider-version provider cwd)])) providers)})

(def status-interval-ms
  "How often a running turn writes a :status receipt: every minute."
  60000)

(def poll-ms
  "How often a turn with receipts on is checked for a new session or a due
  :status receipt."
  250)

(def cancel-wait-ms
  "The longest a turn whose wait threw waits for its cancelled provider to
  stop before it writes :finish."
  10000)

(def ^:private lock (Object.))

(defn- write!
  "Write receipt to out as one line. A receipt out cannot take is dropped."
  [out receipt]
  (try
    (let [line (str prefix (pr-str receipt) "\n")]
      (locking lock
        (.write ^java.io.Writer out line)
        (.flush ^java.io.Writer out)))
    (catch Exception _ nil)))

(defn parse
  "The receipts in text, such as what a cj run wrote on stderr: each line that
  starts with prefix, read as EDN, in order."
  [text]
  (into [] (comp (filter #(str/starts-with? % prefix))
                 (map #(edn/read-string (subs % (count prefix)))))
        (str/split-lines (str text))))

(defn- finish-facts [{:keys [status session error duration-ms]}]
  (cond-> {:status status :session session :duration-ms duration-ms}
    error (assoc :error (select-keys error [:kind :resets-at]))))

(defn- next-due
  "When the :status receipt after one at elapsed-ms is due."
  [elapsed-ms]
  (* status-interval-ms (inc (quot elapsed-ms status-interval-ms))))

(defn run!
  "Run request with execution-options through clajent.core and return the
  provider's result, as clajent.core/run! does. With receipts nil (see
  context), that is clajent.core/run!. Otherwise the turn runs with
  clajent.core/start!, polled every poll-ms, and its receipts are written as
  it goes; facts gives their :run and :tier. The :start receipt's envelope is
  read before the turn starts, so an interrupt while it is read throws
  before any provider runs or any receipt is written, as a request start!
  rejects does. When waiting for the turn throws, the turn is cancelled, its
  :finish written once the provider has stopped (or after cancel-wait-ms),
  and the exception rethrown."
  [receipts facts request execution-options]
  (if-not receipts
    (agent/run! request execution-options)
    (let [turn-envelope (envelope [(:provider request)] (:cwd request))
          handle (agent/start! request execution-options)
          base (merge {:recipe (:recipe receipts) :owner (:owner receipts)}
                      (select-keys facts [:run])
                      {:turn-id (:run-id (agent/snapshot handle))})
          emit! (fn [kind facts]
                  (write! (:out receipts) (merge {:cj/receipt kind :at (str (Instant/now))} base facts)))
          seen (volatile! nil)
          session! (fn [session]
                     (when (and session (not= session @seen))
                       (vreset! seen session)
                       (emit! :session {:session session})))
          result (try
                   (emit! :start (merge (select-keys request [:cwd :provider])
                                        {:model (:model request)}
                                        (select-keys facts [:tier])
                                        {:envelope turn-envelope}))
                   (loop [due status-interval-ms]
                     (let [result (deref handle poll-ms ::pending)]
                       (if (not= ::pending result)
                         result
                         (let [{:keys [session elapsed-ms progress]} (agent/snapshot handle)]
                           (session! session)
                           (if (and elapsed-ms (<= due elapsed-ms))
                             (do (emit! :status {:elapsed-ms elapsed-ms :events (:event-count progress 0)
                                                 :last-event (:last-event progress)})
                                 (recur (next-due elapsed-ms)))
                             (recur due))))))
                   (catch Throwable t
                     (agent/cancel! handle)
                     ;; :finish says the provider stopped, so wait for it to.
                     (let [stopped (try (deref handle cancel-wait-ms nil) (catch Throwable _ nil))
                           now (agent/snapshot handle)
                           session (or (:session stopped) (:session now))]
                       (session! session)
                       (emit! :finish {:status :failed :session session
                                       :duration-ms (or (:duration-ms stopped) (:elapsed-ms now))
                                       :error {:kind (or (:kind (ex-data t)) :exception)}}))
                     (throw t)))]
      (session! (:session result))
      (emit! :finish (finish-facts result))
      result)))
