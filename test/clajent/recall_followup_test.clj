(ns clajent.recall-followup-test
  (:require [clajent.recall :as recall] [clajent.proc :as proc]
            [clajent.recall-test :as fixture]
            [clajent.tools-test-support :refer [with-directory write! error-data]]
            [clojure.java.io :as io] [clojure.data.json :as json]
            [clojure.string :as str] [clojure.test :refer [deftest is]]))

(defn archive [provider root] {:roots [{:provider provider :path root}]})
(defn decoder! [root]
  (let [file (io/file (write! root "decoder" (slurp "test/fixtures/recall_decoder.py" :encoding "UTF-8")))]
    (.setExecutable file true)
    {:binary (.getAbsolutePath file)}))
(defn compressed! [root name spec] (write! root name (json/write-str spec)))
(defn opts [tool] {:zstd tool})

(deftest unrelated-subagents-ancestor-does-not-create-child-identity-or-lineage
  (with-directory
    (fn [root]
      (let [selected (str root "/subagents/claude-projects")
            _ (fixture/put! selected "project/a.jsonl" [(fixture/claude "ordinary" "hello")])
            result (recall/sessions (archive :claude selected))
            session (first (:items result))]
        (is (= "ordinary" (:id session)))
        (is (false? (:subagent? session)))
        (is (nil? (:parent session)))))))

(deftest exact-file-child-refines-early-conversation-id-from-native-markers
  (with-directory
    (fn [root]
      (let [file (fixture/put! root "child.jsonl"
                   [{"type" "queue-operation" "sessionId" "parent"}
                    (assoc (fixture/claude "parent" "child") "agentId" "child" "isSidechain" true)])
            config (archive :claude file)
            found (recall/find-session config {:provider :claude :id "child"})
            session (first (:items found))]
        (is (= :found (:state found)))
        (is (= {:id "parent" :basis :native-session-id} (:parent session)))
        (is (not (:identity-conflict? session)))
        (is (:subagent? session))))))

(deftest nested-nontext-parts-retain-text-and-count-omissions
  (with-directory
    (fn [root]
      (let [record {"type" "user" "sessionId" "a" "message" {"content"
                     [{"type" "tool_result" "content" [{"type" "text" "text" "known λ"}
                                                        {"type" "image" "source" {"data" "invented"}}
                                                        ["nested"]
                                                        {"type" "future" "text" "future text"}]}]}}
            file (fixture/put! root "a.jsonl" [record])
            result (recall/transcript (archive :claude file) {:provider :claude :root file :path file :id "a"})]
        (is (:complete? result))
        (is (= "known λ\nfuture text" (get-in result [:items 0 :text])))
        (is (= 3 (get-in result [:diagnostic-counts :unknown-record])))
        (is (= 1 (get-in result [:items 0 :source :line])))))))

(deftest compressed-records-roundtrip-for-both-providers-with-literal-paths
  (doseq [provider [:claude :codex]]
    (with-directory
      (fn [root]
        (let [tool (decoder! root)
              records (if (= provider :claude) [(fixture/claude "a" "parser λ 🦀 tests")] (fixture/codex "a"))
              file (compressed! root "-archive with space.jsonl.zst" {:text (fixture/jsonl records)})
              original (slurp file)
              config (archive provider file)
              found (recall/find-session config {:provider provider :id "a"} (opts tool))
              hits (recall/search config "λ 🦀" (opts tool))
              ref (:session (first (:items hits)))
              window (recall/transcript config ref (opts tool))]
          (is (= :found (:state found)))
          (is (:complete? hits))
          (is (= 1 (count (:items hits))))
          (is (= "a" (:id ref)))
          (is (:complete? window))
          (is (= 1 (get-in hits [:scanned :decompressions])))
          (is (= (.length (io/file file)) (get-in hits [:scanned :compressed-bytes-admitted])))
          (is (= (count (.getBytes (fixture/jsonl records) "UTF-8")) (get-in hits [:scanned :expanded-bytes])))
          (is (= original (slurp file))))))))

