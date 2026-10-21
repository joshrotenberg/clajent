(ns dogfood.probe-history-review
  "Isolated caller reproductions for query review findings; loading is passive."
  (:require [clajent.history :as history]
            [clajent.run :as run]
            [clajent.task :as task]
            [clojure.java.io :as io]
            [clojure.java.shell :as shell]
            [clojure.edn :as edn])
  (:import [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]
           [java.security MessageDigest]
           [java.time Instant]))
(def source-path *file*)
(defn sha [text]
  (apply str (map #(format "%02x" (bit-and 255 %))
                  (.digest (MessageDigest/getInstance "SHA-256") (.getBytes ^String text "UTF-8")))))
(defn save! [file value]
  (io/make-parents file)
  (spit file (binding [*print-length* nil *print-level* nil] (str (pr-str value) "\n"))))
(defn outcome [f]
  (try {:value (f)}
       (catch Throwable error
         {:error-class (.getName (class error)) :data (ex-data error)
          :cause-class (some-> error ex-cause class .getName)})))
(def id "abcdefab-cdef-abcd-efab-cdefabcdefab")
(defn child [root]
  (let [record (history/run-record {:format :clajent/run-v1 :id id :status :completed})
        query (requiring-resolve 'clajent.history/query)
        nested-root (str root "/nested")
        _ (.mkdirs (io/file nested-root))
        _ (spit (io/file nested-root (str id ".edn")) (str (apply str (repeat 15000 "[")) (apply str (repeat 15000 "]"))))
        nested (outcome #(query (history/store {:root nested-root})))
        missing (.toPath (io/file root "no-such-target"))
        link (.toPath (io/file root "dangling"))
        _ (Files/createSymbolicLink link missing (make-array FileAttribute 0))
        roots [(str link) (str link "/history")]
        dangling (mapv (fn [path]
                         {:query (outcome #(query (history/store {:root path})))
                          :exact (outcome #(history/read-record (history/store {:root path}) id))}) roots)
        case-root (str root "/case")
        config (history/store {:root case-root})
        _ (history/publish! config record)
        ;; A direct case-only Files.move may be a no-op on a case-insensitive FS.
        temporary (.toPath (io/file case-root "rename-intermediate"))
        _ (Files/move (.toPath (io/file case-root (str id ".edn"))) temporary
                      (make-array java.nio.file.CopyOption 0))
        _ (Files/move temporary (.toPath (io/file case-root (str (.toUpperCase id) ".edn")))
                      (make-array java.nio.file.CopyOption 0))
        case-result {:names (mapv #(.getName %) (.listFiles (io/file case-root)))
                     :exact-equal? (= record (history/read-record config id))
                     :query (outcome #(query config))}]
    (prn {:nested nested :dangling dangling :case-variant case-result})))

(defn -main [attempt-dir & [expect-repaired?]]
  (let [directory (io/file attempt-dir)
        _ (io/make-parents directory)
        _ (Files/createDirectory (.toPath directory) (make-array FileAttribute 0))
        raw (io/file directory "raw")
        _ (.mkdirs raw)
        source (slurp source-path)
        _ (spit (io/file directory "workflow.clj") source)
        candidate (slurp "src/clajent/history.clj")
        _ (spit (io/file raw "candidate.clj") candidate)
        skill-text (slurp "dogfood/skills/clajent/history.edn")
        skill (edn/read-string skill-text)
        _ (spit (io/file raw "skill.edn") skill-text)
        started (str (Instant/now))
        root
        (run/run!
         {:name "query-review-reproductions" :journal-dir (.getAbsolutePath (io/file raw "events"))}
         (fn [ctx]
           (task/map!
            ctx {:concurrency 2}
            (fn [ctx runtime]
              (task/run!
               ctx {:key runtime}
               (fn [_]
                 (let [fixture (io/file raw (str runtime "-fixture"))
                       _ (.mkdirs fixture)
                       expression (str "(load-file " (pr-str source-path) ") (dogfood.probe-history-review/child "
                                       (pr-str (.getAbsolutePath fixture)) ")")
                       argv (if (= runtime "bb") ["bb" "-e" expression]
                                ["clojure" "-Srepro" "-M:repl" "-e" expression])
                       result (apply shell/sh argv)
                       _ (save! (io/file raw (str runtime "-process.edn")) result)]
                   {:runtime runtime :exit (:exit result)
                    :observations (when (= 0 (:exit result))
                                    ;; JVM -e prints load-file's returned var before the explicit receipt.
                                    (edn/read-string (last (clojure.string/split-lines (:out result)))))
                    :process-ref (str "raw/" runtime "-process.edn")}))))
            ["bb" "clojure"])))
        _ (save! (io/file raw "root.edn") root)
        unchanged? (= (sha candidate) (sha (slurp "src/clajent/history.clj")))
        repaired? (and (= :completed (:status root)) unchanged?
                       (every? (fn [{:keys [exit observations]}]
                                 (and (= 0 exit)
                                      (= id (get-in observations [:nested :data :id]))
                                      (every? #(and (= {:items [] :next-cursor nil
                                                        :scanned {:entries 0 :records 0 :bytes 0}}
                                                       (get-in % [:query :value]))
                                                    (= {:value nil} (:exact %))) (:dangling observations))
                                      (= :invalid-record-name (get-in observations [:case-variant :query :data :kind]))
                                      (= id (get-in observations [:case-variant :query :data :id]))))
                               (:value root)))
        receipt {:host (:status root) :unchanged? unchanged? :source-sha256 (sha candidate)
                 :expected-repair? (boolean expect-repaired?) :repair-verified? repaired? :checks (:value root)}
        config (history/store {:root (.getAbsolutePath (io/file raw "history"))})
        record (history/run-record root)
        _ (history/publish! config record)
        _ (assert (= record (history/read-record config (:id record))))
        manifest {:format :clajent.attempt/v1 :id (.getName directory) :issue 5 :phase :settled
                  :started-at started :finished-at (str (Instant/now))
                  :previous-attempts ["005/010-query-review"]
                  :intent {:goal "Reproduce the independent query review on both runtimes"
                           :workflow-path "workflow.clj" :workflow-sha256 (sha source)}
                  :skills [{:id (:id skill) :version (:version skill) :sha256 (sha skill-text)
                            :content-ref "raw/skill.edn" :selection :caller-read-guidance}]
                  :outcome {:host (:status root) :provider :not-invoked
                            :acceptance (if expect-repaired? (if repaired? :checks-passed :checks-failed) :observed)
                            :integration :not-merged}
                  :history {:id (:id record) :round-trip? true}
                  :checks [receipt] :lessons ["lessons.md"] :artifacts {:raw "raw/" :root "raw/root.edn"}}]
    (save! (io/file directory "checks.edn") receipt)
    (save! (io/file directory "attempt.edn") manifest)
    (prn receipt)
    (when expect-repaired? (assert repaired? "Independent query repair probe failed; preserve evidence"))))
