(ns clajent.schedule
  "Caller-owned scheduling of ordinary task functions. Creation/registration
  starts nothing. Tick explicitly or start the optional process-local timer."
  (:require [clajent.internal.process :as process]
            [clajent.internal.toolkit :as t]
            [clajent.internal.schedule-store :as store]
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

(defn- identity-key [id] (if (keyword? id) [0 (namespace id) (name id)] [1 id]))

(defn- diagnostic [error]
  ;; Original results keep full errors. Checkpoints carry only bounded diagnostic
  ;; text and explicit omission/loss markers, never arbitrary exception data.
  (when-not (and (map? error) (not (record? error)))
    (t/invalid! "Expected diagnostic map" {}))
  (reduce
   (fn [out field]
     (if-let [text (when (string? (get error field)) (get error field))]
       (let [end (min 1024 (count text))
             end (if (and (< end (count text)) (pos? end)
                          (Character/isHighSurrogate (.charAt ^String text (dec end)))) (dec end) end)
             prefix (subs text 0 end)
             clean (String. (.getBytes ^String prefix "UTF-8") "UTF-8")]
         (cond-> (assoc out field clean)
           (or (< end (count text)) (get error (keyword (str (name field) "-truncated?"))))
           (assoc (keyword (str (name field) "-truncated?")) true)
           (or (not= prefix clean) (get error (keyword (str (name field) "-encoding-loss?"))))
           (assoc (keyword (str (name field) "-encoding-loss?")) true))) out))
   (cond-> {}
     (or (contains? error :data-omitted)
         (some (comp some? val) (dissoc error :class :message :class-truncated? :message-truncated?
                                     :class-encoding-loss? :message-encoding-loss? :data-omitted))
         (some #(and (some? (get error %)) (not (string? (get error %)))) [:class :message]))
     (assoc :data-omitted :checkpoint-summary))
   [:class :message]))

(defn- diagnostic-summary [record]
  (reduce (fn [r k] (if (contains? r k) (update r k diagnostic) r)) record [:error :journal-error]))

(defn- evidence-summary [result]
  (when-not (and (map? result) (not (record? result)))
    (t/invalid! "Expected a supplied workflow result or summary map" {}))
  (diagnostic-summary
   (select-keys result [:format :id :name :input :status :finished-at :error :journal :journal-error])))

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
                                  (dissoc :error :recovery)
                                  (update :launch-count inc)
                                  (update :skipped-count + (dec count))))
                       (conj receipts {:id id :action :started :scheduled-at-ms at
                                       :coalesced (dec count) :run-id (:id (run/snapshot handle))}))
                     (catch Throwable error
                       (swap! state assoc-in [:schedules id]
                              (assoc schedule :enabled? false :attention? true :error (t/error-data error)))
                       (conj receipts {:id id :action :launch-failed :error (t/error-data error)}))))))))
         [] (sort-by identity-key (keys (:schedules @state))))))))

(defn- disable! [scheduler id]
  (let [{:keys [lock state] :as rt} (runtime! scheduler)]
    (locking lock
      (open! rt)
      (collect! rt)
      (when-not (contains? (:schedules @state) id) (t/invalid! "Unknown schedule" {:id id}))
      (swap! state assoc-in [:schedules id :enabled?] false)
      (get-in @state [:schedules id]))))

(defn pause! "Disable future occurrences; leave the active run under its owner."
  [scheduler id] (disable! scheduler id))
