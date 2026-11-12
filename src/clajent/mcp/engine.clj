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
            [clajent.mcp.profiles :as profiles]
            [clajent.mcp.store :as store]
            [clajent.internal.worktree :as worktree]))

(def max-retained-runs 256)
(def interrupt-settle-ms 10000)
(def default-max-context-tokens 120000)
(def default-health
  "How long a provider stays marked after a usage limit with no reset time,
  and after a capacity error (rate limited or overloaded)."
  {:usage-limit-ms (* 30 60 1000) :capacity-ms (* 2 60 1000)})

(defn- invalid [message & [data]]
  (throw (ex-info message (assoc data :clajent.mcp/invalid true))))

(defn- canonical [path] (.getCanonicalPath (io/file path)))

(defn- start-instant [^java.lang.ProcessHandle h]
  (some-> (.orElse (.startInstant (.info h)) nil) str))

(defn- current-owner []
  (let [h (java.lang.ProcessHandle/current)]
    {:pid (.pid h) :started (start-instant h)}))

(defn- alive?
  "Whether owner's process may still be running. It fails safe: false only
  when the owner is certainly gone, because its pid does not exist or no
  longer runs, or the process now at that pid started at a different instant
  than the owner's :started. A process that exists but whose start instant
  cannot be read (another user's, say) counts as alive."
  [{:keys [pid started]}]
  (let [^java.lang.ProcessHandle h (when (int? pid) (.orElse (java.lang.ProcessHandle/of (long pid)) nil))]
    (boolean (and h (.isAlive h)
                  (or (nil? started)
                      (let [now (start-instant h)] (or (nil? now) (= started now))))))))

(declare ^:private canonical-dir lost-snapshot)

(defn engine
  "A new engine. Options:

  - :profiles  a map of named partial assignments (see clajent.mcp.profiles)
  - :providers  the providers assignments may use (default #{:claude :codex})
  - :roots  directories an assignment's cwd must be under (default: any)
  - :default-cwd  working directory when neither spawn nor its profile sets
                  one; with :roots, it must be under one of them
  - :execution-options  passed to clajent.core/start!, e.g. {:binary ...}
  - :choose-provider  (fn [profile-name candidates counts] provider), picking
                      the provider for a fresh conversation when a profile
                      names several (:providers). counts maps each provider
                      to the runs this engine has admitted on it. It runs
                      outside the engine's state update and must return one
                      of candidates, or nil to leave the pick to the default:
                      the fewest admitted runs, ties broken at random, chosen
                      inside the update so concurrent spawns spread out.
  - :affinity  limits for affinity lanes (see spawn): {:max-context-tokens n
               :max-runs m}. Default 120000 tokens and no run limit.
  - :store  a clajent.mcp.store/Store to keep runs, sessions and lanes in,
            shared with the other engines using it. Ids then come from the
            store; a session is held in the store while one of its turns
            runs, so it is busy for every engine; a finished run is written
            to the store before it reads as finished; inspect, wait and
            follow-up reach runs and sessions of other engines, and lanes
            are shared. A run whose engine's process exited reads as
            finished with outcome lost. Startup marks these runs finished in
            the store so later retention can forget them. Default: none, everything in memory.
  - :owner  who this engine is in the store, {:pid :started} (the process
            id and its start time, as a string). Default: this process.
  - :health  how long a provider is marked after a run on it fails with a
             usage limit that names no reset time, and after a capacity
             error: {:usage-limit-ms :capacity-ms}, default 30 and 2
             minutes. See spawn."
  ([] (engine {}))
  ([{:keys [profiles providers roots default-cwd execution-options choose-provider affinity store owner health]}]
   (let [roots (some->> roots (mapv canonical))]
     (when (and default-cwd roots)
       (try (canonical-dir roots default-cwd)
            (catch clojure.lang.ExceptionInfo e
              (invalid (str "default-cwd is not usable: " (ex-message e)) {:default-cwd default-cwd :roots roots}))))
     (when store
       (try (store/mark-lost! store alive? lost-snapshot)
            (catch Throwable e
              (binding [*out* *err*]
                (println (str "clajent.mcp.engine: could not mark lost runs: " (ex-message e)))))))
     (atom {:profiles (or profiles {})
            :store store
            :health (merge default-health health)
            :health-marks {}
            :owner (assoc (or owner (current-owner)) :instance (str (random-uuid)))
            :providers (set (or providers [:claude :codex]))
            :roots roots
            :default-cwd default-cwd
            :execution-options (or execution-options {})
            :choose-provider choose-provider
            :affinity (merge {:max-context-tokens default-max-context-tokens} affinity)
            :lanes {}
            :provider-counts {}
            :counter 0
            :runs {}
            :sessions {}
            :closed? false}))))

(defn- next-id! [eng prefix]
  (let [n (:counter (swap! eng update :counter inc))]
    (str prefix "-" (if-let [s (:store @eng)] (store/next-id! s prefix) n))))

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
    (doseq [k [:timeout-ms :idle-timeout-ms] :let [t (get a k)] :when t]
      (when-not (pos-int? t) (invalid (str (name k) " must be a positive integer"))))
    (let [w (:worktree a)]
      (when-not (or (nil? w) (boolean? w)
                    (and (map? w) (every? #{:branch :base} (keys w))
                         (every? #(and (string? %) (not (str/blank? %))) (vals w))))
        (invalid "worktree must be true, false, or a map of branch and base (nonblank strings)" {:worktree w})))
    (when-let [o (:output-schema a)]
      (when-not (map? o) (invalid "output-schema must be a JSON Schema object")))
    (assoc a :provider provider :cwd (canonical-dir (:roots @eng) (:cwd a)))))

(defn- validate-config
  "A session's stored config, checked as validate-assignment checks an
  assignment. A worktree session's directory is outside the roots, so its
  repository is checked instead, and the worktree must still exist and be a
  worktree of that repository, on the branch named, not its main checkout."
  [eng config]
  (let [wt (:worktree config)
        checked (dissoc (validate-assignment eng (cond-> (assoc config :prompt "-")
                                                   (map? wt) (assoc :cwd (:repo wt) :worktree true)))
                        :prompt :timeout-ms)]
    (if (map? wt)
      (let [dir (canonical-dir nil (:path wt))]
        (when-not (worktree/worktree-of? (:repo wt) dir (:branch wt))
          (invalid (str "worktree " dir " is not a worktree of " (:repo wt) " on branch " (:branch wt))
                   {:path dir :repo (:repo wt) :branch (:branch wt)}))
        (assoc checked :cwd dir :worktree wt))
      checked)))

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
      (:idle-timeout-ms config) (assoc :idle-timeout-ms (:idle-timeout-ms config))
      (:output-schema config) (assoc :output-schema (:output-schema config))
      native-session (assoc :session {:provider (:provider config) :id native-session})
      (seq po) (assoc :provider-options po))))

;; Snapshots

(def ^:private outcomes
  {:completed "succeeded" :failed "failed" :timed-out "timed_out" :cancelled "cancelled"})

(defn- realized-result [done] (when (realized? done) @done))

(defn- native-session-id
  "The native session observed on a finished run, if any."
  [result]
  (get-in result [:session :id]))

(defn- session-of [eng sid] (get-in @eng [:sessions sid]))

(defn- stored-session [eng sid] (some-> (:store @eng) (store/session sid)))

(defn- local-resume-source [eng sid]
  (let [{:keys [runs]} @eng
        s (session-of eng sid)
        finished (keep (fn [rid] (when-let [r (some-> (get runs rid) :done realized-result)] [rid r]))
                       (rseq (:runs s)))
        [skipped [[rid result]]] (split-with (fn [[_ r]] (nil? (native-session-id r))) finished)
        base (cond rid {:native-session-id (native-session-id result) :from-run rid}
                   (:native-id s) {:native-session-id (:native-id s) :from-run "pruned"}
                   (:imported s) {:native-session-id (:imported s) :from-run "imported"})]
    (when base (assoc base :skipped-runs (mapv first skipped)))))

(defn- resume-source
  "Where a follow-up of session sid resumes from: {:native-session-id
  :from-run :skipped-runs}. The native id is the one observed on the newest
  finished run that observed one; :from-run is that run, or \"pruned\" or
  \"imported\" when the id was kept from a forgotten run or a saved
  session. :skipped-runs are newer finished runs that observed no native id
  (a turn cancelled or failed before the provider named its session), whose
  effects are not part of the resumed conversation. nil when there is no id.
  With a store, a native id observed on a run this engine does not hold (one
  another engine ran) is the newer, since runs in a session never overlap
  and a run is in the store before it reads as finished here."
  [eng sid]
  (let [local (local-resume-source eng sid)
        {:keys [native-id native-run]} (stored-session eng sid)]
    (if (and native-id (not (get-in @eng [:runs native-run])) (not= native-run (:from-run local)))
      {:native-session-id native-id :from-run native-run :skipped-runs []}
      local)))

