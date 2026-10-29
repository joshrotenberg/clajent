(ns clajent.recall-compressed-test
  "Compressed .jsonl.zst archives in cj recall and clajent.recall-index, read
  through the synthetic decoder in test/fixtures/recall_decoder.py: a .jsonl.zst
  file here is a JSON spec whose :text the decoder prints."
  (:require [clajent.cli.recall :as recall]
            [clajent.python-fixtures :as python]
            [clajent.recall-index :as index]
            [clajent.recall-index-test :refer [pod-binary]]
            [clajent.tools-test-support :refer [with-directory write! error-data]]
            [clojure.data.json :as json] [clojure.java.io :as io] [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- jsonl [records] (str (str/join "\n" (map json/write-str records)) "\n"))

(defn- codex [id cwd text]
  [{"type" "session_meta" "timestamp" "2026-10-05T00:00:00Z" "payload" {"id" id "cwd" cwd}}
   {"type" "response_item" "payload" {"type" "message" "role" "user"
                                      "content" [{"type" "input_text" "text" text}]}}])

(defn- compressed!
  "A .jsonl.zst the decoder expands to spec's :text, plus any other spec keys."
  [root path spec]
  (write! root path (json/write-str spec)))

(defn- decoder! [root] (python/script! (io/file root "bin" "zstd") "test/fixtures/recall_decoder.py"))

(defn- ctx [root zstd]
  {:cwd "/invented/project" :home "/nonexistent" :zstd zstd
   :env {"CLAUDE_CONFIG_DIR" (str root "/claude") "CODEX_HOME" (str root "/codex")}})

(defn- archives! [root]
  (write! root "codex/sessions/2026/10/05/rollout-plain.jsonl"
          (jsonl (codex "codex-plain" "/invented/project" "A plain topaz note.")))
  (compressed! root "codex/archived_sessions/rollout-packed.jsonl.zst"
               {:text (jsonl (codex "codex-packed" "/invented/project" "A compressed topaz note."))}))

(deftest cj-recall-reads-compressed-archives-with-zstd
  (with-directory
    (fn [root]
      (archives! root)
      (let [r (recall/command (ctx root (decoder! root)) ["list"])]
        (is (= #{"codex-plain" "codex-packed"} (set (map :id (:sessions r)))))
        (is (true? (:complete? r)))
        (is (nil? (:hint r))))
      (let [r (recall/command (ctx root (decoder! root)) ["search" "topaz"])]
        (is (= #{"codex-plain" "codex-packed"} (set (map :session (:hits r)))))
        (is (true? (:complete? r))))
      (let [r (recall/command (ctx root (decoder! root)) ["transcript" "codex-packed"])]
        (is (= :found (:state r)))
        (is (= ["A compressed topaz note."] (mapv :text (:items r))))))))

(deftest cj-recall-without-zstd-reports-the-skipped-archives
  (with-directory
    (fn [root]
      (archives! root)
      (doseq [args [["list"] ["search" "topaz"] ["show" "codex-packed"]]]
        (let [r (recall/command (ctx root nil) args)]
          (is (false? (:complete? r)) (pr-str args))
          (is (pos? (get-in r [:diagnostic-counts :compressed-unsupported] 0)) (pr-str args))
          (is (= (recall/compressed-hint) (:hint r)) (pr-str args))
          (is (str/includes? (:hint r) ":recall {:zstd"))))
      (is (= ["codex-plain"] (mapv :id (:sessions (recall/command (ctx root nil) ["list"]))))))))

(deftest zstd-comes-from-the-user-config-then-path
  (with-directory
    (fn [root]
      (let [on-path (decoder! root)]
        (is (= {:binary "/opt/zstd/bin/zstd" :from :config}
               (recall/zstd {:recall {:zstd "/opt/zstd/lib/../bin/zstd"}} {"PATH" (str root "/bin")}))
            "the user's setting wins over PATH and is normalized")
        (is (= {:binary (.getCanonicalPath (io/file on-path)) :from :path}
               (recall/zstd {} {"PATH" (str "/nonexistent:" root "/bin")})))
        (is (nil? (recall/zstd {} {"PATH" "/nonexistent"})))
        (is (nil? (recall/zstd {} {})))
        (doseq [bad ["zstd" "bin/zstd" 42 {:binary "/x"}]]
          (is (= :invalid-config (:kind (error-data #(recall/zstd {:recall {:zstd bad}} {})))) (pr-str bad)))))))

(deftest doctor-reports-the-decompressor
  (with-directory
    (fn [root]
      (let [on-path (decoder! root)]
        (is (= {:zstd (.getCanonicalPath (io/file on-path)) :from :path}
               (recall/doctor {} {"PATH" (str root "/bin")})))
        (is (= {:zstd on-path :from :config} (recall/doctor {:recall {:zstd on-path}} {})))
        (let [r (recall/doctor {:recall {:zstd (str root "/missing")}} {"PATH" (str root "/bin")})]
          (is (= :config (:from r)))
          (is (str/includes? (:problem r) "not an executable file")))
        (is (= {:zstd nil :hint (recall/compressed-hint)} (recall/doctor {} {"PATH" "/nonexistent"})))
        (let [r (recall/doctor {:recall {:zstd "zstd"}} {})]
          (is (nil? (:zstd r)))
          (is (str/includes? (:problem r) "absolute path")))))))

(deftest index-open-rejects-an-invalid-zstd-before-loading-the-pod
  (let [base {:path "/invented/index.sqlite" :pod "/invented/pod"
              :roots [{:provider :codex :path "/invented/codex"}]}]
    (doseq [bad [{:binary "zstd"} {:binary "/x/zstd" :extra 1} {:binary "/x/zstd" :deadline-ms 0}
                 {:binary "/x/zstd" :memory-mib 2048} {}]]
      (is (= :invalid-input (:kind (error-data #(index/open (assoc base :zstd bad))))) (pr-str bad)))))

(defn- with-index
  "Call f with root and an open index over root/archive/codex, with zstd as the
  index's :zstd."
  [zstd f]
  (when-let [binary (pod-binary)]
    (with-directory
      (fn [root]
        (.mkdirs (io/file root "archive" "codex"))
        (let [ix (index/open (cond-> {:path (str root "/state/index.sqlite") :pod binary
                                      :roots [{:provider :codex :path (str root "/archive/codex")}]}
                               zstd (assoc :zstd (zstd root))))]
          (try (f root ix) (finally (index/close! ix))))))))

(defn- decoder-tool [root] {:binary (decoder! root)})

(deftest index-reads-compressed-archives-with-zstd
  (with-index decoder-tool
    (fn [root ix]
      (let [packed (compressed! root "archive/codex/packed.jsonl.zst"
                                {:text (jsonl (codex "codex-packed" "/invented/project" "A compressed topaz note."))})]
        (write! root "archive/codex/plain.jsonl" (jsonl (codex "codex-plain" "/invented/project" "A plain topaz note.")))
        (is (= {:fresh? true :pending 0 :indexed 2 :items 2 :removed 0 :files 2 :skipped 0 :diagnostics []}
               (index/refresh! ix)))
        (is (= #{"codex-plain" "codex-packed"} (set (map #(get-in % [:session :id]) (:items (index/search ix "topaz"))))))
        (is (= {:line 2 :item 0} (select-keys (:source (first (:items (index/search ix "compressed")))) [:line :item])))
        (testing "an unchanged compressed file is not read again; a changed one is"
          (is (= 0 (:indexed (index/refresh! ix))))
          (compressed! root "archive/codex/packed.jsonl.zst"
                       {:text (jsonl (codex "codex-packed" "/invented/project" "A recompressed basalt note."))})
          (is (= {:indexed 1 :items 1} (select-keys (index/refresh! ix) [:indexed :items])))
          (is (= [packed] (mapv #(get-in % [:source :path]) (:items (index/search ix "basalt")))))
          (is (empty? (:items (index/search ix "compressed")))))))))

(deftest index-without-zstd-skips-compressed-archives
  (with-index nil
    (fn [root ix]
      (compressed! root "archive/codex/packed.jsonl.zst"
                   {:text (jsonl (codex "codex-packed" "/invented/project" "A compressed topaz note."))})
      (write! root "archive/codex/plain.jsonl" (jsonl (codex "codex-plain" "/invented/project" "A plain topaz note.")))
      (let [r (index/refresh! ix)]
        (is (= {:fresh? false :pending 0 :indexed 1 :files 2 :skipped 1} (select-keys r [:fresh? :pending :indexed :files :skipped])))
        (is (= [{:kind :compressed-unsupported :count 1 :hint index/compressed-hint}] (:diagnostics r))))
      (is (= ["codex-plain"] (mapv #(get-in % [:session :id]) (:items (index/search ix "topaz")))))
      (testing "reopened with zstd, the skipped file is indexed"
        (let [again (index/open (assoc (select-keys ix [:path :pod :roots]) :zstd (decoder-tool root)))]
          (try (is (= {:fresh? true :indexed 1 :skipped 0} (select-keys (index/refresh! again) [:fresh? :indexed :skipped])))
               (is (= 2 (count (:items (index/search again "topaz")))))
               (finally (index/close! again))))))))

(deftest index-reports-decompression-failures
  (with-index (fn [root] (assoc (decoder-tool root) :deadline-ms 1500))
    (fn [root ix]
      (let [text (jsonl (codex "codex-bad" "/invented/project" "never indexed"))
            failed (compressed! root "archive/codex/a-failed.jsonl.zst" {:text text :exit 3})
            slow (compressed! root "archive/codex/b-slow.jsonl.zst" {:text text :sleep 5})
            r (index/refresh! ix)]
        (is (= {:fresh? false :indexed 0 :files 2} (select-keys r [:fresh? :indexed :files])))
        (is (= [{:kind :decompression-failed :exit 3 :path failed} {:kind :decompression-deadline :path slow}]
               (mapv #(dissoc % :message) (:diagnostics r))))
        (is (empty? (:items (index/sessions ix))))))))

(deftest index-reports-a-missing-decompressor
  (with-index (fn [root] {:binary (str root "/missing-zstd")})
    (fn [root ix]
      (let [packed (compressed! root "archive/codex/packed.jsonl.zst" {:text "unused"})
            r (index/refresh! ix)]
        (is (false? (:fresh? r)))
        (is (= [{:kind :decompressor-unavailable :path packed}] (mapv #(dissoc % :message) (:diagnostics r))))))))
