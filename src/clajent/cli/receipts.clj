(ns clajent.cli.receipts
  "Opt-in lifecycle receipts for the provider turns a recipe runs through
  clajent.cli.hooks/run!, as every built-in recipe's turns do (those of
  clajent.cli.turn/run-turn! included). cj run NAME --receipts ARGS..., or cj
  resume ID --receipts, turns them on, and so does :receipts {:file true} in
  cj.edn for every cj run and cj resume (see options). While each turn runs
  they are written on stderr, one per line: prefix (\"cj: receipt \") and then
  an EDN map. Other stderr lines, such as cj: durable run ID, do not start
  with prefix, and parse reads the receipts out of stderr text; stdout keeps
  the recipe's one EDN result. A parent process reads them to find the turns
  a recipe is running, where, and their native sessions, as they start,
  without reading provider session archives.

  Each receipt is also appended, as one EDN line without prefix, to the run's
  file: KEY.edn under root, $XDG_STATE_HOME/cj/receipts, where KEY is the
  durable run's id or one for the cj process (see run-key). A watcher that
  does not own the run's stderr, such as one in another terminal, reads the
  files with scan. :receipts {:stderr false} in cj.edn keeps receipts off
  stderr and in the file. When a run with receipts on starts, files last
  written more than :receipts {:keep-days N} days ago (default-keep-days) are
  deleted, unless a turn in one is still running (see prune!).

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
  CLI it runs with. A turn that runs as a direct API call (see record!) has
  :engine :api and no provider CLI in its :envelope, and no :session or
  :status receipts.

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
  prompts, model output, error messages or credentials, on stderr or in the
  file. A receipt that cannot be written to one of them is dropped there; it
  never fails the turn."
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
  (:import (java.time Instant ZoneOffset)
           (java.time.format DateTimeFormatter)))

(def prefix
  "What every receipt line starts with, before the receipt's EDN."
  "cj: receipt ")

(def ^:dynamic *receipts*
  "nil, or where this cj run's receipts go: {:out :root :owner {:pid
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

(defn root
  "The directory receipt files are kept in: $XDG_STATE_HOME/cj/receipts when
  XDG_STATE_HOME is an absolute path, else HOME/.local/state/cj/receipts."
  [env home]
  (let [state (get env "XDG_STATE_HOME")]
    (.getPath (io/file (if (and (not (str/blank? state)) (.isAbsolute (io/file state)))
                         state
                         (io/file home ".local" "state"))
                       "cj" "receipts"))))

(defn default-root
  "root for this process's environment and user.home."
  []
  (root (System/getenv) (System/getProperty "user.home")))

(def default-keep-days
  "How many days a receipt file is kept without :receipts {:keep-days N}."
  (:keep-days config/default-receipts))

(defn settings
  "The :receipts settings of the cj.edn visible from cwd, over the defaults
  (clajent.cli.config/receipt-settings), which cj run and cj resume read
  before the recipe starts. Throws :invalid-config when they are malformed."
  [cwd]
  (config/receipt-settings (config/load-config cwd)))

(defn options
  "with-receipts' options for a cj run or cj resume with receipt settings (see
  settings), or nil when receipts are off. They are on when receipts? (the
  command was given --receipts) or settings have :file true. Then they are
  {:out err :root root :keep-days N}: :out is nil when settings have :stderr
  false, and N is their :keep-days."
  [receipts? {:keys [file stderr keep-days]} err root]
  (when (or receipts? file)
    {:out (when stderr err) :root root :keep-days keep-days}))

(def ^:private stamp (.withZone (DateTimeFormatter/ofPattern "yyyyMMdd-HHmmss") ZoneOffset/UTC))

