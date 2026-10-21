(ns clajent.internal.runner
  "Owned, cooperative workflow execution. No global registry or automatic retry."
  (:require [clajent.internal.process :as process]
            [clajent.internal.toolkit :as t]
            [clojure.java.io :as io]))

(def ^:private marker (Object.))

(defn- runtime! [owner]
  (when-not (identical? marker (::marker (meta owner)))
    (t/invalid! "Expected a toolkit run handle or execution context" {}))
  (::runtime (meta owner)))

(defn- transition! [{:keys [lock state events journal control]} type payload update-state]
  (t/data! payload)
  (locking lock
    (when (:finished? @control)
      (throw (ex-info "Run has finished" {:kind :run-finished})))
    (let [event {:cursor (inc (:cursor @state)) :run-id (:id @state)
                 :at (t/now) :type type :data payload}]
      ;; Persist before publishing this transition to observers. Append is not
      ;; an fsync transaction; a torn final record is reported by read-events.
      (when journal
        (spit journal (str (t/encode event) "\n") :append true :encoding "UTF-8"))
      (swap! events conj event)
      (swap! state #(assoc (update-state %) :cursor (:cursor event)))
      event)))

(defn- settle-transition!
  "Control/cleanup must settle in memory even when its journal append fails."
  [{:keys [state] :as rt} type payload update-state]
  (t/data! payload)
  (try (transition! rt type payload update-state)
       (catch Throwable journal-error
         (swap! state #(assoc (update-state %) :journal-error (t/error-data journal-error)))
         nil)))

(defn check! [ctx]
  (let [{:keys [lock state control]} (runtime! ctx)]
    (locking lock
      (when (:finished? @control)
        (throw (ex-info "Run has finished" {:kind :run-finished})))
      (when (:cancel? @control)
        (throw (ex-info "Workflow cancellation requested" {:kind :workflow-cancelled})))
      (when (and (:task-id ctx)
                 (not= :running (get-in @state [:tasks (:task-id ctx) :status])))
        (throw (ex-info "Parent task has finished" {:kind :task-finished}))))
    ctx))

(defn snapshot [handle]
  (let [{:keys [state]} (runtime! handle)] @state))

(defn events [handle after limit]
  (t/integer! after 0 Long/MAX_VALUE :after)
  (t/integer! limit 1 10000 :limit)
  (let [{:keys [lock events state]} (runtime! handle)]
    (locking lock
      (when (> after (:cursor @state))
        (t/invalid! "Event cursor is beyond the current tail" {}))
      (let [page (vec (take limit (drop after @events)))
            cursor (if (seq page) (:cursor (peek page)) after)]
        {:events page :next-cursor cursor :more? (< cursor (:cursor @state))}))))

(defn emit! [ctx type payload]
  (when-not (keyword? type) (t/invalid! "Event type must be a keyword" {}))
  (let [rt (runtime! ctx)]
    (locking (:lock rt)
      (check! ctx)
      (transition! rt :run/event {:task-id (:task-id ctx) :type type :value payload} identity))))

(defn- call-hook! [rt hook]
  (try (hook)
       (catch Throwable error
         ;; A hook error does not prevent other owned operations from stopping.
         (try (transition! rt :run/cancel-hook-failed (t/error-data error) identity)
              (catch Throwable _ nil)))))

(defn on-cancel! [ctx hook]
  (when-not (fn? hook) (t/invalid! "Cancellation hook must be a function" {}))
  (let [{:keys [lock control state] :as rt} (runtime! ctx)
        key (t/id)
        invoke? (locking lock
                  (when (:finished? @control)
                    (throw (ex-info "Run has finished" {:kind :run-finished})))
                  (when (and (:task-id ctx)
                             (not= :running (get-in @state [:tasks (:task-id ctx) :status])))
                    (throw (ex-info "Parent task has finished" {:kind :task-finished})))
                  (if (:cancel? @control) true
                      (do (swap! control assoc-in [:hooks key] hook) false)))]
    (when invoke? (call-hook! rt hook))
    (fn [] (locking lock (swap! control update :hooks dissoc key)) nil)))

(defn cancel! [handle]
  (let [{:keys [lock control] :as rt} (runtime! handle)
        hooks (locking lock
                (when-not (or (:finished? @control) (:cancel? @control))
                  (let [hooks (vals (:hooks @control))]
                    (swap! control assoc :cancel? true :hooks {})
                    (settle-transition! rt :run/cancel-requested {}
                                        #(assoc % :cancel-requested? true))
                    (vec hooks))))]
    (when (some? hooks)
      (doseq [hook hooks] (call-hook! rt hook)))
    (some? hooks)))

(defn- finish! [{:keys [lock state control] :as rt} value error]
  (locking lock
    (let [unfinished (mapv :id (filter #(= :running (:status %)) (vals (:tasks @state))))
          error (or error (when (seq unfinished)
                            (ex-info "Run body returned with unjoined tasks"
                                     {:kind :unjoined-tasks :task-ids unfinished})))
          status (cond (:cancel? @control) :cancelled error :failed :else :completed)
          terminal (cond-> {:status status :finished-at (t/now)}
                     (nil? error) (assoc :value value)
                     error (assoc :error (t/error-data error)))
          settle (fn [state]
                   (-> (reduce (fn [state id] (assoc-in state [:tasks id :status] :unknown))
                               (merge state terminal) unfinished)
                       (update :approvals
                               #(update-vals % (fn [approval]
                                                 (if (= :pending (:status approval))
                                                   (assoc approval :status :closed) approval))))))]
      (try
        (transition! rt :run/finished terminal settle)
        (catch Throwable journal-error
          ;; Always settle the original handle even if final persistence fails.
          (swap! state #(assoc (settle %) :status (if (:cancel? @control) :cancelled :failed)
                               :journal-error (t/error-data journal-error)))))
      (swap! control assoc :finished? true :hooks {})
      @state)))

(defn start! [options f]
  (t/options! options #{:name :input :journal-dir})
  (t/text! (:name options) :name)
  (t/data! (:input options))
  (when-not (fn? f) (t/invalid! "Run body must be a function" {}))
  (let [id (t/id)
        directory (when (contains? options :journal-dir)
                    (let [path (:journal-dir options)]
                      (t/text! path :journal-dir)
                      (when-not (.isAbsolute (io/file path))
                        (t/invalid! "journal-dir must be absolute" {}))
                      (let [dir (io/file path id)]
                        (when-not (.mkdirs dir)
                          (throw (ex-info "Cannot create owned run directory"
                                          {:kind :journal-create-failed})))
                        dir)))
        journal (when directory (io/file directory "events.edn"))
        rt {:lock (Object.) :control (atom {:finished? false :cancel? false :hooks {}})
            :state (atom {:format :clajent/run-v1 :id id :name (:name options)
                          :input (:input options) :status :running :cursor 0
                          :started-at (t/now) :cancel-requested? false
                          :tasks {} :approvals {} :artifacts {}
                          :journal (some-> journal .getAbsolutePath)})
            :events (atom []) :approvals (atom {}) :directory directory :journal journal}
        handle (with-meta (promise) {::marker marker ::runtime rt})
        ctx (with-meta {:run-id id :task-id nil :path []} (meta handle))]
    (transition! rt :run/started (select-keys @(:state rt) [:format :id :name :input :started-at]) identity)
    (process/daemon! (str "clajent-workflow-" id)
                     (bound-fn []
                       (let [[value error] (try (check! ctx) [(t/data! (f ctx)) nil]
                                                (catch Throwable error [nil error]))]
                         (deliver handle (finish! rt value error)))))
    handle))

(defn task! [ctx options f]
  (t/options! options #{:key :name :input})
  (when-not (contains? options :key) (t/invalid! "Task requires an explicit key" {}))
  (t/data! options)
  (when (contains? options :name) (t/text! (:name options) :name))
  (when-not (fn? f) (t/invalid! "Task body must be a function" {}))
  (let [rt (runtime! ctx)
        id (t/id)
        child (with-meta (assoc ctx :task-id id :path (conj (:path ctx) (:key options))) (meta ctx))
        record (merge options {:id id :parent-id (:task-id ctx) :path (:path child)
                               :status :running :started-at (t/now)})]
    (locking (:lock rt)
      (check! ctx)
      (transition! rt :task/started record #(assoc-in % [:tasks id] record)))
    (try
      (let [value (t/data! (f child))]
        (locking (:lock rt)
          (try (check! child)
               (catch clojure.lang.ExceptionInfo error
                 (throw (ex-info (ex-message error) (assoc (ex-data error) :body-value value) error))))
          (let [facts {:id id :status :completed :value value :finished-at (t/now)}]
            (settle-transition! rt :task/finished facts #(update-in % [:tasks id] merge facts))))
        value)
      (catch Throwable error
        (let [status (if (= :workflow-cancelled (:kind (ex-data error))) :cancelled :failed)
              facts {:id id :status status :error (t/error-data error) :finished-at (t/now)}]
          (locking (:lock rt)
            (when-not (:finished? @(:control rt))
              (settle-transition! rt :task/finished facts #(update-in % [:tasks id] merge facts)))))
        (throw error)))))

(defn map! [ctx options f items]
  (t/options! options #{:concurrency})
  (let [n (get options :concurrency 1)]
    (t/integer! n 1 256 :concurrency)
    (when-not (and (vector? items) (fn? f))
      (t/invalid! "Parallel mapping requires a vector and a function of context/item" {}))
    (check! ctx)
    (let [lock (Object.) cursor (atom 0) stopped? (atom false) outcomes (atom {})
          next-item (fn []
                      (locking lock
                        (when (and (not @stopped?) (< @cursor (count items)))
                          (let [index @cursor] (swap! cursor inc) index))))
          worker (fn []
                   (loop []
                     (when-some [index (next-item)]
                       (try
                         (check! ctx)
                         (swap! outcomes assoc index {:value (f ctx (nth items index))})
                         (catch Throwable error
                           (locking lock (reset! stopped? true))
                           (swap! outcomes assoc index {:error error})))
                       (recur))))
          workers (mapv (fn [i] (process/daemon! (str "clajent-map-" i) (bound-fn [] (worker))))
                        (range (min n (count items))))]
      ;; Join every worker before returning/throwing. A failure stops admission;
      ;; already admitted host functions must settle cooperatively.
      (let [joined (mapv deref workers)]
        (if-let [error (or (some :exception joined)
                          (some (comp :error val) (sort-by key @outcomes)))]
          (throw error)
          (do (check! ctx) (mapv #(get-in @outcomes [% :value]) (range (count items)))))))))

(defn artifact! [ctx name value]
  (t/text! name :name)
  (t/data! value)
  (let [{:keys [lock directory] :as rt} (runtime! ctx)]
    (locking lock
      (check! ctx)
      (let [id (t/id)
            file (when directory (io/file directory "artifacts" (str id ".edn")))
            record {:id id :name name :task-id (:task-id ctx) :value value
                    :path (some-> file .getAbsolutePath)}]
        (when file
          (io/make-parents file)
          (spit file (str (t/encode value) "\n") :encoding "UTF-8"))
        (transition! rt :artifact/saved record #(assoc-in % [:artifacts id] record))
        record))))

(defn gate! [ctx request]
  (t/options! request #{:message :choices :data})
  (t/text! (:message request) :message)
  (t/data! (:data request))
  (when-not (and (vector? (:choices request)) (seq (:choices request))
                 (= (count (:choices request)) (count (distinct (:choices request)))))
    (t/invalid! "Gate choices must be a nonempty vector of distinct strings" {}))
  (doseq [choice (:choices request)] (t/text! choice :choice))
  (let [{:keys [lock approvals] :as rt} (runtime! ctx)
        id (t/id) answer (promise)
        record (assoc request :id id :task-id (:task-id ctx) :status :pending)]
    (locking lock
      (check! ctx)
      (transition! rt :approval/requested record #(assoc-in % [:approvals id] record))
      (swap! approvals assoc id answer))
    (try
      (loop []
        (check! ctx)
        (let [result (deref answer 50 ::pending)]
          (if (= ::pending result) (recur) result)))
      (finally
        (locking lock
          (swap! approvals dissoc id)
          (when (and (not (:finished? @(:control rt)))
                     (= :pending (get-in @(:state rt) [:approvals id :status])))
            (settle-transition! rt :approval/cancelled {:id id}
                                #(assoc-in % [:approvals id :status] :cancelled))))))))

(defn respond! [handle id choice]
  (let [{:keys [lock state approvals control] :as rt} (runtime! handle)]
    (locking lock
      (when-let [answer (and (not (:finished? @control)) (not (:cancel? @control))
                            (get @approvals id))]
        (let [record (get-in @state [:approvals id])]
          (when-not (some #{choice} (:choices record))
            (t/invalid! "Response must match an offered choice exactly" {:id id}))
          (when (= :pending (:status record))
            (transition! rt :approval/answered {:id id :choice choice}
                         #(update-in % [:approvals id] assoc :status :answered :choice choice))
            (deliver answer choice)
            true))))))
