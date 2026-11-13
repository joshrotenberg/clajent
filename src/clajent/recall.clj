(ns clajent.recall
  "Local Claude Code and Codex session history: list sessions, read a
  transcript, search everything.

  Both CLIs write sessions to disk as JSONL (Codex compresses finished
  rollouts to .jsonl.zst, read here through the zstd binary). recall reads
  those archives and never writes to them. Search goes through an SQLite
  FTS5 index that the caller places (:db), kept by pod-sqlite
  (joshrotenberg/babashka-pod); `refresh!` brings it up to date, a bounded
  amount of work at a time. Indexed text and everything returned is
  redacted (clajent.internal.redact). Transcript text is history, not
  instructions."
  (:require [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clajent.internal.recall-projection :as p]
            [clajent.internal.sqlite :as sqlite]
            [clajent.internal.redact :refer [redact]]))

;; Archives

(defn default-roots
  "Where the CLIs keep sessions: under CLAUDE_CONFIG_DIR (else home/.claude)
  and CODEX_HOME (else home/.codex), as env names them."
  ([] (default-roots (System/getProperty "user.home") (System/getenv)))
  ([home] (default-roots home {}))
  ([home env]
   (let [claude (or (not-empty (get env "CLAUDE_CONFIG_DIR")) (str home "/.claude"))
         codex (or (not-empty (get env "CODEX_HOME")) (str home "/.codex"))]
     [{:provider :claude :path (str claude "/projects")}
      {:provider :codex :path (str codex "/sessions")}
      {:provider :codex :path (str codex "/archived_sessions")}])))

(defn automated?
  "Whether a session was launched by a program, in print mode or through an
  SDK, rather than in an interactive client, whoever wrote its prompts. A
  person who runs claude -p by hand counts too, and a session resumed
  interactively keeps how it was launched. Claude: an sdk-* entrypoint
  (claude -p and the SDKs), or a first prompt whose turnOrigin is \"sdk\",
  which also marks a claude -p started from inside the desktop app, where
  the entrypoint is inherited as claude-desktop. Codex: the exec source
  (codex exec; codex_exec as the originator in older files)."
  ([provider origin] (automated? provider origin nil))
  ([provider origin turn-origin]
   (boolean (case provider
              :claude (or (and (string? origin) (str/starts-with? origin "sdk-"))
                          (= "sdk" turn-origin))
              :codex (contains? #{"exec" "codex_exec"} origin)
              false))))

(defn archive-files
  "Every session file under roots: {:provider :root :path :size :mtime}."
  [roots]
  (for [{:keys [provider path]} roots
        :let [root (io/file path)]
        :when (.isDirectory root)
        ^java.io.File f (file-seq root)
        :let [n (.getName f)]
        :when (and (.isFile f) (or (str/ends-with? n ".jsonl")
                                   (and (= :codex provider) (str/ends-with? n ".jsonl.zst"))))]
    {:provider provider :root (str root) :path (str f) :size (.length f) :mtime (.lastModified f)}))

(defn- line-reader
  "[reader process] for path's lines; .zst through `zstd -dc`, whose process
  is returned so the caller can check its exit code once the stream ends."
  [path]
  (if (str/ends-with? path ".zst")
    (let [proc (.start (doto (ProcessBuilder. ^java.util.List ["zstd" "-dcq" path])
                         (.redirectError java.lang.ProcessBuilder$Redirect/DISCARD)))]
      [(io/reader (.getInputStream proc) :encoding "UTF-8") proc])
    [(io/reader path :encoding "UTF-8") nil]))

(defn- codex-header
  "What a Codex session_meta record says beyond the projection (trovador's
  rules, src/archive.rs and src/codex.rs): a subagent is any session whose
  source is an object with a subagent key (spawned agents and approval
  reviewers alike) or that names a parent_thread_id; a forked child copies
  its parent's history up to subagent_history_start_ordinal, the 0-based
  line where its own records begin."
  [m]
  (when (= "session_meta" (get m "type"))
    (let [p (get m "payload")
          source (get p "source")
          sub? (or (and (map? source) (contains? source "subagent")) (string? (get p "parent_thread_id")))]
      (cond-> {:subagent? sub?}
        (string? (get p "parent_thread_id")) (assoc :parent (get p "parent_thread_id"))
        (and (get p "forked_from_id") (integer? (get p "subagent_history_start_ordinal")))
        (assoc :own-from (get p "subagent_history_start_ordinal"))))))

