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
(def cancel-poll-ms
  "How often an engine looks in the store for a cancellation request on a run it owns."
  250)
(def control-version
  "What an owner records in the store (:control) to say it carries out cancellation
  requests made by other engines; an owner without it is an older one."
  1)
(def default-max-context-tokens 120000)
(def default-launch-expiry-ms
  "How long a detached run's launch ticket is good for: a worker that has not
  claimed it by then never will."
  30000)
(def spec-version
  "The version of the execution specification a detached run is launched with."
  1)
(def queue-poll-ms
  "How often queued spawns look for a slot another engine freed."
  200)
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
(declare expire-launch!)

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
             minutes. See spawn.
  - :max-running  how many runs may be live at once,
                  {:total n :per-provider {:claude n :codex n}}, either part
                  optional and nil meaning no limit. With a store, live runs
                  are the store's running rows whose owner is alive, those of
                  every engine sharing it, counted in the store in the same
                  step that takes a place for the new run, so engines cannot
                  both take the last one; without, this engine's running
                  runs. A fresh spawn over a limit is refused (invalid),
                  naming the limit, the count and the runs holding the places,
                  or, with :queue true, queued. A follow-up to an idle
                  session counts like a spawn. Among a profile's providers one
                  with a free place is preferred. See spawn and status.
  - :launcher  (fn [spec-ref] ...), what starts a detached run's worker in a
               process of its own: it receives {:store the store's reopen
               specification, :run the run id, :token the launch ticket's},
               references only, never the prompt, and must make the
               worker call clajent.mcp.worker/run! with them. It throws when
               it knows the launch failed (the run then finishes failed); a
               return, however ambiguous, is never followed by a second
               launch. Detaching needs it and a store that can be reopened
               (see clajent.mcp.store/reopen-spec).
  - :launch-expiry-ms  how long a launched worker has to claim its run
                       (default 30000); after that the run fails and a late
                       worker does nothing."
  ([] (engine {}))
  ([{:keys [profiles providers roots default-cwd execution-options choose-provider affinity store owner health max-running
            launcher launch-expiry-ms]}]
   (let [roots (some->> roots (mapv canonical))
         limits (when max-running
                  (let [{:keys [total per-provider]} max-running]
                    (when-not (and (map? max-running)
                                   (every? #{:total :per-provider} (keys max-running))
                                   (or (nil? total) (pos-int? total))
                                   (or (nil? per-provider)
                                       (and (map? per-provider)
                                            (every? (fn [[k v]] (and (#{:claude :codex} k) (pos-int? v))) per-provider))))
                      (invalid ":max-running must be {:total n :per-provider {:claude n :codex n}}, each n a positive integer"
                               {:max-running max-running}))
                    (not-empty (cond-> {} total (assoc :total total) (seq per-provider) (assoc :per-provider per-provider)))))]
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
            :launcher launcher
            :launch-expiry-ms (or launch-expiry-ms default-launch-expiry-ms)
            :max-running limits
            :slots {}
            :unsettled {}
            :queue []
            :owner (assoc (or owner (current-owner)) :instance (str (random-uuid)) :control control-version)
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
  [eng {:keys [id session-id handle started-at resumed affinity recipe detached]} result]
  (let [progress (when-not result (agent/snapshot handle))
        s (session-of eng session-id)]
    (cond-> {:run id
             :session session-id
             :provider (name (:provider (:config s)))
             :started-at started-at
             :state (if result "finished" "running")}
      recipe (assoc :recipe recipe)
      detached (assoc :detached true)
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

(defn- lost-snapshot [{:keys [id session provider started-at affinity recipe owner detached]}]
  (cond-> {:run id :session session :provider (some-> provider name) :started-at started-at
           :state "finished" :outcome "lost"
           :result {:error {:kind :lost
                            :message (str "the process running it (pid " (:pid owner) ") exited before it finished")}}}
    recipe (assoc :recipe recipe)
    detached (assoc :detached true)
    affinity (assoc :affinity affinity)))

(defn- expired-snapshot
  "The terminal snapshot of a detached run whose worker never claimed it."
  [{:keys [id session provider started-at affinity recipe]}]
  (cond-> {:run id :session session :provider (some-> provider name) :started-at started-at
           :state "finished" :outcome "failed" :detached true
           :result {:error {:kind :launch-expired
                            :message "the detached worker did not start before its launch expired"}}}
    recipe (assoc :recipe recipe)
    affinity (assoc :affinity affinity)))

(defn- launch-expired? [{:keys [launch-expires-at]}]
  (boolean (and launch-expires-at
                (not (.isAfter (java.time.Instant/parse launch-expires-at) (java.time.Instant/now))))))

(defn expire-launch!
  "Finish detached run rid as failed when it is still starting and its launch
  ticket has expired, so that a late worker cannot run it. Returns whether it
  did. Used by reads of a stored run (inspect, wait, interrupt and runs) and by a worker that finds its ticket expired."
  [store rid]
  (when-let [r (store/run store rid)]
    (when (and (= "starting" (:state r)) (launch-expired? r))
      (store/expire-launch! store rid (expired-snapshot r)))))

(defn- stored-snapshot
  "The snapshot of a run another engine started, from its store record. A
  running record whose engine's process exited is recorded as lost."
  [eng {:keys [id session provider started-at affinity recipe owner state snapshot detached] :as r}]
  (cond
    (= "finished" state) snapshot
    (= "starting" state) (if (and (launch-expired? r) (expire-launch! (:store @eng) id))
                           (expired-snapshot r)
                           (let [now (store/run (:store @eng) id)]
                             (if (= "starting" (:state now))
                               (cond-> {:run id :session session :provider (some-> provider name)
                                        :started-at started-at :state "starting" :detached true}
                                 recipe (assoc :recipe recipe)
                                 affinity (assoc :affinity affinity))
                               (stored-snapshot eng now))))
    (alive? owner) (cond-> {:run id :session session :provider (some-> provider name)
                            :started-at started-at :state "running" :owner {:pid (:pid owner)}}
                     recipe (assoc :recipe recipe)
                     detached (assoc :detached true)
                     affinity (assoc :affinity affinity))
    :else (let [lost (lost-snapshot r)]
            (if (store/lose-run! (:store @eng) id owner lost)
              lost
              (:snapshot (store/run (:store @eng) id))))))

(defn- queued-snapshot [{:keys [id queued done]}]
  (if (realized? done)
    @done
    {:run id :state "queued" :provider (some-> (:provider queued) name)
     :queued-at (:queued-at queued) :reason (:reason queued)}))

(defn- render-cancellation
  "A cancellation request (see store/request-cancel!) as reported: who asked is
  only their pid."
  [c]
  (cond-> (select-keys c [:id :at])
    (:pid (:by c)) (assoc :by {:pid (:pid (:by c))})))

(defn- run-snapshot [eng run]
  (let [;; a queued run is read again: it may have started or been cancelled since run was read
        run (if (:queued run) (get-in @eng [:runs (:id run)] run) run)
        snap (cond
               (:stored run) (stored-snapshot eng (store/run (:store @eng) (:id run)))
               (:queued run) (queued-snapshot run)
               :else (run-snapshot* eng run (realized-result (:done run))))
        ;; the store's row is authoritative: a completion race cannot hide who asked
        asked (when (and snap (:store @eng) (not (:queued run)))
                (try (:cancellation (store/run (:store @eng) (:id run))) (catch Throwable _ nil)))]
    (cond-> snap asked (assoc :cancellation (render-cancellation asked)))))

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
  process exited. A starting detached run's reservation is neither: its
  worker has not claimed it yet, and it holds the session until it does or
  its launch expires."
  [eng {:keys [owner starting]}]
  (and (not starting)
       (or (= (:instance owner) (:instance (:owner @eng))) (not (alive? owner)))))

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

(declare pump! drop-slot!)

(def finish-retries
  "How many times a store write recording a finished run is tried."
  3)

(def finish-backoff-ms
  "The pause before the second try of such a write; each next one doubles it."
  50)

(defn- report! [_eng run what e]
  (binding [*out* *err*]
    (println (str "clajent.mcp.engine: run " (:id run) " " what ": " (ex-message e)))))

(defn- retrying
  "Call f up to finish-retries times, pausing finish-backoff-ms, then twice
  that, between tries. Returns nil when it worked, else the last exception."
  [f]
  (loop [n 1]
    (let [e (try (f) nil (catch Throwable e e))]
      (if (and e (< n finish-retries))
        (do (Thread/sleep (long (* finish-backoff-ms (bit-shift-left 1 (dec n))))) (recur (inc n)))
        e))))

(def sweep-ms
  "How often the engine retries its unsettled store work while it has any."
  3000)

(defn- settle-ledger!
  "Retry the engine's ledger of unsettled store work: slots to release and
  finished runs whose row still says running. finish-run! only touches a row
  that is still running, so a run another engine finished is left alone. An
  entry leaves the ledger only when its write succeeds."
  [eng]
  (when-let [s (:store @eng)]
    (doseq [[k {:keys [kind rid finish]}] (:unsettled @eng)]
      (when (try (if (= :slot kind) (store/release-slot! s rid) (store/finish-run! s rid finish))
                 true
                 (catch Throwable _ false))
        (swap! eng update :unsettled dissoc k)))))

(defn- daemon!
  "Start f on a daemon thread, which never keeps the process alive."
  ^Thread [nm f]
  (doto (Thread. ^Runnable f ^String nm) (.setDaemon true) (.start)))

(defn- start-sweeper!
  "Keep one daemon thread settling the ledger every sweep-ms while it is not
  empty. It stops once the engine is closed, woken by :sweep-stop rather than
  interrupted, so a write in progress is never cut off."
  [eng]
  (let [start? (atom false)
        stop (promise)]
    (swap! eng (fn [st] (if (:sweeping? st)
                          (do (reset! start? false) st)
                          (do (reset! start? true) (assoc st :sweeping? true :sweep-stop stop)))))
    (when @start?
      (swap! eng assoc :sweeper
             (daemon! "clajent-mcp-ledger-sweeper"
                      (fn []
                        (loop []
                          (when (and (not (:closed? @eng)) (= ::tick (deref stop sweep-ms ::tick)) (not (:closed? @eng)))
                            (try (settle-ledger! eng) (catch Throwable _))
                            (when (:sweeping? (swap! eng (fn [st] (if (seq (:unsettled st)) st (dissoc st :sweeping?)))))
                              (recur))))))))))

(defn- ledger-add!
  "Record store work that failed, to retry until it works: k is [:slot rid]
  or [:finish rid]."
  [eng k entry]
  (swap! eng assoc-in [:unsettled k] entry)
  (start-sweeper! eng))

(defn- lingering
  "The handle of the process a terminal result says may still be alive (a
  stop that failed), or nil when it has exited or its pid is not known."
  ^java.lang.ProcessHandle [result]
  (let [{:keys [pid alive? phase]} (get-in result [:native :process])]
    (when (and (int? pid) (or alive? (= :stop-failed phase)))
      (let [h (.orElse (java.lang.ProcessHandle/of (long pid)) nil)]
        (when (and h (.isAlive ^java.lang.ProcessHandle h)) h)))))

(defn- await-exit
  "Block until the process result says may still be alive has exited."
  [result]
  (when-let [h (lingering result)]
    (try @(.onExit h) (catch Throwable _))))

(defn- poll-cancellations!
  "One tick: one store read of the running runs, then cancel the handle of each
  live run of this engine that has a cancellation request. Only the owner
  signals its processes. Returns the run ids it cancelled."
  [eng]
  (let [s (:store @eng)
        live (into {} (comp (filter :handle) (remove (comp realized? :done)) (map (juxt :id identity)))
                   (vals (:runs @eng)))]
    (when (seq live)
      (let [asked (filter #(and (:cancellation %) (contains? live (:id %)))
                          (store/runs s {:state "running"}))]
        (doseq [r asked] (agent/cancel! (:handle (get live (:id r)))))
        (mapv :id asked)))))

(defn- start-poller!
  "Start the engine's one cancellation poller, when it has a store and none is
  running: a daemon thread that every cancel-poll-ms reads the cancellation
  requests of its live runs, until close!. A slow or failing store read delays
  only cancellation, never a run's completion."
  [eng]
  (when (:store @eng)
    (let [t (doto (Thread.
                   (fn []
                     (try
                       (loop []
                         (Thread/sleep (long cancel-poll-ms))
                         (when-not (:closed? @eng)
                           (try (poll-cancellations! eng) (catch Throwable _ nil))
                           (recur)))
                       (catch InterruptedException _ nil)))
                   "clajent-cancel-poller")
              (.setDaemon true))
          st (swap! eng #(if (or (:closed? %) (:poller %)) % (assoc % :poller t)))]
      (when (identical? t (:poller st))
        (.start t)))))

(defn- finish!
  "Wait until the run's process has exited (a result can come while a stop
  failed, and the run keeps its place until then), settle a worktree run
  (commit what it changed), record run's result (provider health, and the
  store's copy of the run), then deliver done, so none of them is behind what
  this engine reports. When the snapshot cannot be built, a minimal lost one,
  made without reading the store, is recorded. A store write that keeps
  failing goes to the engine's ledger, retried until it works."
  [eng run done result]
  (try (await-exit result) (catch Throwable _))
  (let [config (:config (session-of eng (:session-id run)))
        result (try (settle-worktree config result) (catch Throwable _ result))]
    (try
      (let [health (retrying #(record-health! eng run (:provider config) result))
            payload (when (:store @eng)
                      (try
                        {:snapshot (cond-> (run-snapshot* eng run result)
                                     (and (native-session-id result) (not (:ephemeral config)))
                                     (assoc :saved-session (descriptor config (native-session-id result))))
                         :native-id (native-session-id result)
                         :context-tokens (get-in result [:context-size :tokens])}
                        (catch Throwable e
                          (report! eng run "could not build its snapshot" e)
                          {:snapshot (lost-snapshot {:id (:id run) :session (:session-id run) :provider (:provider config)
                                                     :started-at (:started-at run) :affinity (:affinity run)
                                                     :recipe (:recipe run) :owner (:owner @eng)})})))
            finished (when payload
                       (retrying #(store/finish-run! (:store @eng) (:id run) payload)))]
        (when health (report! eng run "could not record its provider health" health))
        (when finished
          ;; its running row still counts in the store: the ledger keeps trying
          (report! eng run "could not be recorded" finished)
          (ledger-add! eng [:finish (:id run)] {:kind :finish :rid (:id run) :finish payload}))
        ;; a detached worker exits successfully only once its terminal result is committed
        (when-let [p (:persisted run)]
          (deliver p (if (and payload (not finished)) :committed :not-committed))))
      (catch Throwable e
        (when-let [p (:persisted run)] (deliver p :not-committed))
        (throw e))
      (finally
        ;; in the run itself, which may not be registered yet, and before done is delivered
        (when-let [ended (:ended run)] (reset! ended (str (java.time.Instant/now))))
        (deliver done result)))
    (try (pump! eng) (catch Throwable _))))

(defn- admit!
  "Start one clajent turn for session sid, reserved by `reserve!`, and
  register it. The process starts outside the swap; a failure to start
  releases the reservation. A turn registered after close! began is
  cancelled at once, since close! did not see it. run-meta is what the run
  records beside its session: {:affinity :recipe}, either or both nil, and
  :rid, the run id when already allocated (a place under the run limit is
  held under it). A detached worker's run also has :detached, :claimed (the
  store already has its running row, claimed under this engine's owner) and
  :persisted, a promise that finish! delivers :committed once the terminal
  result is in the store, else :not-committed."
  [eng sid prompt timeout-ms resumed {:keys [affinity recipe rid detached persisted claimed]}]
  (let [s (:store @eng)
        config (:config (session-of eng sid))
        rid (or rid (try (next-id! eng "run") (catch Throwable e (release! eng sid) (throw e))))
        handle (try (agent/start! (request config prompt timeout-ms (:native-session-id resumed))
                                  (:execution-options @eng))
                    ;; validation errors throw here, before anything starts
                    (catch Throwable e (release! eng sid) (throw e)))
        done (promise)
        run (cond-> {:id rid :seq (:counter @eng) :session-id sid :handle handle :done done
                     :ended (atom nil) :started-at (str (java.time.Instant/now))}
              resumed (assoc :resumed resumed)
              affinity (assoc :affinity affinity)
              recipe (assoc :recipe recipe)
              detached (assoc :detached true)
              persisted (assoc :persisted persisted))]
    (when (and s (not claimed))
      (try (store/put-run! s (merge (store/execution-dirs config)
                                    {:id rid :session sid :provider (:provider config) :owner (:owner @eng)
                                     :started-at (:started-at run) :affinity affinity :recipe recipe}))
           (catch Throwable e
             (agent/cancel! handle)
             ;; the caller may remove the worktree: let the process end first
             (let [settled (deref handle interrupt-settle-ms ::pending)
                   ended? (and (not= ::pending settled) (nil? (lingering settled)))]
               ;; its place is held until its process ends, whether or not the session can be released
               (when-not ended?
                 (future (try (await-exit (deref handle)) (catch Throwable _))
                         (drop-slot! eng rid)))
               (try (release! eng sid) (catch Throwable r (.addSuppressed ^Throwable e r)))
               (throw (if ended?
                        e
                        (ex-info (ex-message e) (assoc (or (ex-data e) {}) ::still-running true) e)))))))
    (future (finish! eng run done (deref handle)))
    (let [st (swap! eng #(-> %
                             (assoc-in [:runs rid] run)
                             (update :slots dissoc rid)
                             (update-in [:sessions sid :runs] conj rid)
                             (update-in [:sessions sid] dissoc :reserved?)))]
      (when (:closed? st) (agent/cancel! handle)))
    (start-poller! eng)
    (prune! eng)
    (run-snapshot eng run)))

(defn- serializable?
  "Whether x is plain data that survives being written as EDN and read back."
  [x]
  (cond (or (nil? x) (string? x) (number? x) (boolean? x) (keyword? x) (symbol? x)) true
        (map? x) (every? (fn [[k v]] (and (serializable? k) (serializable? v))) x)
        (or (vector? x) (set? x) (list? x) (seq? x)) (every? serializable? x)
        :else false))

(defn- check-detachable!
  "Refuse a detached run that cannot be launched: no store that another
  process can reopen, no launcher, or options that are not plain data."
  [eng assignment]
  (let [{:keys [store launcher execution-options closed?]} @eng]
    (when closed? (invalid "engine is closed"))
    (when-not (and store (store/reopen-spec store))
      (invalid "a detached run needs a store another process can open, such as an sqlite store"))
    (when-not (fn? launcher) (invalid "a detached run needs the engine's :launcher"))
    (when-not (serializable? execution-options)
      (invalid "a detached run needs execution-options that are plain data, without callbacks"))
    (when-not (serializable? assignment)
      (invalid "a detached run needs an assignment that is plain data, without callbacks"))))

(defn- admit-detached!
  "Record a starting ticket for session sid, reserved by `reserve!`, and
  launch its worker; the counterpart of admit! for a detached run. The
  assignment resolved so far is frozen into the execution specification, so
  a reconnect or a recipe edit cannot change it. The run is a stored
  reference in this engine, without a local handle. A launcher that throws
  settles the run failed; one that returns is never followed by a second
  launch, and nothing after it undoes the run: when the store cannot be read
  for the snapshot, one built from local data is returned. Returns the run's
  snapshot (starting)."
  [eng sid prompt timeout-ms resumed {:keys [affinity recipe rid]}]
  (let [s (:store @eng)
        {:keys [launcher launch-expiry-ms execution-options health owner]} @eng
        sess (session-of eng sid)
        config (:config sess)
        rid (or rid (try (next-id! eng "run") (catch Throwable e (release! eng sid) (throw e))))
        token (str (random-uuid))
        now (java.time.Instant/now)
        spec (cond-> {:version spec-version :run rid :session sid :config config :prompt prompt
                      :execution-options execution-options :health health}
               timeout-ms (assoc :timeout-ms timeout-ms)
               resumed (assoc :resumed resumed)
               affinity (assoc :affinity affinity)
               recipe (assoc :recipe recipe)
               (:selection sess) (assoc :selection (:selection sess)))
        row {:id rid :session sid :provider (:provider config) :owner owner :started-at (str now)
             :affinity affinity :recipe recipe}]
    (when-not (serializable? spec) (release! eng sid) (invalid "a detached run needs a resolved assignment that is plain data"))
    (try (store/put-starting! s (merge (store/execution-dirs config) row)
                              {:token token :expires-at (str (.plusMillis now (long launch-expiry-ms))) :spec spec})
         (catch Throwable e (release! eng sid) (throw e)))
    (swap! eng update-in [:sessions sid] dissoc :reserved?)
    (let [starting (cond-> {:run rid :session sid :provider (some-> (:provider config) name) :started-at (str now)
                            :state "starting" :detached true}
                     recipe (assoc :recipe recipe)
                     affinity (assoc :affinity affinity))
          ;; the snapshot to fall back on when the store cannot be read: once the launcher has
          ;; returned, the run exists and nothing here may undo it
          fallback (try (launcher {:store (store/reopen-spec s) :run rid :token token})
                        starting
                        (catch Throwable e
                          (let [snap (cond-> {:run rid :session sid :provider (some-> (:provider config) name) :started-at (str now)
                                              :state "finished" :outcome "failed" :detached true
                                              :result {:error {:kind :launch-failed
                                                               :message (str "could not launch the detached worker: " (ex-message e))}}}
                                       recipe (assoc :recipe recipe)
                                       affinity (assoc :affinity affinity))]
                            (store/fail-launch! s rid owner snap)
                            snap)))]
      (try (run-snapshot eng {:id rid :stored true})
           (catch Throwable _ fallback)))))

(defn claim-detached!
  "Claim detached run rid's launch ticket for this engine's owner: the
  execution specification, or nil when the ticket is not good (already
  claimed, expired, a different token). A claim that fails because the ticket
  expired also settles the run failed. Used by clajent.mcp.worker."
  [eng rid token]
  (let [s (:store @eng)]
    (or (store/claim-launch! s rid token (:owner @eng))
        (do (try (expire-launch! s rid) (catch Throwable _ nil)) nil))))

(defn run-detached!
  "Execute a claimed specification (see claim-detached!) in this engine, the
  way an ordinary run executes: the same core handle, cancellation polling,
  worktree settlement, health recording and terminal persistence. Blocks until
  the turn has settled and returns :committed when its terminal result is in
  the store, else :not-committed (reported on stderr; the provider is never
  run again to recover a write). A turn that could not start is recorded
  failed."
  [eng {:keys [run session config prompt timeout-ms resumed affinity recipe selection
               execution-options health version]}]
  (when-not (= spec-version version)
    (invalid (str "unknown detached specification version " (pr-str version)) {:version version}))
  (let [persisted (promise)
        s (:store @eng)]
    (swap! eng (fn [st] (-> st
                            (assoc :execution-options (or execution-options {}))
                            (update :health merge health)
                            (assoc-in [:sessions session] (cond-> {:id session :config config :runs []}
                                                            selection (assoc :selection selection))))))
    (try (when (:cancellation (store/run s run))
           ;; asked to stop before the provider started: it never does
           (throw (ex-info "cancelled before the provider started" {::cancelled-before-start true})))
         (admit! eng session prompt timeout-ms resumed
                 {:rid run :affinity affinity :recipe recipe :detached true :claimed true :persisted persisted})
         (catch Throwable e
           (let [snap (cond-> {:run run :session session :provider (some-> (:provider config) name)
                               :started-at (str (java.time.Instant/now)) :state "finished" :outcome "failed" :detached true
                               :result {:error (if (::cancelled-before-start (ex-data e))
                                                 {:kind :cancelled :message (ex-message e)}
                                                 {:kind :failed :message (ex-message e)})}}
                        (::cancelled-before-start (ex-data e)) (assoc :outcome "cancelled")
                        recipe (assoc :recipe recipe)
                        affinity (assoc :affinity affinity))
                 failed (retrying #(store/finish-run! s run {:snapshot snap}))]
             (when failed (report! eng {:id run} "could not be recorded" failed))
             (deliver persisted (if failed :not-committed :committed)))))
    @persisted))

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

(defn- local-live
  "The runs holding a place in engine state st: running ones and those
  between claim and start."
  [st]
  (concat (for [[id r] (:runs st) :when (and (:handle r) (not (realized? (:done r))))]
            {:id id :provider (:provider (:config (get-in st [:sessions (:session-id r)])))})
          (for [[id p] (:slots st)] {:id id :provider p})))

(defn- live-runs
  "Every run holding a place: [{:id :provider}], the store's with a store."
  [eng]
  (if-let [s (:store @eng)]
    (store/live-runs s alive?)
    (vec (local-live @eng))))

(defn- refuse! [provider {:keys [scope limit count ids]}]
  (invalid (str (if (= :total scope) "run limit" (str (name scope) " run limit")) " reached: "
                count " running of " limit " allowed (" (str/join ", " ids) ")")
           {:provider (name provider) :scope scope :limit limit :count count :runs ids ::over-limit true}))

(defn- take-slot!
  "Take a place under :max-running for run rid on provider, or refuse. Does
  nothing without limits."
  [eng provider rid]
  (when-let [limits (:max-running @eng)]
    (settle-ledger! eng)
    (let [over (if-let [s (:store @eng)]
                 (store/claim-slot! s rid provider (:owner @eng) limits alive?)
                 (let [r (atom nil)]
                   (swap! eng (fn [st]
                                (if-let [o (store/over-limit limits (local-live st) provider)]
                                  (do (reset! r o) st)
                                  (do (reset! r nil) (assoc-in st [:slots rid] provider)))))
                   @r))]
      (when over (refuse! provider over)))))

(defn- drop-slot!
  "Release run rid's place. A store write that fails goes to the ledger, to be
  retried, so this does not throw."
  [eng rid]
  (when rid
    (swap! eng update :slots dissoc rid)
    (when-let [s (:store @eng)]
      (try (store/release-slot! s rid)
           (catch Throwable e
             (report! eng {:id rid} "could not release its place" e)
             (ledger-add! eng [:slot rid] {:kind :slot :rid rid}))))))

(declare unclaim!)

(defn- claim!
  "Pick the provider for a fresh conversation and count it, in one swap:
  {:provider p :selection {...}} (:selection only when several were
  possible). explicit is the assignment's own provider. Providers at their
  usage limit are skipped, and capacity-marked ones used only when nothing
  else is left; an explicit or only provider at its usage limit is an
  error. With :max-running, providers with a free place are preferred, and
  a place is taken under run id rid, atomically in the store, or the claim
  is refused."
  [eng profile-name explicit & [rid]]
  (let [st @eng
        marks (active-marks eng)
        profile (profiles/lookup (:profiles st) profile-name)
        listed (profiles/candidates profile)
        candidates (when (and (not explicit) (< 1 (count listed)))
                     (or (seq (filterv (:providers st) listed))
                         (invalid (str "profile " (name profile-name) " names no allowed provider")
                                  {:profile profile-name :candidates listed})))
        limits (:max-running st)
        live (when (and limits candidates) (live-runs eng))
        roomy (fn [ps] (or (when live (seq (filter #(nil? (store/over-limit limits live %)) ps))) ps))
        pool (when candidates
               (let [usable (remove #(blocked marks %) candidates)
                     pool (or (seq (remove marks usable))
                              (seq usable)
                              (unavailable! (first candidates) (blocked marks (first candidates))))]
                 (roomy pool)))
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
    (try (take-slot! eng @picked rid)
         (catch Throwable e (unclaim! eng @picked nil e) (throw e)))
    (cond-> {:provider @picked}
      candidates (assoc :selection (cond-> {:candidates (mapv name candidates)
                                            :reason (if chosen-outside "choose-provider" "fewest admitted runs")}
                                     (seq skipped) (assoc :skipped skipped))))))

(defn- unclaim!
  "Undo claim!: uncount provider and drop the place under run id rid, unless
  e says the run may still be running (admit! drops it when it ends)."
  [eng provider rid e]
  (when provider (swap! eng update-in [:provider-counts provider] (fnil dec 1)))
  (when-not (::still-running (ex-data e)) (drop-slot! eng rid)))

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
  (let [rid (or (:rid run-meta) (when (:max-running @eng) (next-id! eng "run")))
        run-meta (cond-> run-meta rid (assoc :rid rid))
        {chosen :provider selection :selection} (claim! eng profile provider rid)
        resolved (try (validate-assignment
                       eng
                       (resolve-assignment eng assignment chosen))
                      (catch Exception e (unclaim! eng chosen rid e) (throw e)))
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
                          (catch Exception e (unclaim! eng chosen rid e) (throw e)))
        stored? (atom false)
        undo! (fn [e]
                (unclaim! eng chosen rid e)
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
      ((if (:detached run-meta) admit-detached! admit!) eng sid (:prompt resolved) (:timeout-ms resolved) nil run-meta)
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

(defn- lane-write!
  "Run lane write f after a launch was accepted. A failure is reported, never
  thrown: nothing undoes an accepted launch, and the caller must get its run."
  [snap f]
  (try (f)
       (catch Exception e (report! nil {:id (:run snap)} "lane write failed" e))))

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
                     (lane-write! snap #(lane-put! eng key {:session (:session snap) :turns 1})))
                   snap))
        [decision action reason] (lane-decision eng lane assignment max-tokens)]
    (if (= decision :follow)
      (let [snap (try (follow-up* eng (:session lane) (select-keys assignment [:prompt :timeout-ms])
                                  (assoc run-meta :affinity {:key affinity :action "followed"}))
                      (catch clojure.lang.ExceptionInfo e
                        (if (::busy (ex-data e)) ::busy (throw e))))]
        (if (= ::busy snap)
          (fresh! "parallel" (str "lane session " (:session lane) " is busy"))
          (do (lane-write! snap #(lane-bump! eng key (:session lane))) snap)))
      (fresh! action reason))))

(defn- finish-queued!
  "Finish the queued run rid without starting it: outcome and error say why.
  Returns its snapshot, or nil when rid is no longer queued (it became a real
  run, which this does not touch)."
  [eng rid outcome error]
  (let [stub (get-in @eng [:runs rid])]
    (when (and (:queued stub) (not (realized? (:done stub))))
      (let [final {:run rid :state "finished" :outcome outcome
                  :provider (some-> (:provider (:queued stub)) name)
                  :queued-at (:queued-at (:queued stub))
                  :result {:error error}}]
        (swap! eng (fn [st] (-> st
                                (assoc-in [:runs rid :final] final)
                                (update :queue (fn [q] (filterv #(not= rid %) q))))))
        (deliver (:done stub) final)
        final))))

(defn- pump!
  "Start queued spawns that now have a place, strictly oldest first: an
  entry that waits for a limit (the total, or its provider's) holds back
  every younger entry that counts against the same limit; an entry that could
  run on several providers holds every one of them, and one whose providers
  are not known holds against every limit. While younger entries for another
  provider whose limits have room may start. One at a time (under a lock), so
  an interrupt or close! of a queued run cannot meet a start."
  [eng]
  (when (seq (:queue @eng))
    (locking eng
      (loop [seen #{} held #{}]
        (when-not (:closed? @eng)
          (when-let [rid (first (remove seen (:queue @eng)))]
            (let [{:keys [queued]} (get-in @eng [:runs rid])
                  providers (:providers queued)
                  held? (or (contains? held :total)
                            (if (seq providers) (some held providers) (seq held)))
                  outcome (if held?
                            :held
                            (try (spawn-fresh eng (:assignment queued) (assoc (:run-meta queued) :rid rid))
                                 :started
                                 (catch Exception e
                                   (if (::over-limit (ex-data e))
                                     [:waiting (:scope (ex-data e))]
                                     (do (finish-queued! eng rid "failed" {:kind :failed :message (ex-message e)})
                                         :failed)))))]
              (when (= :started outcome)
                (swap! eng update :queue (fn [q] (filterv #(not= rid %) q))))
              ;; an entry that waits holds back younger ones for every provider it could use
              (recur (conj seen rid)
                     (cond
                       (#{:started :failed} outcome) held
                       (= :total (when (vector? outcome) (second outcome))) (conj held :total)
                       (seq providers) (into held providers)
                       :else (conj held :total))))))))))

(defn- start-pump!
  "Keep one thread polling the queue while it is not empty, for places other
  engines free."
  [eng]
  (let [start? (atom false)]
    (swap! eng (fn [st] (if (:pumping? st)
                          (do (reset! start? false) st)
                          (do (reset! start? true) (assoc st :pumping? true)))))
    (when @start?
      (future
        (loop []
          (Thread/sleep (long queue-poll-ms))
          (try (pump! eng) (catch Throwable _))
          (when (:pumping? (swap! eng (fn [st] (if (and (seq (:queue st)) (not (:closed? st))) st (dissoc st :pumping?)))))
            (recur)))))))

(defn- queue!
  "Add a queued stub for run rid to the end of the queue. providers are the
  ones it could run on (see queued-providers)."
  [eng rid provider providers reason assignment run-meta]
  (let [stub {:id rid :done (promise)
              :queued {:provider provider :providers providers :queued-at (str (java.time.Instant/now))
                       :reason reason :assignment assignment :run-meta run-meta}}]
    (swap! eng (fn [st]
                 (when (:closed? st) (invalid "engine is closed"))
                 (-> st
                     (assoc-in [:runs rid] (assoc stub :seq (:counter st)))
                     (update :queue conj rid))))
    (start-pump! eng)))

(defn- queued-providers
  "The providers an assignment could run on when that is known without
  choosing: its own, or its profile's (the allowed ones when it names
  several); else the empty set."
  [eng {:keys [provider profile]}]
  (if provider
    #{(keyword provider)}
    (try (let [cs (profiles/candidates (profiles/lookup (:profiles @eng) profile))]
           (set (if (= 1 (count cs)) cs (filter (:providers @eng) cs))))
         (catch Exception _ #{}))))

(defn- spawn-queued
  "spawn with :queue true: start it, or when a run limit refuses it, or older
  spawns are queued, wait in the engine for a place (behind them: see pump!)."
  [eng assignment run-meta]
  (let [rid (next-id! eng "run")]
    ;; under the pump's lock: no start frees a place between the look at the queue and the join
    (locking eng
      (if (seq (:queue @eng))
        (let [ps (queued-providers eng assignment)]
          (queue! eng rid (when (= 1 (count ps)) (first ps)) ps "waiting behind queued runs" assignment run-meta)
          (pump! eng))
        (try (spawn-fresh eng assignment (assoc run-meta :rid rid))
             (catch clojure.lang.ExceptionInfo e
               (when-not (::over-limit (ex-data e)) (throw e))
               (let [p (keyword (:provider (ex-data e)))]
                 (queue! eng rid p (conj (queued-providers eng assignment) p) (ex-message e) assignment run-meta)))))
      (run-snapshot eng (get-in @eng [:runs rid])))))

(defn- detached-meta
  "Run metadata, {:detached true} or {}, for the :detached of a spawn or
  follow-up, after checking that the run can be launched."
  [eng opts]
  (let [d (:detached opts)]
    (when-not (or (nil? d) (boolean? d)) (invalid "detached must be a boolean"))
    (if d
      (do (check-detachable! eng (dissoc opts :detached)) {:detached true})
      {})))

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
  configured or which lane it joins.

  :detached true runs the turn in a worker process of its own that outlives
  this engine and its server: the assignment is resolved and validated as for
  any spawn, frozen, recorded in the store as a run in state \"starting\" with
  a launch ticket, and handed to the engine's :launcher by reference. The
  snapshot is \"starting\" until the worker claims the run (then \"running\"),
  or the ticket expires (the engine's :launch-expiry-ms) and the run fails.
  It is run metadata like :recipe, not session configuration, and needs a
  store another process can open and a :launcher; close! leaves it alone.
  A detached run at a usage limit fails and marks its provider; it does not
  wait, and it cannot be combined with :queue (invalid).

  Run limits (the engine's :max-running): a spawn over a limit is refused
  (invalid), the message and data naming the limit, the count and the ids of
  the runs holding the places. With :queue true (a boolean, not with
  :affinity) it is accepted instead: it returns a snapshot with :state
  \"queued\" and a run id, waits in this engine, and starts when a place
  frees: it is looked for when one of this engine's runs finishes and every
  queue-poll-ms for places other engines freed. Queued spawns start strictly
  oldest first: one that waits for a limit holds back younger ones counting
  against the same limit (the total, or any provider it could use), though a
  younger one for a provider with room may start; a new :queue true spawn
  joins behind queued ones and never takes freed capacity ahead of them. A queued run can be
  waited on, inspected and interrupted (interrupt takes it out of the queue,
  finished with outcome cancelled); a queued spawn that then fails to start
  finishes failed. Queued runs are this engine's: other engines sharing the
  store do not see them. A follow-up on a busy session is rejected, never
  queued; one on an idle session counts against the limits like a spawn."
  [eng assignment]
  (let [queue? (:queue assignment)
        _ (when-not (or (nil? queue?) (boolean? queue?)) (invalid "queue must be a boolean"))
        _ (when (and queue? (:detached assignment)) (invalid "a detached assignment cannot be queued"))
        run-meta (merge (recipe-meta (:recipe assignment)) (detached-meta eng assignment))
        assignment (dissoc assignment :recipe :queue :detached)]
    (cond
      (contains? assignment :affinity)
      (do (when queue? (invalid "an assignment with affinity cannot be queued"))
          (spawn-affine eng assignment run-meta))
      queue? (spawn-queued eng assignment run-meta)
      :else (spawn-fresh eng assignment run-meta))))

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
  :since, :run, :reason and, when the provider named it, :limit-type. Each
  also has :running, the live runs on it (the store's, so every engine's,
  with a store) and :queued, the spawns this engine has queued for it."
  [eng]
  (let [marks (active-marks eng)
        running (frequencies (map :provider (live-runs eng)))
        st @eng
        queued (frequencies (keep #(:provider (:queued (get-in st [:runs %]))) (:queue st)))]
    {:providers (vec (for [p (sort (:providers @eng))
                           :let [counts {:running (get running p 0) :queued (get queued p 0)}]]
                       (merge
                        (if-let [m (get marks p)]
                          (cond-> {:provider (name p) :state (name (:kind m)) :until (:until m)
                                   :since (:since m) :run (:run m) :reason (health-reason p m)}
                            (:limit-type m) (assoc :limit-type (:limit-type m)))
                          {:provider (name p) :state "ok"})
                        counts)))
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
          rid (when (:max-running @eng)
                (try (let [rid (next-id! eng "run")]
                       (take-slot! eng (:provider (:config s)) rid)
                       rid)
                     (catch Throwable e (release! eng sid) (throw e))))
          snap (try ((if (:detached run-meta) admit-detached! admit!)
                     eng sid prompt timeout-ms resumed (cond-> run-meta rid (assoc :rid rid)))
                    (catch Throwable e
                      ;; a turn that may still be running keeps its place until it ends
                      (when-not (::still-running (ex-data e)) (drop-slot! eng rid))
                      (throw e)))]
      ;; counted once it has started, so a rejected follow-up does not skew balancing
      (swap! eng update-in [:provider-counts (:provider (:config s))] (fnil inc 0))
      snap)))

(defn follow-up
  "Start another assignment in an idle conversation: a live session id, or a
  saved-session map. Reuses the session's resolved configuration; a busy
  session is rejected, not queued. With a store, a session id this engine
  does not hold is loaded from the store. opts: :prompt, :timeout-ms, and
  :recipe as in spawn, for this run only: a follow-up made without one
  records none, whatever earlier runs recorded, and :detached as in spawn."
  [eng session opts]
  (follow-up* eng session opts (merge (recipe-meta (:recipe opts)) (detached-meta eng opts))))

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
    (loop [runs runs]
      ;; a queued run is replaced in the engine by the run it becomes
      (let [runs (mapv (fn [r] (if (:queued r) (or (get-in @eng [:runs (:id r)]) r) r)) runs)
            done (boolean (pick #(finished? eng %) runs))]
        (if (or done
                (>= (System/currentTimeMillis) deadline)
                (and cancelled? (cancelled?)))
          {:condition-met done :runs (mapv #(run-snapshot eng %) runs)}
          (do (Thread/sleep pause) (recur runs)))))))

(def default-run-limit "How many runs `runs` returns when not told." 50)
(def max-run-limit "The most runs `runs` returns." 500)

(def ^:private run-states #{"starting" "running" "finished"})

(defn- run-states-of
  "The set of store states for runs' :state, a state name, \"active\" (starting
  and running) or a collection of them; nil for any."
  [state]
  (when (some? state)
    (let [names (map #(if (or (string? %) (keyword? %)) (name %) %) (if (coll? state) state [state]))]
      (when-let [bad (first (remove #(or (run-states %) (= "active" %)) names))]
        (invalid (str "state must be starting, running, finished or active, not " (pr-str bad)) {:state bad}))
      (into #{} (mapcat #(if (= "active" %) ["starting" "running"] [%])) names))))

(defn- run-summary
  "The compact row for a run record (see store/run): no result text, saved
  session or live progress, which inspect has. It reads the session only for
  its worktree branch, never validating anything, so a run whose directory or
  worktree is gone is still listed."
  [eng {:keys [id session provider state started-at finished-at owner recipe cwd project-cwd snapshot cancellation detached]}]
  (let [branch (:branch (:worktree (:config (or (session-of eng session) (stored-session eng session)))))]
    (cond-> {:run id :session session :state state}
      provider (assoc :provider (name provider))
      recipe (assoc :recipe recipe)
      detached (assoc :detached true)
      cwd (assoc :cwd cwd)
      project-cwd (assoc :project-cwd project-cwd)
      started-at (assoc :started-at started-at)
      (:pid owner) (assoc :owner {:pid (:pid owner)})
      branch (assoc :worktree {:branch branch})
      (= "finished" state) (cond-> finished-at (assoc :finished-at finished-at)
                             (:outcome snapshot) (assoc :outcome (:outcome snapshot)))
      cancellation (assoc :cancellation (render-cancellation cancellation)))))

(defn- local-records
  "This engine's retained runs as store records, for an engine without a
  store. A queued spawn has not been admitted and is not listed."
  [eng]
  (let [st @eng]
    (for [{:keys [id session-id done ended started-at recipe queued]} (vals (:runs st))
          :when (not queued)
          :let [config (:config (session-of eng session-id))
                ;; one look at the run: done is delivered after ended is set
                result (deref done 0 ::running)
                finished? (not= ::running result)]]
      (cond-> (merge (store/execution-dirs config)
                     {:id id :session session-id :provider (:provider config) :owner (:owner st)
                      :started-at started-at :state (if finished? "finished" "running")})
        recipe (assoc :recipe recipe)
        finished? (assoc :finished-at (some-> ended deref) :snapshot {:outcome (outcomes (:status result))})))))

(defn runs
  "Compact summaries of runs, newest first, instead of full results (inspect
  has those): [{:run :session :state :provider :recipe :cwd :project-cwd
  :started-at :owner :worktree}], and for a finished run :finished-at and
  :outcome. With a store these are the runs of every engine sharing it, a
  run whose owner's process is gone is first recorded as lost, so it does not
  read as running; without one, this engine's retained runs. opts:

  - :state  \"starting\", \"running\" or \"finished\", \"active\" for the first
            two, or a collection of them; default any
  - :since  an ISO-8601 instant: runs started at or after it
  - :recipe  a recipe name
  - :cwd  a directory: runs executing in it or under it (by path components)
  - :project  a directory: runs of that project, a checkout and its worktrees
  - :all-projects  true to list every project. Without it, :project defaults
                   to the engine's :default-cwd; with neither that nor
                   :project nor :cwd, it is required.
  - :limit  how many, default 50, at most 500"
  [eng {:keys [state since recipe cwd project all-projects limit]}]
  (let [states (run-states-of state)
        since (when (some? since)
                (or (try (str (java.time.Instant/parse (str since))) (catch Exception _ nil))
                    (invalid (str "since must be an ISO-8601 instant, not " (pr-str since)) {:since since})))
        limit (cond (nil? limit) default-run-limit
                    (and (pos-int? limit) (<= limit max-run-limit)) limit
                    :else (invalid (str "limit must be an integer from 1 to " max-run-limit) {:limit limit}))
        _ (when (and all-projects project) (invalid "all-projects and project cannot both be given"))
        _ (when (and (some? recipe) (not (string? recipe))) (invalid "recipe must be a recipe name"))
        project (cond all-projects nil
                      project (canonical project)
                      (:default-cwd @eng) (canonical (:default-cwd @eng)))
        _ (when-not (or project cwd all-projects)
            (invalid "runs needs a project: the engine has no default cwd, so give project or cwd, or all-projects (all_projects in the runs tool) to list every project"))
        scope (cond-> {}
                cwd (assoc :cwd (canonical cwd))
                project (assoc :project project)
                since (assoc :since since)
                recipe (assoc :recipe recipe))
        select (cond-> (assoc scope :limit limit) states (assoc :state states))]
    (if-let [s (:store @eng)]
      (let [;; reconcile the running rows in scope first, so the state filter and
            ;; the limit see them as they are. Process checks happen here, outside
            ;; any store transaction; the store's transition is guarded.
            alive (memoize alive?)]
        (doseq [{:keys [id owner] :as r} (store/runs s (assoc scope :state "running"))
                :when (not (alive owner))]
          (store/lose-run! s id owner (lost-snapshot r)))
        ;; a starting run whose ticket expired is failed, so it does not read as starting
        (doseq [{:keys [id]} (store/runs s (assoc scope :state "starting"))]
          (expire-launch! s id))
        (mapv #(run-summary eng %) (store/runs s select)))
      (mapv #(run-summary eng %) (store/select-runs (local-records eng) select)))))

(defn- interrupt-stored [eng rid run]
  (let [s (:store @eng)
        owner (:owner (store/run s rid))]
    (when-not (:control owner)
      (invalid (str "run " rid " is running in another server (pid " (:pid owner)
                    ") that does not take cancellation requests; it needs a newer clajent")
               {:run rid}))
    (store/request-cancel! s rid (:owner @eng))
    (let [deadline (+ (System/currentTimeMillis) interrupt-settle-ms)
          settled (loop []
                    (or (finished? eng run)
                        (when (< (System/currentTimeMillis) deadline)
                          (Thread/sleep 50)
                          (recur))))]
      (assoc (run-snapshot eng run) :settlement (if settled "confirmed" "unconfirmed")))))

(defn interrupt
  "Request cancellation of run rid and wait for bounded settlement. A run
  that already finished returns its original terminal snapshot. With a store
  the request is recorded on the run, the first request being kept. This
  engine's own run is cancelled at once; another engine's, which cancels it
  itself within cancel-poll-ms, is waited on in the store. The :settlement is
  \"confirmed\" when the run was seen finished, whatever its outcome, else
  \"unconfirmed\". A run of an owner that cannot take cancellation requests
  (an older release) is refused."
  [eng rid]
  (let [queued (locking eng
                 (let [run (get-in @eng [:runs rid])]
                   (when (and (:queued run) (not (realized? (:done run))) (some #{rid} (:queue @eng)))
                     (finish-queued! eng rid "cancelled" {:kind :cancelled :message "interrupted while queued"}))))
        {:keys [handle done] :as run} (run-of eng rid)]
    (cond
      queued (assoc queued :settlement "confirmed")
      (finished? eng run) (run-snapshot eng run)
      (:stored run) (interrupt-stored eng rid run)
      :else (do (agent/cancel! handle)
                ;; after the cancel, and off this thread: a slow store write cannot delay it
                (when-let [s (:store @eng)]
                  (future (try (store/request-cancel! s rid (:owner @eng))
                               (catch Throwable t (report! eng run "could not record its cancellation request" t)))))
                (let [settled (not= ::pending (deref done interrupt-settle-ms ::pending))]
                  (assoc (run-snapshot eng run) :settlement (if settled "confirmed" "unconfirmed")))))))

(defn close!
  "Reject new work and settle every running turn: cancel them all, then wait
  for them against one deadline of interrupt-settle-ms. Then stop retrying
  unsettled store work, after one last attempt (each step bounded by
  interrupt-settle-ms). Returns a report:
  :cancelled (runs cancelled), :unsettled (runs that had not settled by the
  deadline) and :ledger (store writes still failing, each {:kind :slot or
  :finish, :run id}; those rows stay running until another engine finds
  their owner gone). The store, if any, stays open: it belongs to the caller."
  [eng]
  (swap! eng assoc :closed? true)
  (when-let [^Thread t (:poller @eng)] (.interrupt t))
  ;; under the pump's lock: an entry it started is a real run, settled below
  (locking eng
    (doseq [rid (:queue @eng)]
      (finish-queued! eng rid "cancelled" {:kind :cancelled :message "the engine closed while it was queued"})))
  (let [live (remove (comp realized? :done) (filter :handle (vals (:runs @eng))))
        _ (run! (comp agent/cancel! :handle) live)
        deadline (+ (System/currentTimeMillis) interrupt-settle-ms)
        unsettled (->> live
                       (remove #(not= ::pending (deref (:done %) (max 0 (- deadline (System/currentTimeMillis))) ::pending)))
                       (mapv :id))]
      ;; stop the sweeper, let a pass in progress finish, then try the ledger
      ;; once more; each bounded, on daemon threads, so a blocked store write
      ;; delays close! by at most interrupt-settle-ms twice and never holds the process
      (when-let [p (:sweep-stop @eng)] (deliver p ::stop))
      (when-let [^Thread t (:sweeper @eng)] (.join t (long interrupt-settle-ms)))
      (when (seq (:unsettled @eng))
        (.join (daemon! "clajent-mcp-ledger-close" #(try (settle-ledger! eng) (catch Throwable _)))
               (long interrupt-settle-ms)))
      {:cancelled (count live)
       :unsettled unsettled
       :ledger (->> (vals (:unsettled @eng))
                    (mapv (fn [{:keys [kind rid]}] {:kind kind :run rid}))
                    (sort-by :run)
                    vec)}))
