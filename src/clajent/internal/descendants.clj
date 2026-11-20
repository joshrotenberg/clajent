(ns clajent.internal.descendants
  "Bounded best-effort ownership of descendants observed during a single turn."
  (:import [java.lang ProcessHandle]))

(def ^:private capacity 256)
(def ^:private sample-interval-ns 25000000)

(defn tracker []
  (atom {:known {} :round 0}))

(defn- start-instant [^ProcessHandle handle]
  (.orElse (.startInstant (.info handle)) nil))

(defn- status [[^ProcessHandle handle started]]
  (try
    (if (.isAlive handle)
      (if-let [current (start-instant handle)]
        (if (= started current) :alive :gone)
        :unknown)
      :gone)
    (catch Exception _ :unknown)))

(defn- remember [state ^ProcessHandle handle]
  (let [pid (.pid handle)
        [previous] (get-in state [:known pid])]
    (cond
      (= previous handle) state
      (not (.isAlive handle)) state
      (and (nil? previous) (= capacity (count (:known state)))) (assoc state :limited? true)
      :else
      (if-let [started (start-instant handle)]
        (assoc-in state [:known pid] [handle started])
        (assoc state :inspection-failed? true)))))

(defn- sample-tree! [t ^ProcessHandle root]
  (try
    (when (.isAlive root)
      (if-let [started (start-instant root)]
        (with-open [tree (.descendants root)]
          (let [batch (.toList (.limit tree (inc capacity)))]
            ;; A PID can be reused during a listing. Only trust the ancestry if
            ;; the original root still has the same identity after the listing.
            (when (= :alive (status [root started]))
              (let [handles (take capacity batch)
                    state (cond-> @t
                            (> (+ (count (:known @t)) (count batch)) capacity)
                            (update :known #(into {} (remove (fn [[_ entry]] (= :gone (status entry)))) %))
                            (> (count batch) capacity) (assoc :limited? true))]
                (reset! t (reduce remember state handles))
                (into #{} (map (fn [^ProcessHandle h] (.pid h))) handles)))))
        (do (swap! t assoc :inspection-failed? true) nil)))
    (catch Exception _ (swap! t assoc :inspection-failed? true) nil)))

(defn- sample! [t ^Process provider]
  ;; One tree listing covers every generation still attached to the provider.
  ;; Also check one retained subtree per sample in case it was reparented.
  (let [attached (sample-tree! t (.toHandle provider))
        detached (into [] (keep (fn [[pid entry]]
                                  (when (and (not (contains? attached pid))
                                             (= :alive (status entry)))
                                    (first entry))))
                       (:known @t))]
    (when (seq detached)
      (sample-tree! t (nth detached (mod (:round @t) (count detached))))
      (swap! t update :round inc))))

(defn observe!
  "Sample ancestry while the provider runs. Return the number of retained identities."
  [t provider]
  (locking t
    (let [now (System/nanoTime)
          prev (:last-sample @t)]
      (when (or (nil? prev) (>= (- now prev) sample-interval-ns))
        (swap! t assoc :last-sample now)
        (sample! t provider)))
    (count (:known @t))))

(defn- signal! [t [^ProcessHandle handle :as entry] force?]
  ;; Recheck the PID's start time immediately before signalling and use the
  ;; original ProcessHandle, never a new process looked up just by PID.
  (when (= :alive (status entry))
    (try
      (when (and (not (if force? (.destroyForcibly handle) (.destroy handle)))
                 (= :alive (status entry)))
        (swap! t assoc :signal-failed? true))
      (catch Exception _ (swap! t assoc :signal-failed? true)))))

(defn- stop-phase! [t provider force? grace-ms]
  (let [deadline (+ (System/nanoTime) (* grace-ms 1000000))]
    (loop [sent #{}]
      (sample! t provider)
      (let [live (into #{} (filter #(= :alive (status %))) (vals (:known @t)))]
        (doseq [entry live :when (not (contains? sent entry))]
          (signal! t entry force?))
        (when (and (seq live) (< (System/nanoTime) deadline))
          (Thread/sleep 20)
          (recur live))))))

(defn settle!
  "Stop observed descendants and inspect the retained identities before returning.
  Unsampled descendants can reparent, so even an empty inspection cannot confirm
  the whole tree. Java may report an unreaped zombie as alive on some systems."
  [t ^Process provider]
  (locking t
    (stop-phase! t provider false 250)
    (stop-phase! t provider true 500)
    (let [{:keys [known limited? inspection-failed? signal-failed?]} @t
          pids (group-by (fn [[_ entry]] (status entry)) known)
          unverified (sort (map first (:unknown pids)))
          survivors (cond-> (mapv first (:alive pids))
                      (.isAlive provider) (conj (.pid provider)))]
      (cond-> {:confirmed false
               :observed (count known)
               :surviving-pids (vec (sort survivors))
               :reason (cond (seq survivors) "Processes were still visible after cleanup."
                             (or inspection-failed? (seq unverified)) "Process inspection was incomplete."
                             limited? "The descendant tracking limit was reached."
                             :else "A descendant could have reparented between process observations.")}
        (seq unverified) (assoc :unverified-pids (vec unverified))
        inspection-failed? (assoc :inspection-failed? true)
        signal-failed? (assoc :signal-failed? true)
        limited? (assoc :tracking-limited? true)))))
