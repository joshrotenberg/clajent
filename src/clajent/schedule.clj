(ns clajent.schedule
  "Caller-owned scheduling of ordinary task functions. Creation/registration
  starts nothing. Tick explicitly or start the optional process-local timer."
  (:require [clajent.internal.process :as process]
            [clajent.internal.toolkit :as t]
            [clajent.run :as run]
            [clojure.java.io :as io]))

(def ^:private marker (Object.))

(defn- runtime! [scheduler]
  (when-not (identical? marker (::marker (meta scheduler)))
    (t/invalid! "Expected a Clajent scheduler" {}))
  (::runtime (meta scheduler)))

(defn- open! [rt]
  (when (:closed? @(:state rt))
    (throw (ex-info "Scheduler has closed" {:kind :scheduler-closed}))))

(defn- identity! [id]
  (when-not (or (keyword? id) (string? id))
    (t/invalid! "Schedule and task identities must be keywords or strings" {}))
  (when (string? id) (t/text! id :id)))

(defn create
  "Create a scheduler with explicit :handlers {task-id (fn [ctx input] ...)}.
  Optional :clock returns epoch milliseconds; :journal-dir enables run journals.
  No function is serialized and no background thread is started here."
  [options]
  (t/options! options #{:handlers :clock :journal-dir})
  (when-not (and (map? (:handlers options))
                 (every? (fn [[id f]] (identity! id) (fn? f)) (:handlers options)))
    (t/invalid! "handlers must map identities to functions of context/input" {}))
  (when (contains? options :clock)
    (when-not (fn? (:clock options)) (t/invalid! "clock must be a function" {})))
  (when (contains? options :journal-dir)
    (t/text! (:journal-dir options) :journal-dir)
    (when-not (.isAbsolute (io/file (:journal-dir options)))
      (t/invalid! "journal-dir must be absolute" {})))
  (let [rt {:lock (Object.) :state (atom {:closed? false :schedules {}})
            :handles (atom {}) :timer (atom nil)
            :clock (get options :clock #(System/currentTimeMillis))
            :handlers (:handlers options) :run-options (select-keys options [:journal-dir])}]
    (with-meta (promise) {::marker marker ::runtime rt})))

(defn add!
  "Register {:id :task :input :at-ms}, optionally :every-ms and :enabled?.
  Times are epoch milliseconds. At most one run per schedule is active; late
  ticks coalesce missed occurrences. Failure/cancellation pauses recurrence."
  [scheduler options]
  (t/options! options #{:id :task :input :at-ms :every-ms :enabled?})
  (identity! (:id options))
  (identity! (:task options))
  (t/data! (:input options))
  (t/integer! (:at-ms options) 0 Long/MAX_VALUE :at-ms)
  (when (contains? options :every-ms)
    (t/integer! (:every-ms options) 1 Long/MAX_VALUE :every-ms))
  (when (contains? options :enabled?)
    (when-not (boolean? (:enabled? options)) (t/invalid! "enabled? must be boolean" {})))
  (let [{:keys [lock state handlers] :as rt} (runtime! scheduler)]
    (locking lock
      (open! rt)
      (when-not (contains? handlers (:task options))
        (t/invalid! "Unknown task handler" {:task (:task options)}))
      (when (contains? (:schedules @state) (:id options))
        (t/invalid! "Schedule identity already exists" {:id (:id options)}))
      (let [record (merge options {:next-at-ms (:at-ms options)
                                   :enabled? (get options :enabled? true)
                                   :active? false :launch-count 0 :skipped-count 0})]
        (swap! state assoc-in [:schedules (:id options)] record)
        record))))

(declare collect!)

(defn snapshot
  "Collect terminal run facts and return plain schedule data. run-handle exposes
  the original run for its full result, events and approval gates."
  [scheduler]
  (let [{:keys [lock state timer] :as rt} (runtime! scheduler)]
    (locking lock
      (collect! rt)
      (assoc @state :timer-enabled? (boolean (when-let [timer @timer]
                                              (not (realized? (:stop timer)))))))))

(defn run-handle "Return this schedule's most recently started run handle, or nil."
  [scheduler id] (get @(:handles (runtime! scheduler)) id))

(defn- collect! [{:keys [state handles]}]
  (doseq [[id handle] @handles
          :when (and (get-in @state [:schedules id :active?]) (realized? handle))]
    (let [result @handle
          summary (select-keys result [:id :status :finished-at :error :journal :journal-error])
          failed? (not= :completed (:status result))]
      (swap! state update-in [:schedules id]
             #(cond-> (assoc % :active? false :last-run summary)
                failed? (assoc :enabled? false :attention? true))))))

(defn- advance [schedule now]
  (if-let [interval (:every-ms schedule)]
    (let [count (inc (quot (- now (:next-at-ms schedule)) interval))
          next (+' (:next-at-ms schedule) (*' count interval))]
      {:count count :next (when (<= next Long/MAX_VALUE) next)})
    {:count 1 :next nil}))

(defn tick!
  "Collect terminal runs and admit due schedules once, under one scheduler lock.
  Busy schedules skip due occurrences; late idle ticks start once. A launch
  error pauses that schedule and is returned as :launch-failed, without retry."
  [scheduler]
  (let [{:keys [lock state handles clock handlers run-options] :as rt} (runtime! scheduler)]
    (locking lock
      (open! rt)
      (let [now (clock)]
        (t/integer! now 0 Long/MAX_VALUE :clock)
        (collect! rt)
        (reduce
         (fn [receipts id]
           (let [schedule (get-in @state [:schedules id])
                 at (:next-at-ms schedule)]
             (if-not (and (:enabled? schedule) at (<= at now)) receipts
               (let [{:keys [count next]} (advance schedule now)
                     advanced (assoc schedule :next-at-ms next :enabled? (some? next))]
                 (if (:active? schedule)
                   (do (swap! state assoc-in [:schedules id]
                              (update advanced :skipped-count + count))
                       (conj receipts {:id id :action :skipped :occurrences count}))
                   (try
                     (let [handler (get handlers (:task schedule))
                           handle (run/start! (merge run-options
                                                     {:name (str id) :input (:input schedule)})
                                              (fn [ctx] (handler ctx (:input schedule))))]
                       (swap! handles assoc id handle)
                       (swap! state assoc-in [:schedules id]
                              (-> advanced (assoc :active? true :attention? false
                                                  :last-run-id (:id (run/snapshot handle)))
                                  (dissoc :error)
                                  (update :launch-count inc)
                                  (update :skipped-count + (dec count))))
                       (conj receipts {:id id :action :started :scheduled-at-ms at
                                       :coalesced (dec count) :run-id (:id (run/snapshot handle))}))
                     (catch Throwable error
                       (swap! state assoc-in [:schedules id]
                              (assoc schedule :enabled? false :attention? true :error (t/error-data error)))
                       (conj receipts {:id id :action :launch-failed :error (t/error-data error)}))))))))
         [] (sort-by pr-str (keys (:schedules @state))))))))

(defn- enable! [scheduler id enabled?]
  (let [{:keys [lock state] :as rt} (runtime! scheduler)]
    (locking lock
      (open! rt)
      (collect! rt)
      (when-not (contains? (:schedules @state) id) (t/invalid! "Unknown schedule" {:id id}))
      (when (and enabled? (nil? (get-in @state [:schedules id :next-at-ms])))
        (t/invalid! "Schedule has no remaining occurrence; add a new schedule to run again" {:id id}))
      (swap! state update-in [:schedules id]
             #(cond-> (assoc % :enabled? enabled?) enabled? (assoc :attention? false)))
      (get-in @state [:schedules id]))))

(defn pause! "Disable future occurrences; leave the active run under its owner."
  [scheduler id] (enable! scheduler id false))
(defn resume! "Explicitly re-enable a schedule. A late next occurrence coalesces on tick."
  [scheduler id] (enable! scheduler id true))

(defn stop!
  "Stop the optional timer. Manual ticking and existing runs remain available."
  [scheduler]
  (let [{:keys [lock timer]} (runtime! scheduler)]
    (locking lock
      (when-let [running @timer]
        (deliver (:stop running) :stopped)
        (reset! timer nil)
        true))))

(defn start!
  "Start the optional daemon timer (:poll-ms, default 1000). It is process-local,
  not an OS service. Timer errors stop further ticks and remain in snapshot."
  ([scheduler] (start! scheduler {}))
  ([scheduler options]
   (t/options! options #{:poll-ms})
   (let [poll-ms (get options :poll-ms 1000)
         {:keys [lock state timer] :as rt} (runtime! scheduler)]
     (t/integer! poll-ms 1 60000 :poll-ms)
     (locking lock
       (open! rt)
       (when-not (and @timer (not (realized? (:stop @timer))))
         (let [stop (promise)
               done (process/daemon!
                     "clajent-schedule"
                     (bound-fn []
                       (loop []
                         (when (= ::waiting (deref stop poll-ms ::waiting))
                           (try (locking lock
                                  (when-not (realized? stop) (tick! scheduler)))
                                (catch Throwable error
                                  (locking lock
                                    (when-not (realized? stop)
                                      (swap! state assoc :timer-error (t/error-data error))))
                                  (deliver stop :failed)))
                           (recur)))))]
           (reset! timer {:stop stop :done done})
           (swap! state dissoc :timer-error)
           true))))))

(defn close!
  "Close future admission and stop the timer. Optional {:cancel? true} requests
  cooperative cancellation of owned runs; it does not wait or kill host code.
  Original handles remain accessible for collecting results after closure.
  Cancellation failures are retained in snapshot :cancel-errors; all are attempted."
  ([scheduler] (close! scheduler {}))
  ([scheduler options]
   (t/options! options #{:cancel?})
   (when (contains? options :cancel?)
     (when-not (boolean? (:cancel? options)) (t/invalid! "cancel? must be boolean" {})))
   (let [{:keys [lock state handles] :as rt} (runtime! scheduler)
         owned (locking lock
                 (when-not (:closed? @state)
                   (stop! scheduler)
                   (swap! state assoc :closed? true)
                   (vec (vals @handles))))]
     (when (and owned (:cancel? options))
       (doseq [handle owned]
         (try (run/cancel! handle)
              (catch Throwable error
                (locking lock
                  (swap! state update :cancel-errors (fnil conj [])
                         {:run-id (:id (run/snapshot handle)) :error (t/error-data error)}))))))
     (some? owned))))
