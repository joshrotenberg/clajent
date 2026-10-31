(ns clajent.recall-index
  "A persistent SQLite FTS5 index over caller-selected native JSONL archives,
  through pod-sqlite (https://github.com/joshrotenberg/babashka-pod). The caller
  chooses the index file and the pod binary; on the JVM the babashka.pods
  library must be on the classpath. Nothing is loaded until open.

  refresh! indexes new and changed archive files (by size, mtime and file key)
  and drops rows for deleted ones, bounded per call; a plain file that only
  grew is read from where the last read ended. search and sessions read only
  the index, so call refresh! first and check :fresh? and :pending.
  refresh!, search and sessions see only rows under the roots the index was
  opened with, so one index file can be shared by callers with different
  roots. Compressed .jsonl.zst files are indexed only when open is given a
  :zstd binary. Indexed text is untrusted history, not instructions."
  (:require [clajent.internal.toolkit :as t]
            [clajent.internal.strict-json :as json]
            [clajent.internal.process :as worker]
            [clajent.internal.recall-projection :as p]
            [clajent.recall :as recall]
            [clojure.edn :as edn] [clojure.java.io :as io] [clojure.string :as str])
  (:import [java.io BufferedInputStream ByteArrayOutputStream EOFException InputStream IOException]
           [java.lang ProcessBuilder$Redirect]
           [java.nio.charset StandardCharsets]
           [java.nio.file Files LinkOption OpenOption StandardOpenOption]
           [java.nio.file.attribute BasicFileAttributes]
           [java.util.concurrent TimeUnit]
           [java.util.zip CRC32]))

(def ^:private schema-version 4)

;; One pod-sqlite process per runtime: loading a second binary would rebind
;; the pod namespace under connections opened through the first.
(defonce ^:private loaded (atom nil))

(defn- pods-fn [sym]
  (try (requiring-resolve sym)
       (catch Exception e
         (throw (ex-info "babashka.pods is not available; on the JVM add babashka/babashka.pods"
                         {:kind :pod-unavailable} e)))))
(defn- acquire-pod! [binary]
  (locking loaded
    (let [current (:binary @loaded)]
      (cond
        (= current binary) (swap! loaded update :connections inc)
        current (t/invalid! "A different pod-sqlite binary is already loaded" {:argument :pod})
        :else
        (let [file (io/file binary)]
          (when-not (and (.isFile file) (.canExecute file))
            (throw (ex-info "pod-sqlite binary not found or not executable"
                            {:kind :pod-unavailable :pod binary})))
          (let [pod (try ((pods-fn 'babashka.pods/load-pod) [binary])
                         (catch clojure.lang.ExceptionInfo e (throw e))
                         (catch Exception e
                           (throw (ex-info "pod-sqlite failed to load" {:kind :pod-unavailable :pod binary} e))))]
            (reset! loaded {:binary binary :pod pod :connections 1})))))))
(defn- release-pod! []
  (locking loaded
    (when-let [{:keys [pod connections]} @loaded]
      (if (> connections 1)
        (swap! loaded update :connections dec)
        (do (reset! loaded nil) ((pods-fn 'babashka.pods/unload-pod) pod))))))

(defn- sql [name] (requiring-resolve (symbol "pod.joshrotenberg.sqlite" name)))
(defn- select [index statement params] ((sql "query") (:connection index) statement params))
(defn- execute! [index statement params] ((sql "execute!") (:connection index) statement params))
(defn- batch! [index statements] ((sql "execute-batch!") (:connection index) statements))
(defn- many! [index statement rows]
  (when (seq rows) ((sql "execute-many!") (:connection index) statement rows)))
(defn- transact! [index f]
  ((sql "begin!") (:connection index))
  (try (let [result (f)] ((sql "commit!") (:connection index)) result)
       (catch Throwable e ((sql "rollback!") (:connection index)) (throw e))))

(def ^:private create-schema
  "create table if not exists sessions (
     id integer primary key, path text not null unique, provider text not null, root text not null,
     native_id text, cwd text, title text, started_at text, last_event_at text, event_ms integer,
     parent text, parent_basis text, subagent integer not null,
     size integer not null, mtime integer not null, file_key text, items integer not null,
     resume_at integer, resume text, skipped text);
   create index if not exists sessions_cwd on sessions(cwd);
   create table if not exists items (
     id integer primary key, session integer not null, line integer not null, item integer not null,
     type text not null, name text, timestamp text, text text);
   create index if not exists items_session on items(session);
   create virtual table if not exists items_fts using fts5(
     text, content='items', content_rowid='id', tokenize='unicode61');
   create trigger if not exists items_ai after insert on items begin
     insert into items_fts(rowid, text) values (new.id, new.text); end;
   create trigger if not exists items_ad after delete on items begin
     insert into items_fts(items_fts, rowid, text) values ('delete', old.id, old.text); end;")
(def ^:private drop-schema
  "drop trigger if exists items_ai; drop trigger if exists items_ad;
   drop table if exists items_fts; drop table if exists items; drop table if exists sessions;")

(defn- create! [index]
  (batch! index (str create-schema "pragma user_version = " schema-version ";")))
(defn- recreate! [index] (batch! index drop-schema) (create! index))
(defn- user-version [index] (:user_version (first (select index "pragma user_version" []))))

(defn- migrate!
  "Bring a version 2 or 3 index to this version in place. Version 2 lacks the
  sessions columns a read resumes from and a skip is recorded in; rows
  already there leave them null, so their files are read in full when they
  next change. Versions 2 and 3 titled Codex sessions with the instructions
  Codex injects before the prompt; those rows are marked changed and lose
  their resume point, so the next refresh! reads their files in full and
  titles them again. The write lock is taken before the version is read
  again, so a process opening the file at the same time waits and then finds
  it migrated."
  [index]
  (batch! index "begin immediate;")
  (try (let [version (user-version index)]
         (when (= 2 version)
           (batch! index "alter table sessions add column resume_at integer;
                          alter table sessions add column resume text;
                          alter table sessions add column skipped text;"))
         (when (#{2 3} version)
           ;; An mtime of -1 differs from the file's, so refresh! reads it again.
           (many! index "update sessions set mtime = -1, resume_at = null, resume = null where id = ?"
                  (into [] (comp (filter (comp p/injected-start? :title)) (map (juxt :id)))
                        (select index "select id, title from sessions where provider = 'codex' and title is not null" [])))
           (batch! index (str "pragma user_version = " schema-version ";"))))
       ((sql "commit!") (:connection index))
       (catch Throwable e ((sql "rollback!") (:connection index)) (throw e))))

(defn- absolute! [value key]
  (t/text! value key)
  (let [path (.toPath (io/file value))]
    (when-not (and (.isAbsolute path) (= path (.normalize path)))
      (t/invalid! "Expected a normalized absolute path" {:argument key})))
  value)

(def ^:private zstd-defaults {:deadline-ms 600000 :memory-mib 64})
(defn- zstd-options!
  "The :zstd tool map with defaults, or nil. The keys are clajent.recall's;
  :deadline-ms here covers reading one whole file (default 10 minutes)."
  [tool]
  (when (some? tool)
    (t/options! tool #{:binary :deadline-ms :memory-mib})
    (absolute! (:binary tool) :binary)
    (let [tool (merge zstd-defaults tool)]
      (t/integer! (:deadline-ms tool) 1 3600000 :deadline-ms)
      (t/integer! (:memory-mib tool) 1 1024 :memory-mib)
      tool)))

(defn open
  "Open or create the index. Options: :path (absolute index file), :pod
  (absolute pod-sqlite binary), :roots (as clajent.recall/archive) and
  optional :zstd {:binary absolute :memory-mib n :deadline-ms n} to index
  .jsonl.zst files. Returns a plain map to pass to the other functions; close!
  it when done. An index written by schema version 2 or 3 is migrated in place
  and keeps its rows; one written by any other version is recreated empty."
  [options]
  (t/options! options #{:path :pod :roots :zstd}) (t/data! options)
  (let [path (absolute! (:path options) :path) binary (absolute! (:pod options) :pod)
        {:keys [roots]} (recall/archive (select-keys options [:roots]))
        zstd (zstd-options! (:zstd options))]
    (io/make-parents path)
    (acquire-pod! binary)
    (try
      (let [index {:path path :pod binary :roots roots :zstd zstd
                   :connection ((sql "open") path) :closed (atom false)}]
        (try
          (batch! index "pragma busy_timeout = 5000;")
          (let [version (user-version index)]
            (cond (= version schema-version) (create! index)
                  (#{2 3} version) (migrate! index)
                  :else (recreate! index)))
          index
          (catch Throwable e ((sql "close!") (:connection index)) (throw e))))
      (catch Throwable e (release-pod!) (throw e)))))

(defn close!
  "Close the index connection; the pod is unloaded when its last index closes.
  Closing an index again does nothing."
  [index]
  (when (compare-and-set! (:closed index) false true)
    (try ((sql "close!") (:connection index)) (finally (release-pod!))))
  nil)

(defn- attrs [path]
  (Files/readAttributes path BasicFileAttributes (into-array LinkOption [LinkOption/NOFOLLOW_LINKS])))
(defn- stamp [^BasicFileAttributes attr]
  {:size (.size attr) :mtime (.toMillis (.lastModifiedTime attr)) :file-key (some-> (.fileKey attr) str)})

(defn- compressed? [source] (str/ends-with? (:path source) ".jsonl.zst"))

(defn- discover
  "The .jsonl and .jsonl.zst archive files under each root, without following
  symlinks."
  [roots]
  (let [found (atom [])]
    (letfn [(visit [root path depth]
              (let [attr (try (attrs path) (catch Exception _ nil))]
                (cond
                  (or (nil? attr) (.isSymbolicLink attr)) nil
                  (.isDirectory attr)
                  (when (< depth 64)
                    (doseq [child (try (with-open [stream (Files/newDirectoryStream path)] (vec stream))
                                       (catch Exception _ []))]
                      (visit root child (inc depth))))
                  (and (.isRegularFile attr)
                       (or (str/ends-with? (str path) ".jsonl") (str/ends-with? (str path) ".jsonl.zst")))
                  (swap! found conj (merge {:provider (:provider root) :root (:path root) :path (str path)}
                                           (stamp attr))))))]
      (doseq [root roots] (visit root (.toPath (io/file (:path root))) 0)))
    (sort-by :path @found)))

(defn- stop! [process]
  ;; Its descendants too: a wrapper that forks zstd would leave it running.
  (worker/terminate! process (fn [_]) {:interrupt-grace-ms 0}))

(defn- decompressed
  "Call f with the output of `binary -d -c -q -M<memory-mib>MiB -- path`, the
  command clajent.recall runs, started in the file's directory with stdin
  closed and stderr discarded. The output is streamed rather than captured.
  The process and its descendants are killed at :deadline-ms. Throws
  :decompressor-unavailable, :decompression-deadline or :decompression-failed
  (a nonzero exit)."
  [tool path f]
  (let [argv [(:binary tool) "-d" "-c" "-q" (str "-M" (:memory-mib tool) "MiB") "--" path]
        process (try (.start (doto (ProcessBuilder. ^java.util.List argv)
                               (.directory (.getParentFile (io/file path)))
                               (.redirectError ProcessBuilder$Redirect/DISCARD)))
                     (catch IOException e
                       (throw (ex-info (str "Decompressor could not start: " (.getMessage e))
                                       {:kind :decompressor-unavailable}))))
        timed-out? (atom false)
        deadline! #(throw (ex-info (str "Decompression did not finish within " (:deadline-ms tool) " ms")
                                   {:kind :decompression-deadline}))]
    (try
      (.close (.getOutputStream process))
      (worker/daemon! "clajent-recall-index-zstd"
                      #(when-not (.waitFor process (:deadline-ms tool) TimeUnit/MILLISECONDS)
                         (reset! timed-out? true)
                         (stop! process)))
      (let [result (try (with-open [in (.getInputStream process)] (f in))
                        ;; Killing the process also closes its output, so a
                        ;; read in progress fails rather than reaching the end.
                        (catch Exception e (if @timed-out? (deadline!) (throw e))))
            exit (.waitFor process)]
        (cond @timed-out? (deadline!)
              (not (zero? exit)) (throw (ex-info (str "Decompressor exited " exit)
                                                 {:kind :decompression-failed :exit exit}))
              :else result))
      (finally (stop! process)))))

(defn- crc [^bytes data newline?]
  (let [c (CRC32.)] (.update c data 0 (alength data)) (when newline? (.update c (int 10))) (.getValue c)))

(defn- ends-at?
  "Whether in, a plain file at offset 0, still holds the line from ended with
  just before (:at from), by its length and CRC32; in is then at (:at from)."
  [^InputStream in {:keys [at tail] :as from}]
  (try (.skipNBytes in (- at tail))
       (let [line (.readNBytes in (int tail))]
         (and (= tail (alength line)) (= (:crc from) (crc line false))))
       (catch EOFException _ false)))

(defn- with-archive
  "Call (f in from) with an InputStream of source's JSONL: the file itself,
  opened without following symlinks, or for .jsonl.zst the output of the
  index's :zstd. Given from, a plain file that still ends a line where from
  says is read from (:at from) on; otherwise from is nil and the file is read
  from the start."
  [index source from f]
  (if (compressed? source)
    (decompressed (:zstd index) (:path source) #(f % nil))
    (let [open #(Files/newInputStream (.toPath (io/file (:path source)))
                                      (into-array OpenOption [StandardOpenOption/READ LinkOption/NOFOLLOW_LINKS]))]
      (with-open [in (open)]
        (if (and from (ends-at? in from))
          (f in from)
          (with-open [in (open)] (f in nil)))))))

(defn- read-archive
  "Stream one archive's JSONL into session metadata and projected items, from
  the start or, given from, from an earlier read's :resume. Lines end at \\n
  bytes only and records keep at most 128 items, as in the scan, so lines and
  items match clajent.recall/transcript. As in the scan, a Claude child marker
  after root content is skipped rather than turning the root session into a
  subagent. :resume is where a later read can go on from: the byte offset
  after the last line that ended in \\n, the next line number, the state
  there, and that line's length and CRC32. A last line without \\n, which a
  writer may not have finished, is read but not passed. Throws
  :expanded-file-byte-budget, with the :session :id and :cwd read so far,
  once more than limit bytes have been read."
  [source ^InputStream in limit from]
  (let [claude? (= :claude (:provider source))
        in (BufferedInputStream. in)
        buffer (ByteArrayOutputStream.)
        seen (volatile! 0)
        ended (volatile! nil)
        next-line (fn []
                    (.reset buffer)
                    (let [room (- limit @seen)]
                      (loop [b (.read in) n 0]
                        (cond
                          (neg? b) (when (pos? n)
                                     (vswap! seen + n)
                                     (vreset! ended nil)
                                     (String. (.toByteArray buffer) StandardCharsets/UTF_8))
                          (>= n room) ::over
                          (= 10 b) (let [line (.toByteArray buffer)]
                                     (vswap! seen + n 1)
                                     (vreset! ended line)
                                     (String. line StandardCharsets/UTF_8))
                          :else (do (.write buffer (int b)) (recur (.read in) (inc n)))))))
        place (select-keys source [:provider :root :path])
        start (:at from 0)]
    (loop [session (if from (merge (:session from) place) (p/initial-session place))
           items (transient []) line (:line from 1) root-content? (boolean (:root-content? from))
           resume from]
      (let [raw (next-line)]
        (cond
          (= ::over raw)
          (throw (ex-info (str "Expanded output exceeded " limit " bytes")
                          {:kind :expanded-file-byte-budget :session (select-keys session [:id :cwd])}))
          raw
          (let [m (try (json/read-document raw) (catch Exception _ nil))
                read? (and (map? m) (not (and claude? root-content? (p/claude-child-marker? m))))
                session (if read? (p/metadata session m) session)
                record-items (when read? (take 128 (p/project (:provider source) m)))
                projected (keep-indexed
                            (fn [index item]
                              (let [text (:text item) name (:name item)]
                                (when (and item (not= :unknown (:type item))
                                           (or (string? text) (string? name)))
                                  [line index (clojure.core/name (:type item)) (p/cut name 512)
                                   (p/cut (get m "timestamp") 128) (when (string? text) text)])))
                            record-items)
                title (some p/title record-items)
                root-content? (or root-content?
                                  (boolean (and claude? (seq projected) (not (:subagent? session))
                                                (#{"user" "assistant"} (get m "type")))))
                session (cond-> session (and title (nil? (:title session))) (assoc :title title))]
            (recur session (reduce conj! items projected) (inc line) root-content?
                   (if-let [last-line @ended]
                     {:at (+ start @seen) :line (inc line) :session session :root-content? root-content?
                      :ended last-line}
                     resume)))
          :else
          {:session session :items (persistent! items)
           :resume (when resume
                     (cond-> (update resume :session #(apply dissoc % (keys place)))
                       (:ended resume) (-> (dissoc :ended)
                                           (assoc :tail (inc (alength ^bytes (:ended resume)))
                                                  :crc (crc (:ended resume) true)))))})))))

(defn- epoch-ms
  "Epoch milliseconds of an ISO-8601 timestamp with Z or an offset, or nil."
  [s]
  (when (string? s)
    (try (.toEpochMilli (.toInstant (java.time.OffsetDateTime/parse s)))
         (catch Exception _ nil))))

(defn- marks [values] (str/join ", " (repeat (count values) "?")))

(defn- remove-session! [index id]
  (execute! index "delete from items where session = ?" [id])
  (execute! index "delete from sessions where id = ?" [id]))

(def ^:private session-columns
  "The sessions columns written for a file, besides path, provider, root and items."
  ["native_id" "cwd" "title" "started_at" "last_event_at" "event_ms" "parent" "parent_basis" "subagent"
   "size" "mtime" "file_key" "resume_at" "resume" "skipped"])

(defn- session-values
  "Values for session-columns: source's stamp, session's metadata, where a later
  read can resume (a plain file's :resume), and why the file was skipped."
  [source session resume skipped]
  [(:id session) (:cwd session) (:title session) (:started-at session) (:last-event-at session)
   (some epoch-ms [(:last-event-at session) (:started-at session)])
   (get-in session [:parent :id]) (some-> (get-in session [:parent :basis]) name)
   (boolean (:subagent? session)) (:size source) (:mtime source) (:file-key source)
   (:at resume) (some-> resume (dissoc :at) t/encode) (some-> skipped t/encode)])

(defn- insert-items! [index id items]
  (many! index "insert into items (session, line, item, type, name, timestamp, text) values (?, ?, ?, ?, ?, ?, ?)"
         (mapv #(into [id] %) items)))

(defn- replace-session!
  "Replace the row and items for source's path with a row of values and items."
  [index source values items]
  (when-let [old (first (select index "select id from sessions where path = ?" [(:path source)]))]
    (remove-session! index (:id old)))
  (let [{id :last-insert-id}
        (execute! index (str "insert into sessions (path, provider, root, items, " (str/join ", " session-columns)
                             ") values (?, ?, ?, ?, " (marks session-columns) ")")
                  (into [(:path source) (name (:provider source)) (:root source) (count items)] values))]
    (insert-items! index id items)))

(defn- resume-at
  "The byte offset a plain file can be read on from: its row's, when the file
  kept its file key and grew. Else nil."
  [source row]
  (when (and row (:resume_at row) (= (:file-key source) (:file_key row)) (> (:size source) (:size row)))
    (:resume_at row)))

(defn- index-file!
  "Index source and return the number of items read, or nil when another
  process rewrote its row while it was read and nothing was written. A plain
  file is read in full, unless it only grew since row was written: then it is
  read from the end of its last whole line, and only items from there on are
  replaced. A compressed file's output is read up to expanded-limit bytes."
  [index source row expanded-limit]
  (let [compressed (compressed? source)
        limit (if compressed expanded-limit Long/MAX_VALUE)
        stored (when-let [at (resume-at source row)]
                 (some-> (:resume (first (select index "select resume from sessions where id = ?" [(:id row)])))
                         edn/read-string (assoc :at at)))
        {:keys [from session items resume]}
        (with-archive index source stored #(assoc (read-archive source %1 limit %2) :from %2))
        values (session-values source session (when-not compressed resume) nil)
        written? (transact! index
                   (fn []
                     (if-not from
                       (do (replace-session! index source values items) true)
                       ;; Another process may have rewritten the row since it was read.
                       (when (= [(:id row) (:at from)]
                                ((juxt :id :resume_at)
                                 (first (select index "select id, resume_at from sessions where path = ?"
                                                [(:path source)]))))
                         (execute! index "delete from items where session = ? and line >= ?" [(:id row) (:line from)])
                         (insert-items! index (:id row) items)
                         (execute! index (str "update sessions set items = (select count(*) from items where session = ?), "
                                              (str/join ", " (map #(str % " = ?") session-columns)) " where id = ?")
                                   (-> [(:id row)] (into values) (conj (:id row))))
                         true))))]
    (when written? (count items))))

(defn- skip-of [row] (some-> (:skipped row) edn/read-string))

(def ^:private refresh-defaults {:max-files 100 :max-bytes 67108864 :max-expanded-file-bytes 268435456})
(defn- refresh-options! [options]
  (t/options! options (conj (set (keys refresh-defaults)) :exclude)) (t/data! options)
  (let [opts (merge refresh-defaults options)]
    (t/integer! (:max-files opts) 1 1000000 :max-files)
    (t/integer! (:max-bytes opts) 1 1099511627776 :max-bytes)
    (t/integer! (:max-expanded-file-bytes opts) 1 1073741824 :max-expanded-file-bytes)
    (when-not (or (nil? (:exclude opts)) (and (coll? (:exclude opts)) (every? string? (:exclude opts))))
      (t/invalid! "exclude must be a collection of paths" {:argument :exclude}))
    opts))

;; A decompressor that cannot start or misses its deadline will most likely do
;; the same for the next file, so one refresh! stops decompressing after it.
(def ^:private blocking #{:decompressor-unavailable :decompression-deadline})

(def compressed-hint
  "Said when .jsonl.zst files were skipped for want of a decompressor."
  "Compressed .jsonl.zst files were not indexed; pass :zstd {:binary \"/absolute/path/to/zstd\"} to open to index them.")

(defn- index-or-skip!
  "{:items n} after indexing source (n is nil when nothing was written), or
  for a file whose output passed expanded-limit {:skip d} after recording it
  as skipped, where d is the diagnostic with :limit and the session's :id when
  it was read. Else {:diagnostic d}: source could not be read, the skip could
  not be recorded, or it passed expanded-limit but row holds an earlier read,
  which is kept and is searchable while the file is tried again."
  [index source row expanded-limit]
  (try {:items (index-file! index source row expanded-limit)}
       (catch Exception e
         (let [d (merge {:kind :unreadable-file} (select-keys (ex-data e) [:kind :exit])
                        {:path (:path source) :message (.getMessage e)})
               session (:session (ex-data e))
               skip (cond-> (assoc d :limit expanded-limit) (:id session) (assoc :id (:id session)))]
           (if (and (= :expanded-file-byte-budget (:kind d)) (or (nil? row) (:skipped row)))
             (try (transact! index #(replace-session! index source
                                                      (session-values source session nil (dissoc skip :path)) []))
                  {:skip skip}
                  (catch Exception _ {:diagnostic d}))
             {:diagnostic d})))))

(defn refresh!
  "Bring the index up to date with the archive roots: drop rows for files that
  are gone, then index new and changed files in path order until :max-files or
  :max-bytes (at least one file per call). A plain file that kept its file key
  and grew is read from the end of the last whole line read before, and counts
  toward :max-bytes by the bytes after it. Only rows under the index's roots
  are compared and dropped; rows under other roots are left as they are. A
  .jsonl.zst file whose output passes :max-expanded-file-bytes (default 256
  MiB) is not indexed; it is recorded as skipped and read again only when it
  changes or a later call passes a larger limit. If it was indexed before, its
  earlier rows are kept instead and it is a diagnostic, tried again on every
  call. After a decompressor fails to start or misses its deadline, the call
  decompresses no more files and leaves them pending. :exclude is a collection
  of file paths to leave alone in this call: not indexed and not counted as
  pending. Returns {:fresh? :pending :indexed :items :removed :files :skipped
  :skipped-files :diagnostics}; :pending counts files still to index and
  :skipped files left unindexed: the new or changed .jsonl.zst files when the
  index has no :zstd, and the files recorded as skipped, which :skipped-files
  lists by :path with the :kind and :message that skipped them, the :limit
  they were read with, and the session's :id when it was read before the
  limit. :fresh? is true when nothing is pending and no file failed, though
  files may be skipped."
  ([index] (refresh! index {}))
  ([index options]
   (let [opts (refresh-options! options)
         expanded-limit (:max-expanded-file-bytes opts)
         roots (mapv :path (:roots index))
         excluded (set (:exclude opts))
         found (discover (:roots index))
         by-path (into {} (map (juxt :path identity)) found)
         rows (select index (str "select id, path, size, mtime, file_key, resume_at, skipped from sessions"
                                 " where root in (" (marks roots) ")")
                      roots)
         gone (remove #(contains? by-path (:path %)) rows)
         current (into {} (map (juxt :path identity)) rows)
         changed (filterv (fn [{:keys [path] :as source}]
                            (let [row (current path)]
                              (not (or (excluded path)
                                       (and row (= (:size source) (:size row)) (= (:mtime source) (:mtime row))
                                            (= (:file-key source) (:file_key row))
                                            (<= expanded-limit (:limit (skip-of row) expanded-limit)))))))
                          found)
         unsupported (if (:zstd index) 0 (count (filter compressed? changed)))
         stale (if (:zstd index) changed (filterv (complement compressed?) changed))
         _ (when (seq gone) (transact! index #(doseq [row gone] (remove-session! index (:id row)))))
         cost (fn [source] (max 0 (- (:size source) (or (resume-at source (current (:path source))) 0))))
         batch (loop [left stale taken [] bytes 0]
                 (let [source (first left)]
                   (if (and source (< (count taken) (:max-files opts))
                            (or (empty? taken) (<= (+ bytes (cost source)) (:max-bytes opts))))
                     (recur (rest left) (conj taken source) (+ bytes (cost source)))
                     taken)))
         results (loop [left batch out [] blocked? false]
                   (if-let [source (first left)]
                     (if (and blocked? (compressed? source))
                       (recur (rest left) out blocked?)
                       (let [r (index-or-skip! index source (current (:path source)) expanded-limit)]
                         (recur (rest left) (conj out r)
                                (or blocked? (contains? blocking (get-in r [:diagnostic :kind]))))))
                     out))
         pending (- (count stale) (count results))
         changed? (set (map :path changed))
         skips (->> rows
                    (keep (fn [{:keys [path] :as row}]
                            (when-let [skip (and (by-path path) (not (changed? path)) (skip-of row))]
                              (assoc skip :path path))))
                    (concat (keep :skip results))
                    (sort-by :path)
                    vec)
         diagnostics (cond-> (vec (keep :diagnostic results))
                       (pos? unsupported) (conj {:kind :compressed-unsupported :count unsupported :hint compressed-hint}))]
     {:fresh? (and (zero? pending) (empty? diagnostics)) :pending pending
      :indexed (count (filter :items results)) :items (reduce + 0 (keep :items results))
      :removed (count gone) :files (count found) :skipped (+ unsupported (count skips)) :skipped-files skips
      :diagnostics diagnostics})))

(defn rebuild!
  "Drop every indexed row, under any root, and refresh! from scratch with the
  same options."
  ([index] (rebuild! index {}))
  ([index options]
   (refresh-options! options)
   (recreate! index)
   (refresh! index options)))

(def ^:private read-defaults {:limit 20 :include-subagents false :snippet-tokens 8})
(defn- read-options! [options extra]
  (t/options! options (into #{:limit :provider :cwd :include-subagents} extra)) (t/data! options)
  (let [opts (merge read-defaults options)]
    (t/integer! (:limit opts) 1 1000 :limit)
    (t/integer! (:snippet-tokens opts) 1 64 :snippet-tokens)
    (when-not (or (nil? (:provider opts)) (#{:claude :codex} (:provider opts)))
      (t/invalid! "Invalid provider filter" {:argument :provider}))
    (when-not (boolean? (:include-subagents opts))
      (t/invalid! "include-subagents must be boolean" {:argument :include-subagents}))
    (when (some? (:cwd opts)) (absolute! (:cwd opts) :cwd))
    (when (some? (:id opts)) (t/text! (:id opts) :id))
    (let [exclude (:exclude-sessions opts)]
      (when-not (or (nil? exclude)
                    (and (coll? exclude)
                         (every? #(and (map? %) (#{:claude :codex} (:provider %)) (string? (:id %))) exclude)))
        (t/invalid! "exclude-sessions must be a collection of {:provider :id} identities"
                    {:argument :exclude-sessions})))
    opts))
(defn- filters
  "SQL conditions and params for the index's roots, native id, provider,
  subagent, cwd (the directory or below) and excluded {:provider :id}
  sessions. Rows of skipped files are left out."
  [index opts]
  (let [roots (mapv :path (:roots index))
        cwd (some-> (:cwd opts) (str/replace #"(?<=.)/+$" ""))
        under (when cwd (if (str/ends-with? cwd "/") cwd (str cwd "/")))
        excluded (seq (:exclude-sessions opts))]
    [(cond-> [(str "s.root in (" (marks roots) ")") "s.skipped is null"]
       (:id opts) (conj "s.native_id = ?")
       (:provider opts) (conj "s.provider = ?")
       (not (:include-subagents opts)) (conj "s.subagent = 0")
       cwd (conj "(s.cwd = ? or substr(s.cwd, 1, length(?)) = ?)")
       ;; is, not =, so that a session without a native id is kept rather than compared as null.
       excluded (conj (str "not (" (str/join " or " (repeat (count excluded) "(s.provider = ? and s.native_id is ?)")) ")")))
     (cond-> roots
       (:id opts) (conj (:id opts))
       (:provider opts) (conj (name (:provider opts)))
       cwd (conj cwd under under)
       excluded (into (mapcat (fn [{:keys [provider id]}] [(name provider) id])) excluded))]))
(defn- where [conditions] (str/join "" (map #(str " and " %) conditions)))
(defn- session-ref [row]
  {:provider (keyword (:provider row)) :id (:native_id row) :root (:root row) :path (:path row)})
(defn- page [rows limit f]
  {:items (mapv f (take limit rows)) :more-results? (> (count rows) limit)})

(defn match-expression
  "The FTS5 MATCH expression for a query: each word or quoted phrase from
  clajent.recall/query-terms becomes a quoted phrase, so punctuation such as
  `work-issues` is text rather than query syntax. All phrases must match."
  [query]
  (let [terms (recall/query-terms query)]
    (when (empty? terms) (t/invalid! "Expected at least one query term" {}))
    (str/join " " (map #(str "\"" (str/replace % "\"" "\"\"") "\"") terms))))

(defn search
  "Ranked full-text search of indexed items under the index's roots (bm25,
  best first). Options: :limit, :provider, :cwd (sessions in that directory or
  below), :include-subagents, :snippet-tokens and :exclude-sessions (a
  collection of {:provider :id} identities whose hits are left out before
  :limit). Hits carry the session ref, the source line and item, and a
  snippet with matches in [brackets]."
  ([index query] (search index query {}))
  ([index query options]
   (let [opts (read-options! options #{:snippet-tokens :exclude-sessions})
         [conditions params] (filters index opts)
         rows (select index
                     (str "select s.provider, s.native_id, s.root, s.path, i.line, i.item, i.type, i.name,
                             i.timestamp, bm25(items_fts) as rank,
                             snippet(items_fts, 0, '[', ']', '...', " (:snippet-tokens opts) ") as snippet
                           from items_fts join items i on i.id = items_fts.rowid
                           join sessions s on s.id = i.session
                           where items_fts match ?" (where conditions)
                          " order by rank, s.path, i.line, i.item limit ?")
                     (-> [(match-expression query)] (into params) (conj (inc (:limit opts)))))]
     (assoc (page rows (:limit opts)
                  (fn [row]
                    (cond-> {:session (session-ref row) :type (keyword (:type row)) :timestamp (:timestamp row)
                             :source {:provider (keyword (:provider row)) :root (:root row) :path (:path row)
                                      :line (:line row) :item (:item row)}
                             :text (:snippet row) :rank (:rank row)}
                      (:name row) (assoc :name (:name row)))))
            :engine :index))))

(defn sessions
  "Indexed sessions under the index's roots, by the time of the last event
  (else the start) as an instant, newest first, then path; sessions with
  neither time parseable come last. Options: :limit, :provider, :cwd,
  :include-subagents and :id (only sessions with that exact native id)."
  ([index] (sessions index {}))
  ([index options]
   (let [opts (read-options! options #{:id})
         [conditions params] (filters index opts)
         rows (select index
                     (str "select s.provider, s.native_id, s.root, s.path, s.cwd, s.title, s.started_at,
                             s.last_event_at, s.subagent, s.parent, s.parent_basis, s.items, s.size
                           from sessions s where 1 = 1" (where conditions)
                          " order by s.event_ms is null, s.event_ms desc, s.path limit ?")
                     (conj params (inc (:limit opts))))]
     (assoc (page rows (:limit opts)
                  (fn [row]
                    (merge (session-ref row)
                           {:cwd (:cwd row) :title (:title row) :started-at (:started_at row)
                            :last-event-at (:last_event_at row) :subagent? (= 1 (:subagent row))
                            :parent (when (:parent row) {:id (:parent row) :basis (keyword (:parent_basis row))})
                            :items (:items row) :bytes (:size row)})))
            :engine :index))))
