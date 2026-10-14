(ns lab.code-runtime
  "Serialized admission for the code-work sequence. One current result; retained
  run directories remain on disk. Browser commands never choose repository/argv."
  (:require [clajent.core :as agent]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [lab.clajent-project :as storage]
            [lab.code-candidate :as candidate]
            [lab.code-checks :as checks]
            [lab.code-history :as history]
            [lab.code-work :as work]))

(def areas
  {:dashboard {:label "Dashboard" :allowed-paths ["apps/dashboard/src/" "apps/dashboard/test/" "apps/dashboard/resources/"]
               :checks [:dashboard/test :dashboard/build]}
   :library {:label "Portable library" :allowed-paths ["src/" "test/"]
             :checks [:library/jvm-test :library/bb-test :dashboard/test]}})
(defn- submission-id? [x] (and (string? x) (re-matches #"[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}" x)))
(defn- fail! [message] (throw (ex-info message {})))
(defn- short? [x n] (and (string? x) (not (str/blank? x)) (<= (count x) n)))
(defn- directory [rt id] (str (io/file (:home rt) id)))
(defn- busy? [rt] (boolean (or @(:job rt) @(:handle rt))))

(defn- log-tail [path]
  (try
    (with-open [f (java.io.RandomAccessFile. (io/file path) "r")]
      (let [size (.length f) bytes (byte-array (int (min size 4000)))]
        (.seek f (max 0 (- size 4000))) (.readFully f bytes) (String. bytes "UTF-8")))
    (catch Exception _ "Log unavailable; inspect retained evidence.")))

(defn- projection [rt]
  (let [{:keys [id title work]} @(:record rt)
        receipt (or (:retained work) (:capture work))
        status (:status work)
        busy (busy? rt)]
    {:mode (:mode rt) :budget work/budget :busy? busy :closing? @(:closing? rt)
     :recent-work (history/recent (:history-home rt) id)
     :areas (into {} (map (fn [[k v]] [k (select-keys v [:label :allowed-paths :checks])]) (:areas rt)))
     :can-submit? (boolean (and (not= :disabled (:mode rt)) (not @(:closing? rt)) (not busy)
                               (or (nil? work) (#{:accepted :rejected} status))))
     :current (when id
                {:id id :title title :status status :stop-requested? @(:stopped? rt)
                 :acceptance (get-in work [:task :acceptance]) :worker-summary (:worker-summary work)
                 :execution-mode (:execution-mode work) :error (or (:storage-error work) (get-in work [:error :message]))
                 :candidate (select-keys receipt [:base :tree :commit :changed-paths :outside-scope])
                 :diff (storage/clip (:diff receipt) 65536) :diff-truncated? (> (count (str (:diff receipt))) 65536)
                 :calls (mapv #(select-keys % [:role :provider :status :duration-ms]) (:calls work))
                 :checks (mapv #(assoc (select-keys % [:name :status :exit :argv :duration-ms :source-after])
                                      :log-tail (log-tail (:log %))) (get-in work [:checks :checks]))
                 :review (when (map? (:review work))
                           {:verdict (get-in work [:review "verdict"])
                            :summary (storage/clip (get-in work [:review "summary"]) 2000)
                            :findings (mapv #(storage/clip % 2000) (take 6 (filter string? (when (sequential? (get-in work [:review "findings"]))
                                                                  (get-in work [:review "findings"])))))})
                 :accepted (:accepted work) :directory (if (submission-id? id) (directory rt id) (:pointer rt))
                 :can-accept? (and (not busy) (= :ready status) (not @(:closing? rt)))
                 :can-reject? (and (not busy) (boolean (#{:ready :changes-needed} status)) (not @(:closing? rt)))})}))

(defn- refresh! [rt] (reset! (:state rt) (projection rt)))
(defn runtime
  "Construct without launches or writes. Inject :start only for clearly labeled
  fixtures; native startup requires explicit :live-authorized?. Runtime owns its
  job and public turn handle. There is no client-side enable switch."
  [{:keys [repository home start live-authorized?] :as options}]
  (let [history-home home
        repository (.getCanonicalPath (io/file repository)) home (.getCanonicalPath (io/file home))
        _ (when (or (.startsWith (.toPath (io/file home)) (.toPath (io/file repository)))
                    (.startsWith (.toPath (io/file repository)) (.toPath (io/file home))))
            (fail! "Code-work home must be separate from the source checkout."))
        pointer (io/file home "current.edn")
        record (when (.exists pointer)
                 (try (let [p (edn/read-string (slurp pointer))]
                        (when-not (submission-id? (:id p)) (fail! "Invalid saved submission ID."))
                        (assoc (select-keys p [:id :title :area]) :work
                               (try (work/read-work (str (io/file home (:id p))))
                                    (catch Exception e
                                      {:status :interrupted :error {:message (.getMessage e)}}))))
                      (catch Exception e {:id "recovery" :title "Retained work needs inspection"
                                          :work {:status :interrupted :error {:message (.getMessage e)}}})))
        rt {:repository repository :home home :history-home history-home :pointer (str pointer)
            :mode (cond start :fixture live-authorized? :live :else :disabled)
            :start (or start agent/start!) :live-authorized? (boolean live-authorized?)
            :commands (or (:commands options) checks/catalog) :areas (or (:areas options) areas)
            :execute (or (:execute options) work/run!) :decide (or (:decide options) work/decide!)
            :cancel (or (:cancel options) agent/cancel!)
            :lock (Object.) :record (atom record) :state (atom nil)
            :job (atom nil) :handle (atom nil) :stopped? (atom false) :closing? (atom false)}]
    (refresh! rt) rt))

(defn- submit! [rt {:keys [id title acceptance provider area] :as command}]
  (when-not (and (= #{:action :id :title :acceptance :provider :area} (set (keys command)))
                 (submission-id? id) (short? title 120) (short? acceptance 2000)
                 (#{:claude :codex} provider) (get (:areas rt) area))
    (fail! "Choose an area/provider, a title and acceptance criteria within the displayed limits."))
  (if (= id (:id @(:record rt)))
    {:ok true :id id :duplicate? true}
    (do
      (when-not (:can-submit? @(:state rt)) (fail! "Code work is disabled, busy, or awaiting inspection/decision."))
      (when (.exists (io/file (directory rt id))) (fail! "That submission already has retained work; it will not be replayed."))
      (let [task (merge (select-keys (get (:areas rt) area) [:allowed-paths :checks])
                        {:repository (:repository rt) :base (candidate/current-base (:repository rt))
                         :provider provider :acceptance acceptance})
            pointer {:id id :title title :area area}
            done (promise)]
        ;; Persist identity before admitting the job. A crash here recovers unknown.
        (storage/save! (:pointer rt) pointer)
        (reset! (:stopped? rt) false)
        (reset! (:record rt) (assoc pointer :work {:status :admitted :task task}))
        (reset! (:job rt) done) (refresh! rt)
        (future
          (try
            (let [result ((:execute rt) task
                          {:directory (directory rt id) :start (:start rt) :commands (:commands rt)
                           :live-authorized? (:live-authorized? rt) :handle (:handle rt) :cancel (:cancel rt)
                           :stopped? #(or @(:stopped? rt) @(:closing? rt))
                           :on-state (fn [state]
                                       (locking (:lock rt)
                                         (swap! (:record rt) assoc :work state) (refresh! rt)))})]
              (locking (:lock rt) (swap! (:record rt) assoc :work result)))
            (catch Exception e
              (locking (:lock rt)
                (swap! (:record rt) assoc :work {:status :interrupted :task task
                                                :error {:message (storage/clip (.getMessage e) 1000)}})))
            (finally
              (locking (:lock rt)
                (reset! (:job rt) nil)
                (try (refresh! rt) (finally (deliver done true)))))))
        {:ok true :id id}))))

(defn command! [rt {:keys [action id] :as command}]
  (locking (:lock rt)
    (try
      (if (= :code-submit action)
        (submit! rt command)
        (do
          (when-not (and (= #{:action :id} (set (keys command))) (submission-id? id) (= id (:id @(:record rt))))
            (fail! "This action no longer matches the displayed task."))
          (case action
            :code-stop (do (reset! (:stopped? rt) true)
                           (when-let [handle @(:handle rt)] ((:cancel rt) handle)))
            (:code-accept :code-reject)
            (do (when (or (busy? rt) @(:closing? rt)) (fail! "Wait until the current work is settled."))
                ;; A repeated completed decision is an acknowledgement, never a
                ;; second ref write. Unknown/interrupted outcomes remain blocked.
                (when-not (= (if (= action :code-accept) :accepted :rejected)
                             (get-in @(:record rt) [:work :status]))
                  (swap! (:record rt) assoc :work
                         ((:decide rt) (directory rt id) (if (= action :code-accept) :accept :reject) (:commands rt)))))
            (fail! "Unknown code-work action."))
          (refresh! rt) {:ok true :id id}))
      (catch Exception e {:ok false :error (storage/clip (.getMessage e) 1000)}))))

(defn shutdown!
  "Close admission and request provider cancellation. Check commands finish at
  their own bounds; only restart normally at an idle boundary. No job is replayed."
  [rt]
  (let [job (locking (:lock rt)
              (reset! (:closing? rt) true) (reset! (:stopped? rt) true)
              (when-let [handle @(:handle rt)]
                (try ((:cancel rt) handle) (catch Exception _)))
              (refresh! rt) @(:job rt))]
    (when job (deref job 2000 nil))
    {:settled? (not (busy? rt))}))
