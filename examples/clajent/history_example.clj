(ns clajent.history-example
  "Synthetic explicit history example. Run with -m clajent.history-example."
  (:require [clajent.history :as history]
            [clajent.run :as run]
            [clajent.task :as task]
            [clojure.java.io :as io]
            [clojure.pprint :as pprint])
  (:import [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]))

(defn demo
  "Save/reread a synthetic agent result and an actual completed local workflow.
  Returns their envelopes after removing this example's temporary store."
  []
  (let [directory (.toFile (Files/createTempDirectory "clajent-history-example-"
                                                     (make-array FileAttribute 0)))
        root (.getAbsolutePath (io/file directory "records"))]
    (try
      (let [store (history/store {:root root})
            agent {:run-id (str (random-uuid)) :provider :codex :status :completed
                   :session {:provider :codex :id "synthetic-native-session"}
                   :text "Synthetic saved answer" :native {:fixture? true}}
            workflow (run/run! {:name "synthetic-history" :input [101 102]}
                               (fn [ctx]
                                 (let [plan (task/run! ctx {:key :plan}
                                                      (fn [_] {:issues [101 102]}))]
                                   (task/run! ctx {:key :collect :input plan}
                                              (fn [ctx]
                                                (task/map! ctx {:concurrency 2}
                                                           (fn [_ issue] {:issue issue :synthetic? true})
                                                           (:issues plan)))))))
            agent-record (history/agent-record agent)
            run-record (history/run-record workflow)]
        (when-not (= :completed (:status workflow))
          (throw (ex-info "Synthetic workflow failed" {:result workflow})))
        (history/publish! store agent-record)
        (history/publish! store run-record)
        (let [reopened (history/store {:root root})
              saved-agent (history/read-record reopened (:id agent-record))
              saved-run (history/read-record reopened (:id run-record))]
          (when-not (and (= agent-record saved-agent) (= run-record saved-run))
            (throw (ex-info "History round trip changed the fixture" {})))
          {:agent saved-agent :workflow saved-run}))
      (finally
        (doseq [file (reverse (file-seq directory))] (Files/delete (.toPath file)))))))

(defn -main [& _]
  (let [{:keys [agent workflow]} (demo)]
    (pprint/pprint {:agent (select-keys agent [:id :kind :status])
                    :workflow (select-keys workflow [:id :kind :status])
                    :results-preserved? true :temporary-store-removed? true})))
