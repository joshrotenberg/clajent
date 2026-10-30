(ns clajent.cli.receipts
  "Opt-in lifecycle receipts for the provider turns a recipe runs through
  clajent.cli.turn/run-turn!. cj run NAME --receipts ARGS..., or cj resume ID
  --receipts, writes them on stderr, one EDN map per line, while each turn
  runs; stdout keeps the recipe's one EDN result. A parent process reads them
  to find the turns a recipe is running, where, and their native sessions,
  as they start, without reading provider session archives.

  Every receipt has:

    :cj/receipt  :start, :session, :status or :finish
    :at          when it was written, an ISO-8601 UTC instant
    :recipe      the recipe's name
    :run         the durable cj run's id (cj resume takes it), or nil
    :turn        an id the receipts of one turn share
    :pid         the cj process that runs the turn

  :start is written before the provider starts, with :cwd (the checkout the
  turn runs in), :tier, :provider, :model (nil: the provider's default),
  :provider-version (the first line of `claude --version` or `codex
  --version`, or :unknown) and :cj, the source of the cj running the turn as
  it was when the run started: {:revision SHA :dirty? false},
  {:revision :non-git} when that source is not in a Git checkout, or
  {:revision :unknown} when cj cannot tell where its source is.

  :session {:provider :id} follows once the provider reports its native
  session; a provider that reports none writes no :session receipt. While the
  turn runs, :status every status-interval-ms has :elapsed-ms, :events (the
  provider events observed) and :last-event (the latest one's type). :finish
  ends the turn's receipts, with the provider's :status, its :session (nil
  when it reported none), :error {:kind} (and :resets-at at a usage limit)
  when it failed, and :duration-ms.

  A turn with no :finish receipt is still running only while :pid is a live
  process: a receipt says what the process that wrote it observed then, and
  a provider's session archive does not say whether a turn is running.
  Receipts hold no prompts, model output, error messages or credentials."
  (:require [clajent.cli.skills :as skills]
            [clajent.git :as git]
            [clajent.proc :as proc]
            [clojure.string :as str])
  (:import (java.time Instant)
           (java.util UUID)))

(def ^:dynamic *receipts*
  "nil, or where this cj run's receipts go: {:out writer :cj source}, bound
  by with-receipts."
  nil)

(def ^:dynamic *recipe*
  "The name of the recipe this cj run runs, bound by with-recipe."
  nil)

(defn receipt-args
  "[receipts? args] for the argument strings of cj run NAME or cj resume:
  receipts? when they include --receipts, and args without it."
  [args]
  [(boolean (some #{"--receipts"} args)) (vec (remove #{"--receipts"} args))])

(defn source-revision
  "The Git commit of the cj source at root, {:revision SHA :dirty? bool},
  where :dirty? is whether that checkout has uncommitted changes;
  {:revision :non-git} when root is not in a Git checkout; and
  {:revision :unknown} without a root."
  [root]
  (if-not root
    {:revision :unknown}
    (try {:revision (str/trim (git/git (str root) "rev-parse" "HEAD"))
          :dirty? (not (str/blank? (git/git (str root) "status" "--porcelain")))}
         (catch Exception _ {:revision :non-git}))))

(defn with-receipts
  "Call (f) with this run's receipts written to out, with the source
  revision of cj (see source-revision) as it is now, when the run starts."
  [out f]
  (binding [*receipts* {:out out :cj (source-revision (skills/source-root))}]
    (f)))

(defn with-recipe
  "Call (f) with recipe as the name receipts give."
  [recipe f]
  (binding [*recipe* recipe] (f)))

(defn context
  "Where the receipts of a turn started now go, {:out :cj :recipe}, or nil
  when receipts are off. Read it on the thread that starts the turn."
  []
  (when *receipts* (assoc *receipts* :recipe *recipe*)))

(def version-timeout-ms
  "The longest provider-version waits for PROVIDER --version to exit."
  5000)

(def ^:private versions (atom {}))

(defn provider-version
  "The first line executable --version prints, run in cwd, at most 200
  characters; :unknown when it does not start, exits nonzero, prints nothing
  or takes over version-timeout-ms. Kept per executable for the life of the
  process."
  [executable cwd]
  (or (get @versions executable)
      (let [version (try (let [r (proc/run! {:argv [executable "--version"] :cwd cwd
                                             :deadline-ms version-timeout-ms
                                             :stdout-limit-bytes 4096 :stderr-limit-bytes 4096})
                               line (some-> (get-in r [:stdout :text]) str/split-lines first str/trim not-empty)]
                           (if (and (= :completed (:status r)) line)
                             (subs line 0 (min 200 (count line)))
                             :unknown))
                         (catch Exception _ :unknown))]
        (swap! versions assoc executable version)
        version)))

(def status-interval-ms
  "How often a running turn writes a :status receipt: every minute."
  60000)

(def ^:private lock (Object.))

(defn- write! [out receipt]
  (let [line (str (pr-str receipt) "\n")]
    (locking lock
      (.write ^java.io.Writer out line)
      (.flush ^java.io.Writer out))))

(defn- finish-facts [{:keys [status session error]}]
  (cond-> {:status status :session session}
    error (assoc :error (select-keys error [:kind :resets-at]))))

(defn observe!
  "Run one provider turn as (f execution-options), which returns the
  provider's result, and return that result. With receipts nil (see
  context), (f {}). Otherwise execution-options has :on-event, which f passes
  to the provider run, and the turn's receipts are written around it.
  turn holds the :start receipt's facts: :run, :cwd, :tier, :provider and
  :model. A turn f throws from finishes with :status :failed and the
  exception's :kind (or :exception)."
  [receipts turn f]
  (if-not receipts
    (f {})
    (let [base {:recipe (:recipe receipts) :run (:run turn) :turn (str (UUID/randomUUID))
                :pid (.pid (java.lang.ProcessHandle/current))}
          emit! (fn [kind facts]
                  (write! (:out receipts) (merge {:cj/receipt kind :at (str (Instant/now))} base facts)))
          begun (System/nanoTime)
          elapsed #(quot (- (System/nanoTime) begun) 1000000)
          seen (atom {:events 0 :last-event nil})
          ;; Session and status receipts come from other threads; none is
          ;; written once :finish is.
          gate (Object.)
          closed? (volatile! false)
          session? (volatile! false)
          open! (fn [kind facts] (locking gate (when-not @closed? (emit! kind facts))))
          finish! (fn [facts] (locking gate (vreset! closed? true) (emit! :finish (assoc facts :duration-ms (elapsed)))))
          on-event (fn [{:keys [type data provider]}]
                     (swap! seen #(-> % (update :events inc) (assoc :last-event type)))
                     (when (and (= :run-state type) (:session-id data))
                       (locking gate
                         (when-not @session?
                           (vreset! session? true)
                           (open! :session {:session {:provider provider :id (:session-id data)}})))))
          done (promise)]
      (emit! :start (merge (select-keys turn [:cwd :tier :provider :model])
                           {:provider-version (provider-version (name (:provider turn)) (:cwd turn))
                            :cj (:cj receipts)}))
      (future (loop []
                (when (= ::tick (deref done status-interval-ms ::tick))
                  (open! :status (assoc @seen :elapsed-ms (elapsed)))
                  (recur))))
      (try
        (let [result (f {:on-event on-event})]
          (deliver done true)
          (finish! (finish-facts result))
          result)
        (catch Throwable t
          (deliver done true)
          (finish! {:status :failed :session nil :error {:kind (or (:kind (ex-data t)) :exception)}})
          (throw t))))))