(defn- latest-native-id
  "The native session id a follow-up of session sid resumes, if any."
  [eng sid]
  (:native-session-id (resume-source eng sid)))

(defn- descriptor [config native]
  {:provider (name (:provider config))
   :native-session-id native
   :cwd (:cwd config)
   :config (dissoc config :provider :cwd)})

(defn saved-session
  "A serializable resume descriptor for session sid, or nil when the session
  is ephemeral or no native id has been observed yet."
  [eng sid]
  (let [s (session-of eng sid)]
    (when-let [native (and (not (:ephemeral (:config s))) (latest-native-id eng sid))]
      (descriptor (:config s) native))))

(defn- run-snapshot*
  "The snapshot of run, finished with result when result is not nil."
  [eng {:keys [id session-id handle started-at resumed affinity recipe]} result]
  (let [progress (when-not result (agent/snapshot handle))
        s (session-of eng session-id)]
    (cond-> {:run id
             :session session-id
             :provider (name (:provider (:config s)))
             :started-at started-at
             :state (if result "finished" "running")}
      recipe (assoc :recipe recipe)
      resumed (assoc :resumed resumed)
      affinity (assoc :affinity affinity)
      (and (not resumed) (:selection s)) (assoc :selection (:selection s))
      (map? (:worktree (:config s))) (assoc :worktree (or (:worktree result)
                                                         (select-keys (:worktree (:config s)) [:path :branch :base])))
      progress (assoc :progress (assoc (select-keys progress [:status :elapsed-ms :text :process])
                                       :last-event-ms (get-in progress [:progress :last-event-ms])))
      result (assoc :outcome (outcomes (:status result))
                    :result (cond-> (select-keys result [:text :usage :context-size :cost-usd :duration-ms :error])
                              (contains? result :data) (assoc :data (:data result))
                              (native-session-id result) (assoc :native-session-id (native-session-id result))
                              (get-in result [:native :process]) (assoc :process (select-keys (get-in result [:native :process])
                                                                                              [:stop-reason :stop-outcome :exit-code]))))
      result (assoc :saved-session (saved-session eng session-id)))))

