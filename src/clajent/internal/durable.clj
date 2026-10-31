(ns clajent.internal.durable
  "Append-only step journals for runs that outlive their host process.
  Completed steps are memoized by task path; nothing else is replayed."
  (:refer-clojure :exclude [run!])
  (:require [clajent.internal.liveness :refer [alive? started-at]]
            [clajent.internal.runner :as runner]
            [clajent.internal.toolkit :as t]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import (java.io RandomAccessFile)
           (java.lang ProcessHandle)
           (java.nio ByteBuffer)
           (java.nio.channels FileChannel)
           (java.nio.file OpenOption StandardOpenOption)))

(def ^:private policies #{:retry :resume-session :fail})
(def default-restart-limit 3)
(def default-on-failure
  "Failed agent result statuses and error kinds a rerun retries by default.
  Each retried result, including a :cancelled or :timed-out turn, counts
  against the restart limit, except a :usage-limit failure."
  #{:timed-out :cancelled :capacity :usage-limit :timeout :protocol})
(def resume-note
  "Your previous turn in this session was interrupted before it finished. Check the current state of the work and complete the original task.")
(def ^:private id-pattern #"[A-Za-z0-9][A-Za-z0-9._-]{0,127}")
(def ^:private gate-poll-ms 50)

;; Appends hold an in-process monitor and then an exclusive lock on ID/journal.lock,
;; so writers in this and other processes never interleave. A run holds an
;; exclusive lock on ID/owner.lock for its whole life. Both are keyed by the
;; journal's canonical path (FileChannel locks are per process, not per thread).
(defonce ^:private locks (atom {}))
;; Journals owned by a durable run in this process.
(defonce ^:private active (atom #{}))

(defn- lock-for [path]
  (get (swap! locks update path #(or % (Object.))) path))

;; Validation and paths

(defn- id! [id]
  (when-not (and (string? id) (re-matches id-pattern id))
    (t/invalid! "Durable id must be 1-128 letters, digits, '.', '_' or '-', starting with a letter or digit"
                {:argument :id})))

(defn- root! [root]
  (t/text! root :root)
  (when-not (.isAbsolute (io/file root))
    (t/invalid! "root must be absolute" {:argument :root})))

(defn- policy! [policy]
  (when-not (contains? policies policy)
    (t/invalid! "on-interrupt must be :retry, :resume-session or :fail" {:argument :on-interrupt})))

(defn- on-failure! [policy]
  (when-not (or (contains? #{:keep :retry} policy)
                (and (set? policy) (every? keyword? policy)))
    (t/invalid! "on-failure must be :keep, :retry or a set of statuses and error kinds"
                {:argument :on-failure})))

(defn- limit! [n] (t/integer! n 0 1000 :restart-limit))

(defn journal-file [{:keys [root id]}]
  (root! root)
  (id! id)
  (io/file root id "journal.edn"))

(defn- path-of ^String [file] (.getCanonicalPath (io/file file)))

(defn- sidecar [file name] (io/file (.getParentFile (io/file file)) name))

(defn- open-channel ^FileChannel [file & options]
  (FileChannel/open (.toPath (io/file file))
                    (into-array OpenOption (into [StandardOpenOption/CREATE StandardOpenOption/WRITE] options))))

(defn- with-journal-lock
  "Call f while holding this journal's in-process monitor and its file lock."
  [file f]
  (locking (lock-for (path-of file))
    (io/make-parents (io/file file))
    (with-open [channel (open-channel (sidecar file "journal.lock"))]
      (.lock channel)
      (f))))

;; Journal I/O

(defn- parse-line [line]
  (try
    (let [value (edn/read-string {:readers {}
                                  :default (fn [_ _] (t/invalid! "Unsupported EDN tag" {}))}
                                 line)]
      (when (and (map? value) (keyword? (:type value))) (t/data! value)))
    (catch Exception _ nil)))

(defn read-journal
  "Return {:records [...] :skipped n}. A line that does not parse (a write torn
  by a crash) is skipped and counted; losing one record can only make a step
  run again."
  [file]
  (if-not (.exists (io/file file))
    {:records [] :skipped 0}
    (let [parsed (->> (str/split-lines (slurp file :encoding "UTF-8"))
                      (remove str/blank?)
                      (mapv parse-line))]
      {:records (filterv some? parsed) :skipped (count (remove some? parsed))})))

(defn- torn? [file]
  (let [f (io/file file)]
    (and (.exists f) (pos? (.length f))
         (with-open [in (RandomAccessFile. f "r")]
           (.seek in (dec (.length in)))
           (not= (int \newline) (.read in))))))

(defn- append-locked!
  "Append record as one write. The caller holds the journal lock."
  [file record]
  (let [record (assoc (t/data! record) :at (t/now))
        ;; Start on a fresh line if a crash left a torn final record.
        line (str (when (torn? file) "\n") (t/encode record) "\n")
        buffer (ByteBuffer/wrap (.getBytes line "UTF-8"))]
    (with-open [channel (open-channel file StandardOpenOption/APPEND)]
      (while (.hasRemaining buffer) (.write channel buffer)))
    record))

(defn- append! [file record]
  (with-journal-lock file #(append-locked! file record)))

;; Folding records into state

(defn- apply-step [step {:keys [type path] :as record}]
  (let [step (or step {:path path :starts 0 :interrupted 0 :open? false})]
    (case type
      ;; A start that finds the previous start still open means that attempt died.
      :step/started (cond-> (-> step (update :starts inc)
                                (assoc :open? true :status :running)
                                (dissoc :session :error :value :result-status)
                                ;; A resumed session stays current until the turn reports one.
                                (cond-> (:resumed-session record) (assoc :session (:resumed-session record))))
                      (:open? step) (update :interrupted inc))
      :step/session (assoc step :session (:session record))
      :step/completed (assoc step :open? false :status :completed :value (:value record))
      ;; A failed result that was not stored counts against the restart limit,
      ;; except a usage limit: a rerun before the limit resets fails the same way.
      :step/failed (cond-> (assoc step :open? false :status :failed :error (:error record))
                     (:result-status record) (assoc :result-status (:result-status record))
                     (and (:retry? record) (not= :usage-limit (:kind (:error record))))
                     (update :failures (fnil inc 0)))
      :step/suspended (assoc step :open? false :status :waiting)
      step)))

(defn- under?
  "True when path is prefix or below it; strictly below when strict?."
  [prefix path strict?]
  (and (vector? prefix) (vector? path)
       ((if strict? < <=) (count prefix) (count path))
       (= prefix (subvec path 0 (count prefix)))))

(defn- apply-record [state {:keys [type path] :as record}]
  (case type
    :durable/attempt (-> state
                         (merge (select-keys record [:name :input]))
                         (assoc :attempts (:attempt record) :status :running
                                :owner (select-keys record [:pid :pid-started :run-id])
                                :started-at (or (:started-at state) (:at record)))
                         (dissoc :value :error :gate :stopped-at))
    ;; The owner began shutting down while this attempt ran. A stop recorded
    ;; after the attempt finished, or for an earlier attempt, changes nothing.
    :durable/stopped (cond-> state
                       (and (= :running (:status state)) (= (:attempt record) (:attempts state)))
                       (assoc :stopped-at (:at record)))
    :durable/finished (-> state
                          (merge (select-keys record [:status :value :error :gate]))
                          (assoc :finished-at (:at record))
                          (dissoc :owner :stopped-at))
    :gate/requested (assoc-in state [:gates path]
                              (assoc (select-keys record [:path :message :choices :data])
                                     :status :pending))
    :gate/answered (update-in state [:gates path] assoc :status :answered :choice (:choice record))
    ;; Forgetting clears the step and every step and gate under it, so its
    ;; body reruns in full.
    :step/forgotten (-> state
                        (update :steps #(into {} (remove (fn [[k _]] (under? path k false))) %))
                        (update :gates #(into {} (remove (fn [[k _]] (under? path k true))) %)))
    (if (= "step" (namespace type))
      (update-in state [:steps path] apply-step record)
      state)))

(defn- fold [records]
  (reduce apply-record {:attempts 0 :steps {} :gates {}} records))

(defn- live-owner? [file state]
  (let [{:keys [pid pid-started]} (:owner state)]
    (boolean
     (and (= :running (:status state)) (integer? pid)
          (if (= pid (.pid (ProcessHandle/current)))
            (contains? @active (path-of file))
            (alive? pid pid-started))))))

(defn status [options]
  (let [file (journal-file options)]
    (when (.exists file)
      (let [{:keys [records skipped]} (read-journal file)
            state (fold records)
            live? (live-owner? file state)
            dead? (not live?)]
        (-> state
            (assoc :id (:id options) :journal (path-of file) :skipped-lines skipped
                   :status (cond (and (= :running (:status state)) dead?) :interrupted
                                 (:status state) (:status state)
                                 :else :interrupted))
            (update :steps update-vals
                    (fn [step]
                      (-> step
                          (cond-> (:open? step) (assoc :status (if live? :running :interrupted)))
                          (cond-> (and (:open? step) dead?) (update :interrupted inc))
                          (dissoc :open? :value))))
            (dissoc :owner))))))

(defn runs [root]
  (root! root)
  (->> (or (.listFiles (io/file root)) [])
       (map #(.getName ^java.io.File %))
       (filter #(re-matches id-pattern %))
       (filter #(.isFile (io/file root % "journal.edn")))
       sort
       (mapv #(status {:root root :id %}))))

(defn journal [options]
  (:records (read-journal (journal-file options))))

;; Execution

(defn runtime [ctx] (when (map? ctx) (::runtime (meta ctx))))

(defn- record! [{:keys [file state]} record]
  (let [record (append! file record)]
    (swap! state apply-record record)
    record))

(defn- claim! [{:keys [seen]} id]
  (let [[old] (swap-vals! seen conj id)]
    (when (contains? old id)
      (throw (ex-info "A durable step or gate key repeats within one run"
                      {:kind :durable-duplicate-key :path (second id)})))))

(defn result-failure
  "The :status and :error of a provider result that did not complete, else nil."
  [result]
  (when (and (map? result) (contains? result :status) (not= :completed (:status result)))
    (select-keys result [:status :error])))

(defn- retry-failure? [policy {:keys [status error]}]
  (case policy
    :keep false
    :retry true
    (boolean (or (contains? policy status) (contains? policy (:kind error))))))

(defn step!
  "Run f(child, resume-session) as a memoized task. resume-session is the native
  session to continue when :on-interrupt is :resume-session, otherwise nil.
  failure-of, when given, returns the failure facts of a value (see
  result-failure); a failure that :on-failure retries is journaled as
  :step/failed instead of stored, so the next rerun runs the step again."
  ([ctx options f] (step! ctx options f nil))
  ([ctx options f failure-of]
   (let [drt (runtime ctx)
         policy (get options :on-interrupt (:policy drt))
         limit (get options :restart-limit (:limit drt))
         on-failure (get options :on-failure (:on-failure drt))
         task-options (dissoc options :on-interrupt :restart-limit :on-failure)]
     (policy! policy)
     (limit! limit)
     (on-failure! on-failure)
     (when-not (contains? options :key) (t/invalid! "Task requires an explicit key" {}))
     (t/data! options)
     (runner/check! ctx)
     (let [path (conj (:path ctx) (:key options))
           prior (get-in @(:state drt) [:steps path])]
       (claim! drt [:step path])
       (if (= :completed (:status prior))
         (do (runner/emit! ctx :durable/memoized {:path path})
             (:value prior))
         (let [interrupted? (boolean (:open? prior))
               interrupted (+ (:interrupted prior 0) (if interrupted? 1 0))
               failures (:failures prior 0)]
           (when (> (+ interrupted failures) limit)
             (throw (ex-info "Durable step exceeded its restart limit"
                             {:kind :durable-restart-limit :path path :interrupted interrupted
                              :failures failures :restart-limit limit})))
           (when (and interrupted? (= :fail policy))
             (throw (ex-info "Durable step was interrupted and its policy is :fail"
                             {:kind :durable-interrupted :path path :session (:session prior)})))
           (let [resume (when (and interrupted? (= :resume-session policy)) (:session prior))]
             (runner/task! ctx task-options
               (fn [child]
                 (record! drt (cond-> {:type :step/started :path path :attempt (:attempt drt)}
                                resume (assoc :resumed-session resume)))
                 (try
                   (let [value (t/data! (f child resume))
                         failure (when failure-of (failure-of value))]
                     ;; Stored before runner/task! re-checks the run: the body's
                     ;; effects happened, so a later cancel must not repeat them.
                     (if (and failure (retry-failure? on-failure failure))
                       (record! drt (cond-> {:type :step/failed :path path :retry? true
                                             :result-status (:status failure)}
                                      (:error failure) (assoc :error (:error failure))))
                       (record! drt {:type :step/completed :path path :value value}))
                     value)
                   (catch Throwable error
                     (if (= :durable-waiting (:kind (ex-data error)))
                       (record! drt {:type :step/suspended :path path})
                       (record! drt {:type :step/failed :path path :error (t/error-data error)}))
                     (throw error))))))))))))

(defn session!
  "Record the native session an agent step is running in."
  [child session]
  (record! (runtime child) {:type :step/session :path (:path child) :session session}))

(defn resume-request [request session]
  (cond-> request
    session (assoc :session session :prompt resume-note)))

(defn- answer [file path]
  (let [gate (get-in (fold (:records (read-journal file))) [:gates path])]
    (when (= :answered (:status gate)) gate)))

(defn- file-length [file] (.length (io/file file)))

(defn gate! [ctx request]
  (t/options! request #{:key :message :choices :data :wait-ms})
  (when-not (contains? request :key) (t/invalid! "Durable gate requires a :key" {}))
  (t/text! (:message request) :message)
  (t/data! request)
  (when-not (and (vector? (:choices request)) (seq (:choices request))
                 (= (count (:choices request)) (count (distinct (:choices request)))))
    (t/invalid! "Gate choices must be a nonempty vector of distinct strings" {}))
  (doseq [choice (:choices request)] (t/text! choice :choice))
  (let [wait-ms (get request :wait-ms 0)
        drt (or (runtime ctx) (t/invalid! "durable/gate! requires a durable run context" {}))
        path (conj (:path ctx) (:key request))
        deadline (let [now (System/currentTimeMillis)]
                   (t/integer! wait-ms 0 Long/MAX_VALUE :wait-ms)
                   ;; Saturate rather than overflow for very long waits.
                   (if (> wait-ms (- Long/MAX_VALUE now)) Long/MAX_VALUE (+ now wait-ms)))]
    (runner/check! ctx)
    (claim! drt [:gate path])
    (when-not (get-in @(:state drt) [:gates path])
      (record! drt (assoc (select-keys request [:message :choices :data])
                          :type :gate/requested :path path)))
    ;; Re-read the journal only when it has grown since the last look.
    (loop [length -1]
      (runner/check! ctx)
      (let [now-length (file-length (:file drt))
            gate (when (not= length now-length) (answer (:file drt) path))]
        (if gate
          (do (swap! (:state drt) assoc-in [:gates path :status] :answered)
              (:choice gate))
          (if (< (System/currentTimeMillis) deadline)
            (do (Thread/sleep (long (min gate-poll-ms (max 1 (- deadline (System/currentTimeMillis))))))
                (recur now-length))
            (throw (ex-info "Waiting for a durable gate response"
                            {:kind :durable-waiting :gate path :message (:message request)}))))))))

(defn respond! [options path choice]
  (let [file (journal-file options)]
    (when-not (vector? path) (t/invalid! "Gate path must be a vector" {:argument :path}))
    (when (.exists file)
      ;; Check and answer under the file lock so concurrent responders, in any
      ;; process, record at most one answer.
      (with-journal-lock file
        (fn []
          (let [gate (get-in (fold (:records (read-journal file))) [:gates path])]
            (when (= :pending (:status gate))
              (when-not (some #{choice} (:choices gate))
                (t/invalid! "Response must match an offered choice exactly" {:path path}))
              (append-locked! file {:type :gate/answered :path path :choice choice})
              true)))))))

(defn- busy [id]
  (ex-info "Durable run is already running" {:kind :durable-running :id id}))

(defn- acquire-owner!
  "Take the run's owner lock, or throw :durable-running. The lock is released by
  the OS if this process dies, so no second process can start the run before an
  attempt's record is written. Within this process the lock throws
  OverlappingFileLockException (an IllegalStateException) while another holder
  has it; any other error, such as an IOException, propagates."
  ^FileChannel [file id]
  (let [path (path-of file)]
    (locking (lock-for path)
      (when (contains? @active path) (throw (busy id)))
      (io/make-parents file)
      (let [channel (open-channel (sidecar file "owner.lock"))
            lock (try (.tryLock channel)
                      (catch IllegalStateException _ nil)
                      (catch Throwable error (.close channel) (throw error)))]
        (if lock
          channel
          (do (.close channel) (throw (busy id))))))))

(defn forget! [options path]
  (let [file (journal-file options)]
    (when-not (vector? path) (t/invalid! "Step path must be a vector" {:argument :path}))
    (when (.exists file)
      ;; Holding the owner lock without joining active, so status does not
      ;; read this process as a running owner.
      (with-open [_ (acquire-owner! file (:id options))]
        (with-journal-lock file
          (fn []
            (when (get-in (fold (:records (read-journal file))) [:steps path])
              (append-locked! file {:type :step/forgotten :path path})
              true)))))))

(defn- outcome [terminal]
  (let [error (:error terminal)]
    (case (:status terminal)
      :completed {:status :completed :value (:value terminal)}
      :cancelled {:status :cancelled}
      (if (= :durable-waiting (get-in error [:data :kind]))
        {:status :waiting :gate (get-in error [:data :gate])}
        {:status :failed :error error}))))

(defn- stop-record [attempt]
  {:type :durable/stopped :attempt attempt :pid (.pid (ProcessHandle/current))})

(defn- stopping!
  "Shutdown hook body for the durable run drt owns: record that this process
  is shutting down (it received SIGINT, SIGTERM or SIGHUP, or something called
  System/exit) while drt's attempt is running, so status reports :stopped-at
  and a supervisor can tell the stop from a crash. It records the stop only
  when the journal's latest attempt is drt's and is owned by this process:
  by the time a delayed hook runs, drt's attempt may have finished and
  another process, or a later attempt, may own the run. :stopping is set to
  :recorded or :skipped, so an attempt record written after a skipping hook
  ran is followed by a stop of its own. Best effort."
  [{:keys [file stopping attempt]}]
  (try
    (with-journal-lock file
      (fn []
        (let [state (fold (:records (read-journal file)))
              own? (and (= :running (:status state))
                        (= attempt (:attempts state))
                        (= (.pid (ProcessHandle/current)) (get-in state [:owner :pid])))]
          (when own? (append-locked! file (stop-record attempt)))
          (reset! stopping (if own? :recorded :skipped)))))
    (catch Throwable _ nil)))

(defn- stop-hook!
  "Register a JVM shutdown hook that runs stopping! for drt; nil when the JVM
  is already shutting down."
  [drt]
  (let [hook (Thread. ^Runnable (fn [] (stopping! drt)) "clajent-durable-stop")]
    (try (.addShutdownHook (Runtime/getRuntime) hook)
         hook
         (catch IllegalStateException _ nil))))

(defn- remove-hook! [hook]
  (when hook
    (try (.removeShutdownHook (Runtime/getRuntime) hook)
         (catch IllegalStateException _ nil))))

(defn run! [options f]
  (t/options! options #{:name :id :root :input :on-interrupt :on-failure :restart-limit})
  (t/text! (:name options) :name)
  (t/data! (:input options))
  (when-not (fn? f) (t/invalid! "Run body must be a function" {}))
  (let [file (journal-file options)
        policy (get options :on-interrupt :retry)
        on-failure (get options :on-failure default-on-failure)
        limit (get options :restart-limit default-restart-limit)
        path (path-of file)]
    (policy! policy)
    (on-failure! on-failure)
    (limit! limit)
    ;; The owner lock is held until the attempt finishes.
    (let [^FileChannel owner (acquire-owner! file (:id options))]
      (swap! active conj path)
      (try
        (let [state (fold (:records (read-journal file)))
              drt {:file file :state (atom state) :policy policy :limit limit :on-failure on-failure
                   :attempt (inc (:attempts state)) :seen (atom #{}) :stopping (atom nil)}
              hook (stop-hook! drt)]
          (try
            (let [terminal (deref
                            (runner/start!
                             {:name (:name options) :input (:input options)
                              :journal-dir (path-of (io/file (:root options) (:id options) "runs"))}
                             (fn [ctx]
                               (record! drt {:type :durable/attempt :id (:id options)
                                             :name (:name options) :input (:input options)
                                             :attempt (:attempt drt) :run-id (:run-id ctx)
                                             :pid (.pid (ProcessHandle/current))
                                             :pid-started (started-at (ProcessHandle/current))})
                               ;; The shutdown hook ran before this attempt was recorded.
                               (when (= :skipped @(:stopping drt))
                                 (record! drt (stop-record (:attempt drt))))
                               (f (vary-meta ctx assoc ::runtime drt)))))]
              (record! drt (assoc (outcome terminal) :type :durable/finished :run-id (:id terminal)))
              (swap! active disj path)
              (assoc (status options) :run terminal))
            (finally (remove-hook! hook))))
        (finally
          (swap! active disj path)
          (.close owner))))))
