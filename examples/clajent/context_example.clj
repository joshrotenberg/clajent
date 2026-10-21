(ns clajent.context-example
  "Synthetic multi-phase context use. No provider, network or prompt injection."
  (:require [clajent.context :as context] [clajent.run :as run]
            [clajent.task :as task] [clojure.java.io :as io])
  (:import [java.nio.file Files] [java.nio.file.attribute FileAttribute]))
(defn demo []
  (let [directory (Files/createTempDirectory "clajent-context-" (make-array FileAttribute 0))
        cfg (context/store {:root (str directory)})]
    (try
      (let [result
            (run/run! {:name "context-phases"}
              (fn [ctx]
                (let [observation
                      (task/run! ctx {:key :observe}
                        (fn [_] (context/publish! cfg
                                  (context/record {:scope "example/review"
                                                   :text "Preserve outcomes before deciding to retry."
                                                   :source "synthetic/phase-one"
                                                   :provenance {:phase :observe}}))))
                      chosen
                      (task/run! ctx {:key :curate}
                        (fn [_] (context/publish-brief! cfg
                                  (context/brief {:scope "example/review" :version 1
                                                  :text "Inspect the previous outcome before another attempt."
                                                  :record-ids [(:id observation)]
                                                  :provenance {:phase :curate}}))))]
                  (task/run! ctx {:key :read-explicit-version}
                    (fn [_]
                      (let [reopened (context/store cfg)
                            read-back (context/read-brief reopened "example/review" 1)]
                        (when-not (= chosen read-back)
                          (throw (ex-info "Chosen brief version changed" {})))
                        {:observation-preserved? (= observation (context/read-record reopened "example/review" (:id observation)))
                         :brief-version (:version read-back) :brief-text (:text read-back)
                         :scope (:scope read-back) :provider-starts 0}))))))]
        (when-not (= :completed (:status result))
          (throw (ex-info "Context example failed" {:result result})))
        (:value result))
      (finally
        (doseq [file (reverse (file-seq (io/file (str directory))))]
          (Files/delete (.toPath file)))))))
(defn -main [& _] (prn (demo)))
