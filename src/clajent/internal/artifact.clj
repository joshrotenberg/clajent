(ns clajent.internal.artifact
  "Bounded Codex final-message reads; no symlink traversal or size-check-only cap."
  (:import (java.io ByteArrayOutputStream IOException InputStream)
           (java.nio.charset StandardCharsets)
           (java.nio.file Files LinkOption OpenOption Path)))

(def last-message-limit-bytes (* 1024 1024))

(defn read-utf8!
  "Read at most limit raw bytes plus the first excess byte. Caller owns input."
  [^InputStream input limit]
  (let [bytes (ByteArrayOutputStream. (min limit 8192))
        buffer (byte-array 8192)]
    (loop [total 0]
      (let [n (.read input buffer 0 (int (min 8192 (inc (- limit total)))))]
        (cond
          (neg? n) (String. (.toByteArray bytes) StandardCharsets/UTF_8)
          (> (+ total n) limit)
          (throw (ex-info "Codex last-message artifact exceeds byte limit"
                          {:kind :output-limit :reason :artifact-too-large
                           :artifact :last-message :limit-bytes limit
                           :observed-bytes (inc limit)}))
          :else (do (.write bytes buffer 0 n) (recur (+ total n))))))))

(defn read-last-message!
  "Return bounded UTF-8 content for a regular, non-symlink artifact; nil otherwise.
  NOFOLLOW_LINKS also guards the open if the path becomes a symlink after inspection."
  ([path] (read-last-message! path last-message-limit-bytes))
  ([^Path path limit]
   (try
     (when (Files/isRegularFile path (into-array LinkOption [LinkOption/NOFOLLOW_LINKS]))
       (with-open [input (Files/newInputStream path (into-array OpenOption [LinkOption/NOFOLLOW_LINKS]))]
         (read-utf8! input limit)))
     (catch IOException e
       (throw (ex-info "Cannot read Codex last-message artifact"
                       {:kind :transport :artifact :last-message} e))))))
