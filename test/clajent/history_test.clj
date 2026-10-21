(ns clajent.history-test
  (:require [clajent.history :as history]
            [clajent.internal.toolkit :as t]
            [clajent.run :as run]
            [clajent.task :as task]
            [clajent.tools-test-support :refer [with-directory error-data]]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]])
  (:import [java.io IOException]
           [java.nio.file Files]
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
