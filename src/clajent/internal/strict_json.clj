(ns clajent.internal.strict-json
  "Strict single-document JSON decoding shared by native transports."
  (:require [clojure.data.json :as json])
  (:import (java.io PushbackReader StringReader)))

(defn- reject-raw-controls! [s]
  ;; data.json tolerates raw control characters in strings; JSON does not.
  ;; Let its parser handle all grammar/escapes after this small lexical check.
  (loop [chars (seq s) quoted? false escaped? false]
    (when-let [c (first chars)]
      (when (and (< (int c) 32)
                 (or quoted? (not (#{\tab \newline \return} c))))
        (throw (ex-info "Unescaped control character in JSON" {})))
      (cond
        escaped? (recur (next chars) quoted? false)
        (and quoted? (= c \\)) (recur (next chars) true true)
        (= c \") (recur (next chars) (not quoted?) false)
        :else (recur (next chars) quoted? false)))))

(defn read-document [s]
  ;; read-str alone accepts a valid document followed by trailing input.
  (reject-raw-controls! s)
  (with-open [reader (PushbackReader. (StringReader. s) 64)]
    (let [value (json/read reader :bigdec true)
          eof (Object.)
          trailing (json/read reader :eof-error? false :eof-value eof)]
      (when-not (identical? eof trailing)
        (throw (ex-info "Expected one JSON document" {})))
      value)))
