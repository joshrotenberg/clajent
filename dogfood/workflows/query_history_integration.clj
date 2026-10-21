(ns dogfood.query-history-integration
  "Caller-owned query acceptance over actual saved attempts. Loading is passive."
  (:require [clajent.history :as history]
            [clajent.git :as git]
            [clajent.run :as run]
            [clajent.task :as task]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.java.shell :as shell])
  (:import [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]
           [java.security MessageDigest]
           [java.time Instant]))

(def source-path *file*)
(def prior-attempts
  ["001-implement" "002-integration" "003-review" "004-roundtrip-reproduction"
   "004b-jvm-roundtrip" "005-repair-roundtrip" "006-roundtrip-validation"
   "007-final-review" "008-query-implement" "008b-root-probe"
   "008b-jvm-root-probe" "008c-root-repair" "008d-root-validation"
   "008d-jvm-root-validation" "009-query-acceptance" "010-query-review"
   "011-review-reproduction" "011b-case-reproduction" "012-review-repair" "013-review-validation"])
(defn encode [value]
  (binding [*print-length* nil *print-level* nil *print-meta* false] (pr-str value)))
(defn sha [text]
  (apply str (map #(format "%02x" (bit-and 255 %))
                  (.digest (MessageDigest/getInstance "SHA-256") (.getBytes ^String text "UTF-8")))))
(defn save! [file value]
  (io/make-parents file)
  (spit file (str (encode value) "\n") :encoding "UTF-8"))
(defn read! [file] (edn/read-string {:readers {}} (slurp file :encoding "UTF-8")))
(defn ensure! [condition message]
  (when-not condition (throw (ex-info message {}))))
(defn declared-record! [config id]
  (when id
    (or (history/read-record config id)
        (throw (ex-info "Declared history evidence is missing"
                        {:kind :missing-history-evidence :id id})))))
(defn all-pages [query config options]
  (loop [cursor nil items [] pages 0]
    (ensure! (< pages 100) "Pagination failed to terminate")
    (let [page (query config (cond-> options cursor (assoc :cursor cursor)))
          items (into items (:items page))]
      (if-let [cursor (:next-cursor page)]
        (recur (edn/read-string (encode cursor)) items (inc pages))
        items))))

