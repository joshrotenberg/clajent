(ns clajent.internal.durable
  "Append-only step journals for runs that outlive their host process.
  Completed steps are memoized by task path; nothing else is replayed."
  (:refer-clojure :exclude [run!])
  (:require [clajent.internal.runner :as runner]
            [clajent.internal.toolkit :as t]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import (java.lang ProcessHandle)))

(def ^:private policies #{:retry :resume-session :fail})
(def default-restart-limit 3)
(def resume-note
  "Your previous turn in this session was interrupted before it finished. Check the current state of the work and complete the original task.")
(def ^:private id-pattern #"[A-Za-z0-9][A-Za-z0-9._-]{0,127}")
(def ^:private gate-poll-ms 50)

;; One lock per journal file so in-process appenders (steps, respond!) never
;; interleave. Other processes rely on O_APPEND for small single-line records.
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

(defn- limit! [n] (t/integer! n 0 1000 :restart-limit))

(defn journal-file [{:keys [root id]}]
  (root! root)
  (id! id)
  (io/file root id "journal.edn"))

(defn- path-of ^String [file] (.getAbsolutePath (io/file file)))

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

(defn- append! [file record]
  (let [record (assoc (t/data! record) :at (t/now))
        line (str (t/encode record) "\n")
        f (io/file file)]
    (locking (lock-for (path-of f))
      (io/make-parents f)
      ;; Start on a fresh line if a crash left a torn final record.
      (let [torn? (and (.exists f) (pos? (.length f))
                       (not (str/ends-with? (slurp f :encoding "UTF-8") "\n")))]
        (spit f (str (when torn? "\n") line) :append true :encoding "UTF-8")))
    record))

;; Folding records into state

(defn- apply-step [step {:keys [type path] :as record}]
  (let [step (or step {:path path :starts 0 :interrupted 0 :open? false})]
    (case type
      ;; A start that finds the previous start still open means that attempt died.
      :step/started (cond-> (-> step (update :starts inc)
                                (assoc :open? true :status :running)
                                (dissoc :session :error :value))
                      (:open? step) (update :interrupted inc))
      :step/session (assoc step :session (:session record))
      :step/completed (assoc step :open? false :status :completed :value (:value record))
      :step/failed (assoc step :open? false :status :failed :error (:error record))
      :step/suspended (assoc step :open? false :status :waiting)
      step)))

(defn- apply-record [state {:keys [type path] :as record}]
  (case type
    :durable/attempt (-> state
                         (merge (select-keys record [:name :input]))
                         (assoc :attempts (:attempt record) :status :running
                                :owner (select-keys record [:pid :run-id])
                                :started-at (or (:started-at state) (:at record)))
                         (dissoc :value :error :gate))
    :durable/finished (-> state
                          (merge (select-keys record [:status :value :error :gate]))
                          (assoc :finished-at (:at record))
                          (dissoc :owner))
    :gate/requested (assoc-in state [:gates path]
                              (assoc (select-keys record [:path :message :choices :data])
                                     :status :pending))
    :gate/answered (update-in state [:gates path] assoc :status :answered :choice (:choice record))
    (if (= "step" (namespace type))
      (update-in state [:steps path] apply-step record)
      state)))

(defn- fold [records]
  (reduce apply-record {:attempts 0 :steps {} :gates {}} records))

(defn- alive? [pid]
  (boolean (some-> (ProcessHandle/of pid) (.orElse nil) .isAlive)))

(defn- live-owner? [file state]
  (let [pid (get-in state [:owner :pid])]
    (boolean
     (and (= :running (:status state)) (integer? pid)
          (if (= pid (.pid (ProcessHandle/current)))
            (contains? @active (path-of file))
            (alive? pid))))))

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

(defn step!
  "Run f(child, resume-session) as a memoized task. resume-session is the native
  session to continue when :on-interrupt is :resume-session, otherwise nil."
  [ctx options f]
  (let [drt (runtime ctx)
        policy (get options :on-interrupt (:policy drt))
        limit (get options :restart-limit (:limit drt))
        task-options (dissoc options :on-interrupt :restart-limit)]
    (policy! policy)
    (limit! limit)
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
              interrupted (+ (:interrupted prior 0) (if interrupted? 1 0))]
          (when (> interrupted limit)
            (throw (ex-info "Durable step exceeded its restart limit"
                            {:kind :durable-restart-limit :path path
                             :interrupted interrupted :restart-limit limit})))
          (when (and interrupted? (= :fail policy))
            (throw (ex-info "Durable step was interrupted and its policy is :fail"
                            {:kind :durable-interrupted :path path :session (:session prior)})))
          (let [resume (when (and interrupted? (= :resume-session policy)) (:session prior))]
            (runner/task! ctx task-options
              (fn [child]
                (record! drt (cond-> {:type :step/started :path path :attempt (:attempt drt)}
                               resume (assoc :resumed-session resume)))
                (try
                  (let [value (t/data! (f child resume))]
                    (record! drt {:type :step/completed :path path :value value})
                    value)
                  (catch Throwable error
                    (if (= :durable-waiting (:kind (ex-data error)))
                      (record! drt {:type :step/suspended :path path})
                      (record! drt {:type :step/failed :path path :error (t/error-data error)}))
                    (throw error)))))))))))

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
        deadline (do (t/integer! wait-ms 0 Long/MAX_VALUE :wait-ms)
                     (+ (System/currentTimeMillis) wait-ms))]
    (runner/check! ctx)
    (claim! drt [:gate path])
    (when-not (get-in @(:state drt) [:gates path])
      (record! drt (assoc (select-keys request [:message :choices :data])
                          :type :gate/requested :path path)))
    (loop []
      (runner/check! ctx)
      (if-let [gate (answer (:file drt) path)]
        (do (swap! (:state drt) assoc-in [:gates path :status] :answered)
            (:choice gate))
        (if (< (System/currentTimeMillis) deadline)
          (do (Thread/sleep (long (min gate-poll-ms (max 1 (- deadline (System/currentTimeMillis))))))
              (recur))
          (throw (ex-info "Waiting for a durable gate response"
                          {:kind :durable-waiting :gate path :message (:message request)})))))))

