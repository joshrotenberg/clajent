(ns clajent.jsonl-test
  (:require [clojure.test :refer [deftest is]]
            [clajent.internal.jsonl :as jsonl])
  (:import (java.io ByteArrayInputStream)
           (java.nio.charset StandardCharsets)))

(defn reader [s limit]
  (jsonl/frame-reader (ByteArrayInputStream. (.getBytes ^String s StandardCharsets/UTF_8)) limit))

(deftest frame-delimiters-empty-lines-and-eof
  (doseq [[input expected] [["" []] ["\n" [""]] ["\r\n" [""]]
                            ["a\nb\rc\r\nd" ["a" "b" "c" "d"]]
                            ["a\n\nb\r\r\nc\n" ["a" "" "b" "" "c"]]
                            ["final\r" ["final"]]]]
    (let [read! (reader input 16)]
      (is (= expected (into [] (take-while some? (repeatedly read!)))))
      (is (nil? (read!))))))

(deftest limit-counts-utf8-bytes-and-excludes-delimiters
  (doseq [ending ["" "\n" "\r" "\r\n"]]
    (let [read! (reader (str "λ🦀" ending) 6)]
      (is (= "λ🦀" (read!)))
      (is (nil? (read!)))))
  (doseq [input ["1234567" "1234567\n" "λ🦀x\r\n"]]
    (let [error (try ((reader input 6)) nil
                     (catch clojure.lang.ExceptionInfo e (ex-data e)))]
      (is (= {:kind :output-limit :reason :frame-too-large
              :limit-bytes 6 :observed-bytes 7} error)))))

(deftest boundaries-across-the-fixed-input-buffer
  (let [text (str (apply str (repeat 8191 "x")) "λ🦀")
        size (+ 8191 6)
        read! (reader (str text "\r\nnext") size)]
    (is (= text (read!)))
    (is (= "next" (read!)))
    (is (nil? (read!))))
  (let [text (apply str (repeat 8191 "x"))
        read! (reader (str text "\r\nnext\n") 8191)]
    (is (= text (read!)))
    (is (= "next" (read!)))
    (is (nil? (read!)))))
