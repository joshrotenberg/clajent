(ns dogfood.reuse-compressed-recall
  "Saved real-zstd/native and invented-Codex proof. Loading is passive."
  (:require [clajent.recall :as recall] [clajent.run :as run] [clajent.task :as task]
            [clajent.history :as history] [clajent.internal.strict-json :as json]
            [clojure.data.json :as writer] [clojure.java.io :as io]
            [clojure.edn :as edn] [clojure.string :as str])
  (:import [java.nio.file Files] [java.nio.file.attribute FileAttribute]
           [java.security MessageDigest]))
(load-file "dogfood/workflows/integrate_pr.clj")
(def source-path *file*)
(defn byte-sha [file]
  (apply str (map #(format "%02x" (bit-and 255 %))
                  (.digest (MessageDigest/getInstance "SHA-256") (Files/readAllBytes (.toPath (io/file file)))))))
(defn -main [input-file]
  (let [{:keys [id attempt-dir selected-file expected-id query zstd-binary lessons skill-paths previous-attempts] :as input}
        (edn/read-string (slurp input-file :encoding "UTF-8"))
        directory (io/file attempt-dir) _ (io/make-parents directory)
        _ (Files/createDirectory (.toPath directory) (make-array FileAttribute 0))
        raw (io/file directory "raw") _ (.mkdirs raw)
        save! dogfood.integrate-pr/save! sha dogfood.integrate-pr/sha
        workflow (slurp source-path :encoding "UTF-8") input-text (slurp input-file :encoding "UTF-8")
        _ (spit (io/file directory "workflow.clj") workflow :encoding "UTF-8")
        _ (spit (io/file raw "inputs.edn") input-text :encoding "UTF-8")
        _ (save! (io/file directory "inputs.edn") {:goal :verify-real-compressed-native-evidence
                                                  :input-sha256 (sha input-text) :raw-ref "raw/inputs.edn"})
        pins (mapv (fn [index path]
                     (let [s (slurp path :encoding "UTF-8") skill (edn/read-string s)
                           context (str (:summary skill) "\n" (pr-str (select-keys skill [:operations :pitfalls])))
                           content (str "raw/skill-" index ".edn") rendered (str "raw/skill-" index "-context.txt")]
                       (spit (io/file directory content) s :encoding "UTF-8")
                       (spit (io/file directory rendered) context :encoding "UTF-8")
                       {:id (:id skill) :version (:version skill) :sha256 (sha s) :content-ref content
                        :rendered-ref rendered :rendered-sha256 (sha context)})) (range) skill-paths)
        selected (mapv (fn [path] (let [s (slurp path :encoding "UTF-8")]
                                   {:path path :sha256 (sha s) :text s})) lessons)
        _ (save! (io/file raw "selected-lessons.edn") selected)
        target (.getCanonicalPath (io/file ".")) before (dogfood.integrate-pr/source! target raw "target-before")
        candidate (dogfood.integrate-pr/fingerprints target)
        manifest {:format :clajent.attempt/v1 :id id :issue 8 :phase :running
                  :started-at (str (java.time.Instant/now)) :target before :library before
                  :runtime (if (System/getProperty "babashka.version") :bb :jvm)
                  :previous-attempts previous-attempts
                  :intent {:goal "Verify real compressed native and invented Codex recall against original records"
                           :workflow-path "workflow.clj" :workflow-sha256 (sha workflow)
                           :inputs-path "raw/inputs.edn" :inputs-sha256 (sha input-text)}
                  :skills pins :selected-lessons (mapv #(dissoc % :text) selected)
                  :outcome {:host :running :provider :not-invoked :acceptance :pending :integration :not-integrated}
                  :bootstrap-gaps [:caller-selected-native-file :host-file-and-manifest-operations :manual-skill-rendering]
                  :lessons ["lessons.md"]}
        _ (save! (io/file directory "attempt.edn") manifest)
        root (run/run! {:name id :journal-dir (.getAbsolutePath (io/file raw "events"))}
               (fn [ctx]
                 (assert (<= (.length (io/file selected-file)) 1048576) "Selected original exceeds proof budget")
                 (let [version (task/process! ctx {:key :zstd-version}
                                 {:argv [zstd-binary "--version"] :cwd target :deadline-ms 5000
                                  :stdout-limit-bytes 4096 :stderr-limit-bytes 4096})
                       _ (save! (io/file raw "zstd-version.edn") version)
                       _ (assert (= :completed (:status version)))
                       original (slurp selected-file :encoding "UTF-8")
                       _ (spit (io/file raw "selected-native.jsonl") original :encoding "UTF-8")
                       invented (str/join "\n" (map writer/write-str
                                  [{"type" "session_meta" "payload" {"id" "invented-compressed-codex"}}
                                   {"type" "response_item" "payload" {"type" "message" "role" "user"
                                     "content" [{"type" "input_text" "text" "parser λ 🦀 compression proof"}]}}]))
                       invented (str invented "\n")
                       codex-original (io/file raw "codex-original.jsonl")
                       _ (spit codex-original invented :encoding "UTF-8")
                       compress! (fn [key from to]
                                   (let [result (task/process! ctx {:key key}
                                                  {:argv [zstd-binary "-q" "-k" "-o" (str to) "--" (str from)]
                                                   :cwd target :deadline-ms 5000 :stdout-limit-bytes 4096 :stderr-limit-bytes 8192})]
                                     (save! (io/file raw (str (name key) ".edn")) result)
                                     (assert (= :completed (:status result)))
                                     (assert (= :completed (get-in result [:cleanup :status])))
                                     to))
                       native-zst (compress! :compress-native selected-file (io/file raw "native.jsonl.zst"))
                       codex-zst (compress! :compress-codex codex-original (io/file raw "codex.jsonl.zst"))
                       native-hash (byte-sha native-zst) codex-hash (byte-sha codex-zst)
                       bounds {:zstd {:binary zstd-binary :deadline-ms 5000 :memory-mib 64}
                               :max-scan-bytes 1048576 :max-file-bytes 1048576
                               :max-expanded-bytes 1048576 :max-expanded-file-bytes 1048576
                               :max-record-bytes 262144 :max-records 100 :max-entries 1 :max-files 1
                               :limit 4 :max-chars 1000}
                       native-config (recall/archive {:roots [{:provider :claude :path (str native-zst)}]})
                       codex-config (recall/archive {:roots [{:provider :codex :path (str codex-zst)}]})
                       memory-proofs (mapv (fn [memory]
                                             (let [result (task/run! ctx {:key (str "memory-" memory)}
                                                            (fn [_] (recall/find-session native-config
                                                                      {:provider :claude :id expected-id}
                                                                      (assoc-in bounds [:zstd :memory-mib] memory))))]
                                               (save! (io/file raw (str "memory-" memory ".edn")) result)
                                               (assert (= :found (:state result)))
                                               memory)) [1 128 1024])
                       lookup (task/run! ctx {:key :lookup-native}
                                (fn [_] (recall/find-session native-config {:provider :claude :id expected-id} bounds)))
                       _ (save! (io/file raw "lookup.edn") lookup) _ (assert (= :found (:state lookup)))
                       hits (task/run! ctx {:key :search-native} (fn [_] (recall/search native-config query bounds)))
                       _ (save! (io/file raw "native-search.edn") hits) _ (assert (:complete? hits))
                       hit (first (:items hits)) _ (assert (= expected-id (get-in hit [:session :id])))
                       window (task/run! ctx {:key :native-transcript}
                                (fn [_] (recall/transcript native-config (:session hit) (assoc bounds :limit 1))))
                       _ (save! (io/file raw "native-transcript.edn") window) _ (assert (:complete? window))
                       record (json/read-document (nth (str/split-lines original) (dec (get-in hit [:source :line]))))
                       _ (assert (str/includes? (get-in record ["message" "content"]) (:text hit)))
                       _ (assert (= expected-id (get record "sessionId")))
                       codex-hits (task/run! ctx {:key :search-invented-codex}
                                    (fn [_] (recall/search codex-config "λ 🦀" bounds)))
                       _ (save! (io/file raw "codex-search.edn") codex-hits) _ (assert (:complete? codex-hits))
                       codex-hit (first (:items codex-hits))
                       _ (assert (= "invented-compressed-codex" (get-in codex-hit [:session :id])))
                       codex-record (json/read-document (second (str/split-lines invented)))
                       _ (assert (str/includes? (get-in codex-record ["payload" "content" 0 "text"]) (:text codex-hit)))
                       limited (task/run! ctx {:key :expanded-prefix-budget}
                                 (fn [_] (recall/search native-config query (assoc bounds :max-expanded-file-bytes 128))))
                       _ (save! (io/file raw "limited.edn") limited)
                       _ (assert (false? (:complete? limited)))
                       _ (assert (<= (get-in limited [:scanned :expanded-bytes]) 128))
                       broken (io/file raw "truncated.jsonl.zst") bytes (Files/readAllBytes (.toPath native-zst))
                       _ (with-open [out (io/output-stream broken)] (.write out bytes 0 (quot (alength bytes) 2)))
                       corrupt (task/run! ctx {:key :truncated-native-frame}
                                 (fn [_] (recall/sessions {:roots [{:provider :claude :path (str broken)}]} bounds)))
                       _ (save! (io/file raw "truncated.edn") corrupt)
                       _ (assert (false? (:complete? corrupt)))
                       _ (assert (get-in corrupt [:diagnostic-counts :decompression-failed]))
                       _ (assert (= original (slurp selected-file :encoding "UTF-8")))
                       _ (assert (= native-hash (byte-sha native-zst)))
                       _ (assert (= codex-hash (byte-sha codex-zst)))
                       _ (assert (= candidate (dogfood.integrate-pr/fingerprints target)))]
                   {:state :compressed-native-evidence-verified :exact-session-identity? true
                    :excerpt-in-original-record? true :invented-codex-verified? true
                    :expanded-prefix-budget-verified? true :truncated-frame-diagnosed? true
                    :memory-mib-verified memory-proofs
                    :original-unchanged? true :compressed-archives-unchanged? true :candidate-unchanged? true
                    :original-sha256 (sha original) :compressed-sha256 native-hash :query-sha256 (sha query)
                    :excerpt-sha256 (sha (:text hit)) :line (get-in hit [:source :line]) :item (get-in hit [:source :item])
                    :native-scanned (:scanned hits) :codex-scanned (:scanned codex-hits)
                    :zstd-version (str/trim (str (get-in version [:stdout :text]) (get-in version [:stderr :text])))})))
        _ (save! (io/file raw "root.edn") root)
        store (history/store {:root (.getAbsolutePath (io/file raw "history"))})
        record (history/run-record root) _ (history/publish! store record)
        _ (assert (= record (history/read-record store (:id record))))
        _ (save! (io/file directory "checks.edn") {:status (:status root) :value (:value root) :error (:error root)})
        _ (save! (io/file directory "attempt.edn")
                 (assoc manifest :phase :settled :finished-at (str (java.time.Instant/now))
                        :history {:id (:id record) :round-trip? true}
                        :outcome {:host (:status root) :provider :not-invoked :acceptance :pending :integration :not-integrated}))]
    (prn {:attempt id :host (:status root) :runtime (:runtime manifest)})
    (assert (= :completed (:status root)) "Compressed evidence failed; preserve before follow-up")))
