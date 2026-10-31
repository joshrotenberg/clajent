(ns clajent.cli.dash
  "cj dash: a read-only page on 127.0.0.1 of what each project has in flight,
  over clajent.http. A snapshot is rebuilt every refresh-ms and pushed to the
  page when it changes.

  The projects are those with a durable run or a receipt turn on the page
  (see shown-run? and live-turns), each --project DIR, the :projects of
  :dash in the user's cj.edn, and with --workspace or :dash {:workspace ...}
  the Git checkouts two levels under the workspace root (see settings). A
  directory counts as the project of the Git repository it is in, by the
  repository's main checkout, so runs and turns in REPO.worktrees/NAME are
  REPO's.

  A snapshot is EDN, {:at :projects [...] :summary {...}}, with :errors
  {:sessions message} when recent sessions could not be read, or :notes
  {:sessions message} when they are not set up (no pod-sqlite or no recall
  index). :projects are in order-projects order, and :summary sums their
  :counts. Each project is

    {:path \"/abs/repo\" :name \"repo\"
     :activity :active ; :active, :recent or :quiet (activity)
     :counts {...}     ; what needs a look (project-counts), nonzero only
     :runs [...]       ; durable runs (run-summary, project-runs)
     :older-runs n     ; finished runs on the page but not in :runs, when any
     :turns [...]      ; provider turns from receipt files (live-turns)
     :worktrees [...]  ; clajent.worktree/list, with claims and owner liveness
     :prs [...]        ; open pull requests listed (pr-summary, project-prs), nil until first read
     :other-prs n      ; open pull requests read but not in :prs, when any
     :more-prs? true   ; when gh listed pr-read-limit, so there may be more than were read
     :prs-url \"...\"    ; the repository's pull request page, when it has open ones
     :sessions [...]   ; recent Claude and Codex sessions (recent-sessions)
     :errors {:worktrees message :prs message :viewer message}  ; only for those that failed
     :notes {:prs \"no GitHub remote\"}}         ; when the repository has no remote

  Each pull request has :author and, once the user's login on its host has
  been read (viewer), :mine?; until then, or when that read fails (:errors
  :viewer), it has no :mine?, and counts as possibly the user's own.

  Nothing in a snapshot but :at depends on the time it was built, beyond
  which runs, turns and sessions are within their windows, so an unchanged
  state gives an equal snapshot: a running turn carries its :started-at, and
  the page counts its elapsed time.

  Pull requests and sessions are read on other threads at most every
  remote-ttl-ms, and the user's login on each host at most every
  viewer-ttl-ms, so a slow gh or index refresh never holds up a snapshot.

  Endpoints answer GET and HEAD only (any other method gets 405), and only
  requests whose Host is 127.0.0.1 or localhost on the server's port (others
  get 403, so a page elsewhere cannot read them through DNS rebinding):

    /              the page: scittle (ClojureScript in the browser) and Reagent
                   from a CDN (cdn-scripts, each with its integrity hash), with
                   no build step, served with content-security-policy
    /events        server-sent events: a \"snapshot\" event whose data is the
                   snapshot's EDN, on connect and on each change, and a
                   \"ping\" event every heartbeat-ms
    /snapshot.edn  the latest snapshot

  No endpoint writes. The dash reads durable journals, receipt files and Git
  (git status without optional locks), and runs gh pr list and gh api user;
  the one file it
  can cause to change is cj's own recall index, when one exists, which it
  brings up to date before a sessions query, as cj recall index does."
  (:require [clajent.cli.config :as config]
            [clajent.cli.receipts :as receipts]
            [clajent.cli.recall :as recall]
            [clajent.cli.runs :as runs]
            [clajent.durable :as durable]
            [clajent.gh :as gh]
            [clajent.git :as git]
            [clajent.http :as http]
            [clajent.worktree :as worktree]
            [clojure.java.io :as io]
            [clojure.pprint :as pprint]
            [clojure.string :as str])
  (:import (java.time Instant OffsetDateTime)))

(def usage "cj dash [--port N] [--project DIR]... [--workspace]")

(def host "The address the server listens on; cj dash takes no other." "127.0.0.1")

(def refresh-ms "How often the snapshot is rebuilt." 2000)

(def remote-ttl-ms "How long pull requests and recent sessions are kept before they are read again." 60000)

(def heartbeat-ms "How long an event stream may go without an event before it gets a ping." 15000)

(def stop-wait-ms "How long stop! waits for the refresh thread, and then for each read, to end." 5000)

(def run-window-ms
  "How long a durable run that is not :running, :waiting or :interrupted stays
  on the page after its last journal record."
  (* 24 60 60 1000))

(def turn-window-ms
  "How long a finished or abandoned turn stays on the page after its last
  receipt."
  (* 60 60 1000))

(def finished-runs-per-project
  "How many durable runs that are no longer running, waiting or interrupted
  each project shows, most recently updated first."
  5)

(def sessions-per-project "How many recent sessions each project shows." 5)

(def recent-window-ms
  "How long after a session's last activity its project counts as :recent
  (see activity)."
  (* 24 60 60 1000))

(def pr-read-limit "How many open pull requests open-prs reads per project." 50)

(def viewer-ttl-ms
  "How long the login gh is authenticated as on a host (viewer) is kept
  before it is read again."
  (* 60 60 1000))

(def pull-request-defaults
  "How each project lists its open pull requests (project-prs) unless
  :dash {:pull-requests ...} in the user's cj.edn says otherwise: at most
  :limit, from 1 to pr-read-limit, and with :mine-only? only the user's own."
  {:limit 10 :mine-only? false})

(def workspace-root "The workspace layout's root under the home directory, for --workspace." "Code/github.com")

;;;; Arguments and settings

(defn- invalid! [message]
  (throw (ex-info message {:kind :invalid-input :hint usage})))

(defn parse-args
  "Options for cj dash arguments: --port N (default 0, a free port), --project
  DIR (repeatable) and --workspace."
  [args]
  (loop [[a & more] args opts {:port 0 :projects [] :workspace? false}]
    (case a
      nil opts
      "--port" (let [n (some-> (first more) parse-long)]
                 (when-not (and n (<= 0 n 65535)) (invalid! "--port needs an integer from 0 to 65535"))
                 (recur (rest more) (assoc opts :port n)))
      "--project" (if-let [dir (first more)]
                    (recur (rest more) (update opts :projects conj dir))
                    (invalid! "--project needs a directory"))
      "--workspace" (recur more (assoc opts :workspace? true))
      (invalid! (str "Unknown dash option: " a)))))

(defn- home-path
  "p as an absolute path, with a leading ~/ expanded against home, or nil when
  it is neither absolute nor starts with ~/."
  [p home]
  (cond (not (string? p)) nil
        (str/starts-with? p "~/") (str home (subs p 1))
        (.isAbsolute (io/file p)) p))

(defn settings
  "The :dash settings of user-config, the user's cj.edn, as {:projects [dir]
  :workspace dir :pull-requests {:limit :mine-only?}}: :projects a vector of
  absolute or ~/ paths, :workspace true for ~/Code/github.com, an absolute or
  ~/ path for another root, or false (the default) for none, and
  :pull-requests a map of :limit, an integer from 1 to pr-read-limit, and
  :mine-only?, a boolean, over pull-request-defaults; ~/ is expanded against
  home. Throws
  :invalid-config otherwise. A project's .cj/cj.edn is not read: it comes from
  a checkout and does not choose what the dash reads."
  [user-config home]
  (let [v (get user-config :dash {})
        bad! #(throw (ex-info (str ":dash " % " in " (config/user-file)) {:kind :invalid-config :hint "cj config --origin"}))]
    (when-not (map? v) (bad! (str "must be a map, got " (pr-str v))))
    (when-let [unknown (seq (remove #{:projects :workspace :pull-requests} (keys v)))]
      (bad! (str "has unknown keys " (str/join ", " (sort (map pr-str unknown)))
                 "; it takes :projects, :workspace and :pull-requests")))
    (let [{:keys [projects workspace pull-requests] :or {projects [] workspace false pull-requests {}}} v]
      (when-not (and (vector? projects) (every? #(home-path % home) projects))
        (bad! (str ":projects must be a vector of absolute or ~/ paths, got " (pr-str projects))))
      (when-not (or (boolean? workspace) (home-path workspace home))
        (bad! (str ":workspace must be true, false, or an absolute or ~/ path, got " (pr-str workspace))))
      (when-not (and (map? pull-requests) (every? #{:limit :mine-only?} (keys pull-requests))
                     (or (not (contains? pull-requests :limit))
                         (let [n (:limit pull-requests)] (and (int? n) (<= 1 n pr-read-limit))))
                     (or (not (contains? pull-requests :mine-only?)) (boolean? (:mine-only? pull-requests))))
        (bad! (str ":pull-requests must be a map of :limit, an integer from 1 to " pr-read-limit
                   ", and :mine-only?, a boolean, got " (pr-str pull-requests))))
      {:projects (mapv #(home-path % home) projects)
       :workspace (cond (true? workspace) (.getPath (io/file home workspace-root))
                        workspace (home-path workspace home))
       :pull-requests (merge pull-request-defaults pull-requests)})))

(defn- canonical [path] (.getCanonicalPath (io/file path)))

(defn workspace-projects
  "The Git checkouts two levels under root, as in ~/Code/github.com/OWNER/REPO:
  directories that hold a .git, sorted."
  [root]
  (->> (.listFiles (io/file root))
       (filter #(.isDirectory ^java.io.File %))
       (mapcat #(.listFiles ^java.io.File %))
       (filter #(and (.isDirectory ^java.io.File %) (.exists (io/file % ".git"))))
       (map canonical)
       sort
       vec))

(defn projects
  "The directories the dash shows whether or not anything is in flight there:
  opts' --project directories (relative to cwd; each must be a directory),
  the :projects of settings, and with opts' :workspace? or settings'
  :workspace the workspace-projects of settings' :workspace, else of
  ~/Code/github.com."
  [cwd opts settings home]
  (let [flagged (for [dir (:projects opts)
                      :let [f (io/file dir) f (if (.isAbsolute f) f (io/file cwd dir))]]
                  (if (.isDirectory f) (canonical f) (invalid! (str "--project " dir " is not a directory"))))
        root (or (:workspace settings) (when (:workspace? opts) (.getPath (io/file home workspace-root))))]
    (vec (distinct (concat flagged (:projects settings) (when root (workspace-projects root)))))))

(defn project-root
  "The project dir belongs to: the main checkout of the Git repository it is
  in; when dir no longer exists and its parent is REPO.worktrees, REPO beside
  it; else dir itself."
  [dir]
  (let [f (io/file dir)
        parent (.getParentFile f)
        parent-name (some-> parent .getName)
        suffix ".worktrees"]
    (cond
      (.isDirectory f) (canonical (or (try (worktree/main-path (canonical f)) (catch Exception _ nil)) f))
      (and parent-name (str/ends-with? parent-name suffix) (< (count suffix) (count parent-name)))
      (project-root (.getPath (io/file (.getParentFile parent) (subs parent-name 0 (- (count parent-name) (count suffix))))))
      :else (.getPath f))))

(defn- root-of
  "project-root of dir, kept in cache, since it runs git."
  [cache dir]
  (or (get-in @cache [::roots dir])
      (let [root (project-root dir)]
        (swap! cache assoc-in [::roots dir] root)
        root)))

;;;; Sources

(defn- epoch-ms
  "Epoch milliseconds of an ISO-8601 timestamp with Z or an offset, or nil."
  [s]
  (when (string? s)
    (try (.toEpochMilli (.toInstant (OffsetDateTime/parse s))) (catch Exception _ nil))))

(defn- message [^Throwable e] (or (ex-message e) (.getName (class e))))

(defn- budget-arg
  "The --budget-usd N (or --budget-usd=N) among a run's argument strings, as
  a number, or nil."
  [args]
  (some (fn [[a b]]
          (some-> (cond (= "--budget-usd" a) b
                        (and (string? a) (str/starts-with? a "--budget-usd=")) (subs a (count "--budget-usd=")))
                  parse-double))
        (partition-all 2 1 args)))

(defn run-summary
  "A durable run's clajent.durable/status as the dash shows it: cj runs'
  summary (clajent.cli.runs/summary) with :current, the paths of its steps
  that are running, or were running when its owner died (:interrupted), in
  order; :spent-usd, the :cost-usd its completed steps
  stored, summed, when one stored one; :budget-usd, the --budget-usd it was
  started with, when given; and :wave {:wave :waves} when its [:plan] step
  stored a :plan-report, as work-issues --plan does (:wave counts from 0)."
  [root status]
  (let [done (set (keep (fn [[path step]] (when (= :completed (:status step)) path)) (:steps status)))
        values (into {} (keep #(when (and (= :step/completed (:type %)) (done (:path %))) [(:path %) (:value %)]))
                     (durable/journal {:root root :id (:id status)}))
        costs (keep #(let [c (when (map? %) (:cost-usd %))] (when (number? c) c)) (vals values))
        plan (let [v (get values [:plan])] (when (map? v) (:plan-report v)))
        budget (budget-arg (get-in status [:input :args]))]
    (cond-> (assoc (runs/summary root status)
                   :current (->> (:steps status)
                                 (keep (fn [[path step]] (when (#{:running :interrupted} (:status step)) path)))
                                 (sort-by pr-str)
                                 vec))
      (seq costs) (assoc :spent-usd (double (reduce + costs)))
      budget (assoc :budget-usd budget)
      (map? plan) (assoc :wave (select-keys plan [:wave :waves])))))

(defn- journal-stamp [root id]
  (let [f (io/file root id "journal.edn")] [(.lastModified f) (.length f)]))

(defn durable-runs
  "run-summary of every durable run under root, newest first. A run whose
  journal has not changed since cache last summarized it, and that was not
  :running then, keeps that summary: only a journal record changes any other
  status. A journal that cannot be read is left out."
  [root cache]
  (->> (.listFiles (io/file root))
       (filter #(.isFile (io/file % "journal.edn")))
       (map #(.getName ^java.io.File %))
       (keep (fn [id]
               (let [stamp (journal-stamp root id)
                     hit (get-in @cache [::runs id])]
                 (if (and hit (= stamp (:stamp hit)) (not= :running (:status (:summary hit))))
                   (:summary hit)
                   (when-let [summary (try (some->> (durable/status {:root root :id id}) (run-summary root))
                                           (catch Exception _ nil))]
                     (swap! cache assoc-in [::runs id] {:stamp stamp :summary summary})
                     summary)))))
       (sort-by #(or (epoch-ms (:started-at %)) 0) >)
       vec))

(defn- in-flight? [run] (contains? #{:running :waiting :interrupted} (:status run)))

(defn shown-run?
  "Whether a run-summary is on the page at now-ms: while it is :running,
  :waiting or :interrupted, and for run-window-ms after its last record."
  [run now-ms]
  (boolean (or (in-flight? run)
               (some-> (epoch-ms (:updated-at run)) (> (- now-ms run-window-ms))))))

(defn project-runs
  "A project's shown runs, run-summaries newest first, as {:runs :older-runs}:
  :runs those that are :running, :waiting or :interrupted, in order, then the
  finished-runs-per-project most recently updated others, and :older-runs the
  count of the others left out."
  [runs]
  (let [done (sort-by #(or (epoch-ms (:updated-at %)) 0) > (remove in-flight? runs))]
    {:runs (into (filterv in-flight? runs) (take finished-runs-per-project done))
     :older-runs (max 0 (- (count done) finished-runs-per-project))}))

(defn- turn-summary [turn]
  (let [start (epoch-ms (:started-at turn))
        end (epoch-ms (:at turn))]
    (cond-> (select-keys turn [:turn-id :recipe :run :cwd :provider :model :tier :state :started-at :at
                               :cj/receipt :last-event :events :status :session :error])
      (:pid (:owner turn)) (assoc :pid (:pid (:owner turn)))
      (and (not= :running (:state turn)) start end)
      (assoc :elapsed-ms (if (= :finished (:state turn)) (or (:duration-ms turn) (- end start)) (- end start))))))

(defn live-turns
  "The turns of the receipt files under root (clajent.cli.receipts/scan) that
  are :running, or :finished or :abandoned with a last receipt within
  turn-window-ms of now-ms, newest first. Each has the facts of its receipts
  (:turn-id :recipe :run :cwd :provider :model :tier :state :started-at, :at
  and :cj/receipt of its latest receipt, :last-event and :events from its
  latest :status receipt, and :status :session :error once finished), :pid
  of the cj process that runs it, and once it is not running, :elapsed-ms:
  its :duration-ms once finished, and until its last receipt when abandoned.
  A running turn has no :elapsed-ms, so its summary changes only with its
  receipts; the page counts from :started-at."
  [root now-ms]
  (->> (receipts/scan root)
       (mapcat :turns)
       (filter #(or (= :running (:state %))
                    (some-> (epoch-ms (:at %)) (> (- now-ms turn-window-ms)))))
       (map turn-summary)
       (sort-by #(or (epoch-ms (:started-at %)) 0) >)
       vec))

(defn worktrees
  "The worktrees of the repository at project (clajent.worktree/list): :path
  :branch :main? :dirty? :claimed? and, for a claim or lock, :owner with :live?
  for a cj claim."
  [project]
  (mapv #(select-keys % [:path :branch :main? :detached? :prunable? :dirty? :ahead :behind :claimed? :owner])
        (worktree/list project)))

(def pr-fields
  "The gh pr list fields open-prs reads."
  ["number" "title" "url" "isDraft" "author" "headRefName" "reviewDecision" "statusCheckRollup" "updatedAt"])

(defn- check-bucket
  "The gh pr checks bucket of a statusCheckRollup entry, a check run or a
  commit status, or nil when its state is not one gh names."
  [check]
  (if (= "StatusContext" (get check "__typename"))
    (case (get check "state")
      "SUCCESS" "pass"
      ("PENDING" "EXPECTED") "pending"
      ("FAILURE" "ERROR") "fail"
      nil)
    (if (not= "COMPLETED" (get check "status"))
      "pending"
      (case (get check "conclusion")
        ("SUCCESS" "NEUTRAL") "pass"
        "SKIPPED" "skipping"
        "CANCELLED" "cancel"
        ("FAILURE" "TIMED_OUT" "ACTION_REQUIRED" "STARTUP_FAILURE" "STALE") "fail"
        nil))))

(defn pr-summary
  "A gh pr list row with pr-fields as the dash shows it: :number :title :url
  :draft? :branch :updated-at, :author, its author's login (nil when gh
  gives none), :review from reviewDecision (:approved, :changes-requested,
  :review-required, or nil), and :checks, the clajent.gh/summarize-checks
  :state of its statusCheckRollup (:none without checks), with
  :check-counts, its nonzero counts. Whether it is the user's own (:mine?)
  is added once the user's login is known (see viewer)."
  [row]
  (let [{:keys [state counts]} (gh/summarize-checks (mapv (fn [c] {"bucket" (check-bucket c)})
                                                          (or (get row "statusCheckRollup") [])))]
    {:number (get row "number") :title (get row "title") :url (get row "url")
     :draft? (boolean (get row "isDraft")) :branch (get row "headRefName") :updated-at (get row "updatedAt")
     :author (get-in row ["author" "login"])
     :review (some-> (get row "reviewDecision") not-empty str/lower-case (str/replace "_" "-") keyword)
     :checks state
     :check-counts (into {} (filter (comp pos? val)) counts)}))

(defn- note!
  "Throw message as a note: a state the page shows quietly, not an error."
  [message kind]
  (throw (ex-info message {:kind kind ::note true})))

(defn- url-host [url]
  (when (string? url) (try (.getHost (java.net.URI. url)) (catch Exception _ nil))))

(defn viewer
  "The login gh is authenticated as on host, through gh api user with GH_HOST
  host in project. Throws when gh fails or names no login."
  [project host]
  (or (get (gh/api "user" {:cwd project :env {"GH_HOST" host}}) "login")
      (throw (ex-info (str "gh api user named no login on " host) {:kind :no-login}))))

(defn open-prs
  "The first pr-read-limit open pull requests of the repository at project,
  through gh pr list, as pr-summary maps. A repository without a remote, as
  a new local one is, throws a note (:no-remote) without running gh."
  [project]
  (when (str/blank? (git/git project "remote"))
    (note! "no GitHub remote" :no-remote))
  (mapv pr-summary (gh/pr-list {:cwd project :state "open" :limit pr-read-limit :fields pr-fields})))

(defn- attention? [pr]
  (or (= :fail (:checks pr)) (= :changes-requested (:review pr))))

(defn- maybe-mine?
  "Whether pr may be the user's own: it is, or whose it is is not known (it
  has no :mine?, as before the user's login has been read or when it could
  not be)."
  [pr]
  (get pr :mine? true))

(defn project-prs
  "The open pull requests a project lists, of prs (pr-summary maps), as {:prs
  :other-prs}: :prs the user's own (:mine?) with failing checks or changes
  requested, the user's other ones, the others with failing checks or changes
  requested, then the rest, each most recently updated first and then by
  number, highest first, up to the :limit of options. With its :mine-only?,
  only the user's own, or every one while whose they are is not known.
  :other-prs counts those left out."
  [prs {:keys [limit mine-only?]}]
  (let [listed (sort-by (juxt (comp not true? :mine?) (comp not attention?)
                              #(- (or (epoch-ms (:updated-at %)) 0)) #(- (or (:number %) 0)))
                        (if mine-only? (filter maybe-mine? prs) prs))
        shown (vec (take limit listed))]
    {:prs shown :other-prs (- (count prs) (count shown))}))

(defn- pulls-url
  "The pull request page of the repository of prs, from the url of one."
  [prs]
  (some #(when-let [[_ repo] (some->> (:url %) (re-find #"^(https?://.+)/pull/\d+$"))] (str repo "/pulls"))
        prs))

(defn- session-summary
  "A recall session as a project shows it, with :worktree, the directory
  under the project's REPO.worktrees it was recorded in, and :issue, the N of
  a worktree named issue-N-..., when it has them."
  [project session]
  (let [prefix (str project ".worktrees/")
        cwd (:cwd session)
        wt (when (and (string? cwd) (str/starts-with? cwd prefix))
             (first (str/split (subs cwd (count prefix)) #"/")))
        issue (some->> wt (re-find #"^issue-(\d+)(?:-|$)") second parse-long)]
    (cond-> (select-keys session [:provider :id :title :cwd :started-at :last-event-at])
      (seq wt) (assoc :worktree wt)
      issue (assoc :issue issue))))

(defn- project-sessions [ctx project]
  (->> [project (str project ".worktrees")]
       (mapcat #(:sessions (recall/list-sessions (assoc ctx :cwd %) {:recent sessions-per-project})))
       (sort-by #(or (some epoch-ms [(:last-event-at %) (:started-at %)]) Long/MIN_VALUE) >)
       (take sessions-per-project)
       (mapv #(session-summary project %))))

(defn- stopping?
  "Whether the read on this thread should stop: it was interrupted, or
  sources' :running? is false."
  [sources]
  (or (.isInterrupted (Thread/currentThread))
      (some-> (:running? sources) deref not)))

(defn recent-sessions
  "The sessions-per-project latest Claude and Codex sessions of each of
  projects, recorded in the project or below or in its REPO.worktrees, by
  last activity, newest first, by project: {:provider :id :title :cwd
  :started-at :last-event-at}, with :worktree and :issue for a session in an
  issue-N-... worktree. They come from the cj recall index, with the
  pod-sqlite and zstd cj recall uses from :env and :user-config of sources.
  The index is first brought up to date with every archive file, in batches,
  as cj recall index does (clajent.cli.recall/index-command), so sessions
  recorded since it was last refreshed are in it; between batches, the read
  stops with an InterruptedException when stopping? holds. Throws a note
  without pod-sqlite (:pod-unavailable) and when the index file does not
  exist (:index-missing), so the dash never creates the index; throws
  :index-unavailable when it cannot be opened. It never falls back to
  scanning the archives."
  [projects {:keys [env home user-config] :as sources}]
  (let [pod (or (:binary (recall/pod-sqlite env))
                (note! "Recent sessions need pod-sqlite; see cj doctor" :pod-unavailable))
        ctx {:cwd (first projects) :env env :home home :pod pod :zstd (:binary (recall/zstd user-config env))}
        _ (when-not (.isFile (io/file (recall/index-path ctx)))
            (note! "Recent sessions come from the cj recall index; run cj recall index to create it" :index-missing))
        _ (recall/index-command (assoc ctx :progress (fn [_] (when (stopping? sources)
                                                               (throw (InterruptedException. "cj dash stopped")))))
                                {})
        r (recall/answer ctx (fn [ctx]
                               (if (:pod ctx)
                                 {:by-project (into {} (for [p projects] [p (project-sessions ctx p)]))}
                                 {})))]
    (if-let [problem (get-in r [:index :problem])]
      (throw (ex-info problem {:kind :index-unavailable}))
      (:by-project r))))

(defn- cached!
  "The :cache entry of sources for key: {:value :at}, {:error message :at},
  or {:note message :at} when the read threw a note, nil before the first
  read finishes. When there is none, or it is older than ttl-ms (or an
  :error older than remote-ttl-ms, when that is shorter), (f) runs on a new
  daemon thread, kept in the :workers of sources until it ends, to replace
  it, unless such a read is under way. Once :running? is false, no
  read starts, and a read that ends leaves the cache as it is. A read starts
  while holding :workers as a lock, which stop! takes to set :running? false,
  so every read that starts is in :workers when stop! looks."
  [{:keys [cache workers running?]} key ttl-ms f]
  (let [now (System/currentTimeMillis)
        due? (fn [e] (and (not (:reading? e))
                          (or (nil? (:at e))
                              (< (if (:error e) (min ttl-ms remote-ttl-ms) ttl-ms) (- now (:at e))))))]
    (locking workers
      (when @running?
        (let [[before _] (swap-vals! cache update key #(if (due? %) (assoc % :reading? true) %))]
          (when (due? (get before key))
            (let [t (Thread. ^Runnable
                             (fn []
                               (try (let [entry (try {:value (f)}
                                                     (catch Throwable e {(if (::note (ex-data e)) :note :error) (message e)}))]
                                      (when @running? (swap! cache assoc key (assoc entry :at (System/currentTimeMillis)))))
                                    (finally (swap! workers disj (Thread/currentThread)))))
                             "cj-dash-read")]
              (.setDaemon t true)
              (swap! workers conj t)
              (.start t))))))
    (dissoc (get @cache key) :reading?)))

;;;; Snapshot

(defn project-counts
  "What in a project entry needs a look, as the page's summary counts it:
  :running-turns, :waiting-gates (the pending gates of its runs),
  :interrupted-runs and :failing-checks, the pull requests of prs, every one
  read whether the entry lists it or not, whose checks fail and that are the
  user's own, or all of those while whose they are is not known; each only
  when nonzero."
  [{:keys [runs turns]} prs]
  (into {} (filter (comp pos? val))
        {:running-turns (count (filter #(= :running (:state %)) turns))
         :waiting-gates (count (mapcat :gates runs))
         :interrupted-runs (count (filter #(= :interrupted (:status %)) runs))
         :failing-checks (count (filter #(and (= :fail (:checks %)) (maybe-mine? %)) prs))}))

(defn activity
  "How active a project entry is at now-ms: :active with a running turn, a
  running or waiting durable run, or a pending gate; else :recent with any
  run or turn on the page, a worktree claimed by a live cj process, or a
  session whose last activity is within recent-window-ms; else :quiet."
  [{:keys [runs turns worktrees sessions]} now-ms]
  (cond
    (or (some #(= :running (:state %)) turns)
        (some #(#{:running :waiting} (:status %)) runs)
        (some (comp seq :gates) runs))
    :active
    (or (seq runs) (seq turns)
        (some #(true? (get-in % [:owner :live?])) worktrees)
        (some #(some-> (some epoch-ms [(:last-event-at %) (:started-at %)]) (> (- now-ms recent-window-ms))) sessions))
    :recent
    :else :quiet))

(def ^:private activity-rank {:active 0 :recent 1 :quiet 2})

(defn order-projects
  "Project entries in the order the page shows them: by activity (:active,
  then :recent, then :quiet), then in the order of configured, the project
  paths the dash was given, with the others after them, by path."
  [entries configured]
  (let [index (zipmap (distinct configured) (range))]
    (vec (sort-by (juxt (comp activity-rank :activity) #(get index (:path %) (count index)) :path) entries))))

(defn- with-owners
  "prs with :mine?, whether login is each one's author, when login is known."
  [prs login]
  (cond->> prs login (mapv #(assoc % :mine? (= login (:author %))))))

(defn- project-entry [sources now path runs turns sessions]
  (let [wt (try {:value (worktrees path)} (catch Exception e {:error (message e)}))
        prs (cached! sources [::prs path] remote-ttl-ms #((:open-prs sources open-prs) path))
        host (some #(url-host (:url %)) (:value prs))
        login (when host (cached! sources [::viewer host] viewer-ttl-ms #((:viewer sources viewer) path host)))
        {:keys [runs older-runs]} (project-runs runs)
        all-prs (some-> (:value prs) (with-owners (:value login)))
        listed (when all-prs (project-prs all-prs (merge pull-request-defaults (:pull-requests sources))))
        url (pulls-url all-prs)
        errors (cond-> {}
                 (:error wt) (assoc :worktrees (:error wt))
                 (:error prs) (assoc :prs (:error prs))
                 (:error login) (assoc :viewer (:error login)))
        entry (cond-> {:path path :name (.getName (io/file path))
                       :runs runs :turns (vec turns) :worktrees (:value wt) :prs (:prs listed)
                       :sessions sessions}
                (pos? older-runs) (assoc :older-runs older-runs)
                (pos? (:other-prs listed 0)) (assoc :other-prs (:other-prs listed))
                (= pr-read-limit (count all-prs)) (assoc :more-prs? true)
                url (assoc :prs-url url)
                (seq errors) (assoc :errors errors)
                (:note prs) (assoc :notes {:prs (:note prs)}))]
    (assoc entry :activity (activity entry now) :counts (project-counts entry all-prs))))

(defn snapshot
  "The dash's snapshot (see the namespace docstring) from sources: the
  durable runs under :runs-root, the receipt files under :receipts-root, the
  :projects directories (see projects), and :env :home :user-config for
  recent-sessions. :cache, an atom, keeps project roots, run summaries, pull
  requests and sessions between snapshots. Sessions are read for every
  project at once and one read at a time, so a project that appears while a
  read is under way, or within remote-ttl-ms of the last one, gets its
  sessions with the next read. :pull-requests, as settings returns it, sets
  how each project lists its pull requests (pull-request-defaults when not
  given). :open-prs, :viewer and :recent-sessions, when given, replace those
  functions; the user's login on a host is read once a project's pull
  requests on it have been read and there are some, for every project on
  that host at once. :workers, an atom of a set, holds the threads reading
  pull requests, logins and sessions while they run; once :running?, an
  atom, is false, no read starts and those under way leave the cache alone
  (start! sets both)."
  [sources]
  (let [{:keys [runs-root receipts-root cache] :as sources} (merge {:workers (atom #{}) :running? (atom true)} sources)
        now (System/currentTimeMillis)
        project-of #(root-of cache %)
        runs (filter #(and (:cwd %) (shown-run? % now)) (durable-runs runs-root cache))
        turns (filter :cwd (live-turns receipts-root now))
        runs-by (group-by (comp project-of :cwd) runs)
        turns-by (group-by (comp project-of :cwd) turns)
        configured (map project-of (:projects sources))
        paths (vec (sort (distinct (concat configured (keys runs-by) (keys turns-by)))))
        sessions (when (seq paths)
                   (cached! sources ::sessions remote-ttl-ms
                            #((:recent-sessions sources recent-sessions) paths sources)))
        entries (mapv #(project-entry sources now % (runs-by % []) (turns-by % []) (get-in sessions [:value %])) paths)]
    (cond-> {:at (str (Instant/ofEpochMilli now))
             :projects (order-projects entries configured)
             :summary (reduce #(merge-with + %1 %2) {} (map :counts entries))}
      (:error sessions) (assoc :errors {:sessions (:error sessions)})
      (:note sessions) (assoc :notes {:sessions (:note sessions)}))))

(defn changed?
  "Whether snapshot b says something a does not: they differ other than in :at."
  [a b]
  (not= (dissoc a :at) (dissoc b :at)))

;;;; Server

(def ^:private page (delay (slurp (io/resource "clajent/cli/dash.html") :encoding "UTF-8")))

(def cdn-scripts
  "The scripts the page loads, each at a pinned version with the integrity
  hash its script tag carries, so a changed file does not run."
  {"https://cdn.jsdelivr.net/npm/scittle@0.8.33/dist/scittle.js"
   "sha384-kytuseyo4jKo4Y7OmrbKV5/Cg+KeBJmeYWle+isCUJcjlGOT66FAtqz4k6igqExa"
   "https://cdn.jsdelivr.net/npm/react@18.3.1/umd/react.production.min.js"
   "sha384-DGyLxAyjq0f9SPpVevD6IgztCFlnMF6oW/XQGmfe+IsZ8TqEiDrcHkMLKI6fiB/Z"
   "https://cdn.jsdelivr.net/npm/react-dom@18.3.1/umd/react-dom.production.min.js"
   "sha384-gTGxhz21lVGYNMcdJOyq01Edg0jhn/c22nsx0kyqP0TxaV5WVdsSH1fSDUf5YJj1"
   "https://cdn.jsdelivr.net/npm/scittle@0.8.33/dist/scittle.reagent.js"
   "sha384-++S8+b3sxDcti9qggw9GfLkp+xV+gNlIcv7JwPTJBvMtws6H3JbS4lXrd70/ZKJs"})

(def content-security-policy
  "The page's Content-Security-Policy: scripts only from cdn-scripts (scittle
  interprets the page's ClojureScript, so it needs no eval); its own inline
  style; connections only to this server, for /events; nothing else."
  (str "default-src 'none'; script-src " (str/join " " (sort (keys cdn-scripts))) "; "
       "style-src 'unsafe-inline'; connect-src 'self'; base-uri 'none'; form-action 'none'; frame-ancestors 'none'"))

(defn- text [status body]
  {:status status :headers {"content-type" "text/plain; charset=utf-8"} :body body})

(defn- local-host?
  "Whether a request's Host header names this server: 127.0.0.1 or localhost
  on port."
  [host-header port]
  (contains? #{(str "127.0.0.1:" port) (str "localhost:" port)} (some-> host-header str/lower-case)))

(defn- stream!
  "Send state's snapshot as a \"snapshot\" event now and on each change, and a
  \"ping\" event after heartbeat-ms without one, until the client goes or
  running? is false."
  [state running? emit!]
  (loop [sent nil quiet 0]
    (let [{:keys [version text]} @state]
      (cond
        (not @running?) nil
        (not= version sent) (when (emit! {:event "snapshot" :data text}) (recur version 0))
        (<= heartbeat-ms quiet) (when (emit! {:event "ping"}) (recur sent 0))
        :else (do (Thread/sleep 100) (recur sent (+ quiet 100)))))))

(def ^:private event-headers
  "The headers clajent.http sends for an event stream, for HEAD /events."
  {"content-type" "text/event-stream; charset=utf-8" "cache-control" "no-cache"})

(defn handler
  "The dash's request handler over state, an atom of {:version :snapshot
  :text}, for a server on port (a promise or delay of it). HEAD gets GET's
  status and headers without a body (http-kit leaves it out), and HEAD
  /events starts no stream."
  [state running? port]
  (fn [{:keys [method path headers]}]
    (cond
      (not (local-host? (get headers "host") @port)) (text 403 "Forbidden")
      (not (#{:get :head} method)) (assoc-in (text 405 "Method Not Allowed") [:headers "allow"] "GET, HEAD")
      :else (case path
              "/" {:headers {"content-type" "text/html; charset=utf-8"
                             "content-security-policy" content-security-policy}
                   :body @page}
              "/snapshot.edn" {:headers {"content-type" "application/edn; charset=utf-8"} :body (:text @state)}
              "/events" (if (= :head method)
                          {:headers event-headers}
                          {:sse #(stream! state running? %)})
              (text 404 "Not Found")))))

(defn refresh!
  "Rebuild the snapshot from sources into state, an atom of {:version
  :snapshot :text}; :version and :text change only when the snapshot does
  (changed?). A snapshot that throws keeps the last one, with :error."
  [state sources]
  (let [built (try (snapshot sources)
                   (catch Throwable e (assoc (:snapshot @state) :error (message e))))]
    (swap! state (fn [{:keys [version snapshot] :as current}]
                   (if (or (nil? version) (changed? snapshot built))
                     {:version (inc (or version 0)) :snapshot built :text (pr-str built)}
                     current)))))

(defn start!
  "Start a dash on 127.0.0.1 and :port (0 picks a free one) over sources (see
  snapshot; :cache defaults to a new atom), after building the first
  snapshot, and rebuild it every :refresh-ms (refresh-ms). Returns
  {:host :port :url}, to pass to stop!."
  [{:keys [port] :as options}]
  (let [running? (atom true)
        workers (atom #{})
        sources (merge {:cache (atom {})} (dissoc options :port :refresh-ms) {:running? running? :workers workers})
        interval (get options :refresh-ms refresh-ms)
        state (atom {})
        bound (promise)
        _ (refresh! state sources)
        server (http/serve! {:host host :port (or port 0) :handler (handler state running? bound)})
        _ (deliver bound (:port server))
        thread (doto (Thread. ^Runnable
                              (fn []
                                (try (while @running?
                                       (Thread/sleep (long interval))
                                       (refresh! state sources))
                                     (catch InterruptedException _ nil)))
                              "cj-dash-refresh")
                 (.setDaemon true)
                 (.start))]
    (with-meta server {::server server ::state state
                       ::stop (fn []
                                (locking workers (reset! running? false))
                                (.interrupt thread)
                                (.join thread (long stop-wait-ms))
                                (let [reads @workers]
                                  (run! #(.interrupt ^Thread %) reads)
                                  (run! #(.join ^Thread % (long stop-wait-ms)) reads)))})))

(defn stop!
  "Stop a dash from start!: its refresh thread, then the reads of pull
  requests and sessions under way, which are interrupted (a recall index
  refresh stops between batches; a gh process already started is no longer
  waited for); each has stopped when this returns, or been given
  stop-wait-ms; then its event streams and its server. A refresh still under
  way after that starts no reads."
  [dash]
  ((::stop (meta dash)))
  (http/stop! (::server (meta dash))))

(defn serve!
  "cj dash in this process: start! over this process's durable runs, receipt
  files, recall index and the projects (see projects) for cwd and opts, print
  {:url} as EDN, and block until the process is interrupted, then stop! it."
  [cwd opts]
  (let [env (System/getenv)
        home (System/getProperty "user.home")
        user-config (config/read-file (config/user-file))
        configured (settings user-config home)
        dash (start! {:port (:port opts)
                      :runs-root (runs/default-root)
                      :receipts-root (receipts/default-root)
                      :projects (projects cwd opts configured home)
                      :pull-requests (:pull-requests configured)
                      :env env :home home :user-config user-config})]
    (.addShutdownHook (Runtime/getRuntime) (Thread. #(stop! dash)))
    (pprint/pprint (select-keys dash [:url]))
    (flush)
    @(promise)))
