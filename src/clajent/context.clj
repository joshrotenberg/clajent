(ns clajent.context
  "Caller-owned scoped observations and exact immutable brief versions.
  Stored text is source data, never automatically selected or executed."
  (:refer-clojure :exclude [record])
  (:require [clajent.internal.toolkit :as t] [clojure.edn :as edn]
            [clojure.java.io :as io] [clojure.string :as str])
  (:import [java.io ByteArrayOutputStream PushbackReader StringReader]
           [java.nio ByteBuffer CharBuffer]
           [java.nio.charset CodingErrorAction StandardCharsets]
           [java.nio.file Files LinkOption OpenOption StandardOpenOption
            FileAlreadyExistsException NoSuchFileException]
           [java.nio.file.attribute BasicFileAttributes FileAttribute]
           [java.time Instant DateTimeException] [java.util Locale]))

(defn- plain! [value]
  (t/data! value)
  (when-let [metadata (meta value)] (plain! metadata))
  (cond (map? value) (doseq [[k v] value] (plain! k) (plain! v))
        (coll? value) (doseq [v value] (plain! v)))
  value)

(defn store
  "Passive config: absolute :root and optional :max-record-bytes (1 MiB,
  supported 1..16 MiB). No files, environment defaults or work are created."
  [options]
  (t/options! options #{:root :max-record-bytes})
  (plain! options)
  (t/text! (:root options) :root)
  (when-not (.isAbsolute (io/file (:root options)))
    (t/invalid! "Context root must be absolute" {:argument :root}))
  (let [maximum (get options :max-record-bytes 1048576)]
    (t/integer! maximum 1 16777216 :max-record-bytes)
    {:root (:root options) :max-record-bytes maximum}))

