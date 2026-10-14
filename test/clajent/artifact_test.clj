(ns clajent.artifact-test
  (:require [clojure.test :refer :all]
            [clajent.internal.artifact :as artifact])
  (:import (java.io ByteArrayInputStream)
           (java.nio.charset StandardCharsets)
           (java.nio.file Files)
           (java.nio.file.attribute FileAttribute)))

(defn read-content [s limit]
  (with-open [input (ByteArrayInputStream. (.getBytes ^String s StandardCharsets/UTF_8))]
    (artifact/read-utf8! input limit)))

(deftest bounded-whole-document-utf8-reading
  (doseq [s ["" "λ🦀" "a\r\nb\nc"]]
    (let [size (alength (.getBytes ^String s StandardCharsets/UTF_8))]
      (is (= s (read-content s (max size 1))))))
  (doseq [s ["λ🦀x" "1234567"]]
    (let [error (try (read-content s 6) nil
                     (catch clojure.lang.ExceptionInfo e (ex-data e)))]
      (is (= {:kind :output-limit :reason :artifact-too-large :artifact :last-message
              :limit-bytes 6 :observed-bytes 7} error)))))

(deftest growth-after-open-cannot-bypass-the-read-cap
  (let [path (Files/createTempFile "clajent-growing-artifact-" ".txt" (make-array FileAttribute 0))
        original artifact/read-utf8!]
    (try
      (spit (.toFile path) "1234")
      (with-redefs [artifact/read-utf8! (fn [input limit]
                                        ;; The regular file has already been opened.
                                        (spit (.toFile path) "5" :append true)
                                        (original input limit))]
        (let [error (try (artifact/read-last-message! path 4) nil
                         (catch clojure.lang.ExceptionInfo e (ex-data e)))]
          (is (= :output-limit (:kind error)))
          (is (= 5 (:observed-bytes error)))))
      (finally (Files/deleteIfExists path)))))

(deftest missing-directory-and-symlink-artifacts-are-not-read
  (let [dir (Files/createTempDirectory "clajent-link-artifact-" (make-array FileAttribute 0))
        file (.resolve dir "target.txt")
        link (.resolve dir "link.txt")]
    (try
      (spit (.toFile file) "outside content")
      (Files/createSymbolicLink link file (make-array FileAttribute 0))
      (is (nil? (artifact/read-last-message! (.resolve dir "missing.txt"))))
      (is (nil? (artifact/read-last-message! dir)))
      (is (nil? (artifact/read-last-message! link)))
      (is (= "outside content" (slurp (.toFile file))))
      (finally
        (Files/deleteIfExists link)
        (Files/deleteIfExists file)
        (Files/deleteIfExists dir)))))

(deftest malformed-answer-bytes-have-local-artifact-context
  (doseq [payload [[128] [194] [192 175] [237 160 128] [244 144 128 128]]]
    (with-open [input (ByteArrayInputStream. (byte-array (map unchecked-byte payload)))]
      (let [problem (try (artifact/read-utf8! input (count payload)) nil
                         (catch clojure.lang.ExceptionInfo e e))]
        (is (= {:kind :transport :reason :invalid-utf8 :artifact :last-message} (ex-data problem)))
        (is (= "Invalid UTF-8 input" (some-> problem .getMessage)))
        (is (nil? (some-> problem .getCause))))))
  (let [path (Files/createTempFile "clajent-invalid-utf8-" ".txt" (make-array FileAttribute 0))]
    (try
      (with-open [out (java.io.FileOutputStream. (.toFile path))]
        (.write out (byte-array [(unchecked-byte 128)])))
      (let [problem (try (artifact/read-last-message! path) nil
                         (catch clojure.lang.ExceptionInfo e e))]
        (is (= {:kind :transport :reason :invalid-utf8 :artifact :last-message} (ex-data problem)))
        (is (= "Invalid UTF-8 input" (some-> problem .getMessage)))
        (is (nil? (some-> problem .getCause))))
      (finally (Files/deleteIfExists path)))))

(deftest strict-answer-text-and-raw-cap-precedence
  (let [text "\uFEFFλ🦀\uFFFD\u0000\r\n"]
    (is (= text (read-content text (alength (.getBytes text "UTF-8"))))))
  (with-open [input (ByteArrayInputStream. (byte-array (map unchecked-byte [128 120])))]
    (let [problem (try (artifact/read-utf8! input 1) nil
                       (catch clojure.lang.ExceptionInfo e (ex-data e)))]
      (is (= {:kind :output-limit :reason :artifact-too-large :artifact :last-message
              :limit-bytes 1 :observed-bytes 2} problem)))))
