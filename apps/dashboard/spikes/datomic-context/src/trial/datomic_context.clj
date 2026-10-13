(ns trial.datomic-context
  "Isolated decision/history experiment. Not the dashboard's operational store."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [datomic.client.api :as d]
            [datomic.local :as local])
  (:import (java.nio.charset StandardCharsets)
           (java.nio.file Files)
           (java.security MessageDigest)
           (java.util UUID)))

(defn attr [ident type & [unique?]]
  (cond-> {:db/ident ident :db/valueType type :db/cardinality :db.cardinality/one}
    unique? (assoc :db/unique :db.unique/identity)))

(def schema
  [(attr :project/id :db.type/string true)
   (attr :project/name :db.type/string)
   (attr :decision/id :db.type/string true)
   (attr :decision/project :db.type/ref)
   (attr :decision/order :db.type/long)
   (attr :decision/text :db.type/string)
   (attr :checkpoint/id :db.type/string true)
   (attr :checkpoint/project :db.type/ref)
   (attr :checkpoint/basis-t :db.type/long)
   (attr :checkpoint/path :db.type/string)
   (attr :checkpoint/sha256 :db.type/string)
   (attr :tx/actor :db.type/string)
   (attr :tx/reason :db.type/string)])

(defn encoded [x]
  (binding [*print-length* nil *print-level* nil *print-meta* false
            *print-namespace-maps* false *print-readably* true *print-dup* false]
    (pr-str x)))
(defn sha256 [^String text]
  (format "%064x" (java.math.BigInteger. 1 (.digest (MessageDigest/getInstance "SHA-256")
                                                  (.getBytes text StandardCharsets/UTF_8)))))
(defn open! [root]
  (let [root (.getCanonicalPath (io/file root))
        config {:server-type :datomic-local :system "project-trial"
                :storage-dir (str root "/db")}
        client (d/client config)]
    (d/create-database client {:db-name "decisions"})
    (let [conn (d/connect client {:db-name "decisions"})]
      (d/transact conn {:tx-data schema})
      {:root root :config config :client client :conn conn})))
(defn close! [{:keys [config]}]
  (local/release-db (assoc (dissoc config :server-type) :db-name "decisions")))

(defn seed! [{:keys [conn]} project]
  (let [pid (:id project)]
    (when (:project/id (d/pull (d/db conn) [:project/id] [:project/id pid]))
      (throw (ex-info "Project already seeded; use a fresh trial directory." {:project pid})))
    (d/transact conn
                {:tx-data
                 (into [{:db/id "project" :project/id pid :project/name (:name project)}
                        {:db/id "datomic.tx" :tx/actor "copied-project"
                         :tx/reason "Import settled decisions for an isolated experiment"}]
                       (map-indexed (fn [i text]
                                      {:decision/id (str pid "/" i)
                                       :decision/project "project"
                                       :decision/order i :decision/text text})
                                    (get-in project [:brief :decisions])))})))

(defn decisions [db pid]
  (->> (d/q '[:find ?order ?text
              :in $ ?pid
              :where [?p :project/id ?pid]
              [?d :decision/project ?p]
              [?d :decision/order ?order]
              [?d :decision/text ?text]] db pid)
       (sort-by first) (mapv second)))

(defn replace-decision! [{:keys [conn]} pid index text]
  ;; Deliberate fixture correction, never an update to the live project.
  (let [id (str pid "/" index)]
    (when-not (:decision/id (d/pull (d/db conn) [:decision/id] [:decision/id id]))
      (throw (ex-info "Unknown decision" {:id id})))
    (d/transact conn {:tx-data [{:decision/id id :decision/text text}
                              {:db/id "datomic.tx" :tx/actor "trial-correction"
                               :tx/reason "Synthetic correction to exercise historical retrieval"}]})))

(defn decision-history [db pid index]
  (let [id (str pid "/" index)]
    (->> (d/q '[:find ?tx ?text ?added
                :in $ ?id
                :where [?e :decision/id ?id]
                [?e :decision/text ?text ?tx ?added]] (d/history db) id)
         (sort-by (juxt first second #(if (nth % 2) 1 0))) vec)))

(defn checkpoint! [{:keys [conn root]} db pid context]
  (let [id (str (UUID/randomUUID))
        text (encoded context)
        dir (io/file root "contexts")
        _ (.mkdirs dir)
        path (io/file dir (str id ".edn"))
        checksum (sha256 text)]
    ;; Create before publishing its DB reference. A failed transaction may leave an
    ;; unreferenced file; the experiment never pretends the two stores are atomic.
    (Files/write (.toPath path) (.getBytes text StandardCharsets/UTF_8)
                 (into-array java.nio.file.OpenOption
                             [java.nio.file.StandardOpenOption/CREATE_NEW
                              java.nio.file.StandardOpenOption/WRITE]))
    (d/transact conn {:tx-data [{:checkpoint/id id :checkpoint/project [:project/id pid]
                                :checkpoint/basis-t (:t db) :checkpoint/path (.getCanonicalPath path)
                                :checkpoint/sha256 checksum}]})
    {:id id :basis-t (:t db) :sha256 checksum :bytes (alength (.getBytes text StandardCharsets/UTF_8))}))

(defn read-checkpoint [{:keys [conn]} id]
  (let [receipt (d/pull (d/db conn) [:checkpoint/id :checkpoint/basis-t
                                   :checkpoint/path :checkpoint/sha256]
                        [:checkpoint/id id])]
    (when-not (:checkpoint/id receipt) (throw (ex-info "Unknown checkpoint" {:id id})))
    (let [text (slurp (:checkpoint/path receipt) :encoding "UTF-8")]
      (when-not (= (:checkpoint/sha256 receipt) (sha256 text))
        (throw (ex-info "Checkpoint content changed" {:id id})))
      {:receipt receipt :text text :context (edn/read-string text)})))
