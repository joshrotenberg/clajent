(ns dogfood.bind-final-head
  "Caller admission check with a fresh output path; loading is passive."
  (:require [clajent.git :as git] [clojure.edn :as edn]
            [clojure.java.io :as io] [clojure.string :as str])
  (:import [java.security MessageDigest] [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]))
(defn sha [text]
  (apply str (map #(format "%02x" (bit-and 255 %))
                  (.digest (MessageDigest/getInstance "SHA-256") (.getBytes ^String text "UTF-8")))))
(defn -main [target revision output]
  (let [directory (io/file target "dogfood/attempts/003/010-final-verification")
        root (edn/read-string (slurp (io/file directory "raw/root.edn")))
        manifest (edn/read-string (slurp (io/file directory "attempt.edn")))
        _ (assert (= :completed (:status root)))
        _ (assert (every? :passed? (get-in root [:value :checks])))
        expected (get-in root [:value :candidate-files]) _ (assert (seq expected))
        commit (git/resolve-commit target revision)
        reference (git/resolve-commit target (get-in manifest [:target :revision]))
        scopes ["src" "test" "examples" "deps.edn" "bb.edn"]
        paths (remove str/blank? (str/split
                 (apply git/git target "ls-tree" "-r" "-z" "--name-only" commit "--" scopes) #"\u0000"))
        actual (into (sorted-map) (for [path (keys expected)]
                                   [path (sha (git/git target "show" (str commit ":" path)))]))
        trees (fn [rev] (into (sorted-map) (for [path scopes]
                          [path (str/trim (git/git target "rev-parse" (str rev ":" path)))])))
        receipt {:tested-attempt "003/010-final-verification" :tested-revision reference
                 :final-head commit :files (count expected)
                 :path-set-equal? (= (set (keys expected)) (set paths))
                 :file-content-equal? (= expected actual)
                 :trees-equal? (= (trees reference) (trees commit))
                 :source-trees (trees commit)}
        passed? (every? true? (map receipt [:path-set-equal? :file-content-equal? :trees-equal?]))
        file (io/file output)]
    (io/make-parents file)
    (Files/createFile (.toPath file) (make-array FileAttribute 0))
    (spit file (str (pr-str (assoc receipt :passed? passed?)) "\n"))
    (prn (assoc receipt :passed? passed?))
    (assert passed? "Final head differs from checked source; preserve this receipt")))
