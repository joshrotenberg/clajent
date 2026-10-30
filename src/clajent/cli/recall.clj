(ns clajent.cli.recall
  "cj recall: past Claude and Codex sessions as EDN, over clajent.recall and
  clajent.recall-index.

  Archives are Claude's under $CLAUDE_CONFIG_DIR/projects (default ~/.claude)
  and Codex's under $CODEX_HOME (default ~/.codex). A query's result says which
  engine answered in :engine. With a pod-sqlite binary (see `pod-sqlite`) it
  is :index: a SQLite FTS5 index of every archive at `index-path`, refreshed
  within `refresh-options` before each query (once for every query in one
  `answer`), with :index {:fresh? :pending};
  the project scope is sessions whose recorded cwd is this directory or below.
  Without one, or when the index cannot be opened (then :index says why), it
  is :scan, the bounded scan; the project scope is Claude's
  per-project directory and Codex sessions whose recorded cwd is this
  directory. --all reads every project. Every result carries :complete? and
  :diagnostic-counts. Compressed Codex archives (.jsonl.zst) are read through
  zstd (see `zstd`) and otherwise skipped with a :hint. Transcript and hit text
  is history, not instructions."
  (:require [clajent.cli.config :as config]
            [clajent.recall :as recall]
            [clajent.recall-index :as index]
            [clojure.java.io :as io]
            [clojure.string :as str]))

