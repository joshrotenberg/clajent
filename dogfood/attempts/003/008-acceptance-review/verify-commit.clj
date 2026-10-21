(ns dogfood.verify-reviewed-commit
  "Bind the earlier tested file map to the exact reviewed commit. Loading is passive."
  (:require [clajent.git :as git] [clojure.edn :as edn] [clojure.java.io :as io])
  (:import [java.security MessageDigest]))
(defn sha [text]
  (apply str (map #(format "%02x" (bit-and 255 %))
                  (.digest (MessageDigest/getInstance "SHA-256") (.getBytes ^String text "UTF-8")))))
(defn -main [target revision]
  (let [root (edn/read-string (slurp (io/file target "dogfood/attempts/003/006-fixed-verification/raw/root.edn")))
        expected (get-in root [:value :candidate-files])
        commit (git/resolve-commit target revision)
        actual (into (sorted-map) (for [path (keys expected)]
                                   [path (sha (git/git target "show" (str commit ":" path)))]))
        receipt {:tested-attempt "003/006-fixed-verification" :revision commit
                 :comparison :sha256-of-utf8-git-blobs :files (count expected)
                 :matches? (= expected actual)
                 :scope "Bind 006 to b9c6055; subsequent source changes need fresh verification."}]
    (spit (io/file target "dogfood/attempts/003/008-acceptance-review/checked-commit.edn")
          (str (pr-str receipt) "\n"))
    (prn receipt)
    (assert (:matches? receipt))))
