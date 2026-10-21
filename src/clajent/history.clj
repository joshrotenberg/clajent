(ns clajent.history
  "Explicit, immutable terminal records. No automatic recording or replay."
  (:require [clajent.internal.toolkit :as t]
            [clojure.edn :as edn]
            [clojure.java.io :as io])
  (:import [java.io ByteArrayOutputStream PushbackReader StringReader]
           [java.nio ByteBuffer CharBuffer]
           [java.nio.charset CodingErrorAction StandardCharsets]
           [java.nio.file Files LinkOption OpenOption StandardOpenOption
            FileAlreadyExistsException NoSuchFileException]
           [java.nio.file.attribute BasicFileAttributes FileAttribute]
           [java.time Instant DateTimeException]))

(defn store
  "Validate a passive, plain config with an absolute caller-owned :root.
  :max-record-bytes defaults to 1 MiB, with a supported range of 1..16 MiB."
  [options]
  (t/options! options #{:root :max-record-bytes})
  (t/data! options)
  (t/text! (:root options) :root)
  (when-not (.isAbsolute (io/file (:root options)))
    (t/invalid! "History root must be absolute" {:argument :root}))
  (let [limit (get options :max-record-bytes 1048576)]
    (t/integer! limit 1 16777216 :max-record-bytes)
    {:root (:root options) :max-record-bytes limit}))

(defn- id! [id]
  (when-not (and (string? id)
                (re-matches #"[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}" id))
    (t/invalid! "History ID must be a canonical lowercase UUID string" {:argument :id}))
  id)

(defn- plain! [value]
  (t/data! value)
  ;; Also inspect metadata on metadata, which is outside the encoded payload.
  (when-let [metadata (meta value)] (plain! metadata))
  (cond (map? value) (doseq [[k v] value] (plain! k) (plain! v))
        (coll? value) (doseq [v value] (plain! v)))
  value)

(defn- source! [kind result]
  (when-not (and (map? result) (not (record? result)))
    (t/invalid! "History source must be a result map" {}))
  (case kind
    :agent
    (do
      (id! (:run-id result))
      (when-not (and (#{:claude :codex} (:provider result))
                    (#{:completed :failed :cancelled :timed-out} (:status result)))
        (t/invalid! "Expected a terminal common agent result" {}))
      (when-some [session (:session result)]
        (when-not (and (map? session) (= (:provider result) (:provider session)))
          (t/invalid! "Agent session provider must match the source provider" {}))
        (t/text! (:id session) :session-id)))
    :workflow
    (do
      (when-not (= :clajent/run-v1 (:format result))
        (throw (ex-info "Unsupported workflow result format" {:kind :unsupported-format})))
      (id! (:id result))
      (when-not (#{:completed :failed :cancelled} (:status result))
        (t/invalid! "Expected a terminal workflow result" {})))
    (t/invalid! "History kind must be :agent or :workflow" {}))
  result)

(defn- record! [record]
  (t/options! record #{:format :id :kind :status :recorded-at :result})
  (plain! record)
  (when-not (= :clajent.history/v1 (:format record))
    (throw (ex-info "Unsupported history format" {:kind :unsupported-format})))
  (id! (:id record))
  (source! (:kind record) (:result record))
  (when-not (and (= (:status record) (get-in record [:result :status]))
                (= (:id record) (get-in record [:result (if (= :agent (:kind record)) :run-id :id)])))
    (t/invalid! "History identity and status must match the source result" {}))
  (let [at (:recorded-at record)]
    (when-not (and (string? at) (.endsWith ^String at "Z")
                  (try (Instant/parse at) true (catch DateTimeException _ false)))
      (t/invalid! "recorded-at must be a UTC instant string ending in Z" {})))
  record)

(defn- wrap [kind result]
  (record! {:format :clajent.history/v1
            :id (get result (if (= :agent kind) :run-id :id))
            :kind kind :status (:status result) :recorded-at (t/now) :result result}))

(defn agent-record
  "Wrap an existing terminal clajent.core result unchanged; adds no acceptance verdict."
  [result] (wrap :agent result))

(defn run-record
  "Wrap a terminal :clajent/run-v1 result unchanged; adds no acceptance verdict."
  [result] (wrap :workflow result))

(defn- path [store id]
  (.toPath (io/file (:root store) (str (id! id) ".edn"))))

(defn- too-large! [limit]
  (throw (ex-info "History record exceeds the UTF-8 byte limit"
                  {:kind :record-too-large :max-record-bytes limit})))

(defn- attributes [target]
  (try (Files/readAttributes target BasicFileAttributes
                            (into-array LinkOption [LinkOption/NOFOLLOW_LINKS]))
       (catch NoSuchFileException _ nil)))

(defn- exists! [id cause]
  (throw (ex-info "History ID already exists" {:kind :record-exists :id id} cause)))

(defn- encode-bytes [record]
  (let [encoder (doto (.newEncoder StandardCharsets/UTF_8)
                  (.onMalformedInput CodingErrorAction/REPORT)
                  (.onUnmappableCharacter CodingErrorAction/REPORT))
        buffer (.encode encoder (CharBuffer/wrap ^String (t/encode record)))
        bytes (byte-array (.remaining buffer))]
    (.get buffer bytes)
    bytes))

(defn- link! [target temporary]
  ;; A hard link atomically creates a name for the closed file, never replacing
  ;; another publisher's name. Do not fall back to rename/ATOMIC_MOVE.
  (Files/createLink target temporary))

(declare ^:private decode)

(defn publish!
  "Publish once and return the supplied record. Duplicate IDs throw :record-exists.
  Requires same-directory hard-link support; native filesystem failures propagate."
  [config record]
  (let [{:keys [root max-record-bytes] :as config} (store config)
        record (record! record)
        target (path config (:id record))
        _ (when (attributes target) (exists! (:id record) nil))
        bytes (encode-bytes record)]
    (when (> (alength bytes) max-record-bytes) (too-large! max-record-bytes))
    (let [decoded (try (decode bytes)
                       (catch Exception cause
                         (throw (ex-info "History record must round-trip unchanged"
                                         {:kind :invalid-input :reason :not-roundtrippable}
                                         cause))))]
      (when-not (= record decoded)
        (t/invalid! "History record must round-trip unchanged" {:reason :not-roundtrippable})))
    (Files/createDirectories (.toPath (io/file root)) (make-array FileAttribute 0))
    (let [temporary (Files/createTempFile (.getParent target) ".history-" ".tmp"
                                          (make-array FileAttribute 0))]
      (try
        (with-open [out (Files/newOutputStream temporary (make-array OpenOption 0))]
          (.write out bytes))
        (try (link! target temporary)
             (catch FileAlreadyExistsException error
               (exists! (:id record) error)))
        record
        (finally (Files/deleteIfExists temporary))))))

(defn- bounded-bytes [target limit]
  (with-open [in (Files/newInputStream target (into-array OpenOption [StandardOpenOption/READ
                                                                     LinkOption/NOFOLLOW_LINKS]))
              out (ByteArrayOutputStream.)]
    (let [buffer (byte-array 8192)]
      (loop [total 0]
        ;; Read at most one byte beyond the limit, even if the file grows after stat.
        (let [n (.read in buffer 0 (int (min 8192 (inc (- limit total)))))]
          (if (= -1 n)
            (.toByteArray out)
            (let [total (+ total n)]
              (when (> total limit) (too-large! limit))
              (.write out buffer 0 n)
              (recur total))))))))

(defn- decode [bytes]
  (let [decoder (doto (.newDecoder StandardCharsets/UTF_8)
                  (.onMalformedInput CodingErrorAction/REPORT)
                  (.onUnmappableCharacter CodingErrorAction/REPORT))
        text (str (.decode decoder (ByteBuffer/wrap bytes)))
        eof (Object.)
        options {:eof eof :readers {}
                 :default (fn [_ _] (t/invalid! "Unsupported history EDN tag" {}))}]
    (with-open [reader (PushbackReader. (StringReader. text))]
      (binding [*data-readers* {}]
        (let [record (edn/read options reader)]
          (when (or (identical? eof record)
                    (not (identical? eof (edn/read options reader))))
            (t/invalid! "Expected exactly one history EDN value" {}))
          (record! record))))))

(defn read-record
  "Read an exact UUID, returning its validated envelope or nil only when missing.
  Reject symlinks/non-regular files, oversized bytes and invalid stored records."
  [config id]
  (let [{:keys [max-record-bytes] :as config} (store config)
        target (path config id)
        attributes (attributes target)]
    (when attributes
      (when-not (.isRegularFile attributes)
        (throw (ex-info "History path must be a regular file, never a symlink"
                        {:kind :invalid-record-path :id id})))
      (when (> (.size attributes) max-record-bytes) (too-large! max-record-bytes))
      (let [record (decode (bounded-bytes target max-record-bytes))]
        (when-not (= id (:id record))
          (t/invalid! "Stored history ID does not match its filename" {:id id}))
        record))))