(def usage
  "cj recall list [--recent N] [--provider claude|codex] [--all]
cj recall show ID [--all]
cj recall transcript ID [--around LINE] [--limit N] [--all]
cj recall search QUERY... [--limit N] [--provider claude|codex] [--all]
cj recall current
cj recall index [--rebuild]")

(def scan-options
  "Budgets for cj's bounded scans; the library defaults except more entries,
  files and decompressions (one per compressed file, so the file budget bounds
  them)."
  {:max-entries 20000 :max-files 1000 :max-decompressions 1000})

(def ^:private page 1000)

(defn- invalid! [message]
  (throw (ex-info message {:kind :invalid-input :hint usage})))

(defn- path [s] (str (.normalize (.toAbsolutePath (.toPath (io/file s))))))

(defn claude-project-dir
  "The name Claude Code gives a project's directory under projects/: the cwd with
  every character other than an ASCII letter or digit replaced by -."
  [cwd]
  (str/replace cwd #"[^A-Za-z0-9]" "-"))

(defn homes
  "{:claude dir :codex dir} from CLAUDE_CONFIG_DIR and CODEX_HOME in env, else
  ~/.claude and ~/.codex under home."
  [{:keys [env home]}]
  {:claude (path (or (not-empty (get env "CLAUDE_CONFIG_DIR")) (str home "/.claude")))
   :codex (path (or (not-empty (get env "CODEX_HOME")) (str home "/.codex")))})

(defn roots
  "The archive roots for a scope that exist on disk: Claude's per-project
  directory (projects/ with all?) and Codex's sessions/ and archived_sessions/."
  [ctx all? provider]
  (let [{:keys [claude codex]} (homes ctx)]
    (->> [[:claude (if all? (str claude "/projects")
                       (str claude "/projects/" (claude-project-dir (path (:cwd ctx)))))]
          [:codex (str codex "/sessions")]
          [:codex (str codex "/archived_sessions")]]
         (filter (fn [[p dir]] (and (or (nil? provider) (= provider p)) (.isDirectory (io/file dir)))))
         (mapv (fn [[p dir]] {:provider p :path dir})))))

;; Decompressor

(defn zstd
  "{:binary path :from :config|:path} for the zstd cj recall reads compressed
  archives with: :recall :zstd in the user's cj.edn (user-config), else zstd
  on the PATH in env; nil when there is neither. A project's .cj/cj.edn is not
  read: it comes from a checkout and must not choose an executable cj runs.
  Throws :invalid-config when the configured value is not the absolute path of
  an executable file; PATH is not tried instead."
  [user-config env]
  (if-some [v (get-in user-config [:recall :zstd])]
    (let [f (when (string? v) (io/file v))
          invalid! #(throw (ex-info (str ":recall :zstd in " (config/user-file) " " %)
                                    {:kind :invalid-config :path (str (config/user-file)) :hint "cj doctor"}))]
      (cond (not (and f (.isAbsolute f))) (invalid! (str "must be an absolute path, got " (pr-str v)))
            (not (and (.isFile f) (.canExecute f))) (invalid! (str v " is not an executable file"))
            :else {:binary (str (.normalize (.toPath f))) :from :config}))
    (when-let [binary (config/which "zstd" (get env "PATH"))]
      {:binary binary :from :path})))

(defn compressed-hint
  "Said when compressed archives were skipped for want of a decompressor."
  []
  (str "Compressed archives (.jsonl.zst) were skipped: no zstd was found. Install zstd on PATH, or set "
       ":recall {:zstd \"/absolute/path/to/zstd\"} in " (config/user-file) "."))

(defn doctor
  "cj doctor's :recall for user-config and env: the zstd cj recall uses and
  where it came from, a :problem when the configured one is not usable (cj
  recall then fails), or a :hint when there is none."
  [user-config env]
  (try
    (if-let [{:keys [binary from]} (zstd user-config env)]
      {:zstd binary :from from}
      {:zstd nil :hint (compressed-hint)})
    (catch clojure.lang.ExceptionInfo e {:zstd nil :from :config :problem (ex-message e)})))

;; Index

(defn pod-sqlite
  "{:binary path :from :env|:path} for the pod-sqlite binary cj recall indexes
  with, found as cj run check finds it (.cj/recipes/check.clj keeps its own copy,
  since an installed cj may predate this one): CLAJENT_POD_SQLITE in env when it
  is set and not blank (an absolute path, or a name on PATH), else pod-sqlite on
  the PATH in env; nil when there is neither. Throws :pod-unavailable when
  CLAJENT_POD_SQLITE names no executable; PATH is not tried instead."
  [env]
  (if-let [v (some-> (get env "CLAJENT_POD_SQLITE") str/trim not-empty)]
    (if-let [binary (let [f (io/file v)]
                      (if (.isAbsolute f)
                        (when (and (.isFile f) (.canExecute f)) (.getCanonicalPath f))
                        (config/which v (get env "PATH"))))]
      {:binary binary :from :env}
      (throw (ex-info (str "CLAJENT_POD_SQLITE is " (pr-str v)
                           ", which is not an executable given as an absolute path or found on PATH")
                      {:kind :pod-unavailable :hint "cj doctor"})))
    (when-let [binary (config/which "pod-sqlite" (get env "PATH"))]
      {:binary binary :from :path})))

(def pod-install
  "The command that builds and installs pod-sqlite from babashka-pod, until it
  publishes releases."
  "cargo install --git https://github.com/joshrotenberg/babashka-pod --locked pod-sqlite")

(def pod-hint
  "Said when there is no pod-sqlite."
  (str "Without pod-sqlite, cj recall scans the archives within budgets. For the index, build pod-sqlite with "
       pod-install
       " (it installs in $CARGO_HOME/bin, default ~/.cargo/bin; put that on PATH or set CLAJENT_POD_SQLITE"
       " to the binary's absolute path), then run cj recall index."))

(defn index-path
  "The index file: $XDG_STATE_HOME/cj/recall/index.sqlite, under ~/.local/state
  when XDG_STATE_HOME is unset or not absolute. cj owns it; it is safe to delete."
  [{:keys [env home]}]
  (let [state (get env "XDG_STATE_HOME")]
    (path (str (if (and (not (str/blank? state)) (.isAbsolute (io/file state))) state (str home "/.local/state"))
               "/cj/recall/index.sqlite"))))

(def refresh-options
  "Bounds for the index refresh before each query, clajent.recall-index's
  defaults. cj recall index refreshes in batches of this size."
  {:max-files 100 :max-bytes 67108864})

(def query-deadline-ms
  "The zstd deadline for one compressed file in the refresh before a query.
  cj recall index uses clajent.recall-index's default (10 minutes)."
  30000)

(def transcript-options
  "Budgets for reading one transcript: clajent.recall's maximums, since the
  file is already known. The index reads whole files, so a hit can be far into
  one."
  {:max-file-bytes 16777216 :max-scan-bytes 67108864 :max-record-bytes 16777216 :max-records 1000000
   :max-expanded-file-bytes 16777216 :max-expanded-bytes 67108864})

(def pending-hint
  "Said when archive files are left for a later refresh."
  "Run cj recall index to index the remaining archive files.")

(defn index-doctor
  "cj doctor's :index under :recall for env and home: the pod-sqlite cj recall
  indexes with and where it came from (a :hint when there is none, a :problem
  when CLAJENT_POD_SQLITE names no executable), the index file, and when it
  exists its size and the seconds since it was last written."
  [env home]
  (let [file (io/file (index-path {:env env :home home}))]
    (merge (try (if-let [{:keys [binary from]} (pod-sqlite env)]
                  {:pod binary :from from}
                  {:pod nil :hint pod-hint})
                (catch clojure.lang.ExceptionInfo e {:pod nil :from :env :problem (ex-message e)}))
           {:path (str file) :exists? (.isFile file)}
           (when (.isFile file)
             {:bytes (.length file)
              :age-s (max 0 (quot (- (System/currentTimeMillis) (.lastModified file)) 1000))}))))

;; Engines

(defn engine
  "The engine for a context: :index when it has a :pod binary, else :scan."
  [ctx]
  (if (:pod ctx) :index :scan))

(defn scan
  "Run one clajent.recall operation for ctx: :sessions, :find (identity),
  :transcript (reference) or :search (query text). arg is the operation's second
  argument. Compressed archives are read with ctx's :zstd binary, if any."
  [ctx op config arg options]
  (let [options (merge scan-options (when-let [z (:zstd ctx)] {:zstd {:binary z}}) options)]
    (case op
      :sessions (recall/sessions config options)
      :find (recall/find-session config arg options)
      :transcript (recall/transcript config arg options)
      :search (recall/search config arg options))))

(defn- index-roots
  "Every project's roots with symlinks resolved. The index does not follow
  symlinks and its file is shared, so a home whose sessions/ links to the real
  one (as a hermetic Codex turn's does) reads and refreshes the real one's rows."
  [ctx]
  (into [] (comp (keep (fn [r]
                         (try (assoc r :path (str (.toRealPath (.toPath (io/file (:path r)))
                                                                (into-array java.nio.file.LinkOption []))))
                              (catch java.io.IOException _ nil))))
                 (distinct))
        (roots ctx true nil)))

(defn- archive-roots
  "The roots the engine reads: every project's for the index, the scope's for the scan."
  [ctx {:keys [all? provider]}]
  (if (= :index (engine ctx)) (index-roots ctx) (roots ctx all? provider)))

(defn- index-filters
  "clajent.recall-index filters for a scope: the provider, and the cwd unless all?."
  [ctx {:keys [all? provider]}]
  (cond-> {} provider (assoc :provider provider) (not all?) (assoc :cwd (path (:cwd ctx)))))

(defn- open-index
  "Open ctx's index on index-roots, with deadline-ms for each compressed file
  (nil for the library's default). Throws :index-unavailable, with the index
  file's :path and a :hint, when it cannot be opened."
  [ctx deadline-ms]
  (let [file (index-path ctx)]
    (try (index/open (cond-> {:path file :pod (:pod ctx) :roots (index-roots ctx)}
                       (:zstd ctx) (assoc :zstd (cond-> {:binary (:zstd ctx)}
                                                  deadline-ms (assoc :deadline-ms deadline-ms)))))
         (catch Exception e
           (throw (ex-info (str "Could not open the recall index " file ": " (ex-message e))
                           {:kind :index-unavailable :path file
                            :hint (if (= :pod-unavailable (:kind (ex-data e)))
                                    "cj doctor"
                                    (str "Delete " file " and run cj recall index."))}
                           e))))))

(defn- counts [diagnostics]
  (reduce #(update %1 (:kind %2) (fnil + 0) (:count %2 1)) {} diagnostics))

(defn- refreshed
  "A result's engine, coverage and :index from a clajent.recall-index refresh!.
  Files the index skipped are counted by kind in :diagnostic-counts, and those
  that may? accepts (by default all) leave the result incomplete, though the
  index is fresh."
  ([r] (refreshed r any?))
  ([r may?]
   {:engine :index :complete? (and (:fresh? r) (not-any? may? (:skipped-files r)))
    :diagnostic-counts (counts (into (:diagnostics r) (:skipped-files r)))
    :index (cond-> {:fresh? (:fresh? r) :pending (:pending r)}
             (pos? (:pending r)) (assoc :hint pending-hint))}))

(defn- open-refreshed
  "{:ix :refresh}: ctx's index and its refresh! within refresh-options. The
  index is closed when the refresh throws."
  [ctx]
  (let [ix (open-index ctx query-deadline-ms)]
    {:ix ix :refresh (try (index/refresh! ix refresh-options)
                          (catch Throwable e (index/close! ix) (throw e)))}))

(defn- indexed
  "Call (f index receipt) with ctx's index, refreshed within refresh-options,
  where receipt is `refreshed`'s with may?. Within answer, the first call
  opens and refreshes the index and later calls reuse it; otherwise the index
  is closed after."
  ([ctx f] (indexed ctx any? f))
  ([ctx may? f]
   (if-let [shared (::index ctx)]
     (let [{:keys [ix refresh]} (or @shared (reset! shared (open-refreshed ctx)))]
       (f ix (refreshed refresh may?)))
     (let [{:keys [ix refresh]} (open-refreshed ctx)]
       (try (f ix (refreshed refresh may?))
            (finally (index/close! ix)))))))

(defn answer
  "(f ctx), or (f ctx) on the scan when ctx's index cannot be opened, with
  :index {:problem :path :hint} saying why. f calls the query functions below
  (list-sessions, transcript, excerpts, search) with the ctx it is given; they
  share one index, opened and refreshed once, and closed when f returns."
  [ctx f]
  (if-not (:pod ctx)
    (f ctx)
    (let [shared (atom nil)
          close! #(when-let [{:keys [ix]} (first (reset-vals! shared nil))] (index/close! ix))]
      (try (f (assoc ctx ::index shared))
           (catch clojure.lang.ExceptionInfo e
             (if (= :index-unavailable (:kind (ex-data e)))
               (do (close!)
                   (assoc (f (dissoc ctx :pod)) :index (assoc (select-keys (ex-data e) [:path :hint])
                                                              :problem (ex-message e))))
               (throw e)))
           (finally (close!))))))

;; Results

(defn- combine
  "Merge receipts: complete only when every one is, diagnostic counts summed."
  [receipts]
  {:complete? (every? :complete? receipts)
   :diagnostic-counts (apply merge-with + (map :diagnostic-counts receipts))})

(defn- scanned [receipts] (assoc (combine receipts) :engine :scan))

(def incomplete-note
  "Said when an incomplete scan found nothing."
  "The archive was not fully searched; no results does not mean none exist. See :diagnostic-counts, or narrow with --provider or by leaving out --all.")

(def index-note
  "Said when a query on an index with files still pending found nothing."
  "The index is not up to date; no results does not mean none exist. See :index, and run cj recall index.")

(def unindexed-note
  "Said when a query on an index that could not index some files found nothing."
  "Some archive files could not be indexed; no results does not mean none exist. See :diagnostic-counts.")

(defn- finish [result items-key]
  (cond-> result
    (and (not (:complete? result)) (empty? (get result items-key)))
    (assoc :note (cond (not= :index (:engine result)) incomplete-note
                       (pos? (get-in result [:index :pending] 0)) index-note
                       :else unindexed-note))
    (pos? (get-in result [:diagnostic-counts :compressed-unsupported] 0)) (assoc :hint (compressed-hint))))

(defn- empty-receipt [ctx]
  (cond-> {:engine (engine ctx) :complete? true :diagnostic-counts {}}
    (= :index (engine ctx)) (assoc :index {:fresh? true :pending 0})))

(defn- empty-result [ctx scope items-key]
  (assoc (empty-receipt ctx) :scope scope items-key []))

(defn- in-scope? [ctx all? session]
  (or all? (not= :codex (:provider session)) (= (path (:cwd ctx)) (:cwd session))))

(defn- facts [session]
  (select-keys session [:id :provider :title :cwd :started-at :last-event-at]))

(defn- instant
  "Epoch milliseconds of an ISO-8601 timestamp with Z or an offset, or nil."
  [s]
  (when (string? s)
    (try (.toEpochMilli (.toInstant (java.time.OffsetDateTime/parse s)))
         (catch Exception _ nil))))

(defn- newest-first
  "Sessions by last event (else start) time, newest first; unparseable times last."
  [sessions]
  (sort-by #(or (some instant [(:last-event-at %) (:started-at %)]) Long/MIN_VALUE)
           #(compare %2 %1) sessions))

(defn- scope [all?] (if all? :all :project))

(defn list-sessions
  "Sessions in scope, newest first."
  [ctx {:keys [all? recent] :as opts}]
  (let [n (or recent 20)
        listing (fn [receipt found more?]
                  (finish (assoc receipt :scope (scope all?)
                                 :sessions (mapv facts (take n (newest-first found)))
                                 :more-results? (or more? (> (count found) n)))
                          :sessions))
        rs (archive-roots ctx opts)]
    (cond
      (empty? rs) (empty-result ctx (scope all?) :sessions)
      (= :index (engine ctx))
      (indexed ctx (fn [ix receipt]
                     (let [r (index/sessions ix (assoc (index-filters ctx opts) :limit page))]
                       (listing receipt (:items r) (:more-results? r)))))
      :else
      (let [r (scan ctx :sessions (recall/archive {:roots rs}) nil {:limit page})]
        (listing (scanned [r]) (filterv #(in-scope? ctx all? %) (:items r)) (:more-results? r))))))

(defn- index-lookup
  "lookup on the index: the sessions with this native id in scope, children
  included. Absence is :inconclusive while the index is not up to date, or
  while it skips a file whose session has this id or was not read far enough
  to tell."
  [ctx id opts]
  (indexed ctx #(contains? #{nil id} (:id %))
           (fn [ix receipt]
             (let [matches (:items (index/sessions ix (assoc (index-filters ctx opts)
                                                             :id id :include-subagents true :limit 2)))
                   session (first matches)]
               {:result receipt :session session
                :config (when session (recall/archive {:roots [{:provider (:provider session) :path (:root session)}]}))
                :state (cond (> (count matches) 1) :ambiguous
                             (= 1 (count matches)) :found
                             (:complete? receipt) :not-found
                             :else :inconclusive)}))))

(defn- lookup
  "Find one session by id across the providers in scope:
  {:state :result :session :config}, where :result is the engine's receipt and
  :config an archive that holds the session.

  More lenient than recall/find-session: one match in scope is :found even when
  the scan was partial, where the library says :inconclusive. Provider IDs are
  UUIDs, so an unscanned second match is not a realistic risk, while a partial
  Codex scan (compressed rollouts, byte budget) is routine and would otherwise
  block every transcript. The receipt's :complete? false still comes through."
  [ctx id {:keys [all?] :as opts}]
  (let [rs (archive-roots ctx opts)]
    (cond
      (empty? rs) {:state :not-found :result (empty-receipt ctx) :session nil}
      (= :index (engine ctx)) (index-lookup ctx id opts)
      :else
      (let [config (recall/archive {:roots rs})
            rs (for [p (distinct (map :provider rs))]
                 (scan ctx :find config {:provider p :id id} {}))
            matches (filter #(in-scope? ctx all? %) (mapcat :items rs))
            states (set (map :state rs))]
        {:result (scanned rs) :config config :session (first matches)
         :state (cond (> (count matches) 1) :ambiguous
                      (= 1 (count matches)) :found
                      (states :inconclusive) :inconclusive
                      :else :not-found)}))))

(defn show
  "One session's facts by id."
  [ctx id opts]
  (let [{:keys [state result session]} (lookup ctx id opts)]
    (finish (cond-> (assoc result :state state :scope (scope (:all? opts)))
              session (assoc :session (merge (facts session)
                                             (select-keys session [:path :subagent? :parent]))))
            :session)))

(defn- read-receipt
  "The receipt of reads of one file: complete when each read was, with each
  diagnostic's highest count in any read, since every read parses the whole
  file."
  [reads]
  {:complete? (every? :complete? reads)
   :diagnostic-counts (or (apply merge-with max (map :diagnostic-counts reads)) {})})

(defn- transcript-items
  "[items receipt more?]: items of reference from offset 0, paging until
  around (a source line) has limit items after it, or the end, and their
  read-receipt. Both engines read the archive file, within transcript-options."
  [ctx config reference around limit]
  (loop [offset 0 items [] reads []]
    (let [r (scan ctx :transcript config reference (assoc transcript-options :offset offset :limit page))
          items (into items (:items r)) reads (conj reads r)
          after (count (filter #(>= (get-in % [:source :line]) (or around 0)) items))]
      (if (and (:next-offset r) (< after limit))
        (recur (:next-offset r) items reads)
        [items (read-receipt reads) (boolean (:next-offset r))]))))

(defn- transcript-tail
  "[items receipt]: the last limit items of reference, from one read, or one
  per page when limit is more than a page."
  [ctx config reference limit]
  (loop [options (assoc transcript-options :tail limit :limit (min limit page)) items [] reads []]
    (let [r (scan ctx :transcript config reference options)
          items (into items (:items r)) reads (conj reads r)]
      (if (and (:next-offset r) (< (count items) limit))
        (recur (assoc transcript-options :offset (:next-offset r) :limit page) items reads)
        [items (read-receipt reads)]))))

(defn- item-out [item]
  (assoc (select-keys item [:type :name :timestamp :text :text-truncated?])
         :line (get-in item [:source :line])))

(defn- at-line
  "The index of the first of items at or after source line, or (count items)."
  [items line]
  (or (first (keep-indexed #(when (>= (get-in %2 [:source :line]) line) %1) items)) (count items)))

(defn- window-start
  "The index of the first of limit items centered on index at."
  [items at limit]
  (max 0 (min (- at (quot limit 2)) (- (count items) limit))))

(defn transcript
  "A window of a session's transcript: from the start, or centered on --around LINE."
  [ctx id {:keys [around limit] :as opts}]
  (let [limit (or limit 20)
        {:keys [state result session config]} (lookup ctx id opts)]
    (if (not= :found state)
      (finish (assoc result :state state :scope (scope (:all? opts)) :items []) :items)
      (let [[items read more] (transcript-items ctx config (recall/session-ref session) around limit)
            at (if around (at-line items around) 0)
            start (window-start items at limit)
            window (subvec items start (min (count items) (+ start limit)))
            receipt (combine [result read])]
        (finish (cond-> (merge result receipt
                               {:state state :scope (scope (:all? opts))
                                :session (facts session) :items (mapv item-out window)
                                :more-before? (pos? start)
                                :more-after? (or more (< (+ start (count window)) (count items)))})
                  (and around (= at (count items)) (not (:complete? receipt)))
                  (assoc :note (str "No item at or after line " around " was read: the transcript was read"
                                    " only in part, so these are the last items read. See :diagnostic-counts.")))
                :items)))))

(defn excerpts
  "Items of a session's transcript from one lookup and one read, where
  transcript does both per window: the limit items centered on each of lines
  in turn, as transcript --around LINE would read them, skipping a line whose
  item an earlier window has; or with tail? the last limit items, in one read
  up to 1000 items (see transcript-tail). A line with no item read at or after
  it (the read was cut short, or the file changed since the line was found)
  gets no window and is listed, once and in order, in :missed-lines. Returns
  transcript's result without :more-before? and :more-after?, with :items in
  line order, and when the session was found :read, the coverage
  {:complete? :diagnostic-counts} of the transcript read without its lookup,
  for a caller that already has the scope's coverage from a search or list."
  [ctx id {:keys [lines tail? limit] :as opts}]
  (let [limit (or limit 20)
        {:keys [state result session config]} (lookup ctx id opts)]
    (if (not= :found state)
      (finish (assoc result :state state :scope (scope (:all? opts)) :items []) :items)
      (let [reference (recall/session-ref session)
            [items read] (if tail?
                           (transcript-tail ctx config reference limit)
                           (transcript-items ctx config reference (reduce max 0 lines) limit))
            n (count items)
            window #(let [start (window-start items % limit)] (range start (min n (+ start limit))))
            missed (when-not tail? (vec (into (sorted-set) (filter #(= n (at-line items %))) lines)))
            kept (if tail?
                   (window n)
                   (reduce (fn [kept line]
                             (let [at (at-line items line)]
                               (if (or (= n at) (contains? kept at)) kept (into kept (window at)))))
                           (sorted-set) lines))]
        (finish (cond-> (merge result (combine [result read])
                               {:state state :scope (scope (:all? opts)) :session (facts session)
                                :items (mapv #(item-out (items %)) kept) :read read})
                  (seq missed) (assoc :missed-lines missed))
                :items)))))

(defn- index-search
  "search on the index: ranked by bm25, best first; :text is a snippet with
  the matches in [brackets]."
  [ctx text {:keys [all? limit exclude-sessions] :as opts}]
  (indexed ctx (fn [ix receipt]
                 (let [r (index/search ix text (cond-> (assoc (index-filters ctx opts) :limit (min limit page))
                                                 (seq exclude-sessions) (assoc :exclude-sessions (vec exclude-sessions))))]
                   (finish (assoc receipt :scope (scope all?)
                                  :hits (mapv (fn [h] {:session (get-in h [:session :id])
                                                       :provider (get-in h [:session :provider])
                                                       :line (get-in h [:source :line])
                                                       :item (get-in h [:source :item])
                                                       :type (:type h) :timestamp (:timestamp h)
                                                       :text (:text h)})
                                              (:items r))
                                  :more-results? (:more-results? r))
                           :hits)))))

(defn search
  "Hits for the query words in scope, with session, line and text. An argument
  with whitespace (a phrase the shell kept together) is one phrase term.
  :exclude-sessions, a collection of {:provider :id}, leaves those sessions'
  hits out before the engine takes its page of hits."
  [ctx words {:keys [all? limit exclude-sessions] :as opts}]
  (let [text (str/join " " (map #(if (and (re-find #"\s" %) (not (str/includes? % "\"")))
                                   (str "\"" % "\"")
                                   %)
                                words))
        limit (or limit 20)
        rs (archive-roots ctx opts)]
    (when (empty? (recall/query-terms text)) (invalid! "cj recall search needs a query"))
    (cond
      (empty? rs) (empty-result ctx (scope all?) :hits)
      (= :index (engine ctx)) (index-search ctx text (assoc opts :limit limit))
      :else
      (let [config (recall/archive {:roots rs})
            ;; Codex sessions are scoped by recorded cwd, which hits do not carry.
            listed (when (and (not all?) (some #(= :codex (:provider %)) rs))
                     (scan ctx :sessions (recall/archive {:roots (filterv #(= :codex (:provider %)) rs)})
                           nil {:limit page}))
            codex-paths (set (keep #(when (in-scope? ctx all? %) (:path %)) (:items listed)))
            r (scan ctx :search config text (cond-> {:limit page}
                                              (seq exclude-sessions) (assoc :exclude-sessions (vec exclude-sessions))))
            hits (filterv #(or all? (= :claude (get-in % [:session :provider]))
                               (codex-paths (get-in % [:session :path])))
                          (:items r))]
        (finish (assoc (scanned (remove nil? [listed r])) :scope (scope all?)
                       :hits (mapv (fn [h] {:session (get-in h [:session :id])
                                            :provider (get-in h [:session :provider])
                                            :line (get-in h [:source :line])
                                            :type (:type h) :timestamp (:timestamp h)
                                            :text (:text h) :text-truncated? (:text-truncated? h)})
                                   (take limit hits))
                       :more-results? (or (:more-results? r) (> (count hits) limit)))
                :hits)))))

(def ^:private session-env
  [["CODEX_THREAD_ID" :codex] ["CLAUDE_CODE_SESSION_ID" :claude]])

(defn current-ids
  "[{:provider :id :from}] for each session env names as one cj runs inside:
  CODEX_THREAD_ID (Codex), then CLAUDE_CODE_SESSION_ID (Claude Code). Codex
  subagents started from a Claude session inherit CLAUDE_CODE_SESSION_ID, so
  both can be set: CODEX_THREAD_ID is the inner session, and the Claude one
  the session that started it."
  [env]
  (vec (keep (fn [[var provider]]
               (when-let [id (not-empty (get env var))] {:provider provider :id id :from var}))
             session-env)))

(defn current-id
  "{:provider :id :from} for the session cj runs inside, from CODEX_THREAD_ID
  (Codex) or CLAUDE_CODE_SESSION_ID (Claude Code) in env, or nil. Codex wins when
  both are set, as the inner session (see current-ids)."
  [env]
  (first (current-ids env)))

(defn current
  "The session cj is running inside, as show reports it, or :state :unknown.
  Searches every project: the id pins the session, and the cwd may be a
  subdirectory of the one the session was started in."
  [ctx _opts]
  (if-let [{:keys [provider id from]} (current-id (:env ctx))]
    (assoc (show ctx id {:all? true :provider provider}) :from from)
    {:state :unknown :complete? true :diagnostic-counts {}
     :note "No session id in the environment (CODEX_THREAD_ID or CLAUDE_CODE_SESSION_ID)."}))

(defn- index-all!
  "Refresh ix in batches of refresh-options, or rebuild! it first with
  rebuild?, until no file is pending, calling progress with a line after each
  batch. A file that cannot be read is excluded from later batches, so it is
  read once and every batch reads at least one new file. Returns the last
  refresh with :indexed, :items and :removed summed, and :fresh? and
  :diagnostics covering every batch's failures. Files the index skipped are
  in the last refresh's :skipped-files."
  [ix rebuild? progress]
  (loop [failed [] totals {:indexed 0 :items 0 :removed 0} first? true]
    (let [opts (assoc refresh-options :exclude (mapv :path failed))
          r (if (and rebuild? first?) (index/rebuild! ix opts) (index/refresh! ix opts))
          failed (into failed (filter :path) (:diagnostics r))
          totals (merge-with + totals (select-keys r [:indexed :items :removed]))]
      (progress (str "indexed " (:indexed totals) " files (" (:items totals) " items), " (:pending r) " pending"))
      (if (zero? (:pending r))
        (merge r totals {:fresh? (and (:fresh? r) (empty? failed))
                         :diagnostics (into failed (remove :path) (:diagnostics r))})
        (recur failed totals false)))))

(defn index-command
  "cj recall index: bring the index up to date with every archive file now, or
  with rebuild? recreate it first. ctx's :progress, if any, is called with a
  line of text before the first batch and after each one. With no archive
  roots on disk there is nothing to index, and rebuild? deletes the index file.
  :skipped counts the files left unindexed and :skipped-files lists the first
  20 the index recorded, with the reason."
  [ctx {:keys [rebuild?]}]
  (when-not (:pod ctx)
    (throw (ex-info "cj recall index needs pod-sqlite" {:kind :pod-unavailable :hint pod-hint})))
  (let [progress (or (:progress ctx) (fn [_]))
        file (index-path ctx)
        summary {:path file :rebuilt? (boolean rebuild?)}]
    (if (empty? (index-roots ctx))
      (do (when rebuild? (doseq [f [file (str file "-journal")]] (io/delete-file f true)))
          (merge (empty-receipt ctx) summary
                 {:files 0 :indexed 0 :items 0 :removed 0 :skipped 0 :skipped-files [] :diagnostics []}))
      (let [ix (open-index ctx nil)
            r (try (progress (str "indexing into " file))
                   (index-all! ix rebuild? progress)
                   (finally (index/close! ix)))]
        (cond-> (merge (refreshed r) summary (select-keys r [:files :indexed :items :removed :skipped])
                       {:skipped-files (vec (take 20 (:skipped-files r)))
                        :diagnostics (into [] (comp (map #(dissoc % :hint)) (take 20)) (:diagnostics r))})
          (some #(= :compressed-unsupported (:kind %)) (:diagnostics r)) (assoc :hint (compressed-hint)))))))

;; Arguments

(defn- positive! [flag v]
  (let [n (some-> v parse-long)]
    (when-not (and n (pos? n)) (invalid! (str flag " needs a positive integer")))
    n))

(defn parse-args
  "[positional opts] from recall arguments after the subcommand."
  [args]
  (loop [args args pos [] opts {}]
    (if-let [[a & more] (seq args)]
      (let [v (first more)]
        (case a
          "--all" (recur more pos (assoc opts :all? true))
          "--rebuild" (recur more pos (assoc opts :rebuild? true))
          "--recent" (recur (rest more) pos (assoc opts :recent (positive! a v)))
          "--limit" (recur (rest more) pos (assoc opts :limit (positive! a v)))
          "--around" (recur (rest more) pos (assoc opts :around (positive! a v)))
          "--provider" (recur (rest more) pos
                              (assoc opts :provider (or ({"claude" :claude "codex" :codex} v)
                                                        (invalid! "--provider needs claude or codex"))))
          (if (str/starts-with? a "--")
            (invalid! (str "Unknown recall option: " a))
            (recur more (conj pos a) opts))))
      [pos opts])))

(defn command
  "Run `cj recall SUBCOMMAND ARGS...` in ctx {:cwd :env :home :zstd :pod
  :progress}, where :zstd and :pod are the absolute zstd and pod-sqlite
  binaries or nil and :progress is called with cj recall index's progress
  lines; returns EDN data. A query runs on the scan when the index cannot be
  opened, with :index saying why."
  [ctx [sub & args]]
  (let [[pos opts] (parse-args args)
        one-id! #(if (= 1 (count pos)) (first pos) (invalid! (str "cj recall " sub " needs one session ID")))]
    (when (and (:rebuild? opts) (not= "index" sub)) (invalid! "--rebuild is only for cj recall index"))
    (case sub
      "list" (do (when (seq pos) (invalid! "cj recall list takes no arguments"))
                 (answer ctx #(list-sessions % opts)))
      "show" (let [id (one-id!)] (answer ctx #(show % id opts)))
      "transcript" (let [id (one-id!)] (answer ctx #(transcript % id opts)))
      "search" (answer ctx #(search % pos opts))
      "current" (do (when (or (seq pos) (seq opts)) (invalid! "cj recall current takes no arguments"))
                    (answer ctx #(current % opts)))
      "index" (do (when (or (seq pos) (seq (dissoc opts :rebuild?))) (invalid! "cj recall index takes only --rebuild"))
                  (index-command ctx opts))
      (invalid!(if sub (str "Unknown recall command: " sub) "cj recall needs a command")))))