(defn- lost-snapshot [{:keys [id session provider started-at affinity recipe owner]}]
  (cond-> {:run id :session session :provider (some-> provider name) :started-at started-at
           :state "finished" :outcome "lost"
           :result {:error {:kind :lost
                            :message (str "the process running it (pid " (:pid owner) ") exited before it finished")}}}
    recipe (assoc :recipe recipe)
    affinity (assoc :affinity affinity)))

(defn- stored-snapshot
  "The snapshot of a run another engine started, from its store record. A
  running record whose engine's process exited is recorded as lost."
  [eng {:keys [id session provider started-at affinity recipe owner state snapshot] :as r}]
  (cond
    (= "finished" state) snapshot
    (alive? owner) (cond-> {:run id :session session :provider (some-> provider name)
                            :started-at started-at :state "running" :owner {:pid (:pid owner)}}
                     recipe (assoc :recipe recipe)
                     affinity (assoc :affinity affinity))
    :else (let [lost (lost-snapshot r)]
            (if (store/finish-run! (:store @eng) id {:snapshot lost})
              lost
              (:snapshot (store/run (:store @eng) id))))))

(defn- run-snapshot [eng run]
  (if (:stored run)
    (stored-snapshot eng (store/run (:store @eng) (:id run)))
    (run-snapshot* eng run (realized-result (:done run)))))

(defn- run-of
  "Run rid: this engine's, or with a store another engine's, as {:id rid
  :stored true}."
  [eng rid]
  (or (get-in @eng [:runs rid])
      (when-let [s (:store @eng)] (when (store/run s rid) {:id rid :stored true}))
      (invalid (str "unknown or expired run " rid) {:run rid})))

(defn- finished?
  "Whether run (see run-of) has finished."
  [eng run]
  (if (:stored run)
    (= "finished" (:state (run-snapshot eng run)))
    (realized? (:done run))))

;; Retention

