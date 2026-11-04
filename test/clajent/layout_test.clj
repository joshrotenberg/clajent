(ns clajent.layout-test
  "The library stands without cj: nothing under src/ names clajent.cli, which
  lives in cj/."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]))

(deftest the-library-does-not-use-cj
  (is (= [] (vec (for [f (file-seq (io/file "src"))
                       :when (and (.isFile f) (str/ends-with? (.getName f) ".clj"))
                       :when (re-find #"clajent\.cli\b" (slurp f))]
                   (.getPath f))))))
