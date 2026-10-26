(ns clajent.internal.schedule-store
  "Private bounded checkpoint codec. No execution, discovery or mutable store."
  (:require [clajent.internal.toolkit :as t] [clojure.edn :as edn]
            [clojure.java.io :as io] [clojure.string :as str])
  (:import [java.io ByteArrayOutputStream PushbackReader StringReader]
           [java.nio ByteBuffer CharBuffer] [java.nio.charset StandardCharsets CodingErrorAction]
           [java.nio.file Files LinkOption OpenOption StandardOpenOption FileAlreadyExistsException]
           [java.nio.file.attribute BasicFileAttributes FileAttribute] [java.time Instant]))

(defn invalid! [reason] (t/invalid! "Invalid schedule checkpoint" {:reason reason}))
(defn plain! [value]
  (loop [todo [[value 1]] n 0]
    (when (seq todo)
      (let [[x depth] (peek todo) more (pop todo)]
        (when (>= n 100000) (invalid! :node-limit))
        (when (> depth 32) (invalid! :depth-limit))
        (when (or (meta x) (record? x)) (invalid! :runtime-or-metadata))
        (if (coll? x)
          (do (when-not (or (map? x) (vector? x) (list? x) (set? x)) (invalid! :runtime-object))
              (when (> (count x) 10000) (invalid! :collection-limit))
              (let [children (if (map? x) (mapcat identity x) x)]
                (when (> (+ (inc n) (count more) (count children)) 100000) (invalid! :node-limit))
                (recur (into more (map #(vector % (inc depth)) children)) (inc n))))
          (do (when-not (or (nil? x) (boolean? x) (string? x) (char? x) (symbol? x)
                           (keyword? x) (number? x) (uuid? x) (inst? x)) (invalid! :runtime-object))
              (recur more (inc n)))))))
  value)
(defn identity! [id]
  (when-not (or (keyword? id) (and (string? id) (not (str/blank? id)))) (invalid! :identity)))
(defn run-id! [id]
  (when-not (and (string? id) (re-matches #"[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}" id))
    (invalid! :run-id)))
(defn summary! [s]
  (t/options! s #{:id :status :finished-at :error :journal :journal-error})
  (run-id! (:id s))
  (when-not (#{:completed :failed :cancelled} (:status s)) (invalid! :terminal-status))
  (when-not (and (string? (:finished-at s)) (.endsWith ^String (:finished-at s) "Z")
                (try (Instant/parse (:finished-at s)) true (catch Exception _ false)))
    (invalid! :terminal-time))
  (doseq [k [:error :journal-error] :when (contains? s k)]
    (when-not (map? (get s k)) (invalid! :terminal-error)))
  (when-some [journal (:journal s)] (t/text! journal :journal))
  s)
(def required #{:id :task :input :at-ms :next-at-ms :enabled? :active? :launch-count :skipped-count})
(def fields (into required #{:every-ms :last-run-id :last-run :attention? :error}))
(defn entry! [s]
  (t/options! s fields)
  (when-not (every? #(contains? s %) required) (invalid! :missing-fields))
  (identity! (:id s)) (identity! (:task s))
  (doseq [k [:at-ms :launch-count :skipped-count]] (t/integer! (get s k) 0 Long/MAX_VALUE k))
  (when (contains? s :every-ms) (t/integer! (:every-ms s) 1 Long/MAX_VALUE :every-ms))
  (doseq [k [:enabled? :active? :attention?] :when (contains? s k)]
    (when-not (boolean? (get s k)) (invalid! :boolean)))
  (when-some [next (:next-at-ms s)]
    (t/integer! next (:at-ms s) Long/MAX_VALUE :next-at-ms)
    (when-not (if-let [interval (:every-ms s)] (zero? (mod (- next (:at-ms s)) interval)) (= next (:at-ms s)))
      (invalid! :cursor-cadence)))
  (when (and (:enabled? s) (nil? (:next-at-ms s))) (invalid! :enabled-without-occurrence))
  (if (zero? (:launch-count s))
    (when (or (:active? s) (contains? s :last-run-id) (contains? s :last-run)) (invalid! :unlaunched-run))
    (run-id! (:last-run-id s)))
  (when (contains? s :last-run)
    (summary! (:last-run s))
    (when (and (:active? s) (= (:last-run-id s) (get-in s [:last-run :id]))) (invalid! :active-terminal)))
  (when (contains? s :error) (when-not (map? (:error s)) (invalid! :launch-error)))
  s)
(defn checkpoint! [d]
  (plain! d)
  (t/options! d #{:format :schedules})
  (when-not (= :clajent.schedule/v1 (:format d))
    (throw (ex-info "Unsupported schedule checkpoint format" {:kind :unsupported-format})))
  (when-not (and (vector? (:schedules d)) (<= (count (:schedules d)) 1024)) (invalid! :schedule-limit))
  (doseq [s (:schedules d)] (entry! s))
  (when-not (= (count (:schedules d)) (count (set (map :id (:schedules d))))) (invalid! :duplicate-id))
  d)

(defn- depth! [^String text]
  ;; Bound reader stack before EDN parsing. A character literal consumes its first
  ;; character even when that character is a delimiter or quote.
  (loop [i 0 depth 0 quoted? false escaped? false comment? false]
    (when (< i (count text))
      (let [c (.charAt text i)]
        (cond
          comment? (recur (inc i) depth false false (not (#{\newline \return} c)))
          escaped? (recur (inc i) depth true false false)
          quoted? (recur (inc i) depth (not= c \") (= c \\) false)
          (= c \;) (recur (inc i) depth false false true)
          (= c \") (recur (inc i) depth true false false)
          (= c \\) (let [end (loop [j (min (count text) (+ i 2))]
                               (if (and (< j (count text))
                                        (not (or (Character/isWhitespace (.charAt text j))
                                                 (#{\, \[ \] \{ \} \( \) \" \;} (.charAt text j)))))
                                 (recur (inc j)) j))]
                      (recur end depth false false false))
          (#{\[ \{ \(} c) (do (when (>= depth 32) (invalid! :depth-limit))
                                 (recur (inc i) (inc depth) false false false))
          (#{\] \} \)} c) (recur (inc i) (dec depth) false false false)
          :else (recur (inc i) depth false false false))))))
(defn- decode [bytes]
  (try
    (let [text (str (.decode (doto (.newDecoder StandardCharsets/UTF_8)
                               (.onMalformedInput CodingErrorAction/REPORT)
                               (.onUnmappableCharacter CodingErrorAction/REPORT)) (ByteBuffer/wrap bytes)))
          _ (depth! text) eof (Object.)
          options {:eof eof :readers {} :default (fn [_ _] (invalid! :unsupported-tag))}]
      (with-open [reader (PushbackReader. (StringReader. text))]
        (binding [*data-readers* {}]
          (let [value (edn/read options reader)]
            (when (or (identical? eof value) (not (identical? eof (edn/read options reader))))
              (invalid! :one-form-required))
            (checkpoint! value)))))
    (catch clojure.lang.ExceptionInfo e (throw e))
    (catch StackOverflowError e
      (throw (ex-info "Checkpoint reader nesting exceeded" {:kind :invalid-checkpoint-encoding
                                                            :reason :reader-stack-limit} e)))
    (catch Exception e (throw (ex-info "Invalid checkpoint UTF8/EDN" {:kind :invalid-checkpoint-encoding} e)))))
(defn- limit! [options]
  (t/options! options #{:max-bytes})
  (let [n (get options :max-bytes 1048576)] (t/integer! n 1 16777216 :max-bytes) n))
(defn- oversized! [n]
  (throw (ex-info "Checkpoint exceeds byte limit" {:kind :checkpoint-too-large :max-bytes n})))
(defn- path! [path]
  (t/text! path :path)
  (let [p (.toPath (io/file path))]
    (when-not (and (.isAbsolute p) (= p (.normalize p))) (invalid! :absolute-normalized-path))
    (loop [current (.getRoot p) parts (seq p)]
      (when (Files/isSymbolicLink current) (invalid! :symlink-path))
      (when (seq parts) (recur (.resolve current (str (first parts))) (next parts))))
    p))
(defn- attrs [p]
  (Files/readAttributes p BasicFileAttributes (into-array LinkOption [LinkOption/NOFOLLOW_LINKS])))
(defn- stamp [a] [(.size ^BasicFileAttributes a) (.lastModifiedTime ^BasicFileAttributes a) (.fileKey ^BasicFileAttributes a)])
(defn read-file [path options]
  (let [n (limit! options) p (path! path) before (attrs p)]
    (when-not (.isRegularFile before) (invalid! :regular-file-required))
    (when (> (.size before) n) (oversized! n))
    (let [bytes (with-open [in (Files/newInputStream p (into-array OpenOption [LinkOption/NOFOLLOW_LINKS]))
                           out (ByteArrayOutputStream.)]
                  (let [buffer (byte-array 8192)]
                    (loop [total 0]
                      (let [read (.read in buffer 0 (int (min 8192 (inc (- n total)))))]
                        (cond (neg? read) (.toByteArray out)
                              (> (+ total read) n) (oversized! n)
                              :else (do (.write out buffer 0 read) (recur (+ total read))))))))]
      (when-not (= (stamp before) (stamp (attrs p))) (invalid! :source-changed))
      (decode bytes))))
(defn save! [d path options]
  (let [n (limit! options) d (checkpoint! d) p (path! path)
        text (binding [*print-namespace-maps* false] (t/encode d))
        buffer (.encode (doto (.newEncoder StandardCharsets/UTF_8)
                          (.onMalformedInput CodingErrorAction/REPORT)
                          (.onUnmappableCharacter CodingErrorAction/REPORT)) (CharBuffer/wrap ^String text))
        bytes (byte-array (.remaining buffer))]
    (.get buffer bytes)
    (when (> (alength bytes) n) (oversized! n))
    (when-not (= d (decode bytes)) (invalid! :not-roundtrippable))
    (let [tmp (Files/createTempFile (.getParent p) ".schedule-" ".tmp" (make-array FileAttribute 0))
          primary (volatile! nil) published? (volatile! false)]
      (try
        (with-open [out (Files/newOutputStream tmp (make-array OpenOption 0))] (.write out bytes))
        (try (Files/createLink p tmp)
             (catch FileAlreadyExistsException e
               (throw (ex-info "Checkpoint already exists" {:kind :checkpoint-exists} e))))
        (vreset! published? true)
        d
        (catch Throwable e (vreset! primary e) (throw e))
        (finally
          (try (Files/deleteIfExists tmp)
               (catch Exception e
                 (if-let [error @primary] (.addSuppressed ^Throwable error e)
                   (throw (ex-info "Checkpoint temporary cleanup failed"
                                   {:kind :checkpoint-cleanup-failed :published? @published?} e))))))))))
