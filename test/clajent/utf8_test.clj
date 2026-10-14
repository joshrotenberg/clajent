(ns clajent.utf8-test
  (:require [clajent.internal.utf8 :as utf8]
            [clojure.test :refer [deftest is testing]]))

(defn- supplied-bytes [numbers] (byte-array (map unchecked-byte numbers)))

(deftest exact-valid-utf8-and-unicode-boundaries
  (doseq [[numbers expected]
          [[[] ""] [[65 0 10 13 66] "A\u0000\n\rB"] [[206 187] "λ"]
           [[240 159 166 128] "🦀"] [[239 191 189] "\uFFFD"]
           [[239 187 191 65] "\uFEFFA"] [[194 128] "\u0080"]
           [[223 191] "\u07FF"] [[224 160 128] "\u0800"]
           [[237 159 191] "\uD7FF"] [[238 128 128] "\uE000"]
           [[239 191 191] "\uFFFF"]
           [[240 144 128 128] (String. (Character/toChars 65536))]
           [[244 143 191 191] (String. (Character/toChars 1114111))]]]
    (testing (str "supplied bytes " numbers)
      (let [bytes (supplied-bytes numbers) original (vec bytes)]
        (is (= expected (utf8/decode bytes)))
        (is (= original (vec bytes)))))))

(deftest malformed-bytes-have-bounded-local-errors-without-state-leak
  (doseq [numbers [[128] [191] [194] [226 130] [240 159 166] [192 175] [193 191]
                   [224 128 175] [240 128 128 175] [237 160 128] [237 191 191]
                   [244 144 128 128] [245 128 128 128] [255] [194 65]
                   [226 65 128] [65 128 66]]]
    (testing (str "supplied bytes " numbers)
      (let [bytes (supplied-bytes numbers) original (vec bytes)
            problem (try (utf8/decode bytes) nil
                         (catch clojure.lang.ExceptionInfo e e))]
        (is (= {:kind :transport :reason :invalid-utf8} (ex-data problem)))
        (is (= "Invalid UTF-8 input" (some-> problem .getMessage)))
        (is (nil? (some-> problem .getCause)))
        (is (= original (vec bytes)))
        (is (= "\uFFFD" (utf8/decode (supplied-bytes [239 191 189]))))))))

(deftest whole-supplied-array-without-reader-size-policy
  (let [text (str "\uFEFF" (apply str (repeat 8193 "λ🦀")) "\u0000\r\n\uFFFD")
        bytes (.getBytes text "UTF-8") original (vec bytes)]
    (is (= text (utf8/decode bytes)))
    (is (= original (vec bytes)))
    (is (= text (utf8/decode bytes)))))
