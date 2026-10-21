(ns clajent.recall-example
  "Search invented native archives and explicitly select a historical reference."
  (:require [clajent.recall :as recall] [clajent.run :as run] [clajent.task :as task]
            [clojure.java.io :as io]))
(defn demo [checkout]
  (let [root (str checkout "/test/fixtures/recall")
        config (recall/archive {:roots [{:provider :claude :path (str root "/claude")}
                                        {:provider :codex :path (str root "/codex")}]})]
    (run/run! {:name "recall-example"}
      (fn [ctx]
        (let [hits (task/run! ctx {:key :search}
                     (fn [_] (recall/search config "\"parser tests\"" {:limit 4 :max-scan-bytes 16384})))
              _ (assert (:complete? hits))
              selected (:session (first (:items hits)))
              window (task/run! ctx {:key :read-selected-history}
                       (fn [_] (recall/transcript config selected {:limit 10 :max-file-bytes 16384})))]
          (assert (:complete? window))
          (assert (seq (:items window)))
          {:historical-reference selected :observed-items (count (:items window))
           :acceptance :history-read :provider-started? false})))))
(defn -main [checkout]
  (assert (.isAbsolute (io/file checkout)))
  (let [result (demo checkout)]
    (assert (= :completed (:status result)))
    (prn (select-keys result [:status :value]))))