(defn resume!
  "Enable a remaining occurrence. Restored schedules require :missed :coalesce
  or :skip; unknown outcomes also require :acknowledge-unknown? true."
  ([scheduler id] (resume! scheduler id {}))
  ([scheduler id options]
   (t/options! options #{:missed :acknowledge-unknown?})
   (when (and (contains? options :missed) (not (#{:coalesce :skip} (:missed options))))
     (t/invalid! "Expected missed policy :coalesce or :skip" {}))
   (when (and (contains? options :acknowledge-unknown?) (not (boolean? (:acknowledge-unknown? options))))
     (t/invalid! "acknowledge-unknown? must be boolean" {}))
   (let [{:keys [lock state clock] :as rt} (runtime! scheduler)]
     (locking lock
       (open! rt) (collect! rt)
       (let [s (get-in @state [:schedules id]) recovery (:recovery s)]
         (when (and recovery (not (contains? options :missed)))
           (t/invalid! "Restored schedules require an explicit missed-occurrence policy" {:id id}))
         (when (and (= :unknown (:state recovery)) (not (:acknowledge-unknown? options)))
           (t/invalid! "Unknown previous outcome requires explicit acknowledgement" {:id id}))
         ;; Validate first, then advance without launching. Hold the same admission
         ;; lock as tick! so skip/resume cannot admit the same occurrence twice.
         (when-not (and s (:next-at-ms s))
           (t/invalid! "Schedule has no remaining occurrence" {:id id}))
         (let [now (when (= :skip (:missed options)) (clock))
               _ (when (= :skip (:missed options)) (t/integer! now 0 Long/MAX_VALUE :clock))
               skipped (when (and now (<= (:next-at-ms s) now)) (advance s now))
               updated (cond-> (assoc s :enabled? true :attention? false)
                         skipped (assoc :next-at-ms (:next skipped) :enabled? (some? (:next skipped)))
                         skipped (update :skipped-count + (:count skipped)))]
           (swap! state assoc-in [:schedules id] updated)
           updated))))))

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

(defn checkpoint
  "Collect observations and return versioned plain definitions/cursors. No handles,
  functions or timer state are persisted; this is not atomic with external effects."
  [scheduler]
  (let [s (snapshot scheduler)]
    (store/checkpoint!
     {:format :clajent.schedule/v1
      :schedules (mapv (fn [record]
                         (cond-> (diagnostic-summary (assoc (select-keys record store/fields) :input (:input record)))
                           (:last-run record) (update :last-run diagnostic-summary)))
                       (sort-by (comp identity-key :id) (vals (:schedules s))))})))

(defn save!
  "Publish one immutable checkpoint at an absolute normalized path. Parent must
  exist. Optional :max-bytes defaults to 1MiB, maximum16MiB. Never replaces."
  ([checkpoint path] (save! checkpoint path {}))
  ([checkpoint path options] (store/save! checkpoint path options)))

(defn read-file
  "Read one bounded, strict UTF8/EDN checkpoint, without restoring or starting it."
  ([path] (read-file path {}))
  ([path options] (store/read-file path options)))

(defn reconcile
  "Pure evidence report. Optional :results maps exact schedule IDs to explicitly
  selected terminal workflow records. No journal/history lookup or execution.
  Missing terminal evidence is :unknown, never success."
  ([checkpoint] (reconcile checkpoint {}))
  ([checkpoint options]
   (store/checkpoint! checkpoint)
   (t/options! options #{:results})
   (let [results (get options :results {}) ids (set (map :id (:schedules checkpoint)))]
     (when-not (and (map? results) (every? ids (keys results)))
       (t/invalid! "Results must name exact checkpoint schedules" {}))
     (let [results (into {} (map (fn [[id result]] [id (evidence-summary result)])) results)]
       (store/plain! results)
     {:format :clajent.schedule.reconciliation/v1
      :schedules
      (mapv
       (fn [s]
         (let [result (get results (:id s))
               _ (when (contains? results (:id s))
                   (when-not (= :clajent/run-v1 (:format result))
                     (t/invalid! "Expected a terminal workflow result" {}))
                   (store/summary! (select-keys result [:id :status :finished-at :error :journal :journal-error]))
                   (when-not (and (= (:last-run-id s) (:id result))
                                  (= (str (:id s)) (:name result)) (= (:input s) (:input result)))
                     (t/invalid! "Terminal evidence identity/name/input does not match latest scheduled run" {:id (:id s)})))
               retained (when (= (:last-run-id s) (get-in s [:last-run :id])) (:last-run s))
               _ (when (and result retained
                            (not= (select-keys result [:id :status :finished-at])
                                  (select-keys retained [:id :status :finished-at])))
                   (t/invalid! "Conflicting terminal evidence" {:id (:id s)}))
               terminal (or result retained)
               state (cond (:error s) :unknown terminal :terminal
                           (zero? (:launch-count s)) :never-started :else :unknown)
               persistence-error (or (:journal-error retained) (:journal-error result))]
           (cond-> {:id (:id s) :state state :run-id (:last-run-id s)
                    :reason (cond (:error s) :launch-failed terminal :terminal-evidence
                                  (zero? (:launch-count s)) :no-observed-launch :else :missing-terminal-evidence)
                    :attention? (boolean (or (= :unknown state) persistence-error
                                             (and terminal (not= :completed (:status terminal)))))
                    :persistence (if persistence-error :incomplete :not-established)}
             terminal (assoc :status (:status terminal)))))
       (:schedules checkpoint))}))))

(defn restore
  "Restore with explicit fresh handlers/clock/journal-dir and optional :results.
  Validate everything first; return all schedules paused, no handles or timer.
  Caller must establish single ownership before explicit resume."
  [checkpoint options]
  (t/options! options #{:handlers :clock :journal-dir :results})
  (let [report (reconcile checkpoint (select-keys options [:results]))
        scheduler (create (dissoc options :results))
        rt (runtime! scheduler)]
    (doseq [s (:schedules checkpoint)]
      (when-not (contains? (:handlers options) (:task s))
        (t/invalid! "Missing restored task handler" {:task (:task s)})))
    (let [facts (into {} (map (juxt :id identity) (:schedules report)))
          results (:results options)]
      (reset! (:state rt)
        {:closed? false :reconciliation report
         :schedules (into {}
                      (map (fn [s]
                             (let [fact (get facts (:id s)) result (when (contains? results (:id s)) (evidence-summary (get results (:id s))))]
                               [(:id s) (cond-> (assoc s :enabled? false :active? false
                                                        :attention? (:attention? fact) :recovery fact)
                                          result (assoc :last-run
                                                        (merge (when (= (:id result) (get-in s [:last-run :id])) (:last-run s))
                                                               (select-keys result [:id :status :finished-at :error :journal :journal-error]))))]))
                           (:schedules checkpoint)))}))
    scheduler))