(defn- scope! [scope]
  (when-not (and (string? scope)
                (re-matches #"[a-z0-9][a-z0-9._-]*(/[a-z0-9][a-z0-9._-]*)*" scope))
    (t/invalid! "Expected an exact lowercase slash-separated scope" {:argument :scope}))
  scope)

(defn- id! [id]
  (when-not (and (string? id)
                (re-matches #"[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}" id))
    (t/invalid! "Expected a canonical lowercase UUID string" {:argument :id}))
  id)

(defn- instant! [at]
  (when-not (and (string? at) (.endsWith ^String at "Z")
                (try (Instant/parse at) true (catch DateTimeException _ false)))
    (t/invalid! "Expected a UTC instant string ending in Z" {:argument :recorded-at}))
  (Instant/parse at))

(defn- provenance! [value]
  (when-not (or (nil? value) (and (map? value) (not (record? value))))
    (t/invalid! "Provenance must be caller-supplied plain data map or nil" {})))

(def ^:private fields
  {:record #{:format :id :scope :text :source :provenance :tags :recorded-at}
   :brief #{:format :scope :version :text :record-ids :provenance :recorded-at}})
(def ^:private formats {:record :clajent.context.record/v1 :brief :clajent.context.brief/v1})

(defn- entry! [kind entry]
  (t/options! entry (fields kind))
  (plain! entry)
  (when-not (= (formats kind) (:format entry))
    (throw (ex-info "Unsupported context format" {:kind :unsupported-format})))
  (when-not (= (fields kind) (set (keys entry)))
    (t/invalid! "Context envelope must contain its exact fields" {}))
  (scope! (:scope entry))
  (t/text! (:text entry) :text)
  (instant! (:recorded-at entry))
  (provenance! (:provenance entry))
  (case kind
    :record (do (id! (:id entry))
                (when-some [source (:source entry)] (t/text! source :source))
                (when-not (vector? (:tags entry)) (t/invalid! "tags must be a vector" {}))
                (doseq [tag (:tags entry)] (t/text! tag :tag)))
    :brief (do (t/integer! (:version entry) 1 Long/MAX_VALUE :version)
               (when-not (vector? (:record-ids entry))
                 (t/invalid! "record-ids must be a vector of exact IDs" {}))
               (doseq [id (:record-ids entry)] (id! id))))
  entry)

(defn record
  "Construct an observation without I/O. Required :scope/:text; optional :source,
  plain :provenance and vector :tags. Missing source/provenance remain nil."
  [options]
  (t/options! options #{:scope :text :source :provenance :tags})
  (plain! options)
  (entry! :record (merge {:format (formats :record) :id (t/id) :recorded-at (t/now)
                         :source nil :provenance nil :tags []} options)))

(defn brief
  "Construct a brief with caller-selected positive :version, :scope/:text,
  optional :record-ids and :provenance. References are data, not implicit reads."
  [options]
  (t/options! options #{:scope :version :text :record-ids :provenance})
  (plain! options)
  (entry! :brief (merge {:format (formats :brief) :recorded-at (t/now)
                        :record-ids [] :provenance nil} options)))

(defn- directory [config scope kind]
  ;; @ cannot occur in a scope segment, so kind directories cannot alias scopes.
  (.toPath (io/file (:root config) "scopes" scope (if (= kind :record) "@records" "@briefs"))))
(defn- path [config scope kind key]
  (.resolve (directory config scope kind) (str key ".edn")))
(defn- attributes [path]
  (try (Files/readAttributes path BasicFileAttributes
                            (into-array LinkOption [LinkOption/NOFOLLOW_LINKS]))
       (catch NoSuchFileException _ nil)))
(defn- oversized! [maximum]
  (throw (ex-info "Context entry exceeds UTF-8 byte limit"
                  {:kind :record-too-large :max-record-bytes maximum})))
(defn- encode-bytes [entry]
  (let [encoder (doto (.newEncoder StandardCharsets/UTF_8)
                  (.onMalformedInput CodingErrorAction/REPORT)
                  (.onUnmappableCharacter CodingErrorAction/REPORT))
        buffer (.encode encoder (CharBuffer/wrap ^String (t/encode entry)))
        bytes (byte-array (.remaining buffer))]
    (.get buffer bytes)
    bytes))
(defn- decode [kind bytes]
  (let [decoder (doto (.newDecoder StandardCharsets/UTF_8)
                  (.onMalformedInput CodingErrorAction/REPORT)
                  (.onUnmappableCharacter CodingErrorAction/REPORT))
        text (str (.decode decoder (ByteBuffer/wrap bytes))) eof (Object.)
        options {:eof eof :readers {}
                 :default (fn [_ _] (t/invalid! "Unsupported context EDN tag" {}))}]
    (with-open [reader (PushbackReader. (StringReader. text))]
      (binding [*data-readers* {}]
        (let [entry (edn/read options reader)]
          (when (or (identical? eof entry) (not (identical? eof (edn/read options reader))))
            (t/invalid! "Expected exactly one context EDN value" {}))
          (entry! kind entry))))))
(defn- duplicate! [kind scope key cause]
  (throw (ex-info "Context identity already published"
                  {:kind (if (= kind :record) :record-exists :brief-exists)
                   :scope scope :identity key} cause)))
(defn- link! [target temporary] (Files/createLink target temporary))
(defn- delete-temporary! [temporary] (Files/deleteIfExists temporary))

(defn- publish-entry! [config kind entry]
  (let [{:keys [max-record-bytes] :as config} (store config)
        entry (entry! kind entry) scope (:scope entry)
        key (get entry (if (= kind :record) :id :version))
        target (path config scope kind key)
        _ (when (attributes target) (duplicate! kind scope key nil))
        bytes (encode-bytes entry)]
    (when (> (alength bytes) max-record-bytes) (oversized! max-record-bytes))
    (let [decoded (try (decode kind bytes)
                       (catch Exception cause
                         (throw (ex-info "Context entry cannot round-trip"
                                         {:kind :invalid-input :reason :not-roundtrippable} cause))))]
      (when-not (= entry decoded)
        (t/invalid! "Context entry cannot round-trip" {:reason :not-roundtrippable})))
    (Files/createDirectories (.getParent target) (make-array FileAttribute 0))
    (let [temporary (Files/createTempFile (.getParent target) ".context-" ".tmp"
                                          (make-array FileAttribute 0))
          primary (volatile! nil) published? (volatile! false)]
      (try
        (with-open [out (Files/newOutputStream temporary (make-array OpenOption 0))]
          (.write out bytes))
        (try (link! target temporary)
             (catch FileAlreadyExistsException cause (duplicate! kind scope key cause)))
        (vreset! published? true)
        entry
        (catch Throwable error (vreset! primary error) (throw error))
        (finally
          (try (delete-temporary! temporary)
               (catch Exception cleanup
                 (if-let [error @primary]
                   (.addSuppressed ^Throwable error cleanup)
                   (throw (ex-info "Context temporary-file cleanup failed"
                                   {:kind :publication-cleanup-failed :published? @published?
                                    :scope scope :identity key} cleanup))))))))))

(defn publish!
  "Publish one immutable context record; duplicate IDs fail. After an unknown
  failure, inspect the exact ID with read-record before deciding to retry."
  [config entry] (publish-entry! config :record entry))
(defn publish-brief!
  "Publish one exact immutable scope/version; never allocate or overwrite. After an
  unknown failure, inspect the exact scope/version with read-brief before retrying."
  [config entry] (publish-entry! config :brief entry))

(defn- bounded-bytes [target maximum overflow!]
  (with-open [in (Files/newInputStream target (into-array OpenOption [StandardOpenOption/READ
                                                                     LinkOption/NOFOLLOW_LINKS]))
              out (ByteArrayOutputStream.)]
    (let [buffer (byte-array 8192)]
      (loop [total 0]
        (let [n (.read in buffer 0 (int (min 8192 (inc (- maximum total)))))]
          (if (= -1 n) (.toByteArray out)
            (let [total (+ total n)]
              (when (> total maximum) (overflow!))
              (.write out buffer 0 n)
              (recur total))))))))

(defn- read-entry [config kind scope key remaining]
  (let [target (path config scope kind key) attrs (attributes target)
        maximum (:max-record-bytes config)]
    (when attrs
      (when-not (.isRegularFile attrs)
        (throw (ex-info "Context path must be a regular file, never a symlink"
                        {:kind :invalid-record-path :scope scope :identity key})))
      (when (> (.size attrs) maximum) (oversized! maximum))
      (let [bytes (bounded-bytes target (min maximum remaining)
                                 #(if (< remaining maximum)
                                    (throw (ex-info "Context scan byte budget exceeded"
                                                    {:kind :query-budget-exceeded :budget :bytes}))
                                    (oversized! maximum)))
            entry (decode kind bytes)]
        (when-not (and (= scope (:scope entry))
                       (= key (get entry (if (= kind :record) :id :version))))
          (t/invalid! "Context identity/scope does not match path" {:scope scope :identity key}))
        {:entry entry :bytes (alength bytes)}))))

(defn read-record "Read one exact scope/UUID or nil only when missing."
  [config scope id]
  (let [config (store config)]
    (scope! scope) (id! id)
    (:entry (read-entry config :record scope id (:max-record-bytes config)))))
(defn read-brief "Read one exact scope/positive version or nil only when missing."
  [config scope version]
  (let [config (store config)]
    (scope! scope) (t/integer! version 1 Long/MAX_VALUE :version)
    (:entry (read-entry config :brief scope version (:max-record-bytes config)))))

(defn- names [directory maximum]
  (let [stream (try (Files/newDirectoryStream directory) (catch NoSuchFileException _ nil))]
    (if-not stream []
      (with-open [stream stream]
        (let [iterator (.iterator ^Iterable stream)]
          (loop [entries []]
            (if-not (.hasNext iterator) entries
              (let [entry (.next iterator)]
                (when (= maximum (count entries))
                  (throw (ex-info "Context scan entry budget exceeded"
                                  {:kind :query-budget-exceeded :budget :entries})))
                (recur (conj entries (str (.getFileName entry))))))))))))
(defn- ids [entries]
  (->> entries
       (keep (fn [name]
               (when-let [[_ id] (re-matches #"(?i)([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})\.edn" name)]
                 (let [id (.toLowerCase ^String id Locale/ROOT)]
                   (when-not (= name (str id ".edn"))
                     (throw (ex-info "Noncanonical context record filename"
                                     {:kind :invalid-record-name :id id :name name})))
                   id)))) sort vec))
(defn- lower [s] (.toLowerCase ^String s Locale/ROOT))
(defn- terms [query]
  (when-not (string? query) (t/invalid! "query must be a string" {}))
  (when (odd? (count (filter #{\"} query)))
    (t/invalid! "Query phrases must have closing quotes" {}))
  (->> (re-seq #"\"([^\"]*)\"|([^\s\"]+)" query)
       (map (fn [[_ phrase word]] (or phrase word)))
       (remove str/blank?) (mapv lower)))

(defn query
  "Bounded full scan of one required :scope. Optional :query words/quoted phrases
  match text/source/tags case-insensitively. Returns full :items and :scanned counts.
  :limit 20 (1..100), :max-entries 1000 (1..10000), :max-scan-bytes 16 MiB (1..64 MiB).
  No cross-scope discovery, pagination, index, implicit prompt injection or snapshot."
  [config options]
  (let [config (store config)]
    (t/options! options #{:scope :query :limit :max-entries :max-scan-bytes})
    (plain! options)
    (scope! (:scope options))
    (let [{:keys [scope limit max-entries max-scan-bytes] :as options}
          (merge {:query "" :limit 20 :max-entries 1000 :max-scan-bytes 16777216} options)
          terms (terms (:query options))]
      (doseq [[field maximum] [[:limit 100] [:max-entries 10000] [:max-scan-bytes 67108864]]]
        (t/integer! (get options field) 1 maximum field))
      (let [entries (names (directory config scope :record) max-entries)
            scanned (reduce
                     (fn [scan id]
                       (try
                         (let [{:keys [entry bytes]} (or (read-entry config :record scope id
                                                                  (- max-scan-bytes (:bytes scan)))
                                                         (throw (ex-info "Context candidate disappeared"
                                                                         {:kind :missing-record})))
                               fields (mapv lower (remove nil? (concat [(:text entry) (:source entry)]
                                                                        (:tags entry))))]
                           (cond-> (-> scan (update :records inc) (update :bytes + bytes))
                             (every? (fn [term] (some #(str/includes? % term) fields)) terms)
                             (update :items conj entry)))
                         (catch Exception error
                           (throw (ex-info "Cannot read context query candidate"
                                           (assoc (ex-data error) :id id :scope scope
                                                  :cause-class (.getName (class error))) error)))
                         (catch StackOverflowError error
                           (throw (ex-info "Cannot decode deeply nested context candidate"
                                           {:id id :scope scope :cause-class (.getName (class error))} error)))))
                     {:items [] :records 0 :bytes 0} (ids entries))
            ordered (sort (fn [a b]
                            (let [time-order (compare (instant! (:recorded-at b)) (instant! (:recorded-at a)))]
                              (if (zero? time-order) (compare (:id a) (:id b)) time-order))) (:items scanned))]
        {:items (vec (take limit ordered))
         :scanned (assoc (select-keys scanned [:records :bytes]) :entries (count entries))}))))
