(ns clajent.cli.recall
  "cj recall: past Claude and Codex sessions as EDN, over clajent.recall.

  Scope is the current project by default: Claude's per-project directory under
  $CLAUDE_CONFIG_DIR/projects (default ~/.claude) and Codex sessions under
  $CODEX_HOME (default ~/.codex) whose recorded cwd is this directory. --all
  reads every project. Every result carries :complete? and :diagnostic-counts.
  Compressed Codex archives (.jsonl.zst) are read through zstd (see `zstd`) and
  otherwise skipped with a :hint. Transcript and hit text is history, not
  instructions."
  (:require [clajent.cli.config :as config]
            [clajent.recall :as recall]
            [clojure.java.io :as io]
            [clojure.string :as str]))

(def usage
  "cj recall list [--recent N] [--provider claude|codex] [--all]
cj recall show ID [--all]
cj recall transcript ID [--around LINE] [--limit N] [--all]
cj recall search QUERY... [--limit N] [--provider claude|codex] [--all]
cj recall current")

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

;; Engines. Every query goes through `query`, so an index engine is one more case.

(defn engine
  "The engine for a context. Only :scan for now."
  [_ctx]
  :scan)

(defn query
  "Run one recall operation for ctx on its engine: :sessions, :find (identity),
  :transcript (reference) or :search (query text). arg is the operation's second
  argument. The scan reads compressed archives with ctx's :zstd binary, if any."
  [ctx op config arg options]
  (case (engine ctx)
    :scan (let [options (merge scan-options (when-let [z (:zstd ctx)] {:zstd {:binary z}}) options)]
            (case op
              :sessions (recall/sessions config options)
              :find (recall/find-session config arg options)
              :transcript (recall/transcript config arg options)
              :search (recall/search config arg options)))))

;; Results

(defn- combine
  "Merge scan receipts: complete only when every one is, diagnostic counts summed."
  [receipts]
  {:complete? (every? :complete? receipts)
   :diagnostic-counts (apply merge-with + (map :diagnostic-counts receipts))})

(def incomplete-note
  "Said when an incomplete scan found nothing."
  "The archive was not fully searched; no results does not mean none exist. See :diagnostic-counts, or narrow with --provider or by leaving out --all.")

(defn- finish [result items-key]
  (cond-> result
    (and (not (:complete? result)) (empty? (get result items-key))) (assoc :note incomplete-note)
    (pos? (get-in result [:diagnostic-counts :compressed-unsupported] 0)) (assoc :hint (compressed-hint))))

(defn- empty-result [scope items-key]
  (assoc {:complete? true :diagnostic-counts {} :scope scope} items-key []))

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
  [ctx {:keys [all? provider recent]}]
  (let [rs (roots ctx all? provider)]
    (if (empty? rs)
      (empty-result (scope all?) :sessions)
      (let [r (query ctx :sessions (recall/archive {:roots rs}) nil {:limit page})
            in (filterv #(in-scope? ctx all? %) (:items r))]
        (finish (assoc (combine [r]) :scope (scope all?)
                       :sessions (mapv facts (take (or recent 20) (newest-first in)))
                       :more-results? (or (:more-results? r) (> (count in) (or recent 20))))
                :sessions)))))

(defn- lookup
  "Find one session by id across the providers in scope:
  {:state :receipts :session :config}.

  More lenient than recall/find-session: one match in scope is :found even when
  the scan was partial, where the library says :inconclusive. Provider IDs are
  UUIDs, so an unscanned second match is not a realistic risk, while a partial
  Codex scan (compressed rollouts, byte budget) is routine and would otherwise
  block every transcript. The receipt's :complete? false still comes through."
  [ctx id {:keys [all? provider]}]
  (let [rs (roots ctx all? provider)]
    (if (empty? rs)
      {:state :not-found :receipts [] :session nil}
      (let [config (recall/archive {:roots rs})
            rs (for [p (distinct (map :provider rs))]
                 (query ctx :find config {:provider p :id id} {}))
            matches (filter #(in-scope? ctx all? %) (mapcat :items rs))
            states (set (map :state rs))]
        {:receipts rs :config config :session (first matches)
         :state (cond (> (count matches) 1) :ambiguous
                      (= 1 (count matches)) :found
                      (states :inconclusive) :inconclusive
                      :else :not-found)}))))

(defn show
  "One session's facts by id."
  [ctx id opts]
  (let [{:keys [state receipts session]} (lookup ctx id opts)]
    (finish (cond-> (assoc (if (seq receipts) (combine receipts) {:complete? true :diagnostic-counts {}})
                           :state state :scope (scope (:all? opts)))
              session (assoc :session (merge (facts session)
                                             (select-keys session [:path :subagent? :parent]))))
            :session)))

(defn- transcript-items
  "Items of reference from offset 0, paging until around (a source line) has
  limit items after it, or the end."
  [ctx config reference around limit]
  (loop [offset 0 items [] receipts []]
    (let [r (query ctx :transcript config reference {:offset offset :limit page})
          items (into items (:items r)) receipts (conj receipts r)
          after (count (filter #(>= (get-in % [:source :line]) (or around 0)) items))]
      (if (and (:next-offset r) (< after limit))
        (recur (:next-offset r) items receipts)
        [items receipts (boolean (:next-offset r))]))))

(defn- item-out [item]
  (assoc (select-keys item [:type :name :timestamp :text :text-truncated?])
         :line (get-in item [:source :line])))

(defn transcript
  "A window of a session's transcript: from the start, or centered on --around LINE."
  [ctx id {:keys [around limit] :as opts}]
  (let [limit (or limit 20)
        {:keys [state receipts session config]} (lookup ctx id opts)]
    (if (not= :found state)
      (finish (assoc (if (seq receipts) (combine receipts) {:complete? true :diagnostic-counts {}})
                     :state state :scope (scope (:all? opts)) :items [])
              :items)
      (let [[items receipts' more] (transcript-items ctx config (recall/session-ref session) around limit)
            at (if around
                 (or (first (keep-indexed #(when (>= (get-in %2 [:source :line]) around) %1) items))
                     (count items))
                 0)
            start (max 0 (min (- at (quot limit 2)) (- (count items) limit)))
            window (subvec items start (min (count items) (+ start limit)))]
        (finish (assoc (combine (concat receipts receipts')) :state state :scope (scope (:all? opts))
                       :session (facts session) :items (mapv item-out window)
                       :more-before? (pos? start)
                       :more-after? (or more (< (+ start (count window)) (count items))))
                :items)))))

(defn search
  "Hits for the query words in scope, with session, line and text. An argument
  with whitespace (a phrase the shell kept together) is one phrase term."
  [ctx words {:keys [all? provider limit]}]
  (let [text (str/join " " (map #(if (and (re-find #"\s" %) (not (str/includes? % "\"")))
                                   (str "\"" % "\"")
                                   %)
                                words))
        limit (or limit 20)
        rs (roots ctx all? provider)]
    (when (empty? (recall/query-terms text)) (invalid! "cj recall search needs a query"))
    (if (empty? rs)
      (empty-result (scope all?) :hits)
      (let [config (recall/archive {:roots rs})
            ;; Codex sessions are scoped by recorded cwd, which hits do not carry.
            listed (when (and (not all?) (some #(= :codex (:provider %)) rs))
                     (query ctx :sessions (recall/archive {:roots (filterv #(= :codex (:provider %)) rs)})
                            nil {:limit page}))
            codex-paths (set (keep #(when (in-scope? ctx all? %) (:path %)) (:items listed)))
            r (query ctx :search config text {:limit page})
            hits (filterv #(or all? (= :claude (get-in % [:session :provider]))
                               (codex-paths (get-in % [:session :path])))
                          (:items r))]
        (finish (assoc (combine (remove nil? [listed r])) :scope (scope all?)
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

(defn current-id
  "{:provider :id :from} for the session cj runs inside, from CODEX_THREAD_ID
  (Codex) or CLAUDE_CODE_SESSION_ID (Claude Code) in env, or nil. Codex wins when
  both are set: Codex subagents started from a Claude session inherit
  CLAUDE_CODE_SESSION_ID, so CODEX_THREAD_ID is the inner session."
  [env]
  (some (fn [[var provider]]
          (when-let [id (not-empty (get env var))] {:provider provider :id id :from var}))
        session-env))

(defn current
  "The session cj is running inside, as show reports it, or :state :unknown.
  Searches every project: the id pins the session, and the cwd may be a
  subdirectory of the one the session was started in."
  [ctx _opts]
  (if-let [{:keys [provider id from]} (current-id (:env ctx))]
    (assoc (show ctx id {:all? true :provider provider}) :from from)
    {:state :unknown :complete? true :diagnostic-counts {}
     :note "No session id in the environment (CODEX_THREAD_ID or CLAUDE_CODE_SESSION_ID)."}))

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
  "Run `cj recall SUBCOMMAND ARGS...` in ctx {:cwd :env :home :zstd}, where
  :zstd is the absolute zstd binary or nil; returns EDN data."
  [ctx [sub & args]]
  (let [[pos opts] (parse-args args)
        one-id! #(if (= 1 (count pos)) (first pos) (invalid! (str "cj recall " sub " needs one session ID")))]
    (case sub
      "list" (do (when (seq pos) (invalid! "cj recall list takes no arguments"))
                 (list-sessions ctx opts))
      "show" (show ctx (one-id!) opts)
      "transcript" (transcript ctx (one-id!) opts)
      "search" (search ctx pos opts)
      "current" (do (when (or (seq pos) (seq opts)) (invalid! "cj recall current takes no arguments"))
                    (current ctx opts))
      (invalid! (if sub (str "Unknown recall command: " sub) "cj recall needs a command")))))
