(ns dogfood.verify-final-commit
  "Caller-owned exact blob comparison; loading performs no checks."
  (:require [clajent.git :as git] [clojure.edn :as edn] [clojure.java.io :as io])
  (:import [java.security MessageDigest]))
(defn sha [text]
  (apply str (map #(format "%02x" (bit-and 255 %))
                  (.digest (MessageDigest/getInstance "SHA-256") (.getBytes ^String text "UTF-8")))))
(defn -main [target revision]
  (let [directory (io/file target "dogfood/attempts/003/010-final-verification")
        root (edn/read-string (slurp (io/file directory "raw/root.edn")))
        expected (get-in root [:value :candidate-files])
        commit (git/resolve-commit target revision)
        actual (into (sorted-map) (for [path (keys expected)]
                                   [path (sha (git/git target "show" (str commit ":" path)))]))
        receipt {:tested-attempt "003/010-final-verification" :revision commit
                 :comparison :sha256-of-utf8-git-blobs :files (count expected)
                 :matches? (= expected actual)
                 :scope "Exact tested source correspondence; remote state requires a separate observation."}]
    (spit (io/file directory "checked-commit.edn") (str (pr-str receipt) "\n"))
    (prn receipt)
    (assert (:matches? receipt))))
