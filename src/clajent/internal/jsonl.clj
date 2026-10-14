(ns clajent.internal.jsonl
  "Bounded raw stdout framing. Caller owns and closes the input stream."
  (:require [clajent.internal.utf8 :as utf8])
  (:import (java.io BufferedInputStream ByteArrayOutputStream InputStream)))

(def frame-limit-bytes (* 1024 1024))

(defn frame-reader
  "Return a zero-argument reader of UTF-8 frame strings, nil at EOF.
  LF, CR and CRLF delimit frames and do not count toward the raw byte limit.
  A final unterminated frame is returned; empty frames remain empty strings.
  Reject the first excess payload byte without waiting for a terminator.
  Decode only complete bounded frames; malformed UTF-8 fails before JSON parsing."
  ([input] (frame-reader input frame-limit-bytes))
  ([^InputStream input limit]
   (let [buffered (BufferedInputStream. input 8192)
         skip-lf? (volatile! false)]
     (fn []
       (let [bytes (ByteArrayOutputStream. (min limit 8192))]
         (loop []
           (let [b (.read buffered)]
             (cond
               (neg? b) (when (pos? (.size bytes))
                          (utf8/decode (.toByteArray bytes)))
               (and @skip-lf? (= b 10)) (do (vreset! skip-lf? false) (recur))
               :else
               (do
                 (vreset! skip-lf? false)
                 (cond
                   (= b 13) (do (vreset! skip-lf? true)
                                (utf8/decode (.toByteArray bytes)))
                   (= b 10) (utf8/decode (.toByteArray bytes))
                   (>= (.size bytes) limit)
                   (throw (ex-info "Provider stdout frame exceeds byte limit"
                                   {:kind :output-limit :reason :frame-too-large
                                    :limit-bytes limit :observed-bytes (inc limit)}))
                   :else (do (.write bytes b) (recur))))))))))))
