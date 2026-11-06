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
(def default-max-context-tokens 120000)

(defn- invalid [message & [data]]
  (throw (ex-info message (assoc data :clajent.mcp/invalid true))))

(defn- canonical [path] (.getCanonicalPath (io/file path)))

(defn engine
  "A new engine. Options:

  - :profiles  a map of named partial assignments (see clajent.mcp.profiles)
  - :providers  the providers assignments may use (default #{:claude :codex})
  - :roots  directories an assignment's cwd must be under (default: any)
  - :execution-options  passed to clajent.core/start!, e.g. {:binary ...}
  - :choose-provider  (fn [profile-name candidates counts] provider), picking
                      the provider for a fresh conversation when a profile
                      names several (:providers). counts maps each provider
                      to the runs this engine has admitted on it. It runs
                      outside the engine's state update and must return one
                      of candidates. Default: the fewest admitted runs, ties
                      broken at random.
  - :affinity  limits for affinity lanes (see spawn): {:max-context-tokens n
               :max-runs m}. Default 120000 tokens and no run limit."
  ([] (engine {}))
  ([{:keys [profiles providers roots execution-options choose-provider affinity]}]
   (atom {:profiles (or profiles {})
          :providers (set (or providers [:claude :codex]))
          :roots (some->> roots (mapv canonical))
          :execution-options (or execution-options {})
          :choose-provider choose-provider
          :affinity (merge {:max-context-tokens default-max-context-tokens} affinity)
          :lanes {}
          :provider-counts {}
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

(defn- resume-source
  "Where a follow-up of session sid resumes from: {:native-session-id
  :from-run :skipped-runs}. The native id is the one observed on the newest
  finished run that observed one; :from-run is that run, or \"pruned\" or
  \"imported\" when the id was kept from a forgotten run or a saved
  session. :skipped-runs are newer finished runs that observed no native id
  (a turn cancelled or failed before the provider named its session), whose
  effects are not part of the resumed conversation. nil when there is no id."
  [eng sid]
  (let [{:keys [runs]} @eng
        s (session-of eng sid)
        finished (keep (fn [rid] (when-let [r (some-> (get runs rid) :handle realized-result)] [rid r]))
                       (rseq (:runs s)))
        [skipped [[rid result]]] (split-with (fn [[_ r]] (nil? (native-session-id r))) finished)
        base (cond rid {:native-session-id (native-session-id result) :from-run rid}
                   (:native-id s) {:native-session-id (:native-id s) :from-run "pruned"}
                   (:imported s) {:native-session-id (:imported s) :from-run "imported"})]
    (when base (assoc base :skipped-runs (mapv first skipped)))))

(defn- latest-native-id
  "The native session id a follow-up of session sid resumes, if any."
  [eng sid]
  (:native-session-id (resume-source eng sid)))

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

(defn- run-snapshot [eng {:keys [id session-id handle started-at resumed affinity]}]
  (let [result (realized-result handle)
        progress (when-not result (agent/snapshot handle))]
    (cond-> {:run id
             :session session-id
             :provider (name (:provider (:config (session-of eng session-id))))
             :started-at started-at
             :state (if result "finished" "running")}
      resumed (assoc :resumed resumed)
      affinity (assoc :affinity affinity)
      (and (not resumed) (:selection (session-of eng session-id))) (assoc :selection (:selection (session-of eng session-id)))
      progress (assoc :progress (select-keys progress [:status :elapsed-ms :text :process]))
      result (assoc :outcome (outcomes (:status result))
                    :result (cond-> (select-keys result [:text :usage :context-size :cost-usd :duration-ms :error])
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
  their configuration, and the newest native session id among their
  forgotten runs (:native-id), so they can still be followed up; their run
  lists drop forgotten ids."
  [eng]
  (swap! eng
         (fn [{:keys [runs] :as st}]
           (let [finished (->> (vals runs) (filter (comp realized? :handle)) (sort-by :seq))
                 excess (- (count runs) max-retained-runs)
                 drop-ids (set (map :id (take (max 0 excess) finished)))
                 kept-id (fn [s] (or (some #(when (drop-ids %) (some-> (get runs %) :handle deref native-session-id))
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
  (some #(some-> (get-in st [:runs % :handle]) realized? not)
        (get-in st [:sessions sid :runs])))

(defn- reserve!
  "Reserve session sid for one admission, in one swap: the engine must be
  open and the session neither reserved nor busy. A follow-up's resume
  source is read under the reservation."
  [eng sid]
  (swap! eng (fn [st]
               (when (:closed? st) (invalid "engine is closed"))
               (when (or (get-in st [:sessions sid :reserved?]) (busy? st sid))
                 (invalid (str "session " sid " is busy") {:session sid ::busy true}))
               (assoc-in st [:sessions sid :reserved?] true))))

(defn- admit!
  "Start one clajent turn for session sid, reserved by `reserve!`, and
  register it. The process starts outside the swap; a failure to start
  releases the reservation. A turn registered after close! began is
  cancelled at once, since close! did not see it."
  [eng sid prompt timeout-ms resumed]
  (let [release! #(swap! eng update-in [:sessions sid] dissoc :reserved?)
        handle (try (agent/start! (request (:config (session-of eng sid)) prompt timeout-ms
                                           (:native-session-id resumed))
                                  (:execution-options @eng))
                    ;; validation errors throw here, before anything starts
                    (catch Throwable e (release!) (throw e)))
        rid (next-id! eng "run")
        run (cond-> {:id rid :seq (:counter @eng) :session-id sid :handle handle
                     :started-at (str (java.time.Instant/now))}
              resumed (assoc :resumed resumed))
        st (swap! eng #(-> %
                           (assoc-in [:runs rid] run)
                           (update-in [:sessions sid :runs] conj rid)
                           (update-in [:sessions sid] dissoc :reserved?)))]
    (when (:closed? st) (agent/cancel! handle))
    (prune! eng)
    (run-snapshot eng run)))

(defn- fewest
  "The candidate with the fewest admitted runs in counts, ties at random."
  [candidates counts]
  (let [low (apply min (map #(get counts % 0) candidates))]
    (rand-nth (filterv #(= low (get counts % 0)) candidates))))

(defn- claim!
  "Pick the provider for a fresh conversation and count it, in one swap:
  {:provider p :selection {...}} (:selection only when several were
  possible). explicit is the assignment's own provider."
  [eng profile-name explicit]
  (let [st @eng
        profile (profiles/lookup (:profiles st) profile-name)
        listed (profiles/candidates profile)
        candidates (when (and (not explicit) (< 1 (count listed)))
                     (or (seq (filterv (:providers st) listed))
                         (invalid (str "profile " (name profile-name) " names no allowed provider")
                                  {:profile profile-name :candidates listed})))
        chooser (:choose-provider st)
        chosen-outside (when (and candidates chooser)
                         (let [p (some-> (chooser (keyword profile-name) (vec candidates) (:provider-counts st)) keyword)]
                           (when-not (some #{p} candidates)
                             (invalid (str "choose-provider returned " (pr-str p) ", not one of " (vec candidates))
                                      {:profile profile-name :candidates (vec candidates)}))
                           p))
        picked (atom nil)]
    (swap! eng (fn [st]
                 (let [p (or (some-> explicit keyword) chosen-outside
                             (when candidates (fewest candidates (:provider-counts st)))
                             (first listed))]
                   (reset! picked p)
                   (cond-> st p (update-in [:provider-counts p] (fnil inc 0))))))
    (cond-> {:provider @picked}
      candidates (assoc :selection {:candidates (mapv name candidates)
                                    :reason (if chooser "choose-provider" "fewest admitted runs")}))))

(defn- unclaim! [eng provider]
  (when provider (swap! eng update-in [:provider-counts provider] (fnil dec 1))))

(defn- spawn-fresh
  "Validate and admit one assignment in a fresh conversation; see spawn.
  Returns the snapshot of its run."
  [eng {:keys [profile provider] :as assignment}]
  (let [{chosen :provider selection :selection} (claim! eng profile provider)
        resolved (try (validate-assignment
                       eng
                       (profiles/resolve-assignment (:profiles @eng) profile (dissoc assignment :profile) chosen))
                      (catch Exception e (unclaim! eng chosen) (throw e)))
        sid (next-id! eng "session")]
    (swap! eng assoc-in [:sessions sid]
           (cond-> {:id sid :config (dissoc resolved :prompt :timeout-ms) :runs []}
             selection (assoc :selection selection)))
    (try
      (reserve! eng sid)
      (admit! eng sid (:prompt resolved) (:timeout-ms resolved) nil)
      (catch Exception e
        (unclaim! eng chosen)
        (swap! eng update :sessions dissoc sid)
        (throw e)))))

(defn- annotate!
  "Record affinity on run rid and its snapshot snap."
  [eng snap affinity]
  (swap! eng assoc-in [:runs (:run snap) :affinity] affinity)
  (assoc snap :affinity affinity))

(defn- lane-key
  "A lane is one affinity key, profile and working directory."
  [{:keys [affinity profile cwd]}]
  [affinity (some-> profile name) (when (string? cwd) (canonical cwd))])

(defn- last-context
  "The context size of session sid's newest finished run: its tokens, or nil
  when the run reported none or no finished run is retained."
  [eng sid]
  (let [{:keys [runs]} @eng]
    (some (fn [rid] (when-let [r (some-> (get runs rid) :handle realized-result)]
                      (or (get-in r [:context-size :tokens]) ::unknown)))
          (rseq (:runs (session-of eng sid))))))

(defn- same-config?
  "Whether assignment, resolved on session s's provider, would configure a
  conversation the way s is configured."
  [eng s assignment]
  (try
    (= (:config s)
       (dissoc (validate-assignment
                eng
                (profiles/resolve-assignment (:profiles @eng) (:profile assignment)
                                             (dissoc assignment :profile)
                                             (:provider (:config s))))
               :prompt :timeout-ms))
    (catch Exception _ false)))

(defn- lane-decision
  "What a spawn with affinity does with lane: [:follow] or [:fresh action
  reason]."
  [eng lane assignment max-tokens]
  (let [sid (:session lane)
        s (session-of eng sid)
        max-runs (get-in @eng [:affinity :max-runs])
        tokens (when s (last-context eng sid))]
    (cond
      (nil? s) [:fresh "started" nil]
      (let [st @eng] (or (get-in st [:sessions sid :reserved?]) (busy? st sid)))
      [:fresh "parallel" (str "lane session " sid " is busy")]
      (not (same-config? eng s assignment)) [:fresh "rolled" "the assignment is configured differently"]
      (nil? (resume-source eng sid)) [:fresh "rolled" "no native session to resume"]
      (or (nil? tokens) (= ::unknown tokens)) [:fresh "rolled" "the last run reported no context size"]
      (>= tokens max-tokens) [:fresh "rolled" (str "context " tokens " tokens reached the limit of " max-tokens)]
      (and max-runs (>= (:turns lane 0) max-runs)) [:fresh "rolled" (str (:turns lane) " runs reached the limit of " max-runs)]
      :else [:follow])))

(declare follow-up)

(defn- spawn-affine
  "spawn with :affinity: continue the lane's conversation, or start one."
  [eng {:keys [affinity affinity-max-context-tokens] :as assignment}]
  (when-not (and (string? affinity) (not (str/blank? affinity)))
    (invalid "affinity must be a nonblank string"))
  (when (some? affinity-max-context-tokens)
    (when-not (pos-int? affinity-max-context-tokens)
      (invalid "affinity-max-context-tokens must be a positive integer")))
  (when (:ephemeral assignment)
    (invalid "an assignment with affinity cannot be ephemeral"))
  (let [assignment (dissoc assignment :affinity :affinity-max-context-tokens)
        key (lane-key (assoc assignment :affinity affinity))
        max-tokens (or affinity-max-context-tokens (get-in @eng [:affinity :max-context-tokens]))
        lane (get-in @eng [:lanes key])
        fresh! (fn [action reason]
                 (let [snap (spawn-fresh eng (dissoc assignment :affinity))
                       info (cond-> {:key affinity :action action}
                              reason (assoc :reason reason)
                              (and lane (= action "rolled")) (assoc :previous-session (:session lane)))]
                   (when (not= action "parallel")
                     (swap! eng assoc-in [:lanes key] {:session (:session snap) :turns 1}))
                   (annotate! eng snap info)))
        [decision action reason] (lane-decision eng lane assignment max-tokens)]
    (if (= decision :follow)
      (let [snap (try (follow-up eng (:session lane) (select-keys assignment [:prompt :timeout-ms]))
                      (catch clojure.lang.ExceptionInfo e
                        (if (::busy (ex-data e)) ::busy (throw e))))]
        (if (= ::busy snap)
          (fresh! "parallel" (str "lane session " (:session lane) " is busy"))
          (do (swap! eng update-in [:lanes key :turns] (fnil inc 0))
              (annotate! eng snap {:key affinity :action "followed"}))))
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
  size rolls."
  [eng assignment]
  (if (contains? assignment :affinity)
    (spawn-affine eng assignment)
    (spawn-fresh eng assignment)))

(defn lanes
  "The engine's affinity lanes: [{:affinity :profile :cwd :session :turns
  :context-tokens}]."
  [eng]
  (vec (for [[[affinity profile cwd] {:keys [session turns]}] (sort-by (comp str key) (:lanes @eng))]
         (let [t (last-context eng session)]
           (cond-> {:affinity affinity :session session :turns turns}
             profile (assoc :profile profile)
             cwd (assoc :cwd cwd)
             (int? t) (assoc :context-tokens t))))))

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
    (reserve! eng sid)
    (let [resumed (or (resume-source eng sid)
                      (do (swap! eng update-in [:sessions sid] dissoc :reserved?)
                          (invalid "no native session id observed for this session yet")))
          snap (admit! eng sid prompt timeout-ms resumed)]
      ;; counted once it has started, so a rejected follow-up does not skew balancing
      (swap! eng update-in [:provider-counts (:provider (:config s))] (fnil inc 0))
      snap)))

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
  "Reject new work and settle every running turn: cancel them all, then wait
  for them against one deadline of interrupt-settle-ms. Returns a report."
  [eng]
  (swap! eng assoc :closed? true)
  (let [live (remove (comp realized? :handle) (vals (:runs @eng)))
        _ (run! (comp agent/cancel! :handle) live)
        deadline (+ (System/currentTimeMillis) interrupt-settle-ms)]
    {:cancelled (count live)
     :unsettled (->> live
                     (remove #(not= ::pending (deref (:handle %) (max 0 (- deadline (System/currentTimeMillis))) ::pending)))
                     (mapv :id))}))
