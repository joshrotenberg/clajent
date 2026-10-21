(ns clajent.history-example
  "Synthetic explicit history example. Run with -m clajent.history-example."
  (:require [clajent.history :as history]
            [clajent.run :as run]
            [clajent.task :as task]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.pprint :as pprint])
  (:import [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]))

(defn demo
  "Save/reread and page through synthetic agent and completed local workflow records.
  Returns their envelopes and query pages after removing the temporary store."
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
              saved-run (history/read-record reopened (:id run-record))
              first-page (history/query reopened {:limit 1})
              cursor (edn/read-string (pr-str (:next-cursor first-page)))
              ;; Reopen with the exact root string and byte limit bound by the cursor.
              ;; An alias requires a fresh query; normalizing symlink/.. can change its location.
              second-page (history/query (history/store reopened) {:limit 1 :cursor cursor})
              agent-page (history/query reopened {:kind :agent :provider :codex
                                                   :session (:session agent)})]
          (when-not (and (= agent-record saved-agent) (= run-record saved-run))
            (throw (ex-info "History round trip changed the fixture" {})))
          (when-not (and cursor (= reopened (:store cursor)) (nil? (:next-cursor second-page))
                         (= #{(:id saved-agent) (:id saved-run)}
                            (set (map :id (concat (:items first-page) (:items second-page)))))
                         (= [(:id saved-agent)] (mapv :id (:items agent-page))))
            (throw (ex-info "History pagination changed the fixture" {})))
          {:agent saved-agent :workflow saved-run :pages [first-page second-page]
           :agent-query agent-page}))
      (finally
        (doseq [file (reverse (file-seq directory))] (Files/delete (.toPath file)))))))

(defn -main [& _]
  (let [{:keys [agent workflow pages agent-query]} (demo)]
    (pprint/pprint {:agent (select-keys agent [:id :kind :status])
                    :workflow (select-keys workflow [:id :kind :status])
                    :query-pages (mapv :items pages)
                    :query-scanned (mapv :scanned pages)
                    :filtered-agent-count (count (:items agent-query))
                    :results-preserved? true :temporary-store-removed? true})))
