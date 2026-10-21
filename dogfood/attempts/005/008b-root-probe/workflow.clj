(ns dogfood.probe-history-root
  "Independent store-identity probe; loading is passive. Retains its local fixture."
  (:require [clajent.history :as history]
            [clajent.run :as run]
            [clajent.task :as task]
            [clojure.edn :as edn]
            [clojure.java.io :as io])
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
  (spit file (binding [*print-length* nil *print-level* nil *print-meta* false] (str (pr-str value) "\n"))))
(defn -main [attempt-dir]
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
        query (requiring-resolve 'clajent.history/query)
        root (run/run!
              {:name "history-symlink-parent-identity"
               :journal-dir (.getAbsolutePath (io/file raw "events"))}
              (fn [ctx]
                (task/run!
                 ctx {:key :compare-exact-read-to-query}
                 (fn [_]
                   (let [local (io/file raw "fixture/local")
                         target (io/file raw "fixture/target/inner")
                         _ (.mkdirs local)
                         _ (.mkdirs target)
                         _ (Files/createSymbolicLink (.toPath (io/file local "link"))
                                                     (.toPath (.getAbsoluteFile target))
                                                     (make-array FileAttribute 0))
                         config (history/store {:root (str (.getAbsolutePath local) "/link/../history")})
                         record (history/run-record (run/run! {:name "store-identity-fixture"} (fn [_] {:value 1})))
                         _ (history/publish! config record)
                         exact (history/read-record config (:id record))
                         page (query config {})]
                     (save! (io/file raw "fixture.edn") {:config config :record record :page page})
                     {:exact-read-equal? (= record exact)
                      :query-same-record? (= [(:id record)] (mapv :id (:items page)))
                      :query-records (count (:items page))})))))
        unchanged? (= (sha candidate) (sha (slurp "src/clajent/history.clj")))
        receipt {:host (:status root) :unchanged? unchanged? :observations (:value root)
                 :source-sha256 (sha candidate)}
        _ (save! (io/file raw "root.edn") root)
        config (history/store {:root (.getAbsolutePath (io/file raw "history"))})
        record (history/run-record root)
        _ (history/publish! config record)
        _ (assert (= record (history/read-record config (:id record))))
        manifest {:format :clajent.attempt/v1 :id (.getName directory) :issue 5
                  :phase :settled :started-at started :finished-at (str (Instant/now))
                  :previous-attempts ["005/008-query-implement"]
                  :intent {:goal "Verify that exact reads and queries address the same store"
                           :workflow-path "workflow.clj" :workflow-sha256 (sha source)}
                  :skills [{:id (:id skill) :version (:version skill) :sha256 (sha skill-text)
                            :content-ref "raw/skill.edn" :selection :caller-read-guidance}]
                  :outcome {:host (:status root) :provider :not-invoked :integration :not-merged
                            :acceptance (if (and unchanged? (get-in root [:value :query-same-record?]))
                                          :checks-passed :finding-reproduced)}
                  :history {:id (:id record) :round-trip? true}
                  :checks [receipt] :lessons ["lessons.md"]
                  :artifacts {:raw "raw/" :root "raw/root.edn"}}]
    (save! (io/file directory "checks.edn") receipt)
    (save! (io/file directory "attempt.edn") manifest)
    (prn receipt)))
