(ns clajent.protocol.wire
  "Line-delimited message framing with two codecs: EDN and transit+json.

   Every message is one line. Requests are {:id :op :params}, replies are
   {:id :result} or {:id :error}, and pushed events are {:event ...} with no
   :id. A transit+json line always starts with `[` or `\"` while an EDN map
   starts with `{`, so a server can answer each client in its own codec."
  (:require
   [clojure.edn :as edn]
   [cognitect.transit :as transit])
  (:import
   (java.io BufferedReader ByteArrayInputStream ByteArrayOutputStream Writer)))

(def codecs
  {:edn {:encode pr-str
         :decode edn/read-string}
   :transit {:encode (fn [v]
                       (let [out (ByteArrayOutputStream.)]
                         (transit/write (transit/writer out :json) v)
                         (.toString out "UTF-8")))
             :decode (fn [s]
                       (transit/read (transit/reader (ByteArrayInputStream. (.getBytes ^String s "UTF-8")) :json)))}})

(defn detect [^String line]
  (if (#{\[ \"} (first line)) :transit :edn))

(defn write-msg!
  "Encode and write one message. `lock` serializes writers sharing a stream."
  [^Writer w lock codec msg]
  (let [line ((get-in codecs [codec :encode]) msg)]
    (locking lock
      (.write w ^String line)
      (.write w "\n")
      (.flush w))))

(defn read-msg
  "Read one message, or nil at end of stream. Returns [codec msg]."
  [^BufferedReader r]
  (when-let [line (.readLine r)]
    (let [codec (detect line)]
      [codec ((get-in codecs [codec :decode]) line)])))
