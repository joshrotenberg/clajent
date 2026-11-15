(ns clajent.mcp.store
  "Where a delegation engine keeps runs, sessions and affinity lanes beyond
  its own memory (see clajent.mcp.engine/engine's :store). Engines sharing a
  store share ids, sessions, finished runs and lanes, and see each other's
  sessions as busy.

  `memory` keeps them in an atom, for engines in one process; `sqlite` keeps
  them in a file through pod-sqlite, for engines in several processes.
  Values are plain data; the SQLite store writes them as EDN text."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clajent.internal.sqlite :as sqlite]))

(def session-grace
  "How long a new session is kept by retention though it has no run yet."
  (java.time.Duration/ofHours 1))

(defn- young?
  "Whether a session created at created-at (nil: before it was recorded) is
  within session-grace of now."
  [created-at]
  (boolean (and created-at
                (.isAfter (java.time.Instant/parse created-at)
                          (.minus (java.time.Instant/now) session-grace)))))

(defn over-limit
  "Whether one more run on provider would pass limits, {:total n
  :per-provider {provider n}}, given live, [{:id :provider}]: nil when it
  would not, else {:scope :total or the provider, :limit n, :count c, :ids
  [the run ids holding the places]}."
  [{:keys [total per-provider]} live provider]
  (let [full (fn [scope limit held]
               (when (and limit (>= (count held) limit))
                 {:scope scope :limit limit :count (count held) :ids (vec (sort (map :id held)))}))]
    (or (full :total total live)
        (full provider (get per-provider provider) (filter #(= provider (:provider %)) live)))))

;; Listing runs

(defn execution-dirs
  "Where a run of a session with config executes and the project it belongs
  to, {:cwd :project-cwd}, either missing when unknown. A worktree session
  executes in its worktree, and its project is the repository it was made
  from, so a checkout's runs include those in its worktrees."
  [config]
  (let [cwd (:cwd config)
        repo (when (map? (:worktree config)) (:repo (:worktree config)))
        project (if (string? repo) repo cwd)]
    (cond-> {}
      (string? cwd) (assoc :cwd cwd)
      (string? project) (assoc :project-cwd project))))

(defn- dir-prefix
  "[dir prefix]: dir without trailing slashes, and what a path under it
  starts with, so that /a/b holds /a/b and /a/b/c but not /a/bc."
  [dir]
  (let [d (str/replace dir #"(?<=.)/+$" "")]
    [d (if (= "/" d) "/" (str d "/"))]))

(defn under?
  "Whether path is dir or inside it, by path components."
  [dir path]
  (and (string? dir) (string? path)
       (let [[d prefix] (dir-prefix dir)]
         (or (= path d) (str/starts-with? path prefix)))))

(defn- instant
  "x, an Instant or an ISO-8601 string, as an Instant; nil when it is neither
  or does not parse."
  [x]
  (cond (instance? java.time.Instant x) x
        (string? x) (try (java.time.Instant/parse x) (catch Exception _ nil))))

(defn- run-number [id]
  (or (some-> (re-find #"(\d+)$" (str id)) second parse-long) 0))

(defn- newer
  "Comparator: the later started run first, then the higher run number, then
  the higher id. Starts compare as instants, not text, and a run without a
  readable start comes last."
  [a b]
  (let [ta (instant (:started-at a)) tb (instant (:started-at b))
        c (cond (and ta tb) (compare tb ta) ta -1 tb 1 :else 0)
        c (if (zero? c) (compare (run-number (:id b)) (run-number (:id a))) c)]
    (if (zero? c) (compare (str (:id b)) (str (:id a))) c)))

(defn- states-of [state]
  (when (some? state) (set (if (string? state) [state] state))))

(defn- since-ok? [since r]
  (or (nil? since)
      (when-let [t (instant (:started-at r))] (not (.isBefore t since)))))

(defn- limited [limit rs] (if limit (take limit rs) rs))

(defn select-runs
  "The runs among rows, maps with :id :state :started-at :cwd :project-cwd
  and :recipe, that pass the filters of `runs`, newest first."
  [rows {:keys [state cwd project since recipe limit]}]
  (let [states (states-of state)
        since (some-> since instant)]
    (vec (limited limit
                  (sort newer
                        (filter (fn [r] (and (or (nil? states) (contains? states (:state r)))
                                             (or (nil? cwd) (under? cwd (:cwd r)))
                                             (or (nil? project) (under? project (:project-cwd r)))
                                             (or (nil? recipe) (= recipe (:name (:recipe r))))
                                             (since-ok? since r)))
                                rows))))))

(defprotocol Store
  (next-id! [s kind] "The next number for kind (\"run\", \"session\"), never given out before by this store.")
  (put-session! [s session] "Record a new session, {:id :config}, and :created-at, an ISO-8601 instant, default now.")
  (delete-session! [s sid] "Forget session sid, which has no runs; nothing when unknown.")
  (session [s sid] "Session sid: {:id :config :created-at :native-id :native-run :last-run :context-tokens :holder}, or nil. :native-id is the newest native session id observed, on :native-run; :last-run is the newest finished run and :context-tokens its context size, nil when it reported none; :holder is {:owner :run} while an engine holds the session.")
  (claim-session! [s sid owner stale?] "Hold session sid for owner. nil when held; otherwise the current holder, which another engine keeps. A holder for which (stale? holder) is true is replaced.")
  (release-session! [s sid owner] "Drop owner's hold on sid, if it has one.")
  (put-starting! [s run ticket] "Record a run that a detached worker will start, {:id :session :provider :owner :started-at :affinity :recipe :cwd :project-cwd}, :owner the launching process, in state \"starting\" with its launch ticket {:token :expires-at :spec}, :spec the versioned EDN execution specification, atomically with the session reservation: the session must be held by :owner (see claim-session!), and the hold becomes the run's, marked :starting so that no engine, the launcher's own included, takes it over. Drops the slot with the run's id, if claim-slot! made one. The run counts as live until it is claimed or expires. Not exposed: the ticket.")
  (claim-launch! [s rid token owner] "Atomically move starting run rid to running under owner, the worker's identity, only if token is its ticket's and the ticket has not expired; the session's hold becomes owner's. Returns the execution specification, or nil when the run is not starting (a duplicate claim, a finished run), the token differs or the ticket expired. A starting run is claimed once. A run with a cancellation request already recorded is not claimed: it finishes cancelled in the same atomic step (nil returned), and no worker starts a provider for it.")
  (expire-launch! [s rid snapshot] "Finish starting run rid as failed with snapshot, only if its ticket has expired (so a late worker cannot claim it), dropping the session's hold. Returns whether it did.")
  (fail-launch! [s rid owner snapshot] "Finish starting run rid as failed with snapshot, only if it is starting and owner launched it: for a launch known to have failed. Drops the session's hold. Returns whether it did.")
  (reopen-spec [s] "What another process needs to open this store, {:store :sqlite :db :pod} with an absolute :db, or nil when the store cannot be reopened (memory). See reopen.")
  (put-run! [s run] "Record a started run, {:id :session :provider :owner :started-at :affinity :recipe :cwd :project-cwd}; it becomes the run holding its session. :cwd and :project-cwd are where it executes and its project (see execution-dirs); listing filters on them. Drops the slot with the run's id, if claim-slot! made one.")
  (live-runs [s alive?] "The runs and slots holding a place under a run limit: [{:id :provider}], the running rows and the slots whose owner is alive (alive? owner).")
  (claim-slot! [s id provider owner limits alive?] "Take a place for a run about to start, id, on provider, for owner, atomically with counting the live runs (see live-runs) against limits, {:total n :per-provider {provider n}}, either part optional. nil when taken; otherwise what is full, see over-limit, and nothing is taken. The slot lasts until put-run! records the run with the same id or release-slot! drops it.")
  (release-slot! [s id] "Drop slot id, if it is still held.")
  (finish-run! [s rid finish] "Record run rid finished, if it was running: finish is {:snapshot :native-id :context-tokens}. Updates its session and drops the session's hold by rid. Returns whether the run was running.")
  (lose-run! [s rid owner snapshot] "Finish run rid with snapshot as lost, only if it is running and owner is the owner recorded for it: the one guarded transition for a run whose process is gone, used by startup recovery, inspect, wait and listing. Drops the session's hold only when it is the hold of rid, and leaves the session's :last-run, :context-tokens and native id alone, which a newer run may have set. Returns whether the run was running.")
  (mark-lost! [s alive? snapshot-fn] "Finish running rows whose owner fails (alive? owner), using (snapshot-fn run) as their snapshot, each through lose-run!. Called by the engine on startup; callbacks keep process checks and snapshot shape outside the store. Lost rows finish now and become eligible for later retention. Also releases every hold whose owner fails alive?, such as one left by an engine that exited before recording a run.")
  (request-cancel! [s rid requester] "Record a request to cancel run rid, atomically and only while it is starting or running (a starting run's worker carries it out once it has claimed the run): {:id :at :by}, a fresh request id, an ISO-8601 instant, and requester, the owner that asked. A request already recorded is kept, the first one's identity. Returns the recorded request, or nil when the run is finished or unknown. The owner of the run carries it out; see run.")
  (run [s rid] "Run rid: {:id :session :provider :owner :state :started-at :finished-at :snapshot :affinity :recipe :cwd :project-cwd :cancellation}, :state \"starting\", \"running\" or \"finished\", :finished-at once finished, :cancellation the request (see request-cancel!) when one was made, or nil; :detached true and, while starting, :launch-expires-at for a run made by put-starting!.")
  (runs [s opts] "Runs, in the shape of `run`, newest first (later :started-at first, compared as instants; ties by the higher run number, then id). opts, all optional: :state a state or a collection of them, :cwd a directory the run executed in or under, :project a directory its project is or is under (both by path components, so /a/b does not match /a/bc), :since an instant or ISO-8601 string, runs started at or after it, :recipe a recipe name, :limit a count. A run recorded without a cwd or project never matches those filters. Reads only: a running row is returned as recorded.")
  (lane [s k] "The lane at key k, [affinity profile cwd]: {:session :turns}, or nil.")
  (put-lane! [s k lane] "Set the lane at key k.")
  (bump-lane! [s k sid] "Count one more run in the lane at k, if session sid is still its session.")
  (lanes [s] "Every lane, {key lane}.")
  (mark-provider! [s provider mark] "Mark provider (a keyword) unhealthy: mark is {:kind :until :since ...}, :until and :since ISO-8601 instants. Replaces an earlier mark.")
  (clear-provider! [s provider since] "Drop provider's mark if it is still the one marked at since.")
  (provider-marks [s] "Every provider's mark, {provider mark}, expired ones included.")
  (forget-runs! [s before] "Forget finished runs that finished before before, an ISO-8601 instant; also remove sessions with no runs or lane that no engine holds and that are older than session-grace (a session is recorded before its first run), and lanes whose session is missing. Returns the number of runs forgotten.")
  (close! [s] "Release what the store holds open."))

;; Memory

(defn- held-by [st sid] (get-in st [:sessions sid :holder]))

(defn- public-run
  "run as stores report it: without its launch ticket."
  [r]
  (dissoc r :ticket))

(defn- expired? [expires-at]
  (let [t (instant expires-at)]
    (or (nil? t) (not (.isAfter t (java.time.Instant/now))))))

(defn- cancelled-launch-snapshot
  "The terminal snapshot of a starting detached run cancelled before it was claimed."
  [{:keys [id session provider started-at affinity recipe]}]
  (cond-> {:run id :session session :provider (some-> provider name) :started-at started-at
           :state "finished" :outcome "cancelled" :detached true
           :result {:error {:kind :cancelled :message "cancelled before the detached worker started"}}}
    recipe (assoc :recipe recipe)
    affinity (assoc :affinity affinity)))

(defn memory
  "A store in an atom, shared by the engines given it."
  []
  (let [st (atom {:ids {} :sessions {} :runs {} :lanes {} :providers {} :slots {}})
        live (fn [m alive?]
               (concat (for [[id r] (:runs m) :when (or (= "starting" (:state r))
                                                        (and (= "running" (:state r)) (alive? (:owner r))))]
                         {:id id :provider (:provider r)})
                       (for [[id sl] (:slots m) :when (alive? (:owner sl))]
                         {:id id :provider (:provider sl)})))]
    (reify Store
      (next-id! [_ kind] (get-in (swap! st update-in [:ids kind] (fnil inc 0)) [:ids kind]))
      (put-session! [_ {:keys [id config created-at]}]
        (swap! st assoc-in [:sessions id] {:id id :config config :created-at (or created-at (str (java.time.Instant/now)))}))
      (delete-session! [_ sid] (swap! st update :sessions dissoc sid) nil)
      (session [_ sid] (get-in @st [:sessions sid]))
      (claim-session! [_ sid owner stale?]
        (let [result (atom nil)]
          (swap! st (fn [m]
                      (when-not (get-in m [:sessions sid])
                        (throw (ex-info (str "unknown session " sid) {:session sid})))
                      (let [h (held-by m sid)]
                        (if (or (nil? h) (stale? h))
                          (do (reset! result nil) (assoc-in m [:sessions sid :holder] {:owner owner}))
                          (do (reset! result h) m)))))
          @result))
      (release-session! [_ sid owner]
        (swap! st (fn [m] (cond-> m
                            (= owner (:owner (held-by m sid))) (update-in [:sessions sid] dissoc :holder)))))
      (put-starting! [_ {:keys [id session owner] :as r} ticket]
        (swap! st (fn [m]
                    (when-not (= owner (:owner (held-by m session)))
                      (throw (ex-info (str "session " session " is not held by the launching process") {:session session})))
                    (-> m
                        (assoc-in [:runs id] (assoc r :state "starting" :detached true :ticket ticket
                                                    :launch-expires-at (:expires-at ticket)))
                        (update :slots dissoc id)
                        (assoc-in [:sessions session :holder] {:owner owner :run id :starting true}))))
        nil)
      (claim-launch! [_ rid token owner]
        (let [spec (atom nil)]
          (swap! st (fn [m]
                      (let [r (get-in m [:runs rid])]
                        (cond
                          (and (= "starting" (:state r)) (= token (:token (:ticket r)))
                               (not (expired? (:expires-at (:ticket r))))
                               (:cancellation r))
                          (do (reset! spec nil)
                              (cond-> (update-in m [:runs rid] #(-> % (assoc :state "finished"
                                                                             :snapshot (cancelled-launch-snapshot r)
                                                                             :finished-at (str (java.time.Instant/now)))
                                                                    (dissoc :launch-expires-at)
                                                                    (update :ticket dissoc :spec)))
                                (= rid (:run (held-by m (:session r)))) (update-in [:sessions (:session r)] dissoc :holder)))
                          (and (= "starting" (:state r)) (= token (:token (:ticket r)))
                               (not (expired? (:expires-at (:ticket r)))))
                          (do (reset! spec (:spec (:ticket r)))
                              (cond-> (-> m
                                          (update-in [:runs rid] #(-> % (assoc :state "running" :owner owner)
                                                                      (dissoc :launch-expires-at)
                                                                      (update :ticket dissoc :spec))))
                                (= rid (:run (held-by m (:session r))))
                                (assoc-in [:sessions (:session r) :holder] {:owner owner :run rid})))
                          :else (do (reset! spec nil) m)))))
          @spec))
      (expire-launch! [_ rid snapshot]
        (let [was (atom false)]
          (swap! st (fn [m]
                      (let [r (get-in m [:runs rid])]
                        (if (and (= "starting" (:state r)) (expired? (:expires-at (:ticket r))))
                          (do (reset! was true)
                              (cond-> (update-in m [:runs rid] #(-> % (assoc :state "finished" :snapshot snapshot
                                                                             :finished-at (str (java.time.Instant/now)))
                                                                    (dissoc :launch-expires-at)
                                                                    (update :ticket dissoc :spec)))
                                (= rid (:run (held-by m (:session r)))) (update-in [:sessions (:session r)] dissoc :holder)))
                          (do (reset! was false) m)))))
          @was))
      (fail-launch! [_ rid owner snapshot]
        (let [was (atom false)]
          (swap! st (fn [m]
                      (let [r (get-in m [:runs rid])]
                        (if (and (= "starting" (:state r)) (= owner (:owner r)))
                          (do (reset! was true)
                              (cond-> (update-in m [:runs rid] #(-> % (assoc :state "finished" :snapshot snapshot
                                                                             :finished-at (str (java.time.Instant/now)))
                                                                    (dissoc :launch-expires-at)
                                                                    (update :ticket dissoc :spec)))
                                (= rid (:run (held-by m (:session r)))) (update-in [:sessions (:session r)] dissoc :holder)))
                          (do (reset! was false) m)))))
          @was))
      (reopen-spec [_] nil)
      (put-run! [_ {:keys [id session owner] :as r}]
        (swap! st (fn [m] (cond-> (-> m (assoc-in [:runs id] (assoc r :state "running")) (update :slots dissoc id))
                            (= owner (:owner (held-by m session))) (assoc-in [:sessions session :holder :run] id)))))
      (live-runs [_ alive?] (vec (live @st alive?)))
      (claim-slot! [_ id provider owner limits alive?]
        (let [refused (atom nil)]
          (swap! st (fn [m]
                      (if-let [over (over-limit limits (live m alive?) provider)]
                        (do (reset! refused over) m)
                        (do (reset! refused nil) (assoc-in m [:slots id] {:provider provider :owner owner})))))
          @refused))
      (release-slot! [_ id] (swap! st update :slots dissoc id) nil)
      (finish-run! [_ rid {:keys [snapshot native-id context-tokens]}]
        (let [was (atom false)]
          (swap! st (fn [m]
                      (let [r (get-in m [:runs rid])]
                        (if (not= "running" (:state r))
                          (do (reset! was false) m)
                          (let [sid (:session r)]
                            (reset! was true)
                            (cond-> (-> m
                                        (update-in [:runs rid] assoc :state "finished" :snapshot snapshot
                                                   :finished-at (str (java.time.Instant/now)))
                                        (update-in [:sessions sid] assoc :last-run rid :context-tokens context-tokens))
                              native-id (update-in [:sessions sid] assoc :native-id native-id :native-run rid)
                              (= rid (:run (held-by m sid))) (update-in [:sessions sid] dissoc :holder)))))))
          @was))
      (lose-run! [_ rid owner snapshot]
        (let [was (atom false)]
          (swap! st (fn [m]
                      (let [r (get-in m [:runs rid])]
                        (if (and (= "running" (:state r)) (= owner (:owner r)))
                          (do (reset! was true)
                              (cond-> (update-in m [:runs rid] assoc :state "finished" :snapshot snapshot
                                                 :finished-at (str (java.time.Instant/now)))
                                (= rid (:run (held-by m (:session r)))) (update-in [:sessions (:session r)] dissoc :holder)))
                          (do (reset! was false) m)))))
          @was))
      (mark-lost! [this alive? snapshot-fn]
        (doseq [[id r] (:runs @st)
                :when (and (= "running" (:state r)) (not (alive? (:owner r))))]
          (lose-run! this id (:owner r) (snapshot-fn r)))
        (doseq [[sid s] (:sessions @st)
                :let [h (:holder s)]
                :when (and h (not (:starting h)) (not (alive? (:owner h))))]
          (swap! st (fn [m] (cond-> m (= h (held-by m sid)) (update-in [:sessions sid] dissoc :holder)))))
        (swap! st update :slots #(into {} (filter (fn [[_ sl]] (alive? (:owner sl)))) %)))
      (request-cancel! [_ rid requester]
        (let [made (atom nil)]
          (swap! st (fn [m]
                      (let [r (get-in m [:runs rid])]
                        (if (#{"starting" "running"} (:state r))
                          (let [c (or (:cancellation r)
                                      {:id (str (random-uuid)) :at (str (java.time.Instant/now)) :by requester})]
                            (reset! made c)
                            (assoc-in m [:runs rid :cancellation] c))
                          (do (reset! made nil) m)))))
          @made))
      (run [_ rid] (some-> (get-in @st [:runs rid]) public-run))
      (runs [_ opts] (select-runs (map public-run (vals (:runs @st))) opts))
      (lane [_ k] (get-in @st [:lanes k]))
      (put-lane! [_ k l] (swap! st assoc-in [:lanes k] l))
      (bump-lane! [_ k sid]
        (swap! st (fn [m] (cond-> m (= sid (get-in m [:lanes k :session])) (update-in [:lanes k :turns] (fnil inc 0))))))
      (lanes [_] (:lanes @st))
      (mark-provider! [_ provider mark] (swap! st assoc-in [:providers provider] mark))
      (clear-provider! [_ provider since]
        (swap! st (fn [m] (cond-> m (= since (get-in m [:providers provider :since])) (update :providers dissoc provider)))))
      (provider-marks [_] (:providers @st))
      (forget-runs! [_ before]
        (let [cutoff (java.time.Instant/parse before)
              old? (fn [r] (and (= "finished" (:state r))
                                (.isBefore (java.time.Instant/parse (:finished-at r)) cutoff)))
              gone (atom 0)]
          (swap! st (fn [m] (let [ids (keep (fn [[id r]] (when (old? r) id)) (:runs m))]
                              (reset! gone (count ids))
                              (let [m (update m :runs #(apply dissoc % ids))
                                    referenced (into (set (map :session (vals (:runs m))))
                                                     (map :session (vals (:lanes m))))
                                    keep? (fn [[id s]] (or (contains? referenced id) (:holder s) (young? (:created-at s))))
                                    m (update m :sessions #(into {} (filter keep?) %))]
                                (update m :lanes #(into {} (filter (fn [[_ l]] (contains? (:sessions m) (:session l)))) %))))))
          @gone))
      (close! [_] nil))))

;; SQLite

(def ^:private schema
  "pragma journal_mode = wal;
   create table if not exists ids (kind text primary key, n integer not null);
   create table if not exists sessions (
     id text primary key, config text not null, created_at text, native_id text, native_run text,
     last_run text, context_tokens integer, holder_owner text, holder_run text);
   create table if not exists runs (
     id text primary key, session text not null, provider text, owner text, state text not null,
     started_at text, finished_at text, snapshot text, affinity text, recipe text,
     cwd text, project_cwd text, recipe_name text, cancellation text,
     launch_token text, launch_expires text, launch_spec text);
   create index if not exists runs_session on runs (session);
   create table if not exists lanes (
     affinity text not null, profile text not null, cwd text not null, session text not null,
     turns integer not null, primary key (affinity, profile, cwd));
   create table if not exists providers (provider text primary key, mark text not null, since text not null);
   create table if not exists slots (id text primary key, provider text, owner text)")

(defn- edn-text [v] (when (some? v) (pr-str v)))
(defn- read-text [s] (when s (edn/read-string s)))

(defn- has-column? [q table column]
  (some (fn [c] (= column (:name c))) (q (str "pragma table_info(" table ")"))))

(defn- upgrade!
  "Bring a store made by an earlier release up to the schema: runs gained a
  recipe column, sessions a created_at one, runs a cancellation one and the launch ticket's
  three (launch_token, launch_expires, launch_spec), and runs the scalar cwd,
  project_cwd and recipe_name columns that listing filters on, filled in here
  for the runs already there from their session's configuration and their
  recipe. Checked inside the write transaction, so two processes opening one
  old file add each once."
  [q x! in-tx]
  (doseq [[table column] [["runs" "recipe"] ["sessions" "created_at"] ["runs" "cancellation"]
                         ["runs" "launch_token"] ["runs" "launch_expires"] ["runs" "launch_spec"]]]
    (when-not (has-column? q table column)
      (in-tx #(when-not (has-column? q table column)
                (x! (str "alter table " table " add column " column " text"))))))
  (when-not (has-column? q "runs" "cwd")
    (in-tx (fn []
             (when-not (has-column? q "runs" "cwd")
               (doseq [column ["cwd" "project_cwd" "recipe_name"]]
                 (x! (str "alter table runs add column " column " text")))
               (doseq [{:keys [id session recipe]} (q "select id, session, recipe from runs")
                       :let [config (try (some-> (first (q "select config from sessions where id = ?" [session]))
                                                 :config read-text)
                                         (catch Exception _ nil))
                             {:keys [cwd project-cwd]} (execution-dirs config)
                             recipe-name (try (:name (read-text recipe)) (catch Exception _ nil))]]
                 (x! "update runs set cwd = ?, project_cwd = ?, recipe_name = ? where id = ?"
                     [cwd project-cwd recipe-name id])))))))

(defn- lane-cols [[affinity profile cwd]] [affinity (or profile "") (or cwd "")])
(defn- lane-key [{:keys [affinity profile cwd]}]
  [affinity (not-empty profile) (not-empty cwd)])

(defn- run-record [r]
  (cond-> {:id (:id r) :session (:session r) :provider (some-> (:provider r) keyword)
           :owner (read-text (:owner r)) :state (:state r) :started-at (:started_at r)}
    (:finished_at r) (assoc :finished-at (:finished_at r))
    (:snapshot r) (assoc :snapshot (read-text (:snapshot r)))
    (:affinity r) (assoc :affinity (read-text (:affinity r)))
    (:recipe r) (assoc :recipe (read-text (:recipe r)))
    (:cwd r) (assoc :cwd (:cwd r))
    (:project_cwd r) (assoc :project-cwd (:project_cwd r))
    (:cancellation r) (assoc :cancellation (read-text (:cancellation r)))
    (:launch_token r) (assoc :detached true)
    (and (:launch_expires r) (= "starting" (:state r))) (assoc :launch-expires-at (:launch_expires r))))

(defn- dir-clause
  "[sql params] matching column to dir or what is under it, as `under?`."
  [column dir]
  (let [[d prefix] (dir-prefix dir)]
    [(str "(" column " = ? or substr(" column ", 1, ?) = ?)")
     [d (.codePointCount ^String prefix 0 (count prefix)) prefix]]))

(defn- sqlite-store [conn f q x! in-tx in-read-tx lock session-row reopen]
  (let [;; running and starting rows and slots in one statement, so a slot becoming a run is counted once;
        ;; a starting run's launcher may be gone, its worker is not yet known
        live (fn [alive?]
               (for [r (q "select id, provider, owner, state from runs where state in ('running', 'starting')
                           union all select id, provider, owner, 'slot' from slots")
                     :when (or (= "starting" (:state r)) (alive? (read-text (:owner r))))]
                 {:id (:id r) :provider (some-> (:provider r) keyword)}))
        ;; inside a write transaction: finish rid as lost if it still runs under owner
        lose! (fn [rid owner snapshot]
                (let [r (first (q "select session, owner from runs where id = ? and state = 'running'" [rid]))]
                  (when (and r (= owner (read-text (:owner r))))
                    (x! "update runs set state = 'finished', finished_at = ?, snapshot = ? where id = ? and state = 'running'"
                        [(str (java.time.Instant/now)) (edn-text snapshot) rid])
                    (x! "update sessions set holder_owner = null, holder_run = null where id = ? and holder_run = ?"
                        [(:session r) rid])
                    true)))
        ;; inside a write transaction: finish starting rid as failed, if still starting and (pred row)
        end-launch! (fn [rid snapshot pred]
                      (let [r (first (q "select session, owner, launch_expires from runs where id = ? and state = 'starting'" [rid]))]
                        (when (and r (pred r))
                          (x! "update runs set state = 'finished', finished_at = ?, snapshot = ?, launch_spec = null where id = ? and state = 'starting'"
                              [(str (java.time.Instant/now)) (edn-text snapshot) rid])
                          (x! "update sessions set holder_owner = null, holder_run = null where id = ? and holder_run = ?"
                              [(:session r) rid])
                          true)))]
  (reify Store
    (next-id! [_ kind]
      (locking lock
        (in-tx #(do (x! "insert into ids (kind, n) values (?, 1) on conflict (kind) do update set n = n + 1" [kind])
                    (:n (first (q "select n from ids where kind = ?" [kind])))))))
    (put-session! [_ {:keys [id config created-at]}]
      (locking lock
        (x! "insert into sessions (id, config, created_at) values (?, ?, ?)"
            [id (edn-text config) (or created-at (str (java.time.Instant/now)))])))
    (delete-session! [_ sid]
      (locking lock (x! "delete from sessions where id = ?" [sid]) nil))
    (session [_ sid] (locking lock (session-row sid)))
    (claim-session! [_ sid owner stale?]
      (locking lock
        (in-tx (fn []
                 (let [row (or (session-row sid) (throw (ex-info (str "unknown session " sid) {:session sid})))
                       h (:holder row)]
                   (if (or (nil? h) (stale? h))
                     (do (x! "update sessions set holder_owner = ?, holder_run = null where id = ?" [(edn-text owner) sid])
                         nil)
                     h))))))
    (release-session! [_ sid owner]
      (locking lock
        (x! "update sessions set holder_owner = null, holder_run = null where id = ? and holder_owner = ?"
            [sid (edn-text owner)])))
    (put-starting! [_ {:keys [id session provider owner started-at affinity recipe cwd project-cwd]} {:keys [token expires-at spec]}]
      (locking lock
        (in-tx #(do (x! "insert into runs (id, session, provider, owner, state, started_at, affinity, recipe, cwd, project_cwd, recipe_name,
                                           launch_token, launch_expires, launch_spec)
                         values (?, ?, ?, ?, 'starting', ?, ?, ?, ?, ?, ?, ?, ?, ?)"
                        [id session (some-> provider name) (edn-text owner) started-at (edn-text affinity) (edn-text recipe)
                         cwd project-cwd (:name recipe) token expires-at (edn-text spec)])
                    (x! "delete from slots where id = ?" [id])
                    (when-not (pos? (x! "update sessions set holder_run = ? where id = ? and holder_owner = ?"
                                        [id session (edn-text owner)]))
                      (throw (ex-info (str "session " session " is not held by the launching process") {:session session}))))))
      nil)
    (claim-launch! [_ rid token owner]
      (locking lock
        (in-tx (fn []
                 (let [r (first (q "select session, provider, started_at, affinity, recipe, cancellation, launch_token, launch_expires, launch_spec
                                    from runs where id = ? and state = 'starting'" [rid]))]
                   (when (and r (= token (:launch_token r)) (not (expired? (:launch_expires r))))
                     (if (:cancellation r)
                       ;; cancelled before any worker claimed it: settled here, no provider starts
                       (do (x! "update runs set state = 'finished', finished_at = ?, snapshot = ?, launch_spec = null where id = ? and state = 'starting'"
                               [(str (java.time.Instant/now))
                                (edn-text (cancelled-launch-snapshot {:id rid :session (:session r) :provider (:provider r)
                                                                      :started-at (:started_at r)
                                                                      :affinity (read-text (:affinity r))
                                                                      :recipe (read-text (:recipe r))}))
                                rid])
                           (x! "update sessions set holder_owner = null, holder_run = null where id = ? and holder_run = ?"
                               [(:session r) rid])
                           nil)
                       (do (x! "update runs set state = 'running', owner = ?, launch_spec = null where id = ? and state = 'starting'"
                               [(edn-text owner) rid])
                           (x! "update sessions set holder_owner = ?, holder_run = ? where id = ? and holder_run = ?"
                               [(edn-text owner) rid (:session r) rid])
                           (read-text (:launch_spec r))))))))))
    (expire-launch! [_ rid snapshot]
      (locking lock (boolean (in-tx #(end-launch! rid snapshot (fn [r] (expired? (:launch_expires r))))))))
    (fail-launch! [_ rid owner snapshot]
      (locking lock (boolean (in-tx #(end-launch! rid snapshot (fn [r] (= owner (read-text (:owner r)))))))))
    (reopen-spec [_] reopen)
    (put-run! [_ {:keys [id session provider owner started-at affinity recipe cwd project-cwd]}]
      (locking lock
        (in-tx #(do (x! "insert into runs (id, session, provider, owner, state, started_at, affinity, recipe, cwd, project_cwd, recipe_name)
                         values (?, ?, ?, ?, 'running', ?, ?, ?, ?, ?, ?)"
                        [id session (some-> provider name) (edn-text owner) started-at (edn-text affinity) (edn-text recipe)
                         cwd project-cwd (:name recipe)])
                    (x! "delete from slots where id = ?" [id])
                    (x! "update sessions set holder_run = ? where id = ? and holder_owner = ?"
                        [id session (edn-text owner)])))))
    (live-runs [_ alive?] (locking lock (vec (live alive?))))
    (claim-slot! [_ id provider owner limits alive?]
      (locking lock
        (in-tx #(if-let [over (over-limit limits (live alive?) provider)]
                  over
                  (do (x! "insert or replace into slots (id, provider, owner) values (?, ?, ?)"
                          [id (some-> provider name) (edn-text owner)])
                      nil)))))
    (release-slot! [_ id] (locking lock (x! "delete from slots where id = ?" [id]) nil))
    (finish-run! [_ rid {:keys [snapshot native-id context-tokens]}]
      (locking lock
        (in-tx (fn []
                 (if-let [sid (:session (first (q "select session from runs where id = ? and state = 'running'" [rid])))]
                   (do (x! "update runs set state = 'finished', finished_at = ?, snapshot = ? where id = ?"
                           [(str (java.time.Instant/now)) (edn-text snapshot) rid])
                       (x! "update sessions set last_run = ?, context_tokens = ? where id = ?" [rid context-tokens sid])
                       (when native-id
                         (x! "update sessions set native_id = ?, native_run = ? where id = ?" [native-id rid sid]))
                       (x! "update sessions set holder_owner = null, holder_run = null where id = ? and holder_run = ?" [sid rid])
                       true)
                   false)))))
    (lose-run! [_ rid owner snapshot]
      (locking lock (boolean (in-tx #(lose! rid owner snapshot)))))
    (mark-lost! [s alive? snapshot-fn]
      (locking lock
        (in-tx
         (fn []
           (doseq [{:keys [id]} (q "select id from runs where state = 'running'")
                   :let [r (run s id)]
                   :when (and (= "running" (:state r)) (not (alive? (:owner r))))]
             (lose! id (:owner r) (snapshot-fn r)))
           (doseq [{:keys [id holder_owner]} (q "select id, holder_owner from sessions where holder_owner is not null
                                  and not exists (select 1 from runs where runs.id = sessions.holder_run and runs.state = 'starting')")
                   :when (not (alive? (read-text holder_owner)))]
             (x! "update sessions set holder_owner = null, holder_run = null where id = ? and holder_owner = ?"
                 [id holder_owner]))
           (doseq [{:keys [id owner]} (q "select id, owner from slots")
                   :when (not (alive? (read-text owner)))]
             (x! "delete from slots where id = ?" [id]))))))
    (request-cancel! [_ rid requester]
      (locking lock
        (in-tx (fn []
                 (x! "update runs set cancellation = ? where id = ? and state in ('starting', 'running') and cancellation is null"
                     [(edn-text {:id (str (random-uuid)) :at (str (java.time.Instant/now)) :by requester}) rid])
                 (let [r (first (q "select state, cancellation from runs where id = ?" [rid]))]
                   (when (and r (#{"starting" "running"} (:state r)))
                     (read-text (:cancellation r))))))))
    (run [_ rid]
      (locking lock
        (when-let [r (first (q "select * from runs where id = ?" [rid]))]
          (run-record r))))
    (runs [_ {:keys [state cwd project since recipe limit]}]
      (locking lock
        (let [states (states-of state)
              since (some-> since instant)
              clauses (cond-> []
                        states (conj [(str "state in (" (str/join ", " (repeat (count states) "?")) ")") (vec states)])
                        cwd (conj (dir-clause "cwd" cwd))
                        project (conj (dir-clause "project_cwd" project))
                        recipe (conj ["recipe_name = ?" [recipe]]))
              where (when (seq clauses) (str " where " (str/join " and " (map first clauses))))]
          ;; one read transaction, so the rows read are the ones selected even
          ;; when another connection finishes or forgets runs in between
          (in-read-tx
           (fn []
             ;; order and limit on the start times alone, then read only the rows kept
             (let [light (for [r (q (str "select id, started_at from runs" where) (vec (mapcat second clauses)))
                               :let [r {:id (:id r) :started-at (:started_at r)}]
                               :when (since-ok? since r)]
                           r)
                   ids (mapv :id (limited limit (sort newer light)))
                   rows (into {} (for [batch (partition-all 500 ids)
                                       r (q (str "select * from runs where id in (" (str/join ", " (repeat (count batch) "?")) ")")
                                            (vec batch))]
                                   [(:id r) r]))]
               (mapv #(run-record (get rows %)) ids)))))))
    (lane [_ k]
      (locking lock
        (when-let [r (first (q "select session, turns from lanes where affinity = ? and profile = ? and cwd = ?" (lane-cols k)))]
          {:session (:session r) :turns (:turns r)})))
    (put-lane! [_ k {:keys [session turns]}]
      (locking lock
        (x! "insert into lanes (affinity, profile, cwd, session, turns) values (?, ?, ?, ?, ?)
             on conflict (affinity, profile, cwd) do update set session = excluded.session, turns = excluded.turns"
            (conj (lane-cols k) session turns))))
    (bump-lane! [_ k sid]
      (locking lock
        (x! "update lanes set turns = turns + 1 where affinity = ? and profile = ? and cwd = ? and session = ?"
            (conj (lane-cols k) sid))))
    (lanes [_]
      (locking lock
        (into {} (for [r (q "select * from lanes")]
                   [(lane-key r) {:session (:session r) :turns (:turns r)}]))))
    (mark-provider! [_ provider mark]
      (locking lock
        (x! "insert into providers (provider, mark, since) values (?, ?, ?)
             on conflict (provider) do update set mark = excluded.mark, since = excluded.since"
            [(name provider) (edn-text mark) (:since mark)])))
    (clear-provider! [_ provider since]
      (locking lock (x! "delete from providers where provider = ? and since = ?" [(name provider) since])))
    (provider-marks [_]
      (locking lock
        (into {} (for [r (q "select provider, mark from providers")]
                   [(keyword (:provider r)) (read-text (:mark r))]))))
    (forget-runs! [_ before]
      (locking lock
        (let [cutoff (java.time.Instant/parse before)]
          ;; one write transaction: the runs and sessions it reads cannot change before it deletes
          (in-tx (fn []
                   (let [ids (keep (fn [{:keys [id finished_at]}]
                                     (when (.isBefore (java.time.Instant/parse finished_at) cutoff) id))
                                   (q "select id, finished_at from runs where state = 'finished'"))
                         _ (doseq [id ids] (x! "delete from runs where id = ? and state = 'finished'" [id]))
                         orphans (keep (fn [{:keys [id created_at]}] (when-not (young? created_at) id))
                                       (q "select id, created_at from sessions where holder_owner is null
                                           and not exists (select 1 from runs where runs.session = sessions.id)
                                           and not exists (select 1 from lanes where lanes.session = sessions.id)"))]
                     (doseq [id orphans] (x! "delete from sessions where id = ?" [id]))
                     (x! "delete from lanes where not exists (select 1 from sessions where sessions.id = lanes.session)")
                     (count ids)))))))
    (close! [_] (locking lock ((f :close!) conn))))))

(defn sqlite
  "A store in the SQLite file db, created when missing, through pod-sqlite.
  Options: :db (required), :pod (the pod-sqlite executable, default
  \"pod-sqlite\" on the PATH, or a pod registry coordinate such as
  ['joshrotenberg/sqlite \"0.1.0\"]), :retain-days (when given, runs that
  finished more than that many days ago are forgotten when the store is
  opened, along with orphan sessions and lanes; see forget-runs!). Engines
  mark dead owners lost on startup through mark-lost!, for later retention.
  Several processes may open one file.

  Runs hold subagent output, so only the owner may read the store: its
  directories are created 0700 and its files set to 0600."
  [{:keys [db pod retain-days] :or {pod "pod-sqlite"}}]
  (when-not (string? db) (throw (ex-info "an sqlite store needs :db, a path" {:db db})))
  (sqlite/create-private! db)
  (let [f #(sqlite/f pod %)
        conn ((f :open) db)
        q (fn [s & [params]] ((f :query) conn s (vec params)))
        x! (fn [s & [params]] (:changes ((f :execute!) conn s (vec params))))
        in-tx (fn [body]
                ((f :execute-batch!) conn "begin immediate")
                (try (let [v (body)] ((f :commit!) conn) v)
                     (catch Throwable e ((f :rollback!) conn) (throw e))))
        in-read-tx (fn [body]
                     ((f :execute-batch!) conn "begin")
                     (try (body) (finally ((f :commit!) conn))))
        lock (Object.)
        session-row (fn [sid]
                      (when-let [r (first (q "select * from sessions where id = ?" [sid]))]
                        (cond-> {:id (:id r) :config (read-text (:config r)) :created-at (:created_at r)
                                 :native-id (:native_id r) :native-run (:native_run r)
                                 :last-run (:last_run r) :context-tokens (:context_tokens r)}
                          (:holder_owner r) (assoc :holder (cond-> {:owner (read-text (:holder_owner r))}
                                                             (:holder_run r) (assoc :run (:holder_run r))
                                                             (and (:holder_run r)
                                                                  (= "starting" (:state (first (q "select state from runs where id = ?" [(:holder_run r)])))))
                                                             (assoc :starting true))))))]
    (q "pragma busy_timeout = 10000")
    ;; Switching to WAL and creating the schema can fail with "database is locked"
    ;; without waiting for busy_timeout when another process opens the same file
    ;; at the same moment; retry briefly.
    (loop [attempt 1]
      (let [r (try ((f :execute-batch!) conn schema) nil
                   (catch Exception e
                     (if (and (< attempt 20) (re-find #"(?i)database is locked|busy" (str (ex-message e))))
                       ::retry
                       (throw e))))]
        (when (= ::retry r)
          (Thread/sleep (* 25 attempt))
          (recur (inc attempt)))))
    (upgrade! q x! in-tx)
    (sqlite/restrict-files! db)
    (let [s (sqlite-store conn f q x! in-tx in-read-tx lock session-row
                         {:store :sqlite :db (.getAbsolutePath (io/file db)) :pod pod})]
      (when retain-days
        (when-not (pos-int? retain-days) (throw (ex-info ":retain-days must be a positive integer" {:retain-days retain-days})))
        (forget-runs! s (str (.minus (java.time.Instant/now) (java.time.Duration/ofDays retain-days)))))
      s)))

(defn reopen
  "A new connection to the store that spec describes (see reopen-spec), for
  another process: an SQLite store opened without retention. Throws for a
  specification it does not know."
  [spec]
  (case (:store spec)
    :sqlite (sqlite (select-keys spec [:db :pod]))
    (throw (ex-info "cannot reopen this store" {:spec spec}))))
