(ns dogfood.integrate-history
  "One explicit caller integration attempt; loading performs no effects."
  (:require [clajent.git :as git]
            [clajent.run :as run]
            [clajent.task :as task]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import (java.nio.file Files)
           (java.nio.file.attribute FileAttribute)
           (java.security MessageDigest)))

(def source-path *file*)
(defn encode [x] (binding [*print-length* nil *print-level* nil *print-meta* false] (pr-str x)))
(defn sha [s]
  (apply str (map #(format "%02x" (bit-and 255 %))
                  (.digest (MessageDigest/getInstance "SHA-256") (.getBytes ^String s "UTF-8")))))
(defn save! [p x] (io/make-parents p) (spit p (str (encode x) "\n") :encoding "UTF-8"))
(defn read! [p] (edn/read-string (slurp p :encoding "UTF-8")))
(defn replace-once! [file old new]
  (let [text (slurp file :encoding "UTF-8")]
    (when-not (= 1 (count (re-seq (re-pattern (java.util.regex.Pattern/quote old)) text)))
      (throw (ex-info "Integration expected one exact source match" {:file file :match old})))
    (spit file (str/replace text old new) :encoding "UTF-8")))
(defn archive! [root result kind]
  (let [store ((requiring-resolve 'clajent.history/store) {:root root})
        record ((requiring-resolve (if (= kind :agent) 'clajent.history/agent-record
                                      'clajent.history/run-record)) result)]
    ((requiring-resolve 'clajent.history/publish!) store record)
    (let [saved ((requiring-resolve 'clajent.history/read-record) store (:id record))]
      (assert (= result (:result saved)))
      {:id (:id record) :kind kind :round-trip? true})))

(defn -main []
  (let [id "005-002-integration"
        directory (io/file "dogfood/attempts/005/002-integration")
        _ (io/make-parents directory)
        _ (Files/createDirectory (.toPath directory) (make-array FileAttribute 0))
        raw (io/file directory "raw")
        _ (.mkdirs raw)
        source (slurp source-path :encoding "UTF-8")
        previous "dogfood/attempts/005/001-implement"
        source-run (read! (io/file previous "raw/root.edn"))
        source-agent (read! (io/file previous "raw/provider.edn"))
        history-root (.getAbsolutePath (io/file raw "history"))
        manifest {:format :clajent.attempt/v1 :id id :issue 5 :phase :prepared
                  :previous-attempts ["005/001-implement"]
                  :intent {:goal "Resolve JVM example shadowing, integrate checks, and import prior evidence."
                           :workflow-path "workflow.clj" :workflow-sha256 (sha source)}
                  :target {:revision (git/resolve-commit (.getCanonicalPath (io/file ".")) "HEAD") :dirty? true}
                  :runtime {:kind :bb :version (System/getProperty "babashka.version")}
                  :started-at (str (java.time.Instant/now))
                  :executions [] :checks []
                  :outcome {:host :not-started :provider :not-applicable
                            :acceptance :not-evaluated :integration :not-integrated}
                  :bootstrap-gaps [:caller-file-transformations :manual-edn-manifest]
                  :artifacts {:raw "raw/" :source-attempt "005/001-implement"}}]
    (spit (io/file directory "workflow.clj") source :encoding "UTF-8")
    (save! (io/file directory "inputs.edn") {:previous "005/001-implement"
                                            :change "Distinct example filename and broad-test registration."})
    (save! (io/file directory "attempt.edn") manifest)
    (let [result (run/run!
                  {:name id :journal-dir (.getAbsolutePath (io/file raw "events"))}
                  (fn [ctx]
                    (task/run! ctx {:key :example-path}
                      (fn [_]
                        (Files/move (.toPath (io/file "examples/clajent/history.clj"))
                                    (.toPath (io/file "examples/clajent/history_example.clj"))
                                    (make-array java.nio.file.CopyOption 0))
                        {:renamed-to "examples/clajent/history_example.clj"}))
                    (task/run! ctx {:key :register-tests}
                      (fn [_]
                        (replace-once! "test/clajent/test_runner.clj" "            clajent.run-test\n"
                                       "            clajent.run-test\n            clajent.history-test\n")
                        (replace-once! "test/clajent/test_runner.clj" "'clajent.run-test 'clajent.schedule-test"
                                       "'clajent.run-test 'clajent.history-test 'clajent.schedule-test")
                        {:registered 'clajent.history-test}))
                    (task/run! ctx {:key :import-prior-evidence}
                      (fn [_] {:workflow (archive! history-root source-run :workflow)
                               :agent (archive! history-root source-agent :agent)}))))]
      (save! (io/file raw "root.edn") result)
      (let [archived (when (= :completed (:status result)) (archive! history-root result :workflow))]
        (save! (io/file directory "attempt.edn")
               (assoc manifest :phase :settled :finished-at (str (java.time.Instant/now))
                      :outcome {:host (:status result) :provider :not-applicable
                                :acceptance :pending :integration :not-integrated}
                      :history {:self archived :prior (:value result)}))
        (prn {:attempt id :status (:status result) :history archived})
        (when-not (= :completed (:status result))
          (throw (ex-info "Integration failed; preserve the attempt" {:error (:error result)})))))))
