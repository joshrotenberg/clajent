(ns lab.code-history
  "Read-only, compact discovery of retained code submissions. No native work."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [lab.code-work :as work])
  (:import (java.io PushbackReader StringReader)
           (java.nio.channels Channels)
           (java.nio.file Files LinkOption Path StandardOpenOption)
           (java.nio.file.attribute BasicFileAttributes)
           (java.time Instant)))

(def ^:private nofollow (into-array LinkOption [LinkOption/NOFOLLOW_LINKS]))
(def ^:private record-byte-limit (* 1024 1024))
(def ^:private statuses
  #{:preparing :working :checking :reviewing :accepting :ready :changes-needed
    :accepted :rejected :failed :interrupted :acceptance-failed :acceptance-unknown})

(defn- uuid-name? [s]
  (boolean (re-matches #"(?i)[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}" s)))

(defn- instant [x]
  (when (and (string? x) (<= (count x) 64))
    (try (Instant/parse x) (catch Exception _ nil))))

(defn- excerpt [x]
  (when (string? x)
    (let [s (str/trim (str/replace x #"\s+" " "))]
      (when (seq s) (if (> (count s) 240) (str (subs s 0 239) "…") s)))))

(defn- row [id state]
  (when-not (and (map? state) (statuses (:status state))
                (or (nil? (:task state)) (map? (:task state)))
                (or (nil? (get-in state [:task :acceptance]))
                    (string? (get-in state [:task :acceptance])))
                (or (nil? (:retained state)) (map? (:retained state)))
                (or (nil? (:capture state)) (map? (:capture state))))
    (throw (ex-info "Malformed work record" {})))
  (let [commit (:commit (or (:retained state) (:capture state)))]
    {:id id :status (:status (work/interrupted-view state))
     :created-at (some-> (:created-at state) instant str)
     :finished-at (some-> (:finished-at state) instant str)
     :acceptance (excerpt (get-in state [:task :acceptance]))
     :candidate-commit (when (and (string? commit) (re-matches #"(?i)[0-9a-f]{7,64}" commit))
                         (subs commit 0 7))}))

(defn- attributes ^BasicFileAttributes [^Path path]
  (Files/readAttributes path BasicFileAttributes nofollow))

(defn- read-record [^Path home ^Path directory]
  (let [path (.resolve directory "work.edn")]
    (when-not (and (Files/isDirectory home nofollow)
                   (Files/isDirectory directory nofollow)
                   (.isRegularFile (attributes path)))
      (throw (ex-info "Work record is not a regular file" {})))
    ;; The open itself also refuses a file symlink. Never read logs or provider
    ;; files, or descend into worker/check directories.
    (with-open [channel (Files/newByteChannel path #{StandardOpenOption/READ LinkOption/NOFOLLOW_LINKS}
                                             (make-array java.nio.file.attribute.FileAttribute 0))
                input (Channels/newInputStream channel)]
      (when (> (.size channel) record-byte-limit)
        (throw (ex-info "Work record exceeds read limit" {})))
      (let [bytes (.readNBytes input (inc record-byte-limit))]
        (when (> (alength bytes) record-byte-limit)
          (throw (ex-info "Work record exceeds read limit" {})))
        (with-open [reader (PushbackReader. (StringReader. (String. bytes "UTF-8")))]
          (let [eof (Object.) options {:eof eof :readers {}}
                state (edn/read options reader)]
            (when-not (identical? eof (edn/read options reader))
              (throw (ex-info "Trailing work record data" {})))
            state))))))

(defn- unavailable [id]
  {:id id :status :unavailable :message "Work record unavailable."})

(defn- discover [^Path home entries current-id]
  (keep (fn [^Path entry]
          (let [path (.getFileName entry) id (str path)]
            (when (and (uuid-name? id) (not= id current-id))
              (try
                ;; Symlinks (including dangling ones) and UUID-named files are
                ;; not submissions. Only direct, real directories qualify.
                (when (.isDirectory (attributes entry))
                  (try
                    (row id (read-record home entry))
                    (catch StackOverflowError _ (unavailable id))
                    (catch Exception _ (unavailable id))))
                (catch Exception _ (unavailable id))))))
        entries))

(defn- newest-first [a b]
  ;; Compare instants, not timestamp spelling or file mtime.
  (let [a-time (instant (:created-at a)) b-time (instant (:created-at b))
        order (cond (and a-time b-time) (compare b-time a-time)
                    a-time -1 b-time 1 :else 0)]
    (if (zero? order) (compare (:id a) (:id b)) order)))

(defn recent
  "Up to ten prior submissions, newest created-at then ascending ID, unknown
  dates last. The home comes only from server configuration. Missing homes are
  empty; unreadable/unsafe homes are reported honestly. No writes or launches."
  [home current-id]
  (let [path (.toAbsolutePath (.toPath (io/file home)))]
    (try
      (cond
        (Files/notExists path nofollow) {:rows []}
        (Files/isDirectory path nofollow)
        (with-open [entries (Files/newDirectoryStream path)]
          {:rows (->> (discover path entries current-id) (sort newest-first) (take 10) vec)})
        :else {:rows [] :error "Recent work unavailable: the retained work home is not a regular directory."})
      (catch Exception _ {:rows [] :error "Recent work unavailable: the retained work home could not be read safely."}))))
