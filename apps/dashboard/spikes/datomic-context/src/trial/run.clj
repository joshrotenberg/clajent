(ns trial.run
  (:refer-clojure :exclude [run!])
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.pprint :as pp]
            [datomic.client.api :as d]
            [lab.project-context :as context]
            [trial.datomic-context :as store]))

(defn check! [condition message]
  (when-not condition (throw (ex-info message {}))))

(defn run! [source root]
  (let [source-text (slurp source :encoding "UTF-8")
        state (edn/read-string source-text)
        project (some #(when (= "dashboard" (:id %)) %) (:projects state))
        pid (:id project)
        notes (mapv :text (filter #(= :user (:role %)) (get-in state [:messages pid])))
        implementation "Storage experiment only. No provider calls, live state writes or scheduling."
        fixture-correction "Trial only: evaluate Datomic decision history; EDN still owns the live dashboard."
        started (System/nanoTime)]
    (check! (seq (get-in project [:brief :decisions])) "Expected one real dashboard project with decisions")
    (let [dbstore (store/open! root)
          report (try
                   (store/seed! dbstore project)
                   (let [db-before (d/db (:conn dbstore))
                         before (store/decisions db-before pid)
                         view-before (context/view (assoc-in project [:brief :decisions] before) notes implementation)
                         checkpoint (store/checkpoint! dbstore db-before pid view-before)]
                     (store/replace-decision! dbstore pid 0 fixture-correction)
                     (let [current (d/db (:conn dbstore))
                           after (store/decisions current pid)
                           historical (store/decisions (d/as-of current (:basis-t checkpoint)) pid)
                           view-after (context/view (assoc-in project [:brief :decisions] after) notes implementation)
                           history (store/decision-history current pid 0)
                           restored (:context (store/read-checkpoint dbstore (:id checkpoint)))
                           edn-path (io/file root "edn-baseline.edn")]
                       ;; The straightforward comparison: explicit EDN snapshots can
                       ;; recover exactly the same two views without a database.
                       (spit edn-path (store/encoded {:before view-before :after view-after}) :encoding "UTF-8")
                       (check! (= before historical) "as-of did not recover the original decisions")
                       (check! (= fixture-correction (first after)) "Current query missed correction")
                       (check! (= view-before restored) "Exact checkpoint did not round-trip")
                       (check! (= 3 (count history)) "Expected initial assertion, retraction and correction")
                       (check! (= view-before (:before (edn/read-string (slurp edn-path)))) "EDN baseline failed")
                       {:project pid :decision-count (count before)
                        :historical-decision-recovered? true :current-correction-visible? true
                        :history-datoms (count history) :checkpoint checkpoint
                        :exact-context-recovered? true :edn-baseline-also-recovers? true
                        :context-bytes (context/byte-size view-before)
                        :source-sha256 (store/sha256 source-text)}))
                   (finally (store/close! dbstore)))
          reopened (store/open! root)]
      (try
        (let [restored (store/read-checkpoint reopened (get-in report [:checkpoint :id]))
              current (d/db (:conn reopened))]
          (check! (= (get-in report [:checkpoint :sha256])
                     (store/sha256 (:text restored))) "Reopened context differs")
          (check! (= fixture-correction (first (store/decisions current pid))) "Correction did not persist")
          (check! (= (:source-sha256 report) (store/sha256 (slurp source :encoding "UTF-8"))) "Live input changed")
          (assoc report :reopened? true :source-unchanged? true
                 :elapsed-ms (long (/ (- (System/nanoTime) started) 1000000))
                 :limitations ["Single owning JVM, serial writes and clean reopen; no crash/concurrency/service test."
                               "Copied real project, synthetic decision correction; no model received these checkpoints."
                               "Historical decisions use Datomic; other context comes from the input snapshot."
                               "No dashboard migration, live provider calls or shared MCP endpoint."
                               "EDN also recovered both views. History queries are useful, but adoption is not yet justified."]))
        (finally (store/close! reopened))))))

(defn -main [& [source root]]
  (try
    (when-not (and source root) (throw (ex-info "Usage: clojure -M -m trial.run SOURCE-EDN FRESH-DIRECTORY" {})))
    (let [report (run! source root)]
      (spit (io/file root "result.edn") (with-out-str (pp/pprint report)))
      (pp/pprint report))
    (finally (shutdown-agents))))
