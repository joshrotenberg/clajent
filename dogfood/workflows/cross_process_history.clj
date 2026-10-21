(ns dogfood.cross-process-history
  "Independent process-isolation acceptance check using only public history APIs."
  (:require [clajent.history :as history]
            [clajent.run :as run]
            [clajent.task :as task]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.java.shell :as shell])
  (:import (java.nio.file Files)
           (java.nio.file.attribute FileAttribute)))

(defn -main []
  (let [directory (.toFile (Files/createTempDirectory "clajent-history-processes-"
                                                     (make-array FileAttribute 0)))
        root (.getAbsolutePath (io/file directory "store"))
        record (history/agent-record {:run-id (str (random-uuid)) :provider :codex
                                      :status :completed :text "synthetic"})
        child-source (str "(require '[clajent.history :as h] '[clojure.edn :as edn]) "
                          "(let [[root input] *command-line-args* "
                          "r (edn/read-string (slurp input))] "
                          "(try (h/publish! (h/store {:root root}) r) "
                          "(prn {:outcome :published :text (get-in r [:result :text])}) "
                          "(catch clojure.lang.ExceptionInfo e "
                          "(if (= :record-exists (:kind (ex-data e))) "
                          "(prn {:outcome :collision}) (throw e)))))")]
    (try
      (let [inputs (mapv (fn [n]
                           (let [input (io/file directory (str "writer-" n ".edn"))]
                             (spit input (pr-str (assoc-in record [:result :text] (str "publisher-" n))))
                             (.getAbsolutePath input))) [1 2])
            result (run/run! {:name "cross-process-publication"}
                             (fn [ctx]
                               (task/map!
                                ctx {:concurrency 2}
                                (fn [ctx input]
                                  (task/run!
                                   ctx {:key input}
                                   (fn [_]
                                     (let [receipt (shell/sh "bb" "-cp" "src" "-e" child-source root input)]
                                       (when-not (= 0 (:exit receipt))
                                         (throw (ex-info "Child publisher failed" receipt)))
                                       (edn/read-string (:out receipt)))))) inputs)))
            receipts (:value result)
            winner (first (filter #(= :published (:outcome %)) receipts))
            saved (history/read-record (history/store {:root root}) (:id record))]
        (assert (= :completed (:status result)) (pr-str result))
        (assert (= {:published 1 :collision 1} (frequencies (map :outcome receipts))))
        (assert (= (:text winner) (get-in saved [:result :text])))
        (assert (= #{(str (:id record) ".edn")}
                   (set (map #(.getName %) (.listFiles (io/file root))))))
        (prn {:check :cross-process-publication :passed? true
              :publishers 2 :winners 1 :collisions 1 :fresh-reader? true}))
      (finally
        (doseq [file (reverse (file-seq directory))] (.delete file))))))