(defn -main [attempt-dir]
  (let [query (requiring-resolve 'clajent.history/query)
        directory (io/file attempt-dir)
        _ (io/make-parents directory)
        _ (Files/createDirectory (.toPath directory) (make-array FileAttribute 0))
        raw (io/file directory "raw")
        _ (.mkdirs raw)
        source (slurp source-path :encoding "UTF-8")
        _ (spit (io/file directory "workflow.clj") source :encoding "UTF-8")
        skill-text (slurp "dogfood/skills/clajent/history.edn" :encoding "UTF-8")
        skill (edn/read-string skill-text)
        _ (spit (io/file raw "skill.edn") skill-text :encoding "UTF-8")
        rendered (str (:summary skill) "\n"
                      (encode (select-keys skill [:operations :pitfalls])) "\n")
        _ (spit (io/file raw "skill-context.txt") rendered :encoding "UTF-8")
        selected-lessons ["dogfood/attempts/005/015-final-query-review/lessons.md"
                          "dogfood/attempts/014/001-reconcile/lessons.md"]
        lesson-facts (mapv (fn [path] {:path path :sha256 (sha (slurp path :encoding "UTF-8"))
                                     :content (slurp path :encoding "UTF-8")}) selected-lessons)
        _ (save! (io/file raw "selected-lessons.edn") lesson-facts)
        config (history/store {:root (.getAbsolutePath (io/file raw "reused-history"))
                               :max-record-bytes 16777216})
        input {:previous-attempts prior-attempts :limit 3
               :selected-lessons (mapv #(dissoc % :content) lesson-facts)
               :skill {:id (:id skill) :version (:version skill) :sha256 (sha skill-text)}}
        _ (save! (io/file directory "inputs.edn") input)
        revision (git/resolve-commit (.getCanonicalPath (io/file ".")) "HEAD")
        source-hash (sha (slurp "src/clajent/history.clj" :encoding "UTF-8"))
        started (str (Instant/now))
        source-modes (atom {})
        root
        (run/run!
         {:name (str "014-" (.getName directory)) :input input
          :journal-dir (.getAbsolutePath (io/file raw "events"))}
         (fn [ctx]
           (let [missing-evidence
                 (task/run! ctx {:key :missing-declared-envelope}
                   (fn [_]
                     (let [id "ffffffff-ffff-ffff-ffff-ffffffffffff"
                           missing (history/store {:root (.getAbsolutePath (io/file raw "absent-original"))})
                           error (try (declared-record! missing id) nil
                                      (catch Exception error error))]
                       (ensure! (= :missing-history-evidence (:kind (ex-data error)))
                                "A declared missing envelope must fail, never regenerate")
                       (ensure! (not (.exists (io/file (:root missing))))
                                "Missing-envelope validation created storage")
                       {:missing-declared-history-rejected? true :zero-creation? true})))
                 records
                 (task/run!
                  ctx {:key :import-prior-results}
                  (fn [_]
                    (vec
                     (mapcat
                      (fn [attempt]
                        (let [prior (io/file "dogfood/attempts/005" attempt)
                              manifest (read! (io/file prior "attempt.edn"))
                              result (read! (io/file prior "raw/root.edn"))
                              original (when-let [id (get-in manifest [:history :id])]
                                         (declared-record!
                                          (history/store (cond-> {:root (.getAbsolutePath (io/file prior "raw/history"))}
                                                           (get-in manifest [:history :max-record-bytes])
                                                           (assoc :max-record-bytes (get-in manifest [:history :max-record-bytes])))) id))
                              envelopes (cond-> [(or original (history/run-record result))]
                                          (and (= :completed (get-in manifest [:outcome :provider]))
                                               (.isFile (io/file prior "raw/provider.edn")))
                                          (conj (history/agent-record (read! (io/file prior "raw/provider.edn")))))]
                          (let [mode (if original :original-envelope :new-envelope-from-root)]
                            (swap! source-modes update mode (fnil inc 0))
                            (save! (io/file raw "imports" (str attempt ".edn"))
                                   {:attempt attempt :workflow-mode mode
                                    :id (:id (first envelopes))
                                    :recorded-at (:recorded-at (first envelopes))}))
                          (doseq [record envelopes]
                            (history/publish! config record)
                            (ensure! (= record (history/read-record config (:id record)))
                                     "Imported result changed during persistence"))
                          envelopes)) prior-attempts))))
                 expected (vec (sort (fn [a b]
                                       (let [time-order (.compareTo (Instant/parse (:recorded-at b))
                                                                    (Instant/parse (:recorded-at a)))]
                                         (if (zero? time-order) (compare (:id a) (:id b)) time-order))) records))
                 total-bytes (reduce + (map #(.length %) (.listFiles (io/file (:root config)))))
                 baseline
                 (task/run!
                  ctx {:key :paginate-and-filter}
                  (fn [_]
                    (let [page (query config {:limit 3})
                          items (all-pages query (history/store config) {:limit 3})]
                      (ensure! (= (mapv :id expected) (mapv :id items)) "Query order/pagination lost saved history")
                      (ensure! (every? #(not (contains? % :result)) items) "Summary exposed full result")
                      (ensure! (= {:entries (count records) :records (count records) :bytes total-bytes}
                                  (:scanned page)) "Query accounting differs from actual files")
                      (doseq [provider [:claude :codex]]
                        (ensure! (= (set (map :id (filter #(= provider (get-in % [:result :provider])) records)))
                                    (set (map :id (:items (query config {:provider provider :limit 100})))) )
                                 "Provider filter differs from actual saved sources"))
                      (let [agent (first (filter #(get-in % [:result :session]) records))
                            session (select-keys (get-in agent [:result :session]) [:provider :id])
                            matches (:items (query config {:session session :limit 100}))]
                        (ensure! (and (seq matches) (every? #(= session (:session %)) matches))
                                 "Native conversation identity filter failed"))
                      (let [at (:recorded-at (first records))]
                        (ensure! (= (set (map :id (filter #(= (Instant/parse at) (Instant/parse (:recorded-at %))) records)))
                                    (set (map :id (:items (query config {:since at :until at :limit 100})))) )
                                 "Inclusive instant range failed"))
                      (save! (io/file raw "first-page.edn") page)
                      {:records (count records) :pages (long (Math/ceil (/ (count records) 3.0)))
                       :bytes total-bytes :cursor (:next-cursor page)})))
                 bounds
                 (task/run!
                  ctx {:key :bounds-and-corruption}
                  (fn [_]
                    (let [reject (fn [store options kind budget]
                                   (let [error (try (query store options) nil (catch Exception e e))]
                                     (ensure! (and error (= kind (:kind (ex-data error)))
                                                   (or (nil? budget) (= budget (:budget (ex-data error)))))
                                              "Expected explicit whole-query failure")
                                     (select-keys (ex-data error) [:kind :budget])))
                          _ (ensure! (= (count records) (count (:items (query config {:limit 100 :max-scan-bytes total-bytes}))))
                                     "Exact aggregate byte boundary failed")
                          bytes (reject config {:kind :workflow :status :timed-out :max-scan-bytes (dec total-bytes)}
                                        :query-budget-exceeded :bytes)
                          _ (spit (io/file (:root config) "unrelated.tmp") "ignored")
                          entries (reject config {:limit 1 :max-entries (count records)} :query-budget-exceeded :entries)
                          _ (Files/delete (.toPath (io/file (:root config) "unrelated.tmp")))
                          bad-config (history/store {:root (.getAbsolutePath (io/file raw "bad-history"))})
                          valid (first records)
                          bad-id "ffffffff-ffff-ffff-ffff-ffffffffffff"
                          _ (history/publish! bad-config valid)
                          _ (spit (io/file (:root bad-config) (str bad-id ".edn")) "{:broken")
                          error (try (query bad-config {:kind :agent :provider :claude :status :timed-out}) nil
                                     (catch Exception e e))]
                      (ensure! (= bad-id (:id (ex-data error))) "Corruption outside filters was hidden or lost identity")
                      {:exact-byte-boundary? true :nonmatches-enforce-budget? true
                       :bytes bytes :entries entries :corruption-outside-filter? true})))
                 processes
                 (task/run!
                  ctx {:key :fresh-process-cursor}
                  (fn [_]
                    (let [options {:limit 2 :cursor (:cursor baseline)}
                          expected (query config options)
                          expression (str "(require '[clajent.history :as h]) (prn (h/query "
                                          (encode config) " " (encode options) "))")]
                      (doseq [argv [["bb" "-e" expression]
                                    ["clojure" "-Srepro" "-M:repl" "-e" expression]]]
                        (let [receipt (apply shell/sh argv)]
                          (save! (io/file raw (str (first argv) "-reader.edn")) receipt)
                          (ensure! (= 0 (:exit receipt)) "Fresh reader process failed")
                          (ensure! (= expected (edn/read-string (:out receipt))) "Cursor changed across process/runtime")))
                      {:bb? true :jvm? true :same-page? true})))
                 concurrent
                 (task/run!
                  ctx {:key :new-record-ahead-of-cursor}
                  (fn [_]
                    (let [cursor (:cursor baseline)
                          later (history/run-record (run/run! {:name "query-newer-publication"} (fn [_] {:test true})))
                          later (assoc later :recorded-at "2050-01-01T00:00:00Z")
                          _ (history/publish! config later)
                          rest-page (query config {:limit 100 :cursor cursor})]
                      (ensure! (= (mapv :id (drop 3 expected)) (mapv :id (:items rest-page)))
                               "Publication ahead of cursor duplicated or displaced continuation")
                      (ensure! (= (:id later) (:id (first (:items (query config {:limit 1})))))
                               "Fresh query did not see newer publication")
                      {:ahead-excluded-from-continuation? true :fresh-query-sees-new-record? true})))]
             {:imported {:workflows (count (filter #(= :workflow (:kind %)) records))
                         :agents (count (filter #(= :agent (:kind %)) records))}
              :workflow-envelope-sources @source-modes :missing-evidence missing-evidence
              :baseline (dissoc baseline :cursor) :bounds bounds :processes processes :concurrent concurrent})))
        _ (save! (io/file raw "root.edn") root)
        _ (when (= :completed (:status root))
            (let [own-store (history/store {:root (.getAbsolutePath (io/file raw "history"))
                                            :max-record-bytes 16777216})
                  record (history/run-record root)]
              (history/publish! own-store record)
              (ensure! (= record (history/read-record own-store (:id record))) "Acceptance workflow did not preserve itself")))
        receipt {:format :clajent.query-evidence/v1 :host (:status root)
                 :candidate {:revision revision :source-sha256 source-hash}
                 :checks (:value root)}
        manifest {:format :clajent.attempt/v1 :id (str "014-" (.getName directory)) :issue 5
                  :phase :settled :started-at started :finished-at (str (Instant/now))
                  :previous-attempts (mapv #(str "005/" %) prior-attempts)
                  :intent {:goal "Independently query preserved real attempts on BB and JVM"
                           :workflow-path "workflow.clj" :workflow-sha256 (sha source)
                           :inputs-path "inputs.edn" :inputs-sha256 (sha (slurp (io/file directory "inputs.edn")))}
                  :skills [{:id (:id skill) :version (:version skill) :sha256 (sha skill-text)
                            :content-ref "raw/skill.edn" :selection :caller-read-guidance
                            :rendered-ref "raw/skill-context.txt" :rendered-sha256 (sha rendered)}]
                  :target {:revision revision :dirty? true :source-sha256 source-hash}
                  :library {:root (.getCanonicalPath (io/file ".")) :revision revision
                            :source-sha256 source-hash :execution :target-source}
                  :outcome {:host (:status root) :provider :not-invoked
                            :verification (if (= :completed (:status root)) :checks-passed :checks-failed)
                            :acceptance :pending :integration :not-integrated}
                  :history (when (= :completed (:status root))
                             {:id (:id root) :round-trip? true :max-record-bytes 16777216})
                  :checks [receipt] :lessons ["lessons.md"]
                  :artifacts {:raw "raw/" :root "raw/root.edn"}
                  :bootstrap-gaps [:host-file-and-command-operations :manual-skill-selection]}]
    (save! (io/file directory "checks.edn") receipt)
    (save! (io/file directory "attempt.edn") manifest)
    (prn receipt)
    (ensure! (= :completed (:status root)) "Query acceptance failed; preserve raw workflow/error before follow-up")))