(deftest compressed-dependency-is-opt-in-and-missing-tool-is-visible
  (with-directory
    (fn [root]
      (let [file (compressed! root "a.jsonl.zst" {:text (fixture/jsonl [(fixture/claude "a" "hello")])})
            config (archive :claude file) calls (atom 0)
            disabled (with-redefs [proc/run! (fn [_] (swap! calls inc) (throw (Exception. "unexpected")))]
                       (recall/sessions config))
            missing (recall/sessions config (opts {:binary (str root "/missing")}))]
        (is (= 0 @calls))
        (is (= 1 (get-in disabled [:diagnostic-counts :compressed-unsupported])))
        (is (false? (:complete? missing)))
        (is (= 1 (get-in missing [:diagnostic-counts :decompressor-unavailable])))
        (is (= :failed (get-in missing [:items 0 :decompression :status])))))))

(deftest compression-input-admission-does-not-launch-or-read-oversized-source
  (with-directory
    (fn [root]
      (let [tool (decoder! root) file (compressed! root "a.jsonl.zst" {:text "anything"}) calls (atom 0)
            result (with-redefs [proc/run! (fn [_] (swap! calls inc) (throw (Exception. "unexpected")))]
                     (recall/sessions (archive :codex file) (assoc (opts tool) :max-file-bytes 1)))]
        (is (= 0 @calls))
        (is (false? (:complete? result)))
        (is (= 0 (get-in result [:scanned :bytes])))
        (is (= 0 (get-in result [:scanned :decompressions])))
        (is (= 1 (get-in result [:diagnostic-counts :file-byte-budget])))))))

(deftest expanded-retention-and-command-count-have-independent-budgets
  (with-directory
    (fn [root]
      (let [tool (decoder! root) selected (str root "/archives")
            _ (compressed! selected "a.jsonl.zst" {:text (fixture/jsonl [(fixture/claude "a" "known")]) :repeat 100})
            _ (compressed! selected "b.jsonl.zst" {:text (fixture/jsonl [(fixture/claude "b" "known")])})
            config (archive :claude selected)
            result (recall/sessions config (assoc (opts tool) :max-expanded-bytes 200 :max-expanded-file-bytes 100))
            count-limited (recall/sessions config (assoc (opts tool) :max-decompressions 1))]
        (is (<= (get-in result [:scanned :expanded-bytes]) 200))
        (is (> (get-in result [:scanned :expanded-bytes-seen]) 200))
        (is (false? (:complete? result)))
        (is (= 1 (get-in count-limited [:scanned :decompressions])))
        (is (= 1 (get-in count-limited [:diagnostic-counts :decompression-budget])))))))

(deftest corrupt-and-deadline-results-retain-partial-evidence-without-false-success
  (with-directory
    (fn [root]
      (let [tool (decoder! root) good (fixture/jsonl [(fixture/claude "a" "known")])
            bad (compressed! root "bad.jsonl.zst" {:text good :exit 3 :stderr_repeat 2000})
            sleepy (compressed! root "sleep.jsonl.zst" {:text good :sleep 5})
            failed (recall/search (archive :claude bad) "known" (opts tool))
            failed-sessions (recall/sessions (archive :claude bad) (opts tool))
            timed (recall/sessions (archive :claude sleepy) (opts (assoc tool :deadline-ms 50)))]
        (is (= 1 (count (:items failed))))
        (is (false? (:complete? failed)))
        (is (= 1 (get-in failed [:diagnostic-counts :decompression-failed])))
        (is (false? (:complete? timed)))
        (is (= 1 (get-in timed [:diagnostic-counts :decompression-deadline])))
        (is (= 8192 (get-in failed-sessions [:items 0 :decompression :stderr :bytes-retained])))
        (is (true? (get-in failed-sessions [:items 0 :decompression :stderr :truncated?])))
        (is (= 1 (get-in failed [:diagnostic-counts :decompression-stderr-truncated])))))))

