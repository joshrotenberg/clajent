(ns clajent.jsonl-test
  (:require [clojure.test :refer :all]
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

(deftest malformed-frame-bytes-fail-before-json-at-each-ending
  (doseq [payload [[128] [194] [192 175] [237 160 128] [244 144 128 128]]
          ending [[] [10] [13] [13 10]]]
    (let [input (ByteArrayInputStream. (byte-array (map unchecked-byte (into payload ending))))
          problem (try ((jsonl/frame-reader input (count payload))) nil
                       (catch clojure.lang.ExceptionInfo e e))]
      (is (= {:kind :transport :reason :invalid-utf8} (ex-data problem)))
      (is (= "Invalid UTF-8 input" (some-> problem .getMessage)))
      (is (nil? (some-> problem .getCause))))))

(deftest strict-frame-text-and-raw-cap-precedence
  (doseq [ending ["" "\n" "\r" "\r\n"]]
    (let [text "\uFEFFλ🦀\uFFFD\u0000"
          size (alength (.getBytes text "UTF-8")) read! (reader (str text ending) size)]
      (is (= text (read!)))
      (is (nil? (read!))))
    (let [input (ByteArrayInputStream. (byte-array (map unchecked-byte [128 120])))
          problem (try ((jsonl/frame-reader input 1)) nil
                       (catch clojure.lang.ExceptionInfo e (ex-data e)))]
      (is (= {:kind :output-limit :reason :frame-too-large :limit-bytes 1 :observed-bytes 2}
             problem)))))
