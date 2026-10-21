(ns dogfood.reproduce-history-roundtrip
  "Caller-owned reproduction of a saved review finding; loading starts nothing."
  (:require [clajent.history :as history]
            [clajent.run :as run]
            [clajent.task :as task]
            [clojure.java.io :as io])
  (:import (java.nio.file Files)
           (java.nio.file.attribute FileAttribute)
           (java.security MessageDigest)))

(def source-path *file*)
(defn encode [x] (binding [*print-length* nil *print-level* nil] (pr-str x)))
(defn save! [p x] (io/make-parents p) (spit p (str (encode x) "\n") :encoding "UTF-8"))
(defn sha [s]
  (apply str (map #(format "%02x" (bit-and 255 %))
                  (.digest (MessageDigest/getInstance "SHA-256") (.getBytes ^String s "UTF-8")))))

(defn -main [& [label]]
  (let [label (or label "004-roundtrip-reproduction")
        id (str "005-" label)
        directory (io/file "dogfood/attempts/005" label)
        _ (io/make-parents directory)
        _ (Files/createDirectory (.toPath directory) (make-array FileAttribute 0))
        raw (io/file directory "raw")
        _ (.mkdirs raw)
        source (slurp source-path :encoding "UTF-8")
        manifest {:format :clajent.attempt/v1 :id id :issue 5
                  :phase :prepared :previous-attempts ["005/003-review"]
                  :intent {:goal "Independently test the review's concrete serialization claims."
                           :workflow-path "workflow.clj" :workflow-sha256 (sha source)}
                  :candidate {:history-sha256 (sha (slurp "src/clajent/history.clj"))}
                  :runtime {:kind (if (System/getProperty "babashka.version") :bb :jvm)
                            :version (or (System/getProperty "babashka.version") (clojure-version))}
                  :outcome {:host :not-started :provider :not-applicable :acceptance :not-evaluated}
                  :checks [] :executions [] :bootstrap-gaps [:manual-edn-manifest]}]
    (spit (io/file directory "workflow.clj") source :encoding "UTF-8")
    (save! (io/file directory "inputs.edn") {:claims [:instant :keyword-space :float] :control :date})
    (save! (io/file directory "attempt.edn") manifest)
    (let [root (run/run!
                {:name id :journal-dir (.getAbsolutePath (io/file raw "events"))}
                (fn [ctx]
                  (mapv (fn [[label value]]
                          (task/run!
                           ctx {:key label}
                           (fn [_]
                             (let [store (history/store {:root (.getAbsolutePath (io/file raw (name label)))})]
                               (try
                                 (let [record (history/agent-record {:run-id (str (random-uuid))
                                                                   :provider :codex :status :completed :value value})]
                                   (history/publish! store record)
                                   (try {:case label :published? true
                                         :equal? (= record (history/read-record store (:id record)))}
                                        (catch Exception error
                                          {:case label :published? true :read-error (.getMessage error)})))
                                 (catch Exception error
                                   {:case label :published? false :error (.getMessage error)}))))))
                        [[:instant (java.time.Instant/parse "2026-10-20T00:00:00Z")]
                         [:keyword-space (keyword "has space")]
                         [:float (float 1.1)]
                         [:date (java.util.Date. 0)]])))
          result (:value root)]
      (save! (io/file raw "root.edn") root)
      (save! (io/file directory "checks.edn") result)
      (save! (io/file directory "attempt.edn")
             (assoc manifest :phase :settled :checks result
                    :outcome {:host (:status root) :provider :not-applicable
                              :acceptance (if (some #(and (:published? %) (not (:equal? %))) result)
                                            :defect-confirmed :not-confirmed)}))
      (prn {:attempt id :host (:status root) :checks result}))))