(deftest invalid-decoder-utf8-is-visible-and-never-reencoded-as-original-data
  (with-directory
    (fn [root]
      (let [tool (decoder! root)
            file (compressed! root "bad.jsonl.zst" {:text (fixture/jsonl [(fixture/claude "a" "known")]) :invalid_utf8 true})
            result (recall/search (archive :claude file) "known" (opts tool))]
        (is (empty? (:items result)))
        (is (false? (:complete? result)))
        (is (= 1 (get-in result [:diagnostic-counts :decompression-encoding-error])))))))

(deftest compression-options-reject-invalid-passive-intent
  (with-directory
    (fn [root]
      (let [config (archive :codex root)]
        (doseq [bad [{:zstd {}} {:zstd {:binary "zstd"}} {:zstd {:binary "/invented/zstd" :deadline-ms 0}}
                     {:zstd {:binary "/invented/zstd" :memory-mib 0}} {:max-expanded-bytes 0}
                     {:max-decompressions 0} {:max-expanded-file-bytes 16777217}]]
          (is (= :invalid-input (:kind (error-data #(recall/sessions config bad))))))))))

(deftest simple-fold-width-is-checked-per-code-point-without-an-untested-fallback
  (is (nil? (ns-resolve 'clajent.recall 'original-index)))
  (doseq [[input mapped] [["A" 129408] ["🦀" 65]]]
    (let [error (with-redefs-fn {#'clajent.recall/fold-point (constantly mapped)}
                  #(error-data (fn [] (recall/query-terms input))))]
      (is (= :unsupported-case-fold (:kind error))))))

(deftest codex-nested-message-and-reasoning-unknowns-are-counted
  (with-directory
    (fn [root]
      (let [records [{"type" "session_meta" "payload" {"id" "a"}}
                     {"type" "response_item" "payload" {"type" "message" "role" "assistant"
                       "content" [{"type" "output_text" "text" "known"} {"type" "image"} 7]}}
                     {"type" "response_item" "payload" {"type" "reasoning" "summary"
                       [{"type" "summary_text" "text" "reason"} {"type" "future"}]}}]
            file (fixture/put! root "a.jsonl" records)
            result (recall/transcript (archive :codex file) {:provider :codex :root file :path file :id "a"})]
        (is (= ["known" "reason"] (mapv :text (:items result))))
        (is (= 3 (get-in result [:diagnostic-counts :unknown-record])))
        (is (:complete? result))
        (is (not-any? #(or (contains? % :clajent.internal.recall-projection/unknown)
                              (contains? % :clajent.internal.recall-projection/omit?))
                         (:items result)))))))

(deftest uncertain-decompressor-cleanup-blocks-further-native-launches
  (with-directory
    (fn [root]
      (let [tool (decoder! root) selected (str root "/archives")
            _ (compressed! selected "a.jsonl.zst" {:text "unused"})
            _ (compressed! selected "b.jsonl.zst" {:text "unused"}) calls (atom 0)
            capture {:text "" :bytes-retained 0 :bytes-seen 0 :eof? true :decode-loss? false :truncated? false}
            result (with-redefs [proc/run! (fn [_] (swap! calls inc)
                                           {:status :failed :error {:kind :cleanup}
                                            :process {:alive? true} :cleanup {:status :failed}
                                            :stdout capture :stderr capture})]
                     (recall/sessions (archive :claude selected) (opts tool)))]
        (is (= 1 @calls))
        (is (get-in result [:scanned :decompression-blocked?]))
        (is (= 1 (get-in result [:diagnostic-counts :decompression-cleanup-blocked])))
        (is (false? (:complete? result)))))))

(deftest compressed-source-change-is-visible-after-native-reading
  (with-directory
    (fn [root]
      (let [tool (decoder! root) file (compressed! root "a.jsonl.zst" {:text (fixture/jsonl [(fixture/claude "a" "known")])})
            original proc/run!
            result (with-redefs [proc/run! (fn [request]
                                           (let [value (original request)] (spit file " " :append true) value))]
                     (recall/search (archive :claude file) "known" (opts tool)))]
        (is (= 1 (count (:items result))))
        (is (false? (:complete? result)))
        (is (= 1 (get-in result [:diagnostic-counts :archive-changed])))))))

(deftest mixed-inline-claude-sidechain-keeps-root-visible-and-does-not-rewrite-identity
  (with-directory
    (fn [root]
      (let [file (fixture/put! root "mixed.jsonl"
                   [(fixture/claude "root" "root work")
                    (assoc (fixture/claude "root" "child work") "isSidechain" true "agentId" "child")])
            config (archive :claude file) listed (recall/sessions config)
            found (recall/find-session config {:provider :claude :id "root"})
            window (recall/transcript config {:provider :claude :root file :path file :id "root"})]
        (is (= "root" (get-in listed [:items 0 :id])))
        (is (false? (get-in listed [:items 0 :subagent?])))
        (is (= 1 (get-in listed [:diagnostic-counts :mixed-sidechain-records])))
        (is (false? (:complete? listed)))
        (is (= :inconclusive (:state found)))
        (is (= ["root work"] (mapv :text (:items window))))))))

(deftest wholly-unknown-nested-content-counts-without-empty-transcript-items
  (with-directory
    (fn [root]
      (let [file (fixture/put! root "image.jsonl"
                   [{"type" "user" "sessionId" "a" "message" {"content"
                     [{"type" "tool_result" "content" [{"type" "image"}]}]}}])
            result (recall/transcript (archive :claude file) {:provider :claude :root file :path file :id "a"})]
        (is (empty? (:items result)))
        (is (= 1 (get-in result [:diagnostic-counts :unknown-record])))
        (is (nil? (get-in result [:diagnostic-counts :unsupported-content])))
        (is (:complete? result))))))

(deftest equal-expanded-budgets-name-the-file-cap-consistently
  (with-directory
    (fn [root]
      (let [tool (decoder! root)
            file (compressed! root "a.jsonl.zst" {:text (fixture/jsonl [(fixture/claude "a" "known")]) :repeat 100})
            result (recall/sessions (archive :claude file)
                     (assoc (opts tool) :max-expanded-file-bytes 100 :max-expanded-bytes 100))]
        (is (= 1 (get-in result [:diagnostic-counts :expanded-file-byte-budget])))
        (is (nil? (get-in result [:diagnostic-counts :expanded-scan-byte-budget])))))))

(deftest unknown-capture-accounting-keeps-the-reserved-budget
  (with-directory
    (fn [root]
      (let [tool (decoder! root) selected (str root "/archives")
            _ (compressed! selected "a.jsonl.zst" {:text "unused"})
            _ (compressed! selected "b.jsonl.zst" {:text "unused"}) calls (atom 0)
            result (with-redefs [proc/run! (fn [_] (swap! calls inc)
                                           {:status :completed :process {:alive? false :exit-code 0}
                                            :cleanup {:status :completed}
                                            :stdout {:text "" :decode-loss? false :eof? true}})]
                     (recall/sessions (archive :claude selected)
                       (assoc (opts tool) :max-expanded-file-bytes 100 :max-expanded-bytes 100)))]
        (is (= 1 @calls))
        (is (= 100 (get-in result [:scanned :expanded-bytes])))
        (is (get-in result [:scanned :expanded-accounting-unknown?]))
        (is (= {:decompression-accounting-unknown 1 :expanded-scan-byte-budget 1} (:diagnostic-counts result)))
        (is (false? (:complete? result)))))))

(deftest thrown-process-call-blocks-later-decompression-and-keeps-reservation
  (with-directory
    (fn [root]
      (let [tool (decoder! root) selected (str root "/archives")
            _ (compressed! selected "a.jsonl.zst" {:text "unused"})
            _ (compressed! selected "b.jsonl.zst" {:text "unused"}) calls (atom 0)
            result (with-redefs [proc/run! (fn [_] (swap! calls inc) (throw (ex-info "invented call failure" {})))]
                     (recall/sessions (archive :claude selected)
                       (assoc (opts tool) :max-expanded-file-bytes 100 :max-expanded-bytes 200)))]
        (is (= 1 @calls))
        (is (= 100 (get-in result [:scanned :expanded-bytes])))
        (is (get-in result [:scanned :decompression-blocked?]))
        (is (= 1 (get-in result [:diagnostic-counts :decompression-cleanup-blocked])))
        (is (= {:decompression-accounting-unknown 1 :decompression-failed 1
                :decompression-cleanup-blocked 1} (:diagnostic-counts result)))
        (is (false? (:complete? result)))))))

(deftest memory-limits-use-explicit-nondefault-units-and-reject-unsupported-maximum
  (with-directory
    (fn [root]
      (let [tool (decoder! root)
            file (compressed! root "a.jsonl.zst" {:text (fixture/jsonl [(fixture/claude "a" "known")]) :memory_mib 128})
            config (archive :claude file)
            found (recall/find-session config {:provider :claude :id "a"} (opts (assoc tool :memory-mib 128)))]
        (is (= :found (:state found)))
        (is (= :invalid-input (:kind (error-data #(recall/sessions config (opts (assoc tool :memory-mib 1025)))))))))))

(deftest mid-character-expanded-prefix-cut-visibly-drops-the-entire-capture
  (with-directory
    (fn [root]
      (let [tool (decoder! root) good (fixture/jsonl [(fixture/claude "a" "known")])
            tail (str/replace (fixture/jsonl [(fixture/claude "a" "é suffix")]) "\\u00e9" "é")
            limit (+ (alength (.getBytes good "UTF-8")) (str/index-of tail "é") 1)
            file (compressed! root "a.jsonl.zst" {:text (str good tail)})
            result (recall/search (archive :claude file) "known" (assoc (opts tool) :max-expanded-file-bytes limit))]
        (is (empty? (:items result)))
        (is (false? (:complete? result)))
        (is (= 1 (get-in result [:diagnostic-counts :decompression-encoding-error])))
        (is (= limit (get-in result [:scanned :expanded-bytes])))))))

(deftest empty-supported-content-vectors-have-no-items-or-coverage-error
  (with-directory
    (fn [root]
      (let [file (fixture/put! root "empty.jsonl"
                   [{"type" "session_meta" "payload" {"id" "a"}}
                    {"type" "response_item" "payload" {"type" "reasoning" "summary" []}}
                    {"type" "response_item" "payload" {"type" "message" "role" "assistant" "content" []}}])
            result (recall/transcript (archive :codex file) {:provider :codex :root file :path file :id "a"})]
        (is (empty? (:items result)))
        (is (empty? (:diagnostic-counts result)))
        (is (:complete? result))))))

(deftest native-marker-refinement-order-is-an-explicit-file-classification-limit
  (doseq [prefix [[{"type" "user" "sessionId" "parent" "message" {"content" [{"type" "image"}]}}] []]]
    (with-directory
      (fn [root]
        (let [file (fixture/put! root "ordered.jsonl"
                     (concat prefix [(assoc (fixture/claude "parent" "child work") "agentId" "child" "isSidechain" true)
                                     (fixture/claude "parent" "later unmarked work")]))
              config (archive :claude file) listed (recall/sessions config)
              included (recall/sessions config {:include-subagents true})
              child (first (:items included))
              window (recall/transcript config (recall/session-ref child))]
          (is (empty? (:items listed)))
          (is (= "child" (:id child)))
          (is (= {:id "parent" :basis :native-session-id} (:parent child)))
          (is (= ["child work" "later unmarked work"] (mapv :text (:items window))))
          (is (nil? (get-in included [:diagnostic-counts :mixed-sidechain-records])))
          (is (= (when (seq prefix) 1) (get-in included [:diagnostic-counts :unknown-record])))
          (is (:complete? included)))))))
