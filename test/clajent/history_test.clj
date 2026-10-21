(ns clajent.history-test
  (:require [clajent.history :as history]
            [clajent.internal.toolkit :as t]
            [clajent.run :as run]
            [clajent.task :as task]
            [clajent.tools-test-support :refer [with-directory error-data]]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]])
  (:import [java.io IOException]
           [java.nio.file Files FileVisitOption]
           [java.nio.file.attribute FileAttribute]))

(defn agent-result
  ([] (agent-result :claude :completed))
  ([provider status]
   {:run-id (str (random-uuid)) :provider provider :status status
    :session {:provider provider :id "synthetic-native-session" :future-field [false nil]}
    :text "synthetic answer λ 🦀" :duration-ms 12
    :native {:events [{"type" "invented" "payload" [1 nil false]}]
             :future-field {:a #{:b} :list '(1 2)}}
    :future-field {:original true}}))

(defn record-file [root id] (io/file root (str id ".edn")))
(defn write-record! [root id text]
  (spit (record-file root id) text :encoding "UTF-8"))
(defn byte-count [record] (alength (.getBytes ^String (t/encode record) "UTF-8")))
(defn children [root] (set (map #(.getName %) (.listFiles (io/file root)))))

(deftest passive-store-and-config-validation
  (with-directory
    (fn [directory]
      (let [root (str directory "/absent/nested")
            store (history/store {:root root})]
        (is (= {:root root :max-record-bytes 1048576} store))
        (is (not (.exists (io/file root))))
        (is (nil? (history/read-record store (str (random-uuid)))))
        (is (not (.exists (io/file root))))
        (doseq [limit [1 16777216]]
          (is (= limit (:max-record-bytes (history/store {:root root :max-record-bytes limit})))))
        (doseq [config [nil {} {:root "."} {:root directory :extra true}
                        {:root directory :max-record-bytes nil}
                        {:root directory :max-record-bytes 0}
                        {:root directory :max-record-bytes 16777217}
                        {:root directory :max-record-bytes 1.5}]]
          (is (= :invalid-input (:kind (error-data #(history/store config))))))))))

(deftest provider-results-survive-exact-reopen
  (with-directory
    (fn [directory]
      (doseq [provider [:claude :codex]
              status [:completed :failed :cancelled :timed-out]]
        (let [result (agent-result provider status)
              record (history/agent-record result)
              store (history/store {:root (str directory "/records")})]
          (is (identical? result (:result record)))
          (is (= {:format :clajent.history/v1 :kind :agent :id (:run-id result)
                  :status status :result result}
                 (dissoc record :recorded-at)))
          (is (= (:recorded-at record) (str (java.time.Instant/parse (:recorded-at record)))))
          (is (identical? record (history/publish! store record)))
          (is (= record (history/read-record (history/store {:root (:root store)}) (:id record)))))))))

(deftest actual-workflow-results-are-preserved-with-failed-children
  (with-directory
    (fn [directory]
      (let [result (run/run! {:name "history-fixture" :input {:issue 5}}
                            (fn [ctx]
                              (try (task/run! ctx {:key :failed-phase}
                                              (fn [_] (throw (ex-info "synthetic" {:fixture true}))))
                                   (catch Exception _ nil))
                              (task/run! ctx {:key :finish} (fn [_] {:saved true}))))
            record (history/run-record result)
            store (history/store {:root directory})]
        (is (= :completed (:status result)))
        (is (= #{:completed :failed} (set (map :status (vals (:tasks result))))))
        (is (identical? result (:result record)))
        (is (= :workflow (:kind record)))
        (is (= (:id result) (:id record)))
        (history/publish! store record)
        (is (= record (history/read-record (history/store {:root directory}) (:id result)))))
      (doseq [status [:failed :cancelled]]
        (let [result {:format :clajent/run-v1 :id (str (random-uuid)) :status status
                      :future-field [:kept]}]
          (is (identical? result (:result (history/run-record result)))))))))

(deftest ids-are-exact-and-never-paths-or-prefixes
  (with-directory
    (fn [directory]
      (let [store (history/store {:root directory})
            record (history/agent-record (agent-result))]
        (history/publish! store record)
        (is (nil? (history/read-record store (str (random-uuid)))))
        (doseq [id [nil (random-uuid) "" "../outside" "/tmp/elsewhere"
                    (str (:id record) "/../x") (subs (:id record) 0 8)
                    (str/upper-case (:id record))
                    "1-2-3-4-5" "00000000-0000-0000-0000-00000000000g"]]
          (is (= :invalid-input (:kind (error-data #(history/read-record store id)))))
          (is (= :invalid-input (:kind (error-data #(history/agent-record (assoc (agent-result) :run-id id)))))))))))

(deftest only-terminal-supported-sources-and-consistent-envelopes
  (doseq [status [nil :running :pending :starting :refused :unknown]]
    (is (= :invalid-input (:kind (error-data #(history/agent-record (assoc (agent-result) :status status)))))))
  (doseq [status [:running :pending :timed-out nil]]
    (is (= :invalid-input (:kind (error-data #(history/run-record
                                             {:format :clajent/run-v1 :id (str (random-uuid)) :status status}))))))
  (is (= :unsupported-format (:kind (error-data #(history/run-record
                                                 {:format :clajent/run-v2 :id (str (random-uuid)) :status :completed})))))
  (doseq [result [(assoc (agent-result) :provider :other)
                  (assoc-in (agent-result) [:session :provider] :other)
                  (assoc (agent-result) :session false)
                  (assoc-in (agent-result) [:session :id] "")]]
    (is (= :invalid-input (:kind (error-data #(history/agent-record result))))))
  (with-directory
    (fn [directory]
      (let [store (history/store {:root directory}) record (history/agent-record (agent-result))]
        (doseq [bad [(assoc record :id (str (random-uuid)))
                     (assoc record :status :failed) (assoc record :kind :workflow)
                     (assoc record :kind :unknown) (dissoc record :result)
                     (assoc record :recorded-at "yesterday")
                     (assoc record :recorded-at "2026-10-20T10:00:00+01:00")
                     (assoc record :extra :not-in-envelope)]]
          (is (thrown? Exception (history/publish! store bad))))
        (is (= #{} (children directory)))))))

(deftest rejects-functions-runtime-values-and-their-metadata
  (let [runtime (Object.)
        nested-meta (with-meta [] {:outer (with-meta [] {:bad (fn [] :runtime)})})]
    (doseq [bad [(fn [] nil) (atom {}) (promise) runtime (map identity [1 2])
                 (with-meta {} {:runtime runtime})
                 (with-meta [] {:callback (fn [] nil)})
                 (with-meta {} (with-meta {} {:runtime runtime})) nested-meta
                 {(with-meta 'key {:callback (fn [] nil)}) :value}]]
      (is (= :invalid-input (:kind (error-data #(history/agent-record (assoc (agent-result) :extra bad)))))))
    (with-directory
      (fn [directory]
        (let [record (history/agent-record (agent-result))]
          (is (= :invalid-input (:kind (error-data #(history/publish!
                                                     (history/store {:root directory})
                                                     (with-meta record {:runtime runtime})))))))))))

(deftest immutable-collisions-clean-up-temporary-names
  (with-directory
    (fn [directory]
      (let [store (history/store {:root directory}) record (history/agent-record (agent-result))]
        (history/publish! store record)
        (doseq [candidate [record (assoc-in record [:result :text] "different")]]
          (is (= :record-exists (:kind (error-data #(history/publish! store candidate))))))
        (is (= :record-exists (:kind (error-data #(history/publish!
                                                   (assoc store :max-record-bytes 1) record)))))
        (is (= record (history/read-record store (:id record))))
        (is (= #{(str (:id record) ".edn")} (children directory)))))))

(deftest concurrent-publishers-have-exactly-one-winner
  (with-directory
    (fn [directory]
      (let [store (history/store {:root directory}) record (history/agent-record (agent-result))
            go (promise) linked (atom 0) all-ready (promise)
            original-link @#'history/link!
            workers (mapv (fn [n]
                            (future @go
                                    (let [candidate (assoc-in record [:result :text] (str "publisher-" n))]
                                      (try {:record (history/publish! store candidate)}
                                           (catch clojure.lang.ExceptionInfo e {:error (:kind (ex-data e))})))))
                          (range 12))]
        (try
          ;; Hold every publisher at the native publication boundary so the test
          ;; proves no-replacement publication rather than just a preflight check.
          (with-redefs [history/link! (fn [target temporary]
                                       (when (= 12 (swap! linked inc)) (deliver all-ready true))
                                       (when-not (= true (deref all-ready 5000 ::timeout))
                                         (throw (ex-info "Publishers did not reach the barrier" {})))
                                       (original-link target temporary))]
            (deliver go true)
            (let [results (mapv #(deref % 10000 ::timeout) workers)
                  winners (keep :record results)]
              (is (not-any? #{::timeout} results))
              (is (= 1 (count winners)))
              (is (= 11 (count (filter #(= :record-exists (:error %)) results))))
              (is (= (first winners) (history/read-record store (:id record))))
              (is (= #{(str (:id record) ".edn")} (children directory)))))
          (finally (deliver go true) (doseq [worker workers] (future-cancel worker))))))))

(deftest strict-single-value-decoding-and-stored-identity
  (with-directory
    (fn [directory]
      (let [store (history/store {:root directory}) record (history/agent-record (agent-result))
            id (:id record)]
        (doseq [text ["" "{" "nil" (str (t/encode record) "\n{}")
                      (str (t/encode record) "\n#evil/tag 1") "#=(System/exit 0)"
                      "#evil/tag {}" (t/encode (assoc record :format :clajent.history/v2))
                      (t/encode (assoc record :id (str (random-uuid))))
                      (t/encode (assoc record :status :failed))
                      (t/encode (assoc-in record [:result :run-id] (str (random-uuid))))
                      (t/encode (assoc-in record [:result :status] :pending))]]
          (write-record! directory id text)
          (binding [*data-readers* {'evil/tag (fn [_] (throw (AssertionError. "Reader must not run")))}]
            (is (thrown? Exception (history/read-record store id)) (pr-str text))))
        (write-record! directory id (t/encode (assoc record :format :clajent.history/v2)))
        (is (= :unsupported-format (:kind (error-data #(history/read-record store id)))))
        (write-record! directory id (str (t/encode record) "\n ; permitted trailing whitespace/comment\n"))
        (is (= record (history/read-record store id)))
        (Files/write (.toPath (record-file directory id)) (byte-array [(unchecked-byte 0xc3)])
                     (make-array java.nio.file.OpenOption 0))
        (is (thrown? java.nio.charset.CharacterCodingException (history/read-record store id)))))))

(deftest non-regular-paths-and-filesystem-errors-stay-explicit
  (with-directory
    (fn [directory]
      (let [store (history/store {:root directory}) id (str (random-uuid))
            target (.toPath (record-file directory id))
            record (history/agent-record (assoc (agent-result) :run-id id))]
        (Files/createDirectory target (make-array FileAttribute 0))
        (is (= :invalid-record-path (:kind (error-data #(history/read-record store id)))))
        (is (= :record-exists (:kind (error-data #(history/publish! store record)))))
        (Files/delete target)
        (Files/createSymbolicLink target (.toPath (io/file directory "absent"))
                                  (make-array FileAttribute 0))
        (try (is (= :invalid-record-path (:kind (error-data #(history/read-record store id)))))
             (is (= :record-exists (:kind (error-data #(history/publish! store record)))))
             (finally (Files/delete target)))
        (let [record (history/agent-record (agent-result))]
          (history/publish! store record)
          (with-redefs [history/bounded-bytes (fn [& _] (throw (IOException. "injected read failure")))]
            (is (thrown? IOException (history/read-record store (:id record))))))))))

(deftest utf8-byte-limits-and-independent-print-settings
  (with-directory
    (fn [directory]
      (let [record (history/agent-record (assoc (agent-result) :text (apply str (repeat 100 "🦀λ"))))
            size (byte-count record)
            store (history/store {:root directory :max-record-bytes size})]
        (is (> size (count (t/encode record))))
        (is (= :record-too-large
               (:kind (error-data #(history/publish! (assoc store :max-record-bytes (dec size)) record)))))
        (is (= #{} (children directory)))
        (binding [*print-length* 1 *print-level* 1 *print-meta* true *print-dup* true]
          (is (identical? record (history/publish! store record))))
        (is (= record (history/read-record store (:id record))))
        (is (= :record-too-large
               (:kind (error-data #(history/read-record (assoc store :max-record-bytes (dec size)) (:id record))))))))))

(deftest malformed-source-unicode-fails-without-lossy-publication
  (with-directory
    (fn [directory]
      (let [record (history/agent-record (assoc (agent-result) :text (str (char 0xd800))))]
        (is (thrown? java.nio.charset.CharacterCodingException
                     (history/publish! (history/store {:root directory}) record)))
        (is (= #{} (children directory)))))))

(deftest non-roundtrippable-values-fail-before-creating-the-store
  (doseq [[value decoding-failure?] [[(java.time.Instant/parse "2026-10-20T00:00:00Z") true]
                                    [(keyword "has space") true]
                                    [(float 1.1) false]]]
    (with-directory
      (fn [directory]
        (let [root (str directory "/absent/nested")
              store (history/store {:root root})
              record (history/agent-record (assoc (agent-result) :extra value))
              error (try (history/publish! store record) nil
                         (catch clojure.lang.ExceptionInfo error error))]
          (is (= :invalid-input (:kind (ex-data error))) (pr-str value))
          (is (= :not-roundtrippable (:reason (ex-data error))) (pr-str value))
          (is (= decoding-failure? (some? (some-> error ex-cause))) (pr-str value))
          (is (not (.exists (io/file root))))
          (is (= #{} (children directory))))))))

(deftest supported-date-inst-survives-publication-and-reopen
  (with-directory
    (fn [directory]
      (let [root (str directory "/absent/nested")
            record (history/agent-record (assoc (agent-result) :extra (java.util.Date. 0)))
            store (history/store {:root root})]
        (is (not (.exists (io/file root))))
        (is (identical? record (history/publish! store record)))
        (is (str/includes? (slurp (record-file root (:id record)) :encoding "UTF-8") "#inst"))
        (is (= record (history/read-record (history/store {:root root}) (:id record))))
        (is (= #{(str (:id record) ".edn")} (children root)))))))

(deftest read-bound-is-enforced-even-if-file-grows-after-stat
  (with-directory
    (fn [directory]
      (let [record (history/agent-record (agent-result))
            store (history/store {:root directory :max-record-bytes (byte-count record)})
            original @#'history/bounded-bytes]
        (history/publish! store record)
        (with-redefs [history/bounded-bytes
                      (fn [target limit]
                        (spit (str target) (apply str (repeat (+ limit 10000) "x")))
                        (original target limit))]
          (is (= :record-too-large (:kind (error-data #(history/read-record store (:id record)))))))))))

(deftest failed-native-publication-leaves-no-temporary-or-final-record
  (with-directory
    (fn [directory]
      (let [record (history/agent-record (agent-result)) store (history/store {:root directory})
            observed (atom false)]
        (with-redefs [history/link! (fn [target temporary]
                                     (reset! observed true)
                                     (is (= (t/encode record) (slurp (str temporary) :encoding "UTF-8")))
                                     (is (not (.exists (.toFile target))))
                                     (throw (IOException. "injected native link failure")))]
          (is (thrown? IOException (history/publish! store record))))
        (is @observed)
        (is (= #{} (children directory)))
        (is (nil? (history/read-record store (:id record))))
        (is (= record (history/publish! store record)))))))

(defn query-fixture [n kind status at]
  (let [id (format "00000000-0000-0000-0000-%012d" n)]
    (assoc (if (= kind :agent)
             (history/agent-record (assoc (agent-result (if (odd? n) :claude :codex) status)
                                          :run-id id))
             (history/run-record {:format :clajent/run-v1 :id id :status status
                                  :result {:body "workflow body stays out of summaries"}}))
           :recorded-at at)))

(defn query-records []
  [(query-fixture 1 :agent :completed "2026-10-20T00:00:00.100Z")
   (query-fixture 2 :workflow :failed "2026-10-20T00:00:00.1Z")
   (query-fixture 3 :agent :timed-out "2026-10-20T00:00:01Z")
   (query-fixture 4 :agent :cancelled "2026-10-20T00:00:00Z")])

(defn publish-fixtures! [store records]
  (doseq [record records] (history/publish! store record)))

(deftest query-reopened-mixed-order-and-exact-summaries
  (with-directory
    (fn [directory]
      (let [records (query-records)
            store (history/store {:root directory})]
        (publish-fixtures! store (reverse records))
        (let [{:keys [items next-cursor scanned] :as page}
              (history/query (history/store {:root directory}))]
          (is (= #{:items :next-cursor :scanned} (set (keys page))))
          (is (vector? items))
          (is (= (mapv :id (map records [2 0 1 3])) (mapv :id items)))
          (is (= (mapv :recorded-at (map records [2 0 1 3])) (mapv :recorded-at items)))
          (is (nil? next-cursor))
          (is (= {:entries 4 :records 4 :bytes (reduce + (map byte-count records))} scanned))
          (doseq [item items]
            (is (= (if (= :agent (:kind item))
                     #{:id :kind :status :recorded-at :provider :session}
                     #{:id :kind :status :recorded-at})
                   (set (keys item))))
            (when (= :agent (:kind item))
              (is (= #{:provider :id} (set (keys (:session item)))))))
          (is (= (first records) (history/read-record store (:id (first records)))))))
      (let [root (str directory "/no-session")
            store (history/store {:root root})
            record (history/agent-record (dissoc (agent-result) :session))]
        (history/publish! store record)
        (is (contains? (first (:items (history/query store))) :session))
        (is (nil? (:session (first (:items (history/query store))))))))))

(deftest query-filters-are-conjunctive-and-time-bounds-inclusive
  (with-directory
    (fn [directory]
      (let [store (history/store {:root directory})
            records (query-records)
            ids (fn [filters] (mapv :id (:items (history/query store filters))))
            id #(-> records (nth %) :id)]
        (publish-fixtures! store records)
        (is (= [(id 0) (id 1)] (ids {:since "2026-10-20T00:00:00.100000000Z"
                                     :until "2026-10-20T00:00:00.1Z"})))
        (is (= [(id 1)] (ids {:kind :workflow :status :failed})))
        (is (= [(id 2)] (ids {:kind :agent :provider :claude :status :timed-out})))
        (is (= [(id 2) (id 0)]
               (ids {:session {:provider :claude :id "synthetic-native-session"}})))
        (is (= [(id 3)] (ids {:provider :codex})))
        (doseq [filters [{:session {:provider :claude :id "different-native-id"}}
                         {:provider :codex :session {:provider :claude :id "synthetic-native-session"}}
                         {:kind :workflow :provider :claude}
                         {:kind :workflow :session {:provider :claude :id "synthetic-native-session"}}
                         {:kind :workflow :status :timed-out}]]
          (is (= [] (ids filters)) (pr-str filters)))))))

(deftest query-keyset-pages-roundtrip-and-changing-bounds
  (with-directory
    (fn [directory]
      (let [store (history/store {:root directory}) records (query-records)]
        (publish-fixtures! store records)
        (let [first-page (history/query store {:limit 2})
              cursor (edn/read-string (pr-str (:next-cursor first-page)))
              second-page (history/query (history/store store)
                                         {:limit 1 :max-entries 10000 :max-scan-bytes 67108864
                                          :cursor cursor})
              last-page (history/query store {:limit 100 :max-entries 4
                                             :max-scan-bytes (reduce + (map byte-count records))
                                             :cursor (:next-cursor second-page)})]
          (is (= {:format :clajent.history.cursor/v1 :store store :filters {}
                  :after {:recorded-at "2026-10-20T00:00:00.100Z" :id (:id (first records))}}
                 cursor))
          (is (= [(:id (nth records 1))] (mapv :id (:items second-page))))
          (is (= [(:id (nth records 3))] (mapv :id (:items last-page))))
          (is (nil? (:next-cursor last-page)))
          (is (= (mapv :id (:items (history/query store)))
                 (mapv :id (concat (:items first-page) (:items second-page) (:items last-page)))))
          (is (= (:scanned first-page) (:scanned second-page) (:scanned last-page)))
          (is (nil? (:next-cursor (history/query store {:limit 4})))))
        (let [page (history/query store {:limit 1 :since "2026-10-20T00:00:00.000Z"})
              cursor (:next-cursor page)]
          (is (= {:since "2026-10-20T00:00:00Z"} (:filters cursor)))
          (is (seq (:items (history/query store {:cursor cursor :since "2026-10-20T00:00:00Z"})))))))))

(deftest query-preserves-symlink-parent-root-and-exact-cursor-config
  (let [directory (Files/createTempDirectory "clajent-history-root-"
                                              (make-array FileAttribute 0))
        target (.resolve directory "target/child")
        link (.resolve directory "link")
        root (str link "/../history")
        normalized (str (.normalize (.toPath (io/file root))))
        alias (str (.resolve directory "target/history"))
        store (history/store {:root root :max-record-bytes 65536})]
    (try
      (Files/createDirectories target (make-array FileAttribute 0))
      (Files/createSymbolicLink link target (make-array FileAttribute 0))
      (let [result (run/run! {:name "history-root-fixture"}
                             (fn [ctx]
                               (task/run! ctx {:key :collect} (fn [_] {:saved true}))))
            record (assoc (history/run-record result) :recorded-at "2026-10-20T00:00:02Z")
            other (first (query-records))]
        (is (= :completed (:status result)))
        (is (identical? result (:result record)))
        (is (= root (:root store)))
        (is (distinct? root normalized alias))
        (is (= record (history/publish! store record)))
        (is (= record (history/read-record (history/store store) (:id record))))
        (is (= [(:id record)] (mapv :id (:items (history/query store)))))
        ;; The alias reaches the published record; lexical normalization does not.
        (is (= record (history/read-record (assoc store :root alias) (:id record))))
        (is (nil? (history/read-record (assoc store :root normalized) (:id record))))
        (history/publish! store other)
        (let [first-page (history/query store {:limit 1})
              cursor (edn/read-string (pr-str (:next-cursor first-page)))
              second-page (history/query (history/store store) {:limit 1 :cursor cursor})]
          (is (= store (:store cursor)))
          (is (= [(:id record)] (mapv :id (:items first-page))))
          (is (= [(:id other)] (mapv :id (:items second-page))))
          (is (nil? (:next-cursor second-page)))
          (is (= (:scanned first-page) (:scanned second-page)))
          (is (= 2 (get-in first-page [:scanned :records])))
          ;; Config mismatches fail before enumeration or stat, even for aliases.
          (with-redefs [history/query-entries (fn [& _] (throw (AssertionError. "Unexpected enumeration")))
                        history/attributes (fn [& _] (throw (AssertionError. "Unexpected stat")))]
            (doseq [changed [(assoc store :root normalized)
                             (assoc store :root alias)
                             (assoc store :root (str root "/./"))
                             (update store :max-record-bytes inc)]]
              (is (= :invalid-input
                     (:kind (error-data #(history/query changed {:cursor cursor})))))))))
      (finally
        ;; Files.walk without FOLLOW_LINKS visits the link itself, never its target.
        (with-open [paths (Files/walk directory (make-array FileVisitOption 0))]
          (doseq [path (reverse (vec (iterator-seq (.iterator paths))))]
            (Files/delete path)))))))

(deftest query-new-publication-ahead-of-cursor-is-excluded
  (with-directory
    (fn [directory]
      (let [store (history/store {:root directory}) records (query-records)]
        (publish-fixtures! store records)
        (let [page (history/query store {:limit 2})
              newer (query-fixture 5 :workflow :completed "2026-10-21T00:00:00Z")]
          (history/publish! store newer)
          (is (= (:id newer) (:id (first (:items (history/query store))))))
          (is (= (mapv :id (map records [1 3]))
                 (mapv :id (:items (history/query store {:cursor (:next-cursor page)})))))
          ;; External deletion is visible to the next full scan, not snapshot isolation.
          (Files/delete (.toPath (record-file directory (:id (nth records 1)))))
          (let [remaining (history/query store {:cursor (:next-cursor page)})]
            (is (= [(:id (nth records 3))] (mapv :id (:items remaining))))))))))

(deftest query-default-limit-and-per-record-exact-boundary
  (with-directory
    (fn [directory]
      (let [record (first (query-records)) size (byte-count record)
            store (history/store {:root directory :max-record-bytes size})]
        (history/publish! store record)
        (is (= {:entries 1 :records 1 :bytes size}
               (:scanned (history/query store {:max-entries 1 :max-scan-bytes size}))))
        (is (= :record-too-large
               (:kind (error-data #(history/query (assoc store :max-record-bytes (dec size))))))))
      (let [store (history/store {:root (str directory "/default-limit")})
            records (mapv #(query-fixture % :workflow :completed "2026-10-20T00:00:00Z")
                          (range 1 22))]
        (publish-fixtures! store (reverse records))
        (let [page (history/query store)
              last-page (history/query store {:cursor (:next-cursor page)})]
          (is (= (mapv :id (take 20 records)) (mapv :id (:items page))))
          (is (some? (:next-cursor page)))
          (is (= [(:id (peek records))] (mapv :id (:items last-page))))
          (is (nil? (:next-cursor last-page)))
          (is (= 21 (get-in page [:scanned :records]))))))))

(deftest query-validates-options-and-cursors-before-filesystem-access
  (with-directory
    (fn [directory]
      (let [root (str directory "/absent") store (history/store {:root root})
            cursor {:format :clajent.history.cursor/v1 :store store :filters {}
                    :after {:recorded-at "2026-10-20T00:00:00Z"
                            :id "00000000-0000-0000-0000-000000000001"}}
            bad-options (concat
                          [nil [] {:unknown 1} {:limit 0} {:limit 101} {:limit 1.5}
                           {:max-entries 0} {:max-entries 10001}
                           {:max-scan-bytes 0} {:max-scan-bytes 67108865}
                           {:kind :other} {:status :running} {:provider :other}
                           {:session {:provider :claude :id " "}}
                           {:session {:provider :claude :id "native" :extra true}}
                           {:session {:provider :other :id "native"}}
                           {:session {:provider :claude}}
                           {:session (Object.)} {:since (java.time.Instant/now)}
                           {:since "2026-10-20T00:00:00+00:00"} {:until "yesterday"}
                           {:since "2026-10-21T00:00:00Z" :until "2026-10-20T00:00:00Z"}
                           (with-meta {} {:run (fn [] :bad)})
                           (with-meta {} (with-meta {} {:runtime (Object.)}))
                           {:cursor (with-meta cursor {:run (fn [] :bad)})}]
                          (map #(hash-map % nil) [:limit :max-entries :max-scan-bytes
                                                  :kind :status :provider :session :since :until :cursor])
                          (map #(hash-map :cursor %)
                               [nil {} (assoc cursor :unknown true) (dissoc cursor :after)
                                (assoc cursor :filters {:extra true})
                                (assoc-in cursor [:filters :provider] nil)
                                (assoc-in cursor [:filters :since] "2026-10-20T00:00:00.0Z")
                                (assoc-in cursor [:after :extra] true)
                                (assoc-in cursor [:after :id] (random-uuid))
                                (assoc-in cursor [:after :id] "../bad")
                                (assoc-in cursor [:after :recorded-at] nil)
                                (assoc-in cursor [:after :recorded-at] "2026-10-20T00:00:00.0Z")
                                (assoc-in cursor [:after :recorded-at] "tomorrow")
                                (assoc-in cursor [:store :root] (str root "/./"))
                                (assoc-in cursor [:store :extra] 1)
                                (assoc-in cursor [:store :root] directory)
                                (assoc-in cursor [:store :max-record-bytes] 42)
                                (assoc cursor :filters {:kind :agent})]))]
        ;; Failing here proves invalid requests never even enumerate or stat.
        (with-redefs [history/query-entries (fn [& _] (throw (AssertionError. "Unexpected enumeration")))
                      history/attributes (fn [& _] (throw (AssertionError. "Unexpected stat")))]
          (doseq [options bad-options]
            (is (= :invalid-input (:kind (error-data #(history/query store options)))) (pr-str options)))
          (is (= :unsupported-format
                 (:kind (error-data #(history/query store {:cursor (assoc cursor :format :future/v2)})))))
          (is (= :invalid-input
                 (:kind (error-data #(history/query store {:cursor cursor :kind :agent})))))
          (is (= :invalid-input
                 (:kind (error-data #(history/query (with-meta store {:run (fn [] :bad)}) {}))))))
        (is (= #{} (children directory)))
        (is (= {:items [] :next-cursor nil :scanned {:entries 0 :records 0 :bytes 0}}
               (history/query store {:cursor cursor})))
        (is (not (.exists (io/file root))))))))

(deftest query-entry-budget-counts-all-direct-names-without-recursion
  (with-directory
    (fn [directory]
      (let [store (history/store {:root directory}) record (first (query-records))
            nested (io/file directory "nested")]
        (history/publish! store record)
        (.mkdir nested)
        (spit (io/file nested "unread-broken.edn") "{")
        (write-record! (str nested) (:id record) "{")
        (spit (io/file directory ".history-unfinished.tmp") "temporary")
        (spit (io/file directory "00000000-0000-0000-0000-00000000000A.edn.bak") "{")
        (let [page (history/query store {:limit 1 :max-entries 4})]
          (is (= {:entries 4 :records 1 :bytes (byte-count record)} (:scanned page)))
          (is (= [(:id record)] (mapv :id (:items page))))
          (is (nil? (:next-cursor page))))
        (doseq [options [{:limit 1 :max-entries 3}
                         {:max-entries 3 :provider :codex}]]
          (is (= {:kind :query-budget-exceeded :budget :entries}
                 (error-data #(history/query store options)))))
        ;; Enumeration overflow is detected before reading any canonical candidate.
        (write-record! directory (:id record) "{")
        (is (= :entries (:budget (error-data #(history/query store {:max-entries 3})))))))))

(deftest query-aggregate-budget-uses-actual-source-utf8-bytes
  (with-directory
    (fn [directory]
      (let [store (history/store {:root directory}) records (take 2 (query-records))
            suffix "\n ; trailing λ 🦀 comment\n  "
            extra (alength (.getBytes suffix "UTF-8"))
            total (+ (reduce + (map byte-count records)) extra)]
        (publish-fixtures! store (reverse records))
        (spit (record-file directory (:id (first records))) suffix :append true :encoding "UTF-8")
        (let [page (history/query store {:max-scan-bytes total})]
          (is (= total (get-in page [:scanned :bytes])))
          (is (= 2 (get-in page [:scanned :records]))))
        (doseq [options [{:limit 1} {:provider :codex} {:kind :workflow :status :cancelled}]]
          (let [error (error-data #(history/query store (assoc options :max-scan-bytes (dec total))))]
            (is (= :query-budget-exceeded (:kind error)))
            (is (= :bytes (:budget error)))
            (is (= (:id (second records)) (:id error)))))
        (is (= :record-too-large
               (:kind (error-data #(history/query (assoc store :max-record-bytes 1))))))
        ;; Cursor exclusion also does not hide work or corruption from the scanner.
        (let [cursor (:next-cursor (history/query store {:limit 1}))]
          (is (= :bytes (:budget (error-data #(history/query store {:cursor cursor :max-scan-bytes 1}))))))))))

(deftest query-growing-files-remain-byte-bounded-after-stat
  (with-directory
    (fn [directory]
      (let [record (first (query-records)) size (byte-count record)
            store (history/store {:root directory :max-record-bytes (+ size 20000)})
            original @#'history/bounded-bytes]
        (history/publish! store record)
        (doseq [[budget expected] [[size :query-budget-exceeded]
                                  [67108864 :record-too-large]]]
          (write-record! directory (:id record) (t/encode record))
          (with-redefs [history/bounded-bytes
                        (fn [target limit overflow!]
                          (is (= (min budget (:max-record-bytes store)) limit))
                          (spit (str target) (apply str (repeat (+ size 30000) "x")))
                          (original target limit overflow!))]
            (let [error (error-data #(history/query store {:max-scan-bytes budget}))]
              (is (= expected (:kind error)))
              (is (= (:id record) (:id error)))
              (when (= :query-budget-exceeded expected) (is (= :bytes (:budget error)))))))))))

(deftest query-candidate-error-order-is-independent-of-enumeration
  (with-directory
    (fn [directory]
      (let [[lower higher] (take 2 (query-records))
            store (history/store {:root directory})
            original @#'history/query-entries]
        (write-record! directory (:id higher) "{")
        (write-record! directory (:id lower) (t/encode (assoc lower :format :future/v2)))
        (with-redefs [history/query-entries
                      (fn [root maximum] (vec (reverse (sort (original root maximum)))))]
          (let [error (error-data #(history/query store {:limit 1 :kind :workflow}))]
            (is (= (:id lower) (:id error)))
            (is (= :unsupported-format (:kind error)))))))))

(deftest query-candidate-corruption-is-explicit-even-outside-filters
  (with-directory
    (fn [directory]
      (let [store (history/store {:root directory}) record (first (query-records)) id (:id record)
            cursor {:format :clajent.history.cursor/v1 :store store :filters {:provider :codex}
                    :after {:recorded-at "2000-01-01T00:00:00Z" :id id}}]
        (doseq [[source expected] [["{" nil]
                                    [(t/encode (assoc record :format :future/v2)) :unsupported-format]
                                    [(t/encode (assoc (second (query-records)) :id id
                                                     :result {:format :clajent/run-v2 :id id
                                                              :status :failed})) :unsupported-format]
                                    [(t/encode (assoc-in record [:result :status] :running)) :invalid-input]
                                    [(t/encode (assoc record :id (str (random-uuid)))) :invalid-input]
                                    [(str (t/encode record) "\n{}") :invalid-input]
                                    ["#evil/tag {}" :invalid-input]]]
          (write-record! directory id source)
          (let [error (try (history/query store {:provider :codex :cursor cursor}) nil
                           (catch clojure.lang.ExceptionInfo e e))]
            (is (= id (:id (ex-data error))))
            (is (some? (ex-cause error)))
            (is (string? (:cause-class (ex-data error))))
            (when expected (is (= expected (:kind (ex-data error)))))))
        (Files/write (.toPath (record-file directory id)) (byte-array [(unchecked-byte 0xc3)])
                     (make-array java.nio.file.OpenOption 0))
        (let [error (try (history/query store {:provider :codex}) nil
                         (catch clojure.lang.ExceptionInfo e e))]
          (is (= id (:id (ex-data error))))
          (is (instance? java.nio.charset.CharacterCodingException (ex-cause error))))))))

(deftest query-invalid-paths-missing-candidates-and-io-failures
  (with-directory
    (fn [directory]
      (let [store (history/store {:root directory}) record (first (query-records)) id (:id record)
            target (.toPath (record-file directory id))]
        (Files/createDirectory target (make-array FileAttribute 0))
        (let [error (error-data #(history/query store {:provider :codex}))]
          (is (= :invalid-record-path (:kind error)))
          (is (= id (:id error))))
        (Files/delete target)
        (doseq [link-target [(io/file directory "absent") (io/file directory "ordinary-file")]]
          (when (= "ordinary-file" (.getName link-target)) (spit link-target "{}"))
          (Files/createSymbolicLink target (.toPath link-target) (make-array FileAttribute 0))
          (try (let [error (error-data #(history/query store {:provider :codex}))]
                 (is (= :invalid-record-path (:kind error)))
                 (is (= id (:id error))))
               (finally (Files/delete target))))
        (history/publish! store record)
        (with-redefs [history/bounded-bytes (fn [& _] (throw (IOException. "injected read failure")))]
          (let [error (try (history/query store) nil (catch clojure.lang.ExceptionInfo e e))]
            (is (= id (:id (ex-data error))))
            (is (instance? IOException (ex-cause error)))))
        (let [original @#'history/query-entries]
          (with-redefs [history/query-entries (fn [root maximum]
                                               (let [names (original root maximum)]
                                                 (Files/delete target)
                                                 names))]
            (let [error (error-data #(history/query store))]
              (is (= :missing-record (:kind error)))
              (is (= id (:id error))))))
        (spit (io/file directory "root-file") "not a directory")
        (is (thrown? IOException
                     (history/query (history/store {:root (str directory "/root-file")}))))))))

(deftest query-stack-overflow-retains-candidate-identity-and-cause
  (with-directory
    (fn [directory]
      (let [store (history/store {:root directory})
            record (first (query-records)) id (:id record)
            ;; BB's native image cannot construct this Error reflectively.
            cause (letfn [(overflow [] (overflow))]
                    (try (overflow) (catch StackOverflowError error error)))]
        (history/publish! store record)
        (with-redefs [history/decode (fn [_] (throw cause))]
          (let [error (try (history/query store {:kind :workflow}) nil
                           (catch clojure.lang.ExceptionInfo e e))]
            (is (= id (:id (ex-data error))))
            (is (= "java.lang.StackOverflowError" (:cause-class (ex-data error))))
            (is (identical? cause (ex-cause error)))))
        ;; JVM EDN parsing can overflow here; BB can parse it then reject the schema.
        (write-record! directory id (str (apply str (repeat 15000 "["))
                                        (apply str (repeat 15000 "]"))))
        (let [error (try (history/query store {:provider :codex}) nil
                         (catch clojure.lang.ExceptionInfo e e))]
          (is (= id (:id (ex-data error))))
          (is (some? (ex-cause error)))
          (is (= (.getName (class (ex-cause error))) (:cause-class (ex-data error)))))))))

(deftest query-dangling-final-and-ancestor-roots-are-empty
  (with-directory
    (fn [directory]
      (let [link (.toPath (io/file directory "dangling"))
            missing (.toPath (io/file directory "absent"))
            id (:id (first (query-records)))]
        (Files/createSymbolicLink link missing (make-array FileAttribute 0))
        (try
          (doseq [root [(str link) (str link "/records")]]
            (let [store (history/store {:root root})]
              (is (= {:items [] :next-cursor nil :scanned {:entries 0 :records 0 :bytes 0}}
                     (history/query store)))
              (is (nil? (history/read-record store id)))))
          (is (not (.exists (.toFile missing))))
          ;; Delete the link itself before the generic directory cleanup walks.
          (finally (Files/delete link)))))))

(deftest query-rejects-actual-case-renames-even-with-no-matches
  (with-directory
    (fn [directory]
      (let [store (history/store {:root directory})
            id "abcdefab-cdef-abcd-efab-cdefabcdefab"
            record (history/agent-record (assoc (agent-result) :run-id id))
            canonical (.toPath (record-file directory id))
            intermediate (.toPath (io/file directory "case-rename.tmp"))]
        (doseq [name [(str (str/upper-case id) ".edn") (str id ".EDN")
                     (str id ".EdN") (str "Ab" (subs id 2) ".eDn")]]
          (history/publish! store record)
          (let [renamed (.toPath (io/file directory name))]
            ;; A direct case-only move can be a no-op on a case-insensitive FS.
            (Files/move canonical intermediate (make-array java.nio.file.CopyOption 0))
            (Files/move intermediate renamed (make-array java.nio.file.CopyOption 0))
            (try
              (is (= #{name} (children directory)))
              ;; Exact lookup remains filesystem-dependent and otherwise unchanged.
              (let [exact (history/read-record store id)]
                (is (or (nil? exact) (= record exact))))
              (doseq [options [{} {:kind :workflow} {:provider :codex :max-scan-bytes 1}]]
                (is (= {:kind :invalid-record-name :id id :name name}
                       (error-data #(history/query store options)))))
              (finally (Files/delete renamed)))))))))

(deftest query-name-validation-is-bounded-and-deterministic-before-reads
  (with-directory
    (fn [directory]
      (let [store (history/store {:root directory})
            lower "00000000-0000-0000-0000-00000000000a"
            higher "00000000-0000-0000-0000-00000000000b"
            names [(str higher ".EDN") (str lower ".edN") (str lower ".EDN")]
            expected {:kind :invalid-record-name :id lower :name (str lower ".EDN")}]
        ;; Synthetic enumeration also exercises same-ID spelling ties on any FS.
        (with-redefs [history/query-record (fn [& _] (throw (AssertionError. "Unexpected read")))]
          (doseq [entries [names (reverse names) (sort names)]]
            (with-redefs [history/query-entries (fn [& _] (conj (vec entries) (str lower ".edn")))]
              (is (= expected (error-data #(history/query store {:kind :workflow
                                                                 :max-scan-bytes 1})))))))
        (spit (io/file directory (first names)) "{")
        (spit (io/file directory "unrelated") "{")
        (doseq [options [{:max-entries 1} {:max-entries 1 :max-scan-bytes 1 :kind :workflow}]]
          (is (= {:kind :query-budget-exceeded :budget :entries}
                 (error-data #(history/query store options)))))
        (is (= {:kind :invalid-record-name :id higher :name (first names)}
               (error-data #(history/query store {:max-entries 2}))))))))
