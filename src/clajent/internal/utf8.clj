(ns clajent.internal.utf8
  "Strict conversion of supplied bytes; readers own byte limits and failure context."
  (:import (java.nio ByteBuffer)
           (java.nio.charset CharacterCodingException CodingErrorAction StandardCharsets)))

(defn decode
  "Decode one byte array exactly, including literal U+FFFD/BOM/NUL. No I/O or cap.
  Malformed bytes fail locally with constant data/message and no raw decoder cause.
  A fresh decoder per call retains no state after success or failure."
  [bytes]
  (try
    (str (.decode (doto (.newDecoder StandardCharsets/UTF_8)
                    (.onMalformedInput CodingErrorAction/REPORT)
                    (.onUnmappableCharacter CodingErrorAction/REPORT))
                  (ByteBuffer/wrap bytes)))
    (catch CharacterCodingException _
      (throw (ex-info "Invalid UTF-8 input" {:kind :transport :reason :invalid-utf8})))))
