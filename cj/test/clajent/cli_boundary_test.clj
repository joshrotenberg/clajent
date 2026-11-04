(ns clajent.cli-boundary-test
  "cj reaches into the library's clajent.internal namespaces only on a known
  list. A new one fails here: make what cj needs public in the library, or add
  it to the list on purpose."
  (:require [clojure.java.io :as io]
            [clojure.set :as set]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]))

(def internal
  "The clajent.internal namespaces cj and its built-in recipes use."
  '#{clajent.internal.durable clajent.internal.hermetic clajent.internal.liveness
     clajent.internal.strict-json clajent.internal.toolkit clajent.internal.tools})

(defn- mentioned
  "The clajent.internal namespaces named in the .clj files under dir."
  [dir]
  (into #{} (comp (filter #(str/ends-with? (.getName ^java.io.File %) ".clj"))
                  (mapcat #(re-seq #"clajent\.internal\.[a-z0-9-]+" (slurp %)))
                  (map symbol))
        (file-seq (io/file dir))))

(deftest cj-uses-only-the-listed-internal-namespaces
  (let [used (into (mentioned "src") (mentioned "recipes"))]
    (is (= #{} (set/difference used internal)))
    (is (= #{} (set/difference internal used)) "a namespace cj no longer uses leaves the list")))
