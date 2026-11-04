(ns clajent.client.load-test
  "The client and the view folds load on Babashka's built-ins alone, so a bb
   with no deps (cj/bin/cj) can talk to a kernel in-process."
  (:require
   [babashka.fs :as fs]
   [babashka.process :as p]
   [clojure.edn :as edn]
   [clojure.java.io :as io]
   [clojure.test :refer [deftest is]]))

;; the suite runs from client/
(def root (.getCanonicalPath (io/file (System/getProperty "user.dir") "..")))

(def probe
  '(do
     (require 'clajent.client 'clajent.protocol.tasks 'clajent.protocol.model)
     (let [schema? (some? (find-ns 'clajent.protocol.schema))
           malli (try (require 'malli.core) :loaded (catch Exception _ :absent))
           view (reduce clajent.protocol.model/apply-event {:sessions {}}
                        [{:event :task/created :task/id "k-1" :title "t" :spec {} :seq 1 :ts 1}
                         {:event :task/finished :task/id "k-1" :status :succeeded :reason nil :seq 2 :ts 2}])]
       (prn {:schema schema? :malli malli :status (get-in view [:tasks "k-1" :status])}))))

(defn- bare-bb
  "Run bb with only protocol/src and client/src on the classpath: an empty
   working directory (no bb.edn) and no classpath from the environment."
  [expr]
  (let [dir (str (fs/create-temp-dir {:prefix "clajent-load-test-"}))]
    (try
      (p/shell {:dir dir :out :string :err :string :continue true
                :env (dissoc (into {} (System/getenv)) "BABASHKA_CLASSPATH" "BABASHKA_EDN")}
               (or (System/getenv "CLAJENT_BB") "bb")
               "-cp" (str root "/protocol/src:" root "/client/src")
               "-e" (pr-str expr))
      (finally (fs/delete-tree dir)))))

(deftest the-client-and-the-folds-load-without-deps
  (let [{:keys [exit out err]} (bare-bb probe)]
    (is (zero? exit) err)
    (when (zero? exit)
      (let [r (edn/read-string out)]
        (is (= :absent (:malli r)) "malli is not on the classpath, so the load proves nothing needs it")
        (is (false? (:schema r)) "the event contract is not loaded")
        (is (= :succeeded (:status r)) "the :task reducer folds task events")))))