(defn respond! [options path choice]
  (let [file (journal-file options)]
    (when-not (vector? path) (t/invalid! "Gate path must be a vector" {:argument :path}))
    (locking (lock-for (path-of file))
      (let [gate (get-in (fold (:records (read-journal file))) [:gates path])]
        (when (= :pending (:status gate))
          (when-not (some #{choice} (:choices gate))
            (t/invalid! "Response must match an offered choice exactly" {:path path}))
          (append! file {:type :gate/answered :path path :choice choice})
          true)))))

(defn- outcome [terminal]
  (let [error (:error terminal)]
    (case (:status terminal)
      :completed {:status :completed :value (:value terminal)}
      :cancelled {:status :cancelled}
      (if (= :durable-waiting (get-in error [:data :kind]))
        {:status :waiting :gate (get-in error [:data :gate])}
        {:status :failed :error error}))))

(defn run! [options f]
  (t/options! options #{:name :id :root :input :on-interrupt :restart-limit})
  (t/text! (:name options) :name)
  (t/data! (:input options))
  (when-not (fn? f) (t/invalid! "Run body must be a function" {}))
  (let [file (journal-file options)
        policy (get options :on-interrupt :retry)
        limit (get options :restart-limit default-restart-limit)
        path (path-of file)]
    (policy! policy)
    (limit! limit)
    (let [state (locking (lock-for path)
                  (let [state (fold (:records (read-journal file)))]
                    (when (or (contains? @active path) (live-owner? file state))
                      (throw (ex-info "Durable run is already running"
                                      {:kind :durable-running :id (:id options)})))
                    (swap! active conj path)
                    state))]
      (try
        (let [drt {:file file :state (atom state) :policy policy :limit limit
                   :attempt (inc (:attempts state)) :seen (atom #{})}
              terminal (deref
                        (runner/start!
                         {:name (:name options) :input (:input options)
                          :journal-dir (path-of (io/file (:root options) (:id options) "runs"))}
                         (fn [ctx]
                           (record! drt {:type :durable/attempt :id (:id options)
                                         :name (:name options) :input (:input options)
                                         :attempt (:attempt drt) :run-id (:run-id ctx)
                                         :pid (.pid (ProcessHandle/current))})
                           (f (vary-meta ctx assoc ::runtime drt)))))]
          (record! drt (assoc (outcome terminal) :type :durable/finished :run-id (:id terminal)))
          (swap! active disj path)
          (assoc (status options) :run terminal))
        (finally (swap! active disj path))))))
