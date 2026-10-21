(ns dogfood.verify-history
  "Caller-owned checks composed with public run/task APIs. Loading starts nothing."
  (:require [clajent.git :as git]
            [clajent.run :as run]
            [clajent.task :as task]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.java.shell :as shell])
  (:import (java.security MessageDigest)))

(def source-path *file*)
(defn encode [value]
  (binding [*print-length* nil *print-level* nil *print-meta* false] (pr-str value)))
(defn save! [file value]
  (io/make-parents file)
  (spit file (str (encode value) "\n") :encoding "UTF-8"))
(defn sha [text]
  (apply str (map #(format "%02x" (bit-and 255 %))
                  (.digest (MessageDigest/getInstance "SHA-256") (.getBytes ^String text "UTF-8")))))
(defn file-hashes []
  (into {} (for [path ["src/clajent/history.clj" "test/clajent/history_test.clj"
                       "test/clajent/test_runner.clj" "docs/HISTORY.md"
                       "examples/clajent/history_example.clj" "dogfood/workflows/cross_process_history.clj"
                       "dogfood/workflows/query_saved_history.clj" "dogfood/workflows/probe_history_root.clj"
                       "dogfood/workflows/probe_history_review.clj"
                       "dogfood/workflows/check_evidence.clj" "dogfood/skills/clajent/history.edn"]]
             [path (sha (slurp path :encoding "UTF-8"))])))

(defn -main [attempt-dir]
  (let [directory (io/file attempt-dir)
        manifest-file (io/file directory "attempt.edn")
        manifest (edn/read-string (slurp manifest-file))
        id (str "outer-" (random-uuid))
        raw (io/file directory "raw" "checks" id)
        source (slurp source-path :encoding "UTF-8")
        hashes (file-hashes)
        revision (git/resolve-commit (.getCanonicalPath (io/file ".")) "HEAD")
        commands [{:key :bb-suite :argv ["bb" "test"]}
                  {:key :jvm-suite :argv ["clojure" "-Srepro" "-M:test"]}
                  {:key :bb-example :argv ["bb" "-m" "clajent.history-example"]}
                  {:key :jvm-example :argv ["clojure" "-Srepro" "-M:repl" "-m" "clajent.history-example"]}
                  {:key :cross-process :argv ["bb" "-e" "(load-file \"dogfood/workflows/cross_process_history.clj\") (dogfood.cross-process-history/-main)"]}]
        _ (save! (io/file raw "plan.edn") {:revision revision :hashes hashes :commands commands
                                           :workflow-sha256 (sha source)})
        _ (spit (io/file raw "workflow.clj") source :encoding "UTF-8")
        root (run/run! {:name id :input {:revision revision :hashes hashes}
                        :journal-dir (.getAbsolutePath (io/file raw "events"))}
                       (fn [ctx]
                         (task/map!
                          ctx {:concurrency 2}
                          (fn [ctx {:keys [key argv]}]
                            (task/run!
                             ctx {:key key}
                             (fn [_]
                               (let [started (System/nanoTime)
                                     result (try (apply shell/sh argv)
                                                 (catch Exception error
                                                   {:exit nil :out ""
                                                    :err (str (.getName (class error)) ": " (.getMessage error))}))
                                     prefix (name key)]
                                 (spit (io/file raw (str prefix ".stdout")) (:out result) :encoding "UTF-8")
                                 (spit (io/file raw (str prefix ".stderr")) (:err result) :encoding "UTF-8")
                                 {:key key :argv argv :exit (:exit result)
                                  :passed? (= 0 (:exit result))
                                  :duration-ms (quot (- (System/nanoTime) started) 1000000)
                                  :stdout-ref (str "raw/checks/" id "/" prefix ".stdout")
                                  :stderr-ref (str "raw/checks/" id "/" prefix ".stderr")}))))
                          commands)))
        after (file-hashes)
        receipt {:id id :revision revision :candidate-files hashes :unchanged? (= hashes after)
                 :workflow-sha256 (sha source)
                 :host (:status root) :checks (:value root)
                 :passed? (and (= :completed (:status root)) (= hashes after)
                               (every? :passed? (:value root)))}
        previous-file (io/file directory "checks.edn")
        previous (if (.isFile previous-file) (edn/read-string (slurp previous-file)) [])]
    (save! (io/file raw "root.edn") root)
    (save! (io/file raw "receipt.edn") receipt)
    (save! previous-file (conj previous receipt))
    (save! manifest-file (update manifest :checks conj
                                 (select-keys receipt [:id :revision :candidate-files :unchanged? :passed?])))
    (println (encode receipt))
    (flush)
    (when-not (:passed? receipt) (throw (ex-info "Independent checks failed; preserve their evidence" {:id id})))))