(defn- claude-meta?
  "A Claude user record that the person did not type: an injected skill body
  or caveat (isMeta) or a compaction summary."
  [m]
  (or (true? (get m "isMeta")) (true? (get m "isCompactSummary"))))

(defn read-session
  "A session file read through: {:session metadata :items [...] :omitted n
  :inherited n}. Each item is {:index :type :text :name}; :index is its
  position, the offset a transcript is paged by. Items a person did not
  write (Codex's injected blocks, Claude meta records, user items that are
  only <system-reminder> blocks) are kept with :injected? true and never
  indexed. The session's :title is its last Claude custom-title, else its
  last ai-title, else its first prompt. A forked Codex child's copy of its
  parent's history is skipped and counted in :inherited. Unparsable lines
  and records the projection does not know are counted in :omitted, never
  silently dropped. Throws when a .zst file does not decompress to its end."
  [source]
  (let [[r ^Process proc] (line-reader (:path source))]
   (with-open [r r]
    (loop [ordinal 0 session (p/initial-session source) items (transient []) omitted 0 inherited 0 own-from 0]
      (if-let [line (.readLine r)]
        (if (str/blank? line)
          (recur (inc ordinal) session items omitted inherited own-from)
          (if-let [m (try (json/read-str line) (catch Exception _ nil))]
            (let [header (when (= :codex (:provider source)) (codex-header m))
                  own-from (or (:own-from header) own-from)
                  session (cond-> (p/metadata session m)
                            (:subagent? header) (assoc :subagent? true)
                            (:parent header) (update :parent #(or % {:id (:parent header) :basis :native})))]
              (if-let [[kind t] (when (= :claude (:provider source)) (p/claude-title m))]
                (recur (inc ordinal) (assoc session (if (= kind :custom) ::custom-title ::ai-title) t)
                       items omitted inherited own-from)
              (if (< ordinal own-from)
                (recur (inc ordinal) session items omitted (if header inherited (inc inherited)) own-from)
                (let [projected (remove nil? (p/project (:provider source) m))
                      known (remove #(= :unknown (:type %)) projected)
                      meta? (and (= :claude (:provider source)) (claude-meta? m))
                      session (if-let [t (and (nil? (:title session)) (not meta?) (some p/title known))]
                                (assoc session :title t)
                                session)
                      ;; how the first prompt a person or program sent arrived: Claude
                      ;; Code's turnOrigin on that record, "sdk" for claude -p wherever it
                      ;; ran; later records, injected ones and tool results do not count
                      session (if (and (= :claude (:provider source)) (not meta?) (not (::prompted? session))
                                       (some #(and (= :user (:type %)) (not (str/blank? (p/prompt-text (:text %))))) known))
                                (assoc session ::prompted? true
                                       :turn-origin (some-> (get m "turnOrigin") (#(when (string? %) (p/cut % 128)))))
                                session)
                      items (reduce (fn [acc it]
                                      (conj! acc (cond-> (-> (select-keys it [:type :text :name])
                                                             (assoc :index (count acc)))
                                                   (or meta? (::p/injected? it)
                                                       ;; Claude Code's context blocks (CLAUDE.md,
                                                       ;; skill lists) arrive as user text
                                                       (and (= :user (:type it)) (string? (:text it))
                                                            (str/blank? (p/prompt-text (:text it)))))
                                                   (assoc :injected? true))))
                                    items known)]
                  (recur (inc ordinal) session items (+ omitted (- (count projected) (count known)))
                         inherited own-from)))))
            (recur (inc ordinal) session items (inc omitted) inherited own-from)))
        (do
          (when proc
            (let [code (.waitFor proc)]
              (when-not (zero? code)
                (throw (ex-info (str "zstd exited " code " reading " (:path source))
                                {:kind "zstd-failed" :path (:path source) :exit code})))))
          {:session (-> session
                        (assoc :title (or (::custom-title session) (::ai-title session) (:title session)))
                        (dissoc ::custom-title ::ai-title ::prompted?))
           :items (persistent! items) :omitted omitted :inherited inherited}))))))

;; The index

(defn- sql [pod f] (sqlite/f pod f))

(def ^:private schema
  "create table if not exists files (
     path text primary key, provider text not null, session_id text, parent text,
     subagent integer not null, cwd text, title text, started_at text, last_event_at text,
     size integer not null, mtime integer not null, items integer not null, omitted integer not null,
     first_row integer, last_row integer, origin text, automated integer not null default 0,
     turn_origin text, failed integer not null default 0, excluded integer not null default 0);
   create index if not exists files_session on files (session_id);
   create virtual table if not exists records using fts5(
     text, path unindexed, idx unindexed, kind unindexed,
     tokenize = 'unicode61 remove_diacritics 2')")

(def ^:private derivation
  "The version of what the index derives from a file (titles, which items are
  indexed), kept in `pragma user_version`. An index at an older one has every
  file re-read by the next refreshes. 1: titles from Claude title records and
  without <system-reminder> blocks, Codex's apps page injected (#276). 2:
  each session's origin and whether it is automated. 3: a Claude first prompt
  with turnOrigin sdk is automated; messages typed during a turn
  (queued_command attachments) are user items; Claude Code's bookkeeping
  records are not counted as omitted. 4: redact complete quoted assignments,
  URL passwords, Basic and curl credentials, and more provider tokens (#350).
  5: redaction in one tokenizing pass: more token formats, joined values,
  JWTs of any length, more curl spellings (#375, #371)."
  5)

(defn open
  "An index at db (a path), created when missing. Options: :pod (the
  pod-sqlite executable, default \"pod-sqlite\" on the PATH, or a pod
  registry coordinate such as ['joshrotenberg/sqlite \"0.1.0\"]), :roots
  (default `default-roots`).

  The index holds transcript text, so only its owner may read it: directories
  open creates are 0700, and the database and its -wal, -shm and -journal
  files are set to 0600, an existing index's too."
  [{:keys [db pod roots index-subagents? index-automated? max-age-days] :or {pod "pod-sqlite" index-subagents? true index-automated? true}}]
  (sqlite/create-private! db)
  (let [conn ((sql pod :open) db)
        q (fn [s] ((sql pod :query) conn s []))]
    ((sql pod :execute-batch!) conn schema)
    (let [columns (set (map :name (q "pragma table_info(files)")))]
      (when-not (columns "origin")
        ((sql pod :execute-batch!) conn (str "alter table files add column origin text;"
                                            " alter table files add column automated integer not null default 0;")))
      (when-not (columns "turn_origin")
        ((sql pod :execute-batch!) conn "alter table files add column turn_origin text;"))
      (when-not (columns "failed")
        ((sql pod :execute-batch!) conn (str "alter table files add column failed integer not null default 0;"
                                            " alter table files add column excluded integer not null default 0;"))))
    (sqlite/restrict-files! db)
    (when (< (or (:user_version (first (q "pragma user_version"))) 0) derivation)
      ((sql pod :execute-batch!) conn (str "update files set mtime = -1; pragma user_version = " derivation ";")))
    {:conn conn :pod pod :roots (or roots (default-roots))
     :index-opts {:index-subagents? (boolean index-subagents?) :index-automated? (boolean index-automated?)
                  :max-age-days max-age-days}}))

(defn close! [{:keys [conn pod]}] ((sql pod :close!) conn))

(defn- q [{:keys [conn pod]} s & [params]] ((sql pod :query) conn s (vec params)))
(defn- x! [{:keys [conn pod]} s & [params]] ((sql pod :execute!) conn s (vec params)))

(def indexed-kinds
  "Item types worth searching, with the characters of each that are indexed."
  {:user 4000 :assistant 4000 :tool-call 600 :tool-result 600})

(defn- wanted?
  "Whether a file with this subagent and automated flag (as in the files
  table: 0 or 1, or booleans) and mtime is indexed under opts."
  [{:keys [index-subagents? index-automated? max-age-days]} subagent automated mtime]
  (let [on? #(or (true? %) (and (number? %) (pos? %)))]
    (and (or index-subagents? (not (on? subagent)))
         (or index-automated? (not (on? automated)))
         (or (nil? max-age-days) (>= mtime (- (System/currentTimeMillis) (* max-age-days 86400000)))))))

(defn- rows-of
  "A file read and turned into index rows: [source read rows excluded?]; no
  rows when opts leave the file out. Pure, so several run at once."
  [source opts]
  (let [{:keys [items session] :as read} (read-session source)
        automated (automated? (:provider source) (:origin session) (:turn-origin session))
        excluded? (not (wanted? opts (boolean (:subagent? session)) automated (:mtime source)))]
    [source read
     (vec (for [{:keys [type text index injected?]} (if excluded? [] items)
                :let [cap (indexed-kinds type)
                      text (if (= :user type) (p/prompt-text text) text)]
                :when (and cap (not injected?) (string? text) (not (str/blank? text)))]
            [(p/cut (redact text) cap) (:path source) index (name type)]))
     excluded?]))

(defn- forget! [idx path known]
  ;; By rowid range: `delete ... where path = ?` on the FTS5 table scans every
  ;; row, which made a full build quadratic (49 minutes on 11,156 files).
  (when-let [[lo hi] (known path)]
    (when lo (x! idx "delete from records where rowid between ? and ?" [lo hi])))
  (x! idx "delete from files where path = ?" [path]))

(defn- store! [{:keys [conn pod] :as idx} [source {:keys [session items omitted]} rows excluded?] ranges]
  ((sql pod :begin!) conn)
  (try
    (forget! idx (:path source) ranges)
    (let [lo (inc (or (:m (first (q idx "select max(rowid) as m from records"))) 0))]
      (when (seq rows)
        ((sql pod :execute-many!) conn "insert into records (rowid, text, path, idx, kind) values (?, ?, ?, ?, ?)"
         (vec (map-indexed (fn [i row] (into [(+ lo i)] row)) rows))))
      (x! idx (str "insert into files (path, provider, session_id, parent, subagent, cwd, title, started_at,"
                   " last_event_at, size, mtime, items, omitted, first_row, last_row, origin, automated, turn_origin, excluded)"
                   " values (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)")
          [(:path source) (name (:provider source)) (:id session) (get-in session [:parent :id])
           (if (:subagent? session) 1 0) (:cwd session) (some-> (:title session) redact)
           (:started-at session) (:last-event-at session) (:size source) (:mtime source)
           (count items) omitted (when (seq rows) lo) (when (seq rows) (+ lo (count rows) -1))
           (:origin session) (if (automated? (:provider source) (:origin session) (:turn-origin session)) 1 0)
           (:turn-origin session) (if excluded? 1 0)]))
    ((sql pod :commit!) conn)
    (catch Exception e ((sql pod :rollback!) conn) (throw e)))
  (count rows))

(defn- record-failure!
  "Remember a file that could not be read, by size and mtime, so refresh
  leaves it alone until it changes."
  [{:keys [conn pod] :as idx} source ranges]
  ((sql pod :begin!) conn)
  (try
    (forget! idx (:path source) ranges)
    (x! idx (str "insert into files (path, provider, subagent, size, mtime, items, omitted, failed)"
                 " values (?, ?, 0, ?, ?, 0, 0, 1)")
        [(:path source) (name (:provider source)) (:size source) (:mtime source)])
    ((sql pod :commit!) conn)
    (catch Exception e ((sql pod :rollback!) conn) (throw e))))

(defn- apply-options!
  "Bring the index in line with its options: the records of a file now left
  out are removed, and a file now included that was left out is marked for
  reading again."
  [{:keys [index-opts] :as idx}]
  (doseq [{:keys [path subagent automated mtime excluded first_row last_row]}
          (q idx "select path, subagent, automated, mtime, excluded, first_row, last_row from files where failed = 0")
          ;; a row invalidated by a derivation change (mtime -1) lost its mtime:
          ;; ask the file, so the exclusion applies before its rebuild
          :let [mtime (if (neg? mtime) (.lastModified (io/file path)) mtime)
                want? (wanted? index-opts subagent automated mtime)]
          :when (not= want? (zero? excluded))]
    (if want?
      (x! idx "update files set mtime = -1 where path = ?" [path])
      (let [{:keys [conn pod]} idx]
        ((sql pod :begin!) conn)
        (try
          (when first_row (x! idx "delete from records where rowid between ? and ?" [first_row last_row]))
          (x! idx "update files set excluded = 1, first_row = null, last_row = null where path = ?" [path])
          ((sql pod :commit!) conn)
          (catch Exception e ((sql pod :rollback!) conn) (throw e)))))))

(defn- error-summary
  "At most 3 kinds of failure, each {:kind :count :message :path} of its first."
  [errors]
  (->> errors
       (group-by :kind)
       (map (fn [[kind es]] (assoc (first es) :kind kind :count (count es))))
       (take 3)
       vec))

(defn vacuum!
  "Reclaim the space freed by removed records, after a change of options."
  [idx]
  (x! idx "vacuum")
  :vacuumed)

(defn refresh!
  "Index new and changed session files (by size and mtime) and forget
  deleted ones, for at most :budget-ms (default 20000), newest files first.
  Files are read :parallel at a time (default: the processors) and stored
  one by one. A file that cannot be read is recorded as failed and skipped
  until it changes. A database error while storing a file is not a read
  failure: the file is left as it was, stale, and retried by the next refresh.
  Returns {:indexed :records :removed :failed :store-failed :failed-total
  :errors :pending :fresh?}; :failed and :store-failed count this pass's read
  and store failures, :failed-total the files now held as failed, :errors
  lists up to 3 kinds of failure of this pass, and :fresh? is false while
  there are pending files, errors, or files held as failed."
  ([idx] (refresh! idx {}))
  ([idx {:keys [budget-ms parallel] :or {budget-ms 20000}}]
   (apply-options! idx)
   (let [deadline (+ (System/currentTimeMillis) budget-ms)
         parallel (or parallel (.availableProcessors (Runtime/getRuntime)))
         rows (q idx "select path, size, mtime, first_row, last_row from files")
         known (into {} (map (juxt :path (juxt :size :mtime))) rows)
         ranges (into {} (map (juxt :path (juxt :first_row :last_row))) rows)
         files (vec (archive-files (:roots idx)))
         present (set (map :path files))
         gone (remove present (keys known))
         stale (->> files (remove #(= (known (:path %)) [(:size %) (:mtime %)])) (sort-by :mtime >))]
     (doseq [path gone] (forget! idx path ranges))
     (loop [batches (partition-all parallel stale) indexed 0 records 0 errors []]
       (if (and (seq batches) (< (System/currentTimeMillis) deadline))
         (let [results (->> (first batches)
                            (mapv #(future (try (rows-of % (:index-opts idx))
                                                (catch Exception e {::error e ::source %}))))
                            (mapv deref)
                            (mapv (fn [r]
                                    (if (::error r)
                                      r
                                      (try (assoc {} ::stored (store! idx r ranges))
                                           (catch Exception e {::store-error e ::source (first r)}))))))
               failures (keep (fn [r]
                                (when-let [e (::error r)]
                                  (let [source (::source r)]
                                    (try (record-failure! idx source ranges) (catch Exception _ nil))
                                    {:kind (or (:kind (ex-data e)) (.getSimpleName (class e)))
                                     :message (ex-message e) :path (:path source)})))
                              results)
               store-failures (keep (fn [r]
                                      (when-let [e (::store-error r)]
                                        {:kind "store-failed" :message (ex-message e) :path (:path (::source r))}))
                                    results)
               stored (keep ::stored results)]
           (recur (rest batches) (+ indexed (count stored)) (+ records (reduce + stored))
                  (into errors (concat failures store-failures))))
         (let [pending (reduce + (map count batches))
               failed-total (:n (first (q idx "select count(*) as n from files where failed = 1")))]
           {:indexed indexed :records records :removed (count gone)
            :failed (count (remove #(= "store-failed" (:kind %)) errors))
            :store-failed (count (filter #(= "store-failed" (:kind %)) errors))
            :failed-total failed-total :errors (error-summary errors)
            :pending pending :fresh? (and (zero? pending) (empty? errors) (zero? failed-total))}))))))

;; Reading

(defn- session-row [r]
  (-> r
      (update :provider keyword)
      (update :subagent pos?)
      (update :automated #(boolean (and % (pos? %))))
      (dissoc :size :mtime :first_row :last_row)))

(def active-ms
  "A session whose file was written this recently is active (the caller's
  own among them), and left out unless asked for."
  300000)

(defn- time-bound
  "An ISO date or time as given, or a duration back from now (30m, 2d, 1w)
  as an ISO instant."
  [s]
  (if-let [[_ n unit] (re-matches #"(\d+)([smhdw])" (str s))]
    (str (.minusSeconds (java.time.Instant/now)
                        (* (parse-long n) ({"s" 1 "m" 60 "h" 3600 "d" 86400 "w" 604800} unit))))
    (str s)))

(defn- file-filters
  "[clauses params] over the files table aliased f, for the shared options:
  :provider, :cwd (prefix), :subagents?, :automated?, :active? (each default
  false), :since and :until (on the last event; see time-bound)."
  [{:keys [provider cwd subagents? automated? active? since until]}]
  (reduce (fn [[w p] [clause & vs]] [(conj w clause) (into p vs)])
          [["f.failed = 0"] []]
          (cond-> []
            provider (conj ["f.provider = ?" (name provider)])
            cwd (conj ["f.cwd like ?" (str cwd "%")])
            (not subagents?) (conj ["f.subagent = ?" 0])
            (not automated?) (conj ["f.automated = ?" 0])
            (not active?) (conj ["f.mtime < ?" (- (System/currentTimeMillis) active-ms)])
            since (conj ["f.last_event_at >= ?" (time-bound since)])
            until (conj ["f.last_event_at < ?" (time-bound until)]))))

(defn sessions
  "Indexed sessions, newest first. Options: :provider, :cwd (a prefix),
  :subagents?, :automated? and :active? (each default false: subagent,
  automated and active sessions are left out), :since and :until (an ISO
  date or time, or a duration back from now such as 2d), :limit (default
  20), :offset. A session is active when its file was written in the last
  `active-ms`; automated when `automated?` says so of its origin."
  [idx {:keys [limit offset] :or {limit 20 offset 0} :as opts}]
  (let [[where params] (file-filters opts)]
    (mapv session-row
          (q idx (str "select f.* from files f where " (str/join " and " where)
                      " order by f.last_event_at desc limit ? offset ?")
             (conj params limit offset)))))

(defn find-session
  "The indexed session whose id, or file path, is ref, or starts with ref."
  [idx ref]
  (some-> (first (q idx "select * from files where session_id = ? or path = ? or session_id like ? order by last_event_at desc limit 1"
                    [ref ref (str ref "%")]))
          session-row))

(defn- match-expression
  "words and \"quoted phrases\" as an FTS5 query that needs all of them; each
  is quoted, so FTS5 syntax in the input is just text."
  [query]
  (->> (re-seq #"\"([^\"]+)\"|(\S+)" query)
       (map (fn [[_ phrase word]] (str "\"" (str/replace (or phrase word) "\"" "") "\"")))
       (str/join " ")))

(defn- regex-snippet
  "The text around the first match of re in text, the match in brackets."
  [^java.util.regex.Matcher m ^String text]
  (let [start (.start m) end (.end m)
        from (max 0 (- start 60)) to (min (count text) (+ end 60))]
    (str (when (pos? from) "...") (subs text from start) "[" (subs text start end) "]"
         (subs text end to) (when (< to (count text)) "..."))))

(defn regex-literals
  "ASCII letter, digit and underscore runs of 3 or more that every match of
  regex must contain, found conservatively: none when it has an alternation,
  escapes, classes, groups and other metacharacters end a run, and a run
  loses its last character to a following ?, * or { quantifier, and all of
  itself when inside a group that one follows. Lowercased, for a LIKE
  prefilter that SQLite runs before any text reaches the caller."
  [regex]
  (if (str/includes? regex "|")
    []
    (let [s (-> regex
                (str/replace #"\\." " ")
                (str/replace #"\[[^\]]*\]" " ")
                (str/replace #"\([^()]*\)[?*{]" " "))]
      (->> (re-seq #"([A-Za-z0-9_]+)([?*{])?" s)
           (keep (fn [[_ run q]] (let [run (if q (subs run 0 (dec (count run))) run)]
                                   (when (>= (count run) 3) (str/lower-case run)))))
           distinct
           vec))))

(defn- regex-search
  "Rows matching the regex query, newest rows first, scanned in pages until
  limit hits or budget-ms run out. SQLite first keeps only rows that contain
  the regex's literals (see regex-literals). The result's metadata says
  whether the scan was :complete?."
  [idx query where params limit budget-ms]
  (let [re (try (java.util.regex.Pattern/compile query java.util.regex.Pattern/CASE_INSENSITIVE)
                (catch java.util.regex.PatternSyntaxException e
                  (throw (ex-info (str "invalid regex: " (ex-message e)) {:query query}))))
        deadline (+ (System/currentTimeMillis) budget-ms)
        page 2000
        literals (regex-literals query)
        where (into where (repeat (count literals) "r.text like ? escape '\\'"))
        params (into params (map #(str "%" (str/replace % "_" "\\_") "%") literals))]
    (loop [before Long/MAX_VALUE hits []]
      (let [rows (q idx (str "select f.*, r.rowid as rid, r.text as text, r.idx as idx, r.kind as kind"
                             " from records r join files f on f.path = r.path"
                             " where r.rowid < ? and " (str/join " and " where)
                             " order by r.rowid desc limit ?")
                    (into [before] (conj params page)))
            hits (into hits (keep (fn [r]
                                    (let [m (.matcher re ^String (:text r))]
                                      (when (.find m)
                                        {:session (session-row (dissoc r :rid :text :idx :kind))
                                         :index (:idx r) :kind (:kind r) :snippet (regex-snippet m (:text r))}))))
                       rows)]
        (cond (>= (count hits) limit) (with-meta (subvec hits 0 limit) {:complete? true})
              (< (count rows) page) (with-meta hits {:complete? true})
              (>= (System/currentTimeMillis) deadline) (with-meta hits {:complete? false})
              :else (recur (:rid (peek rows)) hits))))))

(defn search
  "Items matching query (words and \"quoted phrases\", all required), best
  first: {:session {...} :index :kind :snippet}. :index is the transcript
  offset of the item. Options: those of `sessions` but :offset, plus
  :exclude-session (an id), :limit (default 10), :fts? (query is raw FTS5
  syntax), and :regex? (query is a case-insensitive Java regex, scanned
  newest rows first for at most :budget-ms, default 10000; the result's
  metadata has :complete? false when the scan stopped early). When :subagents?
  or :automated? is asked for but not indexed (see `open`), the metadata has a
  :note saying so."
  [idx query {:keys [exclude-session limit fts? regex? budget-ms] :or {limit 10 budget-ms 10000} :as opts}]
  (let [[where params] (cond-> (file-filters opts)
                         exclude-session (-> (update 0 conj "coalesce(f.session_id, '') <> ?")
                                             (update 1 conj exclude-session)))
        {:keys [index-subagents? index-automated?]} (:index-opts idx)
        missing (cond-> []
                  (and (:subagents? opts) (not index-subagents?)) (conj "subagent")
                  (and (:automated? opts) (not index-automated?)) (conj "automated"))
        note (when (seq missing)
               (str (str/join " and " missing) " sessions are not indexed under the current options, "
                    "so they cannot be searched (sessions and transcript still show them)"))
        noted (fn [hits] (cond-> hits note (vary-meta assoc :note note)))]
    (noted
     (if regex?
      (regex-search idx query where params limit budget-ms)
      (with-meta
        (mapv (fn [r]
                {:session (session-row (dissoc r :idx :kind :snippet))
                 :index (:idx r) :kind (:kind r) :snippet (:snippet r)})
              (q idx (str "select f.*, r.idx as idx, r.kind as kind,"
                          " snippet(records, 0, '[', ']', '...', 16) as snippet"
                          " from records r join files f on f.path = r.path"
                          " where records match ? and " (str/join " and " where) " order by rank limit ?")
                 (-> [(if fts? query (match-expression query))] (into params) (conj limit))))
        {:complete? true})))))

(defn transcript
  "Items of the session ref (see find-session) from :offset (default 0), at
  most :limit (default 40), each text cut to :max-chars (default 2000) and
  redacted: {:session :items :total :next-offset}."
  [idx ref {:keys [offset limit max-chars] :or {offset 0 limit 40 max-chars 2000}}]
  (let [s (or (find-session idx ref) (throw (ex-info (str "No session " ref) {:session ref})))
        {:keys [items omitted]} (read-session {:provider (:provider s) :path (:path s)
                                               :root (str (.getParent (io/file (:path s))))})
        page (subvec items (min offset (count items)) (min (count items) (+ offset limit)))]
    {:session s
     :total (count items)
     :omitted omitted
     :items (mapv (fn [it] (update it :text #(some-> % redact (p/cut max-chars)))) page)
     :next-offset (when (< (+ offset limit) (count items)) (+ offset limit))}))
