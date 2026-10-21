(ns clajent.internal.toolkit
  "Shared portable toolkit validation and data helpers."
  (:require [clajent.internal.data :as data]
            [clajent.internal.tools :as tools]
            [clojure.edn :as edn]
            [clojure.java.io :as io]))

(def invalid! tools/invalid!)
(def options! tools/options!)
(def text! tools/text!)
(def integer! tools/integer!)

(defn- metadata-data? [value]
  (and (data/edn-data? (meta value))
       (cond (map? value) (every? (fn [[k v]] (and (metadata-data? k) (metadata-data? v))) value)
             (coll? value) (every? metadata-data? value)
             :else true)))

(defn data! [value]
  (when-not (and (data/edn-data? value) (metadata-data? value))
    (invalid! "Expected plain EDN data; keep handles and functions outside records" {}))
  value)

(defn now [] (str (java.time.Instant/now)))
(defn id [] (str (random-uuid)))

(defn encode [value]
  (binding [*print-length* nil *print-level* nil *print-meta* false
            *print-dup* false *print-readably* true]
    (pr-str value)))

(defn error-data [^Throwable error]
  (cond-> {:class (.getName (class error)) :message (or (.getMessage error) "")}
    (data/edn-data? (ex-data error)) (assoc :data (ex-data error))))

(defn read-values
  "Read EDN forms without evaluation, custom tags or inherited data readers.
  A truncated final form fails explicitly; this does not repair journals."
  [path]
  (with-open [reader (java.io.PushbackReader. (io/reader path :encoding "UTF-8"))]
    (let [eof (Object.)
          options {:eof eof :readers {}
                   :default (fn [_ _] (invalid! "Unsupported EDN tag" {}))}]
      (binding [*data-readers* {}]
        (loop [values []]
          (let [value (edn/read options reader)]
            (if (identical? eof value) values
                (recur (conj values (data! value))))))))))
