(ns clajent.mcp.engine
  "The five delegation functions over clajent turns.

  An engine owns runs and sessions for one scope (one MCP connection). Each
  turn is a fresh `claude -p` / `codex exec` process started by clajent;
  a follow-up resumes the native session observed on the session's last turn.
  clajent owns the process lifecycle (deadline, SIGINT/TERM/KILL settlement,
  terminal status); the engine keeps references, session rules and waiting."
  (:require [clajent.core :as agent]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clajent.mcp.profiles :as profiles]))

(def max-retained-runs 256)
(def interrupt-settle-ms 10000)

(defn- invalid [message & [data]]
  (throw (ex-info message (assoc data :clajent.mcp/invalid true))))

(defn- canonical [path] (.getCanonicalPath (io/file path)))

(defn engine
  "A new engine. Options:

  - :profiles  a map of named partial assignments (see clajent.mcp.profiles)
  - :providers  the providers assignments may use (default #{:claude :codex})
  - :roots  directories an assignment's cwd must be under (default: any)
  - :execution-options  passed to clajent.core/start!, e.g. {:binary ...}"
  ([] (engine {}))
  ([{:keys [profiles providers roots execution-options]}]
   (atom {:profiles (or profiles {})
          :providers (set (or providers [:claude :codex]))
          :roots (some->> roots (mapv canonical))
          :execution-options (or execution-options {})
          :counter 0
          :runs {}
          :sessions {}
          :closed? false})))

(defn- next-id! [eng prefix]
  (str prefix "-" (:counter (swap! eng update :counter inc))))

;; Assignment validation and translation to a clajent request

(def providers #{:claude :codex})

(defn- canonical-dir [roots cwd]
  (when-not (and (string? cwd) (.isAbsolute (io/file cwd)))
    (invalid "cwd must be an absolute path" {:cwd cwd}))
  (let [f (io/file cwd)]
    (when-not (.isDirectory f) (invalid "cwd is not an existing directory" {:cwd cwd}))
    (let [dir (.getCanonicalPath f)]
      (when (and roots (not-any? #(or (= dir %) (str/starts-with? dir (str % "/"))) roots))
        (invalid "cwd is outside the allowed roots" {:cwd dir :roots roots}))
      dir)))

(defn- validate-assignment [eng a]
  (when-let [unknown (seq (remove profiles/assignment-keys (keys a)))]
    (invalid (str "unknown assignment keys: " (str/join ", " (map name unknown)))))
  (let [provider (some-> (:provider a) keyword)
        allowed (:providers @eng)]
    (when-not (and (providers provider) (allowed provider))
      (invalid (str "provider must be one of " (str/join ", " (map name (sort allowed))))
               {:provider (:provider a)}))
    (when-not (and (string? (:prompt a)) (not (str/blank? (:prompt a))))
      (invalid "prompt must be a nonblank string"))
    (when-let [t (:timeout-ms a)]
      (when-not (pos-int? t) (invalid "timeout-ms must be a positive integer")))
    (assoc a :provider provider :cwd (canonical-dir (:roots @eng) (:cwd a)))))

(defn- provider-options
  "Portable effort and ephemeral fields plus the provider's native options."
  [{:keys [provider effort ephemeral native-options]}]
  (cond-> (or native-options {})
    effort (assoc (if (= provider :claude) :effort :reasoning-effort) effort)
    (and ephemeral (= provider :claude)) (assoc :no-session-persistence true)
    (and ephemeral (= provider :codex)) (assoc :ephemeral true)))

(defn- request [config prompt timeout-ms native-session]
  (let [po (provider-options config)]
    (cond-> {:provider (:provider config) :cwd (:cwd config) :prompt prompt}
      (:model config) (assoc :model (:model config))
      timeout-ms (assoc :timeout-ms timeout-ms)
      native-session (assoc :session {:provider (:provider config) :id native-session})
      (seq po) (assoc :provider-options po))))

;; Snapshots

(def ^:private outcomes
  {:completed "succeeded" :failed "failed" :timed-out "timed_out" :cancelled "cancelled"})

(defn- realized-result [handle] (when (realized? handle) @handle))

(defn- native-session-id
  "The native session observed on a finished run, if any."
  [result]
  (get-in result [:session :id]))

(defn- session-of [eng sid] (get-in @eng [:sessions sid]))

(defn- latest-native-id
  "The native session id observed on the session's most recent finished run."
  [eng sid]
  (let [{:keys [runs]} @eng]
    (some (fn [rid] (some-> (get runs rid) :handle realized-result native-session-id))
          (rseq (:runs (session-of eng sid))))))

(defn saved-session
  "A serializable resume descriptor for session sid, or nil when the session
  is ephemeral or no native id has been observed yet."
  [eng sid]
  (let [s (session-of eng sid)]
    (when-let [native (and (not (:ephemeral (:config s))) (latest-native-id eng sid))]
      {:provider (name (:provider (:config s)))
       :native-session-id native
       :cwd (:cwd (:config s))
       :config (dissoc (:config s) :provider :cwd)})))

(defn- run-snapshot [eng {:keys [id session-id handle started-at]}]
  (let [result (realized-result handle)
        progress (when-not result (agent/snapshot handle))]
    (cond-> {:run id
             :session session-id
             :provider (name (:provider (:config (session-of eng session-id))))
             :started-at started-at
             :state (if result "finished" "running")}
      progress (assoc :progress (select-keys progress [:status :elapsed-ms :text :process]))
      result (assoc :outcome (outcomes (:status result))
                    :result (cond-> (select-keys result [:text :usage :cost-usd :duration-ms :error])
                              (contains? result :data) (assoc :data (:data result))
                              (native-session-id result) (assoc :native-session-id (native-session-id result))
                              (get-in result [:native :process]) (assoc :process (select-keys (get-in result [:native :process])
                                                                                              [:stop-reason :stop-outcome :exit-code]))))
      result (assoc :saved-session (saved-session eng session-id)))))

(defn- run-of [eng rid]
  (or (get-in @eng [:runs rid])
      (invalid (str "unknown or expired run " rid) {:run rid})))

;; Retention

(defn- prune!
  "Forget the oldest finished runs beyond the retention bound. Sessions keep
  their configuration; their run lists drop forgotten ids."
  [eng]
  (swap! eng
         (fn [{:keys [runs] :as st}]
           (let [finished (->> (vals runs) (filter (comp realized? :handle)) (sort-by :seq))
                 excess (- (count runs) max-retained-runs)
                 drop-ids (set (map :id (take (max 0 excess) finished)))]
             (if (empty? drop-ids)
               st
               (-> st
                   (update :runs #(apply dissoc % drop-ids))
                   (update :sessions update-vals
                           (fn [s] (update s :runs #(vec (remove drop-ids %)))))))))))

;; The five functions

(defn- admit!
  "Start one clajent turn for session sid and register it."
  [eng sid prompt timeout-ms native-session]
  (when (:closed? @eng) (invalid "engine is closed"))
  (let [config (:config (session-of eng sid))
        req (request config prompt timeout-ms native-session)
        ;; validation errors throw here, before anything starts
        handle (agent/start! req (:execution-options @eng))
        rid (next-id! eng "run")
        run {:id rid :seq (:counter @eng) :session-id sid :handle handle
             :started-at (str (java.time.Instant/now))}]
    (swap! eng #(-> %
                    (assoc-in [:runs rid] run)
                    (update-in [:sessions sid :runs] conj rid)))
    (prune! eng)
    (run-snapshot eng run)))

(defn spawn
  "Validate and admit one assignment in a fresh conversation. With
  :profile, that profile's fields are defaults under the explicit ones."
  [eng {:keys [profile] :as assignment}]
  (let [resolved (validate-assignment
                  eng
                  (profiles/resolve-assignment (:profiles @eng) profile (dissoc assignment :profile)))
        sid (next-id! eng "session")]
    (swap! eng assoc-in [:sessions sid]
           {:id sid :config (dissoc resolved :prompt :timeout-ms) :runs []})
    (try
      (admit! eng sid (:prompt resolved) (:timeout-ms resolved) nil)
      (catch Exception e
        (swap! eng update :sessions dissoc sid)
        (throw e)))))

(defn- busy? [eng sid]
  (some #(some-> (get-in @eng [:runs % :handle]) realized? not)
        (:runs (session-of eng sid))))

(defn- import-saved!
  "A new engine session from a saved descriptor."
  [eng {:keys [provider native-session-id cwd config]}]
  (when-not (and (string? native-session-id) (not (str/blank? native-session-id)))
    (invalid "a saved session needs native-session-id"))
  (let [config (validate-assignment
                eng
                (assoc (or config {}) :provider provider :cwd cwd :prompt "-"))
        sid (next-id! eng "session")]
    (swap! eng assoc-in [:sessions sid]
           {:id sid :config (dissoc config :prompt :timeout-ms) :runs [] :imported native-session-id})
    sid))

(defn follow-up
  "Start another assignment in an idle conversation: a live session id, or a
  saved-session map. Reuses the session's resolved configuration; a busy
  session is rejected, not queued."
  [eng session {:keys [prompt timeout-ms]}]
  (when-not (and (string? prompt) (not (str/blank? prompt)))
    (invalid "prompt must be a nonblank string"))
  (let [sid (if (map? session)
              (import-saved! eng session)
              (or (:id (session-of eng session)) (invalid (str "unknown session " session))))
        s (session-of eng sid)]
    (when (:ephemeral (:config s)) (invalid "session is ephemeral and cannot be resumed"))
    (when (busy? eng sid) (invalid (str "session " sid " is busy") {:session sid}))
    (let [native (or (latest-native-id eng sid) (:imported s)
                     (invalid "no native session id observed for this session yet"))]
      (admit! eng sid prompt timeout-ms native))))

(defn inspect
  "A non-consuming snapshot of run rid."
  [eng rid]
  (run-snapshot eng (run-of eng rid)))

(defn wait
  "Wait on a nonempty set of runs. :until :any or :all (default :all);
  :timeout-ms bounds the wait, not the runs. :cancelled? is polled so a
  cancelled MCP request stops waiting without touching the runs."
  [eng rids {:keys [until timeout-ms cancelled?] :or {until :all timeout-ms 30000}}]
  (when (empty? rids) (invalid "wait needs at least one run"))
  (let [runs (mapv #(run-of eng %) rids)
        met? (case (keyword until)
               :any #(some (comp realized? :handle) runs)
               :all #(every? (comp realized? :handle) runs)
               (invalid "until must be any or all"))
        deadline (+ (System/currentTimeMillis) timeout-ms)]
    (loop []
      (let [done (boolean (met?))]
        (if (or done
                (>= (System/currentTimeMillis) deadline)
                (and cancelled? (cancelled?)))
          {:condition-met done :runs (mapv #(run-snapshot eng %) runs)}
          (do (Thread/sleep 50) (recur)))))))

(defn interrupt
  "Request cancellation of run rid and wait for bounded settlement. A run
  that already finished returns its original terminal snapshot."
  [eng rid]
  (let [{:keys [handle] :as run} (run-of eng rid)]
    (if (realized? handle)
      (run-snapshot eng run)
      (do (agent/cancel! handle)
          (let [settled (not= ::pending (deref handle interrupt-settle-ms ::pending))]
            (assoc (run-snapshot eng run) :settlement (if settled "confirmed" "unconfirmed")))))))

(defn close!
  "Reject new work and settle every running turn. Returns a report."
  [eng]
  (swap! eng assoc :closed? true)
  (let [live (remove (comp realized? :handle) (vals (:runs @eng)))]
    (run! (comp agent/cancel! :handle) live)
    {:cancelled (count live)
     :unsettled (->> live
                     (remove #(not= ::pending (deref (:handle %) interrupt-settle-ms ::pending)))
                     (mapv :id))}))
