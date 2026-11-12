(ns clajent.mcp.store
  "Where a delegation engine keeps runs, sessions and affinity lanes beyond
  its own memory (see clajent.mcp.engine/engine's :store). Engines sharing a
  store share ids, sessions, finished runs and lanes, and see each other's
  sessions as busy.

  `memory` keeps them in an atom, for engines in one process; `sqlite` keeps
  them in a file through pod-sqlite, for engines in several processes.
  Values are plain data; the SQLite store writes them as EDN text."
  (:require [clojure.edn :as edn]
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

(defprotocol Store
  (next-id! [s kind] "The next number for kind (\"run\", \"session\"), never given out before by this store.")
  (put-session! [s session] "Record a new session, {:id :config}, and :created-at, an ISO-8601 instant, default now.")
  (delete-session! [s sid] "Forget session sid, which has no runs; nothing when unknown.")
  (session [s sid] "Session sid: {:id :config :created-at :native-id :native-run :last-run :context-tokens :holder}, or nil. :native-id is the newest native session id observed, on :native-run; :last-run is the newest finished run and :context-tokens its context size, nil when it reported none; :holder is {:owner :run} while an engine holds the session.")
  (claim-session! [s sid owner stale?] "Hold session sid for owner. nil when held; otherwise the current holder, which another engine keeps. A holder for which (stale? holder) is true is replaced.")
  (release-session! [s sid owner] "Drop owner's hold on sid, if it has one.")
  (put-run! [s run] "Record a started run, {:id :session :provider :owner :started-at :affinity :recipe}; it becomes the run holding its session. Drops the slot with the run's id, if claim-slot! made one.")
  (live-runs [s alive?] "The runs and slots holding a place under a run limit: [{:id :provider}], the running rows and the slots whose owner is alive (alive? owner).")
  (claim-slot! [s id provider owner limits alive?] "Take a place for a run about to start, id, on provider, for owner, atomically with counting the live runs (see live-runs) against limits, {:total n :per-provider {provider n}}, either part optional. nil when taken; otherwise what is full, see over-limit, and nothing is taken. The slot lasts until put-run! records the run with the same id or release-slot! drops it.")
  (release-slot! [s id] "Drop slot id, if it is still held.")
  (finish-run! [s rid finish] "Record run rid finished, if it was running: finish is {:snapshot :native-id :context-tokens}. Updates its session and drops the session's hold by rid. Returns whether the run was running.")
  (mark-lost! [s alive? snapshot-fn] "Finish running rows whose owner fails (alive? owner), using (snapshot-fn run) as their snapshot. Called by the engine on startup; callbacks keep process checks and snapshot shape outside the store. Lost rows finish now and become eligible for later retention. A lost run never changes its session's :last-run, :context-tokens or native id, which a newer run may have set; it only drops a hold by that run. Also releases every hold whose owner fails alive?, such as one left by an engine that exited before recording a run.")
  (run [s rid] "Run rid: {:id :session :provider :owner :state :started-at :snapshot :affinity :recipe}, :state \"running\" or \"finished\", or nil.")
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

(defn memory
  "A store in an atom, shared by the engines given it."
  []
  (let [st (atom {:ids {} :sessions {} :runs {} :lanes {} :providers {} :slots {}})
        live (fn [m alive?]
               (concat (for [[id r] (:runs m) :when (and (= "running" (:state r)) (alive? (:owner r)))]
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
      (mark-lost! [_ alive? snapshot-fn]
        (doseq [[id r] (:runs @st)
                :when (and (= "running" (:state r)) (not (alive? (:owner r))))
                :let [snapshot (snapshot-fn r)]]
          (swap! st (fn [m]
                      (if (not= "running" (get-in m [:runs id :state]))
                        m
                        (cond-> (update-in m [:runs id] assoc :state "finished" :snapshot snapshot
                                           :finished-at (str (java.time.Instant/now)))
                          (= id (:run (held-by m (:session r)))) (update-in [:sessions (:session r)] dissoc :holder))))))
        (doseq [[sid s] (:sessions @st)
                :let [h (:holder s)]
                :when (and h (not (alive? (:owner h))))]
          (swap! st (fn [m] (cond-> m (= h (held-by m sid)) (update-in [:sessions sid] dissoc :holder)))))
        (swap! st update :slots #(into {} (filter (fn [[_ sl]] (alive? (:owner sl)))) %)))
      (run [_ rid] (get-in @st [:runs rid]))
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
     started_at text, finished_at text, snapshot text, affinity text, recipe text);
   create index if not exists runs_session on runs (session);
   create table if not exists lanes (
     affinity text not null, profile text not null, cwd text not null, session text not null,
     turns integer not null, primary key (affinity, profile, cwd));
   create table if not exists providers (provider text primary key, mark text not null, since text not null);
   create table if not exists slots (id text primary key, provider text, owner text)")

(defn- upgrade!
  "Bring a store made by an earlier release up to the schema: runs gained a
  recipe column and sessions a created_at one. Checked inside the write
  transaction, so two processes opening one old file add each once."
  [q x! in-tx]
  (doseq [[table column] [["runs" "recipe"] ["sessions" "created_at"]]]
    (let [has? #(some (fn [c] (= column (:name c))) (q (str "pragma table_info(" table ")")))]
      (when-not (has?)
        (in-tx #(when-not (has?) (x! (str "alter table " table " add column " column " text"))))))))

(defn- edn-text [v] (when (some? v) (pr-str v)))
(defn- read-text [s] (when s (edn/read-string s)))

(defn- lane-cols [[affinity profile cwd]] [affinity (or profile "") (or cwd "")])
(defn- lane-key [{:keys [affinity profile cwd]}]
  [affinity (not-empty profile) (not-empty cwd)])

(defn- sqlite-store [conn f q x! in-tx lock session-row]
  (let [live (fn [alive?]
               (concat (for [r (q "select id, provider, owner from runs where state = 'running'")
                             :when (alive? (read-text (:owner r)))]
                         {:id (:id r) :provider (some-> (:provider r) keyword)})
                       (for [r (q "select id, provider, owner from slots")
                             :when (alive? (read-text (:owner r)))]
                         {:id (:id r) :provider (some-> (:provider r) keyword)})))]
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
    (put-run! [_ {:keys [id session provider owner started-at affinity recipe]}]
      (locking lock
        (in-tx #(do (x! "insert into runs (id, session, provider, owner, state, started_at, affinity, recipe) values (?, ?, ?, ?, 'running', ?, ?, ?)"
                        [id session (some-> provider name) (edn-text owner) started-at (edn-text affinity) (edn-text recipe)])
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
    (mark-lost! [s alive? snapshot-fn]
      (locking lock
        (in-tx
         (fn []
           (doseq [{:keys [id]} (q "select id from runs where state = 'running'")
                   :let [r (run s id)]
                   :when (and (= "running" (:state r)) (not (alive? (:owner r))))]
             (x! "update runs set state = 'finished', finished_at = ?, snapshot = ? where id = ? and state = 'running'"
                 [(str (java.time.Instant/now)) (edn-text (snapshot-fn r)) id])
             (x! "update sessions set holder_owner = null, holder_run = null where id = ? and holder_run = ?"
                 [(:session r) id]))
           (doseq [{:keys [id holder_owner]} (q "select id, holder_owner from sessions where holder_owner is not null")
                   :when (not (alive? (read-text holder_owner)))]
             (x! "update sessions set holder_owner = null, holder_run = null where id = ? and holder_owner = ?"
                 [id holder_owner]))
           (doseq [{:keys [id owner]} (q "select id, owner from slots")
                   :when (not (alive? (read-text owner)))]
             (x! "delete from slots where id = ?" [id]))))))
    (run [_ rid]
      (locking lock
        (when-let [r (first (q "select * from runs where id = ?" [rid]))]
          (cond-> {:id (:id r) :session (:session r) :provider (some-> (:provider r) keyword)
                   :owner (read-text (:owner r)) :state (:state r) :started-at (:started_at r)}
            (:snapshot r) (assoc :snapshot (read-text (:snapshot r)))
            (:affinity r) (assoc :affinity (read-text (:affinity r)))
            (:recipe r) (assoc :recipe (read-text (:recipe r)))))))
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
        lock (Object.)
        session-row (fn [sid]
                      (when-let [r (first (q "select * from sessions where id = ?" [sid]))]
                        (cond-> {:id (:id r) :config (read-text (:config r)) :created-at (:created_at r)
                                 :native-id (:native_id r) :native-run (:native_run r)
                                 :last-run (:last_run r) :context-tokens (:context_tokens r)}
                          (:holder_owner r) (assoc :holder (cond-> {:owner (read-text (:holder_owner r))}
                                                             (:holder_run r) (assoc :run (:holder_run r)))))))]
    (q "pragma busy_timeout = 10000")
    ((f :execute-batch!) conn schema)
    (upgrade! q x! in-tx)
    (sqlite/restrict-files! db)
    (let [s (sqlite-store conn f q x! in-tx lock session-row)]
      (when retain-days
        (when-not (pos-int? retain-days) (throw (ex-info ":retain-days must be a positive integer" {:retain-days retain-days})))
        (forget-runs! s (str (.minus (java.time.Instant/now) (java.time.Duration/ofDays retain-days)))))
      s)))