(defn- prune!
  "Forget the oldest finished runs beyond the retention bound. Sessions keep
  their configuration, and the newest native session id among their
  forgotten runs (:native-id), so they can still be followed up; their run
  lists drop forgotten ids."
  [eng]
  (swap! eng
         (fn [{:keys [runs] :as st}]
           (let [finished (->> (vals runs) (filter (comp realized? :done)) (sort-by :seq))
                 excess (- (count runs) max-retained-runs)
                 drop-ids (set (map :id (take (max 0 excess) finished)))
                 kept-id (fn [s] (or (some #(when (drop-ids %) (some-> (get runs %) :done deref native-session-id))
                                           (rseq (:runs s)))
                                     (:native-id s)))]
             (if (empty? drop-ids)
               st
               (-> st
                   (update :runs #(apply dissoc % drop-ids))
                   (update :sessions update-vals
                           (fn [s] (-> s
                                       (assoc :native-id (kept-id s))
                                       (update :runs #(vec (remove drop-ids %))))))))))))

;; The five functions

(defn- busy?
  "Whether session sid has a running turn, in engine state st."
  [st sid]
  (some #(some-> (get-in st [:runs % :done]) realized? not)
        (get-in st [:sessions sid :runs])))

(defn- stale-holder?
  "Whether a store hold on a session can be taken over by eng: it is eng's
  own (eng's memory, checked first, says the session is free) or its
  process exited."
  [eng {:keys [owner]}]
  (or (= (:instance owner) (:instance (:owner @eng))) (not (alive? owner))))

(defn- reserve!
  "Reserve session sid for one admission, in one swap: the engine must be
  open and the session neither reserved nor busy. A follow-up's resume
  source is read under the reservation."
  [eng sid]
  (swap! eng (fn [st]
               (when (:closed? st) (invalid "engine is closed"))
               (when (or (get-in st [:sessions sid :reserved?]) (busy? st sid))
                 (invalid (str "session " sid " is busy") {:session sid ::busy true}))
               (assoc-in st [:sessions sid :reserved?] true)))
  (when-let [s (:store @eng)]
    (when-let [holder (try (store/claim-session! s sid (:owner @eng) #(stale-holder? eng %))
                           (catch Throwable e (swap! eng update-in [:sessions sid] dissoc :reserved?) (throw e)))]
      (swap! eng update-in [:sessions sid] dissoc :reserved?)
      (invalid (str "session " sid " is busy in another server (pid " (get-in holder [:owner :pid]) ")")
               {:session sid ::busy true}))))

(defn- release! [eng sid]
  (swap! eng update-in [:sessions sid] dissoc :reserved?)
  (some-> (:store @eng) (store/release-session! sid (:owner @eng))))

(defn- instant [s] (java.time.Instant/parse s))

(defn- health-marks
  "Each provider's mark, {provider mark}, the store's with a store."
  [eng]
  (if-let [s (:store @eng)] (store/provider-marks s) (:health-marks @eng)))

(defn- active-marks
  "The marks still in force: {provider mark}."
  [eng]
  (let [now (java.time.Instant/now)]
    (into {} (filter (fn [[_ m]] (.isAfter (instant (:until m)) now))) (health-marks eng))))

(defn- record-health!
  "Mark provider after a run on it failed with a usage limit or a capacity
  error; clear its mark after a run that started after the mark succeeded."
  [eng {:keys [id started-at]} provider result]
  (let [{:keys [kind resets-at limit-type]} (:error result)
        now (java.time.Instant/now)
        s (:store @eng)
        {:keys [usage-limit-ms capacity-ms]} (:health @eng)]
    (cond
      (#{:usage-limit :capacity} kind)
      (let [until (or (when (and (= kind :usage-limit) resets-at (.isAfter (instant resets-at) now)) resets-at)
                      (str (.plusMillis now (if (= kind :usage-limit) usage-limit-ms capacity-ms))))
            mark (cond-> {:kind kind :until until :since (str now) :run id}
                   limit-type (assoc :limit-type limit-type))]
        (if s (store/mark-provider! s provider mark) (swap! eng assoc-in [:health-marks provider] mark)))

      (= :completed (:status result))
      (when-let [{:keys [since]} (get (health-marks eng) provider)]
        (when (.isAfter (instant started-at) (instant since))
          (if s
            (store/clear-provider! s provider since)
            (swap! eng update :health-marks
                   (fn [m] (cond-> m (= since (get-in m [provider :since])) (dissoc provider))))))))))

(def ^:private attribution-line #"(?i)^\s*co-authored-by:|^\W*generated with\b")

(defn- without-attribution
  "message without its Co-Authored-By and Generated with lines."
  [message]
  (str/trim (str/join "\n" (remove #(re-find attribution-line %) (str/split-lines message)))))

(defn- commit-message
  "The commit message for a worktree run's result: its structured
  commit_message without attribution lines, else agent: <branch>."
  [result branch]
  (let [m (get (:data result) "commit_message")
        m (when (string? m) (without-attribution m))]
    (if (str/blank? m) (str "agent: " branch) m)))

(defn- checks-failed?
  "The run's own report, in its structured result, that its checks did not pass."
  [result]
  (false? (get (:data result) "checks_passed")))

(defn- settle-worktree
  "result with :worktree, after committing a succeeded run's changes, when
  the session runs in a worktree."
  [config result]
  (if-let [wt (when (map? (:worktree config)) (:worktree config))]
    (let [failed? (checks-failed? result)
          settled (worktree/settle! wt (and (= :completed (:status result)) (not failed?))
                                    (commit-message result (:branch wt)))]
      (assoc result :worktree
             (cond-> settled
               failed? (assoc :not-committed "the run reported that its checks did not pass")
               (and (:error settled) (= :commit (:error-step settled))) (assoc :not-committed (str "git refused the commit: " (:error settled))))))
    result))

(defn- finish!
  "Settle a worktree run (commit what it changed), record run's result
  (provider health, and the store's copy of the run), then deliver done, so
  none of them is behind what this engine reports."
  [eng run done result]
  (let [config (:config (session-of eng (:session-id run)))
        result (try (settle-worktree config result) (catch Throwable _ result))]
    (try
      (record-health! eng run (:provider config) result)
      (when-let [s (:store @eng)]
        (let [snap (cond-> (run-snapshot* eng run result)
                     (and (native-session-id result) (not (:ephemeral config)))
                     (assoc :saved-session (descriptor config (native-session-id result))))]
          (store/finish-run! s (:id run) {:snapshot snap
                                          :native-id (native-session-id result)
                                          :context-tokens (get-in result [:context-size :tokens])})))
      (catch Throwable e
        (binding [*out* *err*]
          (println (str "clajent.mcp.engine: run " (:id run) " could not be recorded: " (ex-message e)))))
      (finally (deliver done result)))))

(defn- admit!
  "Start one clajent turn for session sid, reserved by `reserve!`, and
  register it. The process starts outside the swap; a failure to start
  releases the reservation. A turn registered after close! began is
  cancelled at once, since close! did not see it. run-meta is what the run
  records beside its session: {:affinity :recipe}, either or both nil."
  [eng sid prompt timeout-ms resumed {:keys [affinity recipe]}]
  (let [s (:store @eng)
        config (:config (session-of eng sid))
        rid (try (next-id! eng "run") (catch Throwable e (release! eng sid) (throw e)))
        handle (try (agent/start! (request config prompt timeout-ms (:native-session-id resumed))
                                  (:execution-options @eng))
                    ;; validation errors throw here, before anything starts
                    (catch Throwable e (release! eng sid) (throw e)))
        done (promise)
        run (cond-> {:id rid :seq (:counter @eng) :session-id sid :handle handle :done done
                     :started-at (str (java.time.Instant/now))}
              resumed (assoc :resumed resumed)
              affinity (assoc :affinity affinity)
              recipe (assoc :recipe recipe))]
    (when s
      (try (store/put-run! s {:id rid :session sid :provider (:provider config) :owner (:owner @eng)
                              :started-at (:started-at run) :affinity affinity :recipe recipe})
           (catch Throwable e
             (agent/cancel! handle)
             ;; the caller may remove the worktree: let the process end first
             (let [ended? (not= ::pending (deref handle interrupt-settle-ms ::pending))]
               (release! eng sid)
               (throw (if ended?
                        e
                        (ex-info (ex-message e) (assoc (or (ex-data e) {}) ::still-running true) e)))))))
    (future (finish! eng run done (deref handle)))
    (let [st (swap! eng #(-> %
                             (assoc-in [:runs rid] run)
                             (update-in [:sessions sid :runs] conj rid)
                             (update-in [:sessions sid] dissoc :reserved?)))]
      (when (:closed? st) (agent/cancel! handle)))
    (prune! eng)
    (run-snapshot eng run)))

(defn- fewest
  "The candidate with the fewest admitted runs in counts, ties at random."
  [candidates counts]
  (let [low (apply min (map #(get counts % 0) candidates))]
    (rand-nth (filterv #(= low (get counts % 0)) candidates))))

(defn- health-reason [provider {:keys [kind until]}]
  (str (name provider) (if (= kind :usage-limit) " is at its usage limit" " is rate limited or overloaded")
       " until " until))

(defn- blocked
  "provider's mark when it is at its usage limit, else nil."
  [marks provider]
  (let [m (get marks (keyword provider))] (when (= :usage-limit (:kind m)) m)))

(defn- unavailable! [provider mark]
  (invalid (health-reason provider mark)
           {:provider (name provider) :health mark ::unavailable true}))

(defn- claim!
  "Pick the provider for a fresh conversation and count it, in one swap:
  {:provider p :selection {...}} (:selection only when several were
  possible). explicit is the assignment's own provider. Providers at their
  usage limit are skipped, and capacity-marked ones used only when nothing
  else is left; an explicit or only provider at its usage limit is an
  error."
  [eng profile-name explicit]
  (let [st @eng
        marks (active-marks eng)
        profile (profiles/lookup (:profiles st) profile-name)
        listed (profiles/candidates profile)
        candidates (when (and (not explicit) (< 1 (count listed)))
                     (or (seq (filterv (:providers st) listed))
                         (invalid (str "profile " (name profile-name) " names no allowed provider")
                                  {:profile profile-name :candidates listed})))
        pool (when candidates
               (let [usable (remove #(blocked marks %) candidates)]
                 (or (seq (remove marks usable))
                     (seq usable)
                     (unavailable! (first candidates) (blocked marks (first candidates))))))
        skipped (into {} (for [p candidates :when (not (some #{p} pool))]
                           [(name p) (health-reason p (get marks p))]))
        chooser (:choose-provider st)
        chosen-outside (when (and pool chooser)
                         (let [p (some-> (chooser (keyword profile-name) (vec pool) (:provider-counts st)) keyword)]
                           (when-not (or (nil? p) (some #{p} pool))
                             (invalid (str "choose-provider returned " (pr-str p) ", not one of " (vec pool))
                                      {:profile profile-name :candidates (vec pool)}))
                           p))
        single (when-not pool (or (some-> explicit keyword) (first listed)))
        picked (atom nil)]
    (when-let [m (and single (blocked marks single))] (unavailable! single m))
    (swap! eng (fn [st]
                 (let [p (or single chosen-outside (when pool (fewest pool (:provider-counts st))))]
                   (reset! picked p)
                   (cond-> st p (update-in [:provider-counts p] (fnil inc 0))))))
    (cond-> {:provider @picked}
      candidates (assoc :selection (cond-> {:candidates (mapv name candidates)
                                            :reason (if chosen-outside "choose-provider" "fewest admitted runs")}
                                     (seq skipped) (assoc :skipped skipped))))))

(defn- unclaim! [eng provider]
  (when provider (swap! eng update-in [:provider-counts provider] (fnil dec 1))))

(defn- recipe-meta
  "Run metadata, {:recipe recipe} or {}, for the :recipe of a spawn or
  follow-up: nil, or {:name :target}, :name a nonblank string and :target,
  when present, one."
  [recipe]
  (cond
    (nil? recipe) {}
    (not (and (map? recipe)
              (string? (:name recipe)) (not (str/blank? (:name recipe)))
              (or (nil? (:target recipe)) (and (string? (:target recipe)) (not (str/blank? (:target recipe)))))
              (empty? (dissoc recipe :name :target))))
    (invalid "recipe must be {:name :target}, :name a nonblank string and :target, when given, one" {:recipe recipe})
    :else {:recipe (into {} (remove (comp nil? val)) recipe)}))

(defn- resolve-assignment [eng assignment provider]
  (let [a (profiles/resolve-assignment (:profiles @eng) (:profile assignment)
                                      (dissoc assignment :profile) provider)]
    (cond-> a
      (and (or (nil? (:cwd a)) (and (string? (:cwd a)) (str/blank? (:cwd a))))
           (:default-cwd @eng)) (assoc :cwd (:default-cwd @eng)))))

(defn- spawn-fresh
  "Validate and admit one assignment in a fresh conversation; see spawn.
  Returns the snapshot of its run. run-meta: see admit!."
  [eng {:keys [profile provider] :as assignment} run-meta]
  (when (and (false? (:worktree assignment)) (:worktree (profiles/lookup (:profiles @eng) profile)))
    (invalid (str "profile " (name profile) " runs in a worktree; an assignment cannot turn that off")
             {:profile profile}))
  (let [{chosen :provider selection :selection} (claim! eng profile provider)
        resolved (try (validate-assignment
                       eng
                       (resolve-assignment eng assignment chosen))
                      (catch Exception e (unclaim! eng chosen) (throw e)))
        config (dissoc resolved :prompt :timeout-ms)
        made (atom nil)
        [sid config] (try (let [sid (next-id! eng "session")
                                w (:worktree config)
                                config (if w
                                         (let [wt (worktree/create! {:cwd (:cwd config)
                                                                     :branch (or (:branch w) (str "agent/" sid))
                                                                     :base (:base w)})]
                                           (reset! made wt)
                                           (assoc config :cwd (:path wt) :worktree wt))
                                         (dissoc config :worktree))]
                            [sid config])
                          (catch Exception e (unclaim! eng chosen) (throw e)))
        stored? (atom false)
        undo! (fn [e]
                (unclaim! eng chosen)
                (swap! eng update :sessions dissoc sid)
                (when (and @stored? (:store @eng))
                  (try (store/delete-session! (:store @eng) sid) (catch Exception _)))
                (throw (if-let [wt @made]
                         (if (::still-running (ex-data e))
                           (ex-info (str (ex-message e) "; kept the worktree " (:path wt) " and branch "
                                         (:branch wt) " because the turn had not stopped")
                                    (ex-data e) e)
                           (try (worktree/remove! wt) e
                                (catch Exception r
                                  (ex-info (str (ex-message e) "; " (ex-message r)) (or (ex-data e) {}) e))))
                         e)))]
    (try
      (some-> (:store @eng) (store/put-session! {:id sid :config config}))
      (reset! stored? true)
      (swap! eng assoc-in [:sessions sid]
             (cond-> {:id sid :config config :runs []}
               selection (assoc :selection selection)))
      (reserve! eng sid)
      (admit! eng sid (:prompt resolved) (:timeout-ms resolved) nil run-meta)
      (catch Exception e (undo! e)))))

(defn- lane-key
  "A lane is one affinity key, profile and working directory."
  [{:keys [affinity profile cwd]}]
  [affinity (some-> profile name) (when (string? cwd) (canonical cwd))])

(defn- lane-get [eng k]
  (if-let [s (:store @eng)] (store/lane s k) (get-in @eng [:lanes k])))

(defn- lane-put! [eng k lane]
  (if-let [s (:store @eng)] (store/put-lane! s k lane) (swap! eng assoc-in [:lanes k] lane)))

(defn- lane-bump! [eng k sid]
  (if-let [s (:store @eng)]
    (store/bump-lane! s k sid)
    (swap! eng update-in [:lanes k :turns] (fnil inc 0))))

(defn- last-context
  "The context size of session sid's newest finished run: its tokens,
  ::unknown when the run reported none, or nil when no finished run is
  known."
  [eng sid]
  (if-let [row (stored-session eng sid)]
    (when (:last-run row) (or (:context-tokens row) ::unknown))
    (let [{:keys [runs]} @eng]
      (some (fn [rid] (when-let [r (some-> (get runs rid) :done realized-result)]
                        (or (get-in r [:context-size :tokens]) ::unknown)))
            (rseq (:runs (session-of eng sid)))))))

(defn- held-elsewhere?
  "Whether another engine, still running, holds session sid in the store."
  [eng sid]
  (when-let [h (:holder (stored-session eng sid))]
    (not (stale-holder? eng h))))

(defn- load-stored!
  "Session sid from the store into this engine, under its roots and
  providers. Returns sid, or nil when the store has no such session."
  [eng sid]
  (when-let [{:keys [config]} (stored-session eng sid)]
    (let [config (validate-config eng config)]
      (swap! eng update-in [:sessions sid] #(or % {:id sid :config config :runs []}))
      sid)))

(defn- same-config?
  "Whether assignment, resolved on session s's provider, would configure a
  conversation the way s is configured."
  [eng s assignment]
  (try
    (= (:config s)
       (dissoc (validate-assignment
                eng
                (resolve-assignment eng assignment (:provider (:config s))))
               :prompt :timeout-ms))
    (catch Exception _ false)))

(defn- lane-decision
  "What a spawn with affinity does with lane: [:follow] or [:fresh action
  reason]."
  [eng lane assignment max-tokens]
  (let [sid (:session lane)
        s (when sid (or (session-of eng sid)
                        (try (some->> (load-stored! eng sid) (session-of eng)) (catch Exception _ nil))))
        max-runs (get-in @eng [:affinity :max-runs])
        tokens (when s (last-context eng sid))]
    (cond
      (nil? lane) [:fresh "started" nil]
      (nil? s) [:fresh "rolled" (str "lane session " sid " could not be loaded")]
      (let [st @eng] (or (get-in st [:sessions sid :reserved?]) (busy? st sid) (held-elsewhere? eng sid)))
      [:fresh "parallel" (str "lane session " sid " is busy")]
      (blocked (active-marks eng) (:provider (:config s)))
      [:fresh "rolled" (health-reason (:provider (:config s)) (blocked (active-marks eng) (:provider (:config s))))]
      (not (same-config? eng s assignment)) [:fresh "rolled" "the assignment is configured differently"]
      (nil? (resume-source eng sid)) [:fresh "rolled" "no native session to resume"]
      (or (nil? tokens) (= ::unknown tokens)) [:fresh "rolled" "the last run reported no context size"]
      (>= tokens max-tokens) [:fresh "rolled" (str "context " tokens " tokens reached the limit of " max-tokens)]
      (and max-runs (>= (:turns lane 0) max-runs)) [:fresh "rolled" (str (:turns lane) " runs reached the limit of " max-runs)]
      :else [:follow])))

(declare follow-up*)

(defn- spawn-affine
  "spawn with :affinity: continue the lane's conversation, or start one.
  run-meta: see admit!; its :affinity is set here."
  [eng {:keys [affinity affinity-max-context-tokens] :as assignment} run-meta]
  (when-not (and (string? affinity) (not (str/blank? affinity)))
    (invalid "affinity must be a nonblank string"))
  (when (some? affinity-max-context-tokens)
    (when-not (pos-int? affinity-max-context-tokens)
      (invalid "affinity-max-context-tokens must be a positive integer")))
  (when (:ephemeral assignment)
    (invalid "an assignment with affinity cannot be ephemeral"))
  (when (or (:worktree assignment)
            (and (not (false? (:worktree assignment)))
                 (:worktree (profiles/lookup (:profiles @eng) (:profile assignment)))))
    (invalid "an assignment with affinity cannot run in a worktree; follow up its session instead"))
  (let [assignment (dissoc assignment :affinity :affinity-max-context-tokens)
        key (lane-key (assoc assignment :affinity affinity))
        max-tokens (or affinity-max-context-tokens (get-in @eng [:affinity :max-context-tokens]))
        lane (lane-get eng key)
        fresh! (fn [action reason]
                 (let [info (cond-> {:key affinity :action action}
                              reason (assoc :reason reason)
                              (and lane (= action "rolled")) (assoc :previous-session (:session lane)))
                       snap (spawn-fresh eng assignment (assoc run-meta :affinity info))]
                   (when (not= action "parallel")
                     (lane-put! eng key {:session (:session snap) :turns 1}))
                   snap))
        [decision action reason] (lane-decision eng lane assignment max-tokens)]
    (if (= decision :follow)
      (let [snap (try (follow-up* eng (:session lane) (select-keys assignment [:prompt :timeout-ms])
                                  (assoc run-meta :affinity {:key affinity :action "followed"}))
                      (catch clojure.lang.ExceptionInfo e
                        (if (::busy (ex-data e)) ::busy (throw e))))]
        (if (= ::busy snap)
          (fresh! "parallel" (str "lane session " (:session lane) " is busy"))
          (do (lane-bump! eng key (:session lane)) snap)))
      (fresh! action reason))))

(defn spawn
  "Validate and admit one assignment in a fresh conversation. With
  :profile, that profile's fields are defaults under the explicit ones. A
  profile naming several providers (:providers) has one picked per
  conversation (see engine's :choose-provider); an explicit :provider always
  wins and never falls back.

  With :affinity, a nonblank string, spawns with the same affinity, profile
  and cwd share a lane: one conversation they continue while it is idle,
  configured the same way (the assignment resolved on the lane's provider),
  and under the limits: its last run's context size below
  :affinity-max-context-tokens (default: the engine's :affinity
  :max-context-tokens), and, when the engine sets :max-runs, fewer runs.
  Otherwise a fresh conversation starts and becomes the lane (rolled), except
  when the lane is busy: then it runs alongside and the lane stays
  (parallel). The snapshot's :affinity has :key, :action (started, followed,
  rolled or parallel) and :reason. A lane whose last run reported no context
  size rolls.

  Provider health: a run that fails with a usage limit marks its provider
  until the limit resets (the engine's :health :usage-limit-ms when the
  provider names no reset time); one that fails with a capacity error (rate
  limited, overloaded) marks it for :health :capacity-ms. A later run that
  succeeds on it clears the mark. Among a profile's providers, one at its
  usage limit is skipped and a capacity-marked one used only when nothing
  else is left; :selection :skipped says why. An explicit provider, a
  profile's only provider, or a follow-up or lane on a provider at its usage
  limit is an error (a lane rolls instead), naming the reset time. See
  status.

  With :worktree (true, or {:branch :base}), the conversation runs in a new
  git worktree of the repository :cwd is in, at REPO.worktrees/<branch>
  beside its main checkout (a / in the branch becomes -), on a new branch
  (default agent/<session id>) from :base (default HEAD of :cwd). An
  existing branch or directory is an error. Follow-ups run there too. When
  a run succeeds and the worktree has changes, they are all committed, as
  the repository's configured user, with the result's structured
  commit_message (see :output-schema) without Co-Authored-By or Generated
  with lines, else agent: <branch>. A run that does not succeed, or whose
  structured result has checks_passed false, leaves them uncommitted. The
  snapshot's :worktree has :path, :branch, :base and, once finished, :commit
  (this run's, or nil), :commits (the branch's since its base), :dirty,
  :not-committed when checks_passed held the commit back or git refused it
  (a hook, signing, no identity, or past its 60s deadline) and, when git
  failed, :error. A spawn that fails after its worktree is made removes the
  worktree and its branch. A saved session's worktree must be a worktree of
  its repository, on its branch.
  Worktrees are kept. An assignment cannot set :worktree false when its
  profile sets it, nor combine it with :affinity.

  :output-schema, a JSON Schema map, asks for a structured final answer, in
  the result's :data.

  :recipe, {:name :target}, names the recipe that made the assignment (see
  clajent.mcp.recipe/start!). It is recorded on the run and its snapshot
  only, not the session, so it does not change how the conversation is
  configured or which lane it joins."
  [eng assignment]
  (let [run-meta (recipe-meta (:recipe assignment))
        assignment (dissoc assignment :recipe)]
    (if (contains? assignment :affinity)
      (spawn-affine eng assignment run-meta)
      (spawn-fresh eng assignment run-meta))))

(defn lanes
  "The engine's affinity lanes, the store's with a store: [{:affinity
  :profile :cwd :session :turns :context-tokens}]."
  [eng]
  (let [all (if-let [s (:store @eng)] (store/lanes s) (:lanes @eng))]
    (vec (for [[[affinity profile cwd] {:keys [session turns]}] (sort-by (comp str key) all)]
           (let [t (last-context eng session)]
             (cond-> {:affinity affinity :session session :turns turns}
               profile (assoc :profile profile)
               cwd (assoc :cwd cwd)
               (int? t) (assoc :context-tokens t)))))))

(defn status
  "What needs attention: {:providers [...] :lanes (lanes eng)}. Each
  allowed provider is {:provider :state}, :state \"ok\", or \"usage-limit\"
  or \"capacity\" while a mark from a failed run is in force, with :until,
  :since, :run, :reason and, when the provider named it, :limit-type."
  [eng]
  (let [marks (active-marks eng)]
    {:providers (vec (for [p (sort (:providers @eng))]
                       (if-let [m (get marks p)]
                         (cond-> {:provider (name p) :state (name (:kind m)) :until (:until m)
                                  :since (:since m) :run (:run m) :reason (health-reason p m)}
                           (:limit-type m) (assoc :limit-type (:limit-type m)))
                         {:provider (name p) :state "ok"})))
     :lanes (lanes eng)}))

(defn- import-saved!
  "Validate a saved descriptor and its follow-up before recording a session."
  [eng {:keys [provider native-session-id cwd config]} prompt timeout-ms]
  (when-not (and (string? native-session-id) (not (str/blank? native-session-id)))
    (invalid "a saved session needs native-session-id"))
  (let [config (validate-config eng (assoc (or config {}) :provider provider :cwd cwd))
        _ (when (:ephemeral config) (invalid "session is ephemeral and cannot be resumed"))
        _ (when (:closed? @eng) (invalid "engine is closed"))
        _ (when-let [m (blocked (active-marks eng) (:provider config))]
            (unavailable! (:provider config) m))
        _ (agent/plan (request config prompt timeout-ms native-session-id) (:execution-options @eng))
        sid (next-id! eng "session")]
    (some-> (:store @eng) (store/put-session! {:id sid :config config}))
    (swap! eng assoc-in [:sessions sid]
           {:id sid :config config :runs [] :imported native-session-id})
    sid))

(defn- follow-up*
  "follow-up; run-meta: see admit!."
  [eng session {:keys [prompt timeout-ms]} run-meta]
  (when-not (and (string? prompt) (not (str/blank? prompt)))
    (invalid "prompt must be a nonblank string"))
  (let [sid (if (map? session)
              (import-saved! eng session prompt timeout-ms)
              (or (:id (session-of eng session))
                  (load-stored! eng session)
                  (invalid (str "unknown session " session))))
        s (session-of eng sid)]
    (when (:ephemeral (:config s)) (invalid "session is ephemeral and cannot be resumed"))
    (when-let [m (blocked (active-marks eng) (:provider (:config s)))]
      (unavailable! (:provider (:config s)) m))
    (reserve! eng sid)
    (let [resumed (or (resume-source eng sid)
                      (do (release! eng sid)
                          (invalid "no native session id observed for this session yet")))
          snap (admit! eng sid prompt timeout-ms resumed run-meta)]
      ;; counted once it has started, so a rejected follow-up does not skew balancing
      (swap! eng update-in [:provider-counts (:provider (:config s))] (fnil inc 0))
      snap)))

(defn follow-up
  "Start another assignment in an idle conversation: a live session id, or a
  saved-session map. Reuses the session's resolved configuration; a busy
  session is rejected, not queued. With a store, a session id this engine
  does not hold is loaded from the store. opts: :prompt, :timeout-ms, and
  :recipe as in spawn, for this run only: a follow-up made without one
  records none, whatever earlier runs recorded."
  [eng session opts]
  (follow-up* eng session opts (recipe-meta (:recipe opts))))

(defn inspect
  "A non-consuming snapshot of run rid."
  [eng rid]
  (run-snapshot eng (run-of eng rid)))

(defn wait
  "Wait on a nonempty set of runs. :until :any or :all (default :all);
  :timeout-ms bounds the wait, not the runs. :cancelled? is polled so a
  cancelled MCP request stops waiting without touching the runs. Runs of
  other engines, read from the store, are polled there."
  [eng rids {:keys [until timeout-ms cancelled?] :or {until :all timeout-ms 30000}}]
  (when (empty? rids) (invalid "wait needs at least one run"))
  (let [runs (mapv #(run-of eng %) rids)
        pick (case (keyword until)
               :any some
               :all every?
               (invalid "until must be any or all"))
        pause (if (some :stored runs) 250 50)
        deadline (+ (System/currentTimeMillis) timeout-ms)]
    (loop []
      (let [done (boolean (pick #(finished? eng %) runs))]
        (if (or done
                (>= (System/currentTimeMillis) deadline)
                (and cancelled? (cancelled?)))
          {:condition-met done :runs (mapv #(run-snapshot eng %) runs)}
          (do (Thread/sleep pause) (recur)))))))

(defn interrupt
  "Request cancellation of run rid and wait for bounded settlement. A run
  that already finished returns its original terminal snapshot. A run
  another engine is running cannot be interrupted here."
  [eng rid]
  (let [{:keys [handle done] :as run} (run-of eng rid)]
    (cond
      (finished? eng run) (run-snapshot eng run)
      (:stored run) (invalid (str "run " rid " is running in another server (pid "
                                  (get-in (run-snapshot eng run) [:owner :pid]) ")")
                             {:run rid})
      :else (do (agent/cancel! handle)
                (let [settled (not= ::pending (deref done interrupt-settle-ms ::pending))]
                  (assoc (run-snapshot eng run) :settlement (if settled "confirmed" "unconfirmed")))))))

(defn close!
  "Reject new work and settle every running turn: cancel them all, then wait
  for them against one deadline of interrupt-settle-ms. Returns a report.
  The store, if any, stays open: it belongs to the caller."
  [eng]
  (swap! eng assoc :closed? true)
  (let [live (remove (comp realized? :done) (vals (:runs @eng)))
        _ (run! (comp agent/cancel! :handle) live)
        deadline (+ (System/currentTimeMillis) interrupt-settle-ms)]
    {:cancelled (count live)
     :unsettled (->> live
                     (remove #(not= ::pending (deref (:done %) (max 0 (- deadline (System/currentTimeMillis))) ::pending)))
                     (mapv :id))}))