(defn run-key
  "The name, less .edn, of the file receipt goes to: its :run, the durable
  run's id, when it has one, else RECIPE-STARTED-PID for its :recipe and the
  cj process in its :owner, with STARTED the process's start as UTC
  yyyyMMdd-HHmmss (unknown when the OS does not report it), so the turns one
  cj process runs for a plain run share a file. Characters other than
  letters, digits, ., _ and - become -."
  [{:keys [run recipe owner]}]
  (str/replace (or run
                   (str (or recipe "run") "-"
                        (or (some->> (:started owner) Instant/parse (.format stamp)) "unknown")
                        "-" (:pid owner)))
               #"[^A-Za-z0-9._-]" "-"))

(defn file
  "The file under root that receipt goes to: KEY.edn for its run-key."
  [root receipt]
  (io/file root (str (run-key receipt) ".edn")))

(def ^:private lock (Object.))

(defn- write!
  "Write receipt on receipts' :out as one line, prefix and then its EDN, and
  append its EDN as one line to its file under receipts' :root, each when
  given. A receipt one of them cannot take is dropped there."
  [{:keys [out root]} receipt]
  (try
    (let [edn (pr-str receipt)]
      (locking lock
        (when out
          (try (.write ^java.io.Writer out (str prefix edn "\n"))
               (.flush ^java.io.Writer out)
               (catch Exception _ nil)))
        (when root
          (try (let [f (file root receipt)]
                 (io/make-parents f)
                 (spit f (str edn "\n") :append true))
               (catch Exception _ nil)))))
    (catch Exception _ nil)))

(defn- file-receipts
  "The receipts in the receipt file f, in order: each line that reads as an
  EDN map with :cj/receipt. A line that does not, such as one a crash cut
  short, is skipped."
  [f]
  (with-open [r (io/reader f)]
    (into [] (keep (fn [line]
                     (let [v (try (edn/read-string line) (catch Exception _ nil))]
                       (when (and (map? v) (:cj/receipt v)) v))))
          (line-seq r))))

(defn- turn-state
  "The latest state of a turn from its receipts rs, in order: their maps
  merged, with :started-at the first one's :at, and :state :finished when the
  last is :finish, else :running while its :owner is a live process, else
  :abandoned."
  [rs]
  (let [{{:keys [pid started]} :owner :as latest} (apply merge rs)]
    (assoc latest
           :started-at (:at (first rs))
           :state (cond (= :finish (:cj/receipt (peek rs))) :finished
                        (and (pos-int? pid) (liveness/alive? pid started)) :running
                        :else :abandoned))))

(defn- scan-file
  "{:key :path :state :turns} for the receipt file f, or nil when it holds no
  receipts."
  [^java.io.File f]
  (let [rs (file-receipts f)
        by-turn (group-by :turn-id rs)
        turns (mapv #(turn-state (by-turn %)) (distinct (map :turn-id rs)))
        states (set (map :state turns))]
    (when (seq turns)
      {:key (str/replace (.getName f) #"\.edn$" "")
       :path (.getPath f)
       :state (some states [:running :abandoned :finished])
       :turns turns})))

(defn- receipt-files [root]
  (filter #(and (.isFile ^java.io.File %) (str/ends-with? (.getName ^java.io.File %) ".edn"))
          (.listFiles (io/file root))))

(defn scan
  "The receipt files under root (see root), last written first, each as {:key
  :path :state :turns}. :key is the file's run-key and :turns the latest
  state of each turn with receipts in it, in the order they started: its
  receipts merged in order, so it has its :start receipt's :cwd, :provider
  and :model, its latest :session and the :cj/receipt and :at of its latest
  receipt, with :started-at the :at of its first receipt (its :start, unless
  that line was lost), and :state :finished when that is :finish, else :running while
  its :owner is a live process (clajent.internal.liveness/alive?), else
  :abandoned: the process that wrote it is gone and the turn will not
  finish. The file's :state is :running when a turn's is, else :abandoned
  when a turn's is, else :finished. A line that does not read as a receipt,
  such as one cut short, is skipped, and so is a file that cannot be read or
  holds none. scan writes nothing."
  [root]
  (->> (receipt-files root)
       (map (fn [^java.io.File f] [(.lastModified f) (.getName f) f]))
       (sort-by (fn [[modified name]] [(- modified) name]))
       (keep (fn [[_ _ f]] (try (scan-file f) (catch Exception _ nil))))
       vec))

(defn prune!
  "Delete the receipt files under root last written more than keep-days days
  ago, unless a turn in one is still :running (see scan). Returns the paths
  deleted. Best effort: a file that cannot be read or deleted stays."
  [root keep-days]
  (let [cutoff (- (System/currentTimeMillis) (* keep-days 86400000.0))]
    (into [] (keep (fn [^java.io.File f]
                     (try (when (and (< (.lastModified f) cutoff)
                                     (not= :running (:state (scan-file f)))
                                     (.delete f))
                            (.getPath f))
                          (catch Exception _ nil))))
          (receipt-files root))))

(defn with-receipts
  "Call (f) with this run's receipts written as options (see options) say: on
  :out, a writer, and to the run's file under :root, each when it is not nil.
  options may also be a writer, as {:out writer}. With :root, prune! deletes
  the files there older than :keep-days days (default-keep-days by default)
  first."
  [options f]
  (let [{:keys [out root keep-days]} (if (instance? java.io.Writer options) {:out options} options)]
    (when root (prune! root (or keep-days default-keep-days)))
    (binding [*receipts* {:out out :root root :owner (liveness/current)}]
      (f))))

(defn with-recipe
  "Call (f) with recipe as the name receipts give."
  [recipe f]
  (binding [*recipe* recipe] (f)))

(defn context
  "Where the receipts of a turn started now go, {:out :root :owner :recipe},
  or nil when receipts are off. Read it on the thread that starts the turn."
  []
  (when *receipts* (assoc *receipts* :recipe *recipe*)))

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

(defn record!
  "(f) as a turn that runs no provider process, a direct API call (see
  clajent.cli.turn/run-capable!), returning the result f returns, with a
  :start and a :finish receipt when receipts is not nil (see context). The
  :start receipt has request's :cwd, :provider and :model, facts' :tier,
  :engine :api, and an :envelope without provider CLIs; :turn-id is a new
  id, and facts' :run the durable run's. When f throws, :finish has :status
  :failed and the exception's :kind, or :exception, and it is rethrown."
  [receipts facts request f]
  (if-not receipts
    (f)
    (let [base (merge {:recipe (:recipe receipts) :owner (:owner receipts)}
                      (select-keys facts [:run])
                      {:turn-id (str (random-uuid))})
          emit! (fn [kind facts]
                  (write! receipts (merge {:cj/receipt kind :at (str (Instant/now))} base facts)))]
      (emit! :start (merge (select-keys request [:cwd :provider])
                           {:model (:model request) :engine :api}
                           (select-keys facts [:tier])
                           {:envelope (envelope [] (:cwd request))}))
      (let [result (try (f)
                        (catch Throwable t
                          (emit! :finish {:status :failed :session nil :duration-ms nil
                                          :error {:kind (or (:kind (ex-data t)) :exception)}})
                          (throw t)))]
        (emit! :finish (finish-facts result))
        result))))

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
                  (write! receipts (merge {:cj/receipt kind :at (str (Instant/now))} base facts)))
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
