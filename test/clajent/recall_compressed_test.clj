(ns clajent.recall-compressed-test
  "Compressed .jsonl.zst archives in cj recall and clajent.recall-index, read
  through the synthetic decoder in test/fixtures/recall_decoder.py: a .jsonl.zst
  file here is a JSON spec whose :text the decoder prints."
  (:require [clajent.cli :as cli]
            [clajent.cli.config :as config]
            [clajent.cli.init :as init]
            [clajent.cli.recall :as recall]
            [clajent.cli-support :refer [in-dir]]
            [clajent.python-fixtures :as python]
            [clajent.recall-index :as index]
            [clajent.recall-index-test :refer [pod-binary]]
            [clajent.tools-test-support :refer [with-directory write! error-data]]
            [clojure.data.json :as json] [clojure.java.io :as io] [clojure.string :as str]
            [clojure.test :refer [deftest is testing]])
  (:import (java.lang ProcessHandle)))

(defn- jsonl [records] (str (str/join "\n" (map json/write-str records)) "\n"))

(defn- codex [id cwd text]
  [{"type" "session_meta" "timestamp" "2026-10-05T00:00:00Z" "payload" {"id" id "cwd" cwd}}
   {"type" "response_item" "payload" {"type" "message" "role" "user"
                                      "content" [{"type" "input_text" "text" text}]}}])

(defn- compressed!
  "A .jsonl.zst the decoder expands to spec's :text, plus any other spec keys."
  [root path spec]
  (write! root path (json/write-str spec)))

(defn- decoder! [root] (python/script! (io/file root "bin" "zstd") (python/fixture-path "recall_decoder.py")))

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

(deftest cj-recall-reads-plain-sessions-before-compressed-archives
  (with-directory
    (fn [root]
      ;; archived_sessions sorts before sessions, and this archive has more
      ;; records than the scan's 10,000 budget.
      (compressed! root "codex/archived_sessions/rollout-old.jsonl.zst" {:text "{}\n" :repeat 12000})
      (write! root "codex/sessions/2026/10/05/rollout-new.jsonl"
              (jsonl (codex "codex-new" "/invented/project" "A recent plain note.")))
      (let [r (recall/command (ctx root (decoder! root)) ["list"])]
        (is (= ["codex-new"] (mapv :id (:sessions r))))
        (is (pos? (get-in r [:diagnostic-counts :record-budget] 0)) "the archive was still read, after")))))

(deftest cj-recall-decompresses-more-than-ten-archives
  (with-directory
    (fn [root]
      (doseq [n (range 11)]
        (compressed! root (format "codex/archived_sessions/rollout-%02d.jsonl.zst" n)
                     {:text (jsonl (codex (str "codex-" n) "/invented/project" "A compressed note."))}))
      (let [r (recall/command (ctx root (decoder! root)) ["list" "--all"])]
        (is (= (set (map #(str "codex-" %) (range 11))) (set (map :id (:sessions r)))))
        (is (true? (:complete? r)))
        (is (nil? (get-in r [:diagnostic-counts :decompression-budget])))))))

(deftest zstd-comes-from-the-user-config-then-path
  (with-directory
    (fn [root]
      (let [on-path (decoder! root)
            configured (python/script! (io/file root "opt" "bin" "zstd") (python/fixture-path "recall_decoder.py"))]
        (is (= {:binary configured :from :config}
               (recall/zstd {:recall {:zstd (str root "/opt/bin/../bin/zstd")}} {"PATH" (str root "/bin")}))
            "the user's setting wins over PATH and is normalized")
        (is (= {:binary (.getCanonicalPath (io/file on-path)) :from :path}
               (recall/zstd {} {"PATH" (str "/nonexistent:" root "/bin")})))
        (is (nil? (recall/zstd {} {"PATH" "/nonexistent"})))
        (is (nil? (recall/zstd {} {})))
        (write! root "not-executable" "")
        (doseq [bad ["zstd" "bin/zstd" 42 {:binary "/x"} (str root "/missing") (str root "/not-executable")
                     (str root "/bin")]]
          (let [e (error-data #(recall/zstd {:recall {:zstd bad}} {"PATH" (str root "/bin")}))]
            (is (= :invalid-config (:kind e)) (str "no fallback to PATH for " (pr-str bad)))
            (is (= "cj doctor" (:hint e)))))))))

(deftest only-the-user-cj-edn-chooses-zstd
  (with-directory
    (fn [root]
      (let [user-zstd (decoder! root)
            project-zstd (python/script! (io/file root "project-bin" "zstd") (python/fixture-path "recall_decoder.py"))
            project (str root "/project")
            user-file (io/file root "user" "cj.edn")
            dispatched (fn []
                         (let [seen (atom nil)]
                           (with-redefs [config/user-file (constantly user-file)
                                         recall/command (fn [ctx _] (reset! seen ctx) nil)]
                             (in-dir project #(cli/dispatch ["recall" "list"])))
                           (:zstd @seen)))
            doctor #(with-redefs [config/user-file (constantly user-file)
                                  config/codex-config-file (constantly (io/file "/nonexistent/codex.toml"))
                                  init/sign-in-status (constantly {:signed-in? true})]
                      (dissoc (:recall (init/doctor project)) :index))]
        (write! project ".cj/cj.edn" (pr-str {:recall {:zstd project-zstd}}))
        (testing "a project's .cj/cj.edn does not choose it"
          (is (not= project-zstd (dispatched)))
          (is (not= project-zstd (:zstd (doctor)))))
        (testing "the user's cj.edn does, and the project's does not override it"
          (write! root "user/cj.edn" (pr-str {:recall {:zstd user-zstd}}))
          (is (= user-zstd (dispatched)))
          (is (= {:zstd user-zstd :from :config} (doctor))))
        (testing "an unreadable user cj.edn is a problem in doctor, as it is an error in cj recall"
          (write! root "user/cj.edn" "{:recall")
          (is (= :invalid-config (:kind (error-data dispatched))))
          (let [r (doctor)]
            (is (nil? (:zstd r)))
            (is (str/includes? (:problem r) "Invalid EDN"))))))))

(deftest doctor-reports-the-decompressor
  (with-directory
    (fn [root]
      (let [on-path (decoder! root)]
        (is (= {:zstd (.getCanonicalPath (io/file on-path)) :from :path}
               (recall/doctor {} {"PATH" (str root "/bin")})))
        (is (= {:zstd on-path :from :config} (recall/doctor {:recall {:zstd on-path}} {})))
        (let [r (recall/doctor {:recall {:zstd (str root "/missing")}} {"PATH" (str root "/bin")})]
          (is (= {:zstd nil :from :config} (dissoc r :problem)))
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

(deftest index-refresh-rejects-an-invalid-expanded-file-limit-before-the-pod
  (doseq [bad [0 (inc 1073741824) "1"]]
    (is (= :invalid-input (:kind (error-data #(index/refresh! {} {:max-expanded-file-bytes bad})))) (pr-str bad))
    (is (= :invalid-input (:kind (error-data #(index/rebuild! {} {:max-expanded-file-bytes bad})))) (pr-str bad))))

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
        (is (= {:fresh? true :pending 0 :indexed 2 :items 2 :removed 0 :files 2 :skipped 0 :skipped-files []
                :diagnostics []}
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

(deftest index-reports-the-deadline-while-output-is-still-streaming
  ;; Killing the decompressor also closes its output, so a read in progress
  ;; fails rather than reaching the end. That is still the deadline.
  (with-index (fn [root] (assoc (decoder-tool root) :deadline-ms 300))
    (fn [root ix]
      (let [big (compressed! root "archive/codex/big.jsonl.zst"
                             {:text (jsonl (codex "codex-big" "/invented/project" "A streamed note."))
                              :repeat 100000 :sleep 5})
            r (index/refresh! ix)]
        (is (= [{:kind :decompression-deadline :path big}] (mapv #(dissoc % :message) (:diagnostics r))))
        (is (empty? (:items (index/sessions ix))))))))

(deftest index-stops-decompressing-after-the-deadline
  ;; A hung decompressor would otherwise cost the deadline once per file.
  (with-index (fn [root] (assoc (decoder-tool root) :deadline-ms 300))
    (fn [root ix]
      (let [slow (compressed! root "archive/codex/a-slow.jsonl.zst" {:text "{}\n" :sleep 5})]
        (compressed! root "archive/codex/b-packed.jsonl.zst"
                     {:text (jsonl (codex "codex-packed" "/invented/project" "A compressed note."))})
        (write! root "archive/codex/c-plain.jsonl" (jsonl (codex "codex-plain" "/invented/project" "A plain note.")))
        (let [r (index/refresh! ix)]
          (is (= {:fresh? false :pending 1 :indexed 1} (select-keys r [:fresh? :pending :indexed])))
          (is (= [{:kind :decompression-deadline :path slow}] (mapv #(dissoc % :message) (:diagnostics r)))))
        (is (= ["codex-plain"] (mapv :id (:items (index/sessions ix)))))
        (is (= {:fresh? true :pending 0 :indexed 1} (select-keys (index/refresh! ix {:exclude [slow]})
                                                                 [:fresh? :pending :indexed])))))))

(defn- gone?
  "Whether process pid has exited, waiting up to two seconds."
  [pid]
  (loop [tries 0]
    (let [alive? (some-> (.orElse (ProcessHandle/of pid) nil) .isAlive)]
      (cond (not alive?) true
            (>= tries 200) false
            :else (do (Thread/sleep 10) (recur (inc tries)))))))

(deftest index-kills-a-forking-decompressor-at-the-deadline
  ;; A wrapper that runs zstd as its child, rather than with exec, leaves that
  ;; child running, and holding the output pipe, unless it is killed too.
  (with-index (fn [root]
                (let [wrapper (write! root "bin/forking-zstd"
                                      (str "#!/bin/sh\n" (python/sh-quote (decoder! root)) " \"$@\" &\n"
                                           "echo $! > " (python/sh-quote (str root "/child.pid")) "\nwait $!\n"))]
                  (.setExecutable (io/file wrapper) true)
                  {:binary wrapper :deadline-ms 500}))
    (fn [root ix]
      (let [slow (compressed! root "archive/codex/slow.jsonl.zst" {:text "{}\n" :sleep 10})
            r (index/refresh! ix)]
        (is (= [{:kind :decompression-deadline :path slow}] (mapv #(dissoc % :message) (:diagnostics r))))
        (is (gone? (parse-long (str/trim (slurp (str root "/child.pid"))))))))))

(defn- logging-decoder
  "A zstd that writes the path it is given to root/decoded.log, then runs the
  decoder."
  [root]
  (let [zstd (write! root "bin/logging-zstd"
                     (str "#!/bin/sh\necho \"$6\" >> " (python/sh-quote (str root "/decoded.log")) "\nexec "
                          (python/sh-quote (decoder! root)) " \"$@\"\n"))]
    (.setExecutable (io/file zstd) true)
    {:binary zstd}))

(defn- decoded [root]
  (let [log (io/file root "decoded.log")] (if (.isFile log) (str/split-lines (slurp log)) [])))

(deftest index-bounds-the-expanded-size-of-a-compressed-file
  (with-index logging-decoder
    (fn [root ix]
      (let [text (jsonl (codex "codex-big" "/invented/project" "A long note."))
            big (compressed! root "archive/codex/big.jsonl.zst" {:text text :repeat 10})
            skipped [{:kind :expanded-file-byte-budget :path big :limit 200 :id "codex-big"}]
            refresh #(update (index/refresh! ix %) :skipped-files (partial mapv (fn [s] (dissoc s :message))))]
        (write! root "archive/codex/plain.jsonl" (jsonl (codex "codex-plain" "/invented/project" "A plain note.")))
        (let [r (refresh {:max-expanded-file-bytes 200})]
          (is (= {:fresh? true :pending 0 :indexed 1 :skipped 1 :skipped-files skipped :diagnostics []}
                 (select-keys r [:fresh? :pending :indexed :skipped :skipped-files :diagnostics]))
              "plain files are not limited; the large one is skipped, not pending")
          (is (str/includes? (:message (first (:skipped-files (index/refresh! ix {:max-expanded-file-bytes 200}))))
                             "Expanded output exceeded 200 bytes"))
          (is (= ["codex-plain"] (mapv :id (:items (index/sessions ix {:include-subagents true})))))
          (is (empty? (:items (index/sessions ix {:id "codex-big" :include-subagents true}))))
          (is (empty? (:items (index/search ix "long")))))
        (testing "a skipped file is not read again until it changes"
          (is (= {:indexed 0 :pending 0 :skipped-files skipped}
                 (select-keys (refresh {:max-expanded-file-bytes 200}) [:indexed :pending :skipped-files])))
          (is (= [big] (decoded root)))
          (compressed! root "archive/codex/big.jsonl.zst" {:text text :repeat 20})
          (is (= {:indexed 0 :pending 0 :skipped-files skipped}
                 (select-keys (refresh {:max-expanded-file-bytes 200}) [:indexed :pending :skipped-files])))
          (is (= [big big] (decoded root))))
        (testing "nor counted as unsupported when the index is opened without :zstd"
          (let [again (index/open (select-keys ix [:path :pod :roots]))]
            (try (is (= {:fresh? true :skipped 1 :skipped-files skipped :diagnostics []}
                        (-> (index/refresh! again {:max-expanded-file-bytes 200})
                            (update :skipped-files (partial mapv #(dissoc % :message)))
                            (select-keys [:fresh? :skipped :skipped-files :diagnostics]))))
                 (finally (index/close! again)))))
        (testing "a file that passes the limit before its id is skipped without one"
          (compressed! root "archive/codex/big.jsonl.zst" {:text text :repeat 25})
          (is (= [{:kind :expanded-file-byte-budget :path big :limit 100}]
                 (:skipped-files (refresh {:max-expanded-file-bytes 100})))))
        (testing "or a larger limit is passed; a file at the limit is indexed"
          (is (= {:indexed 1 :skipped 0 :skipped-files [] :diagnostics []}
                 (select-keys (refresh {:max-expanded-file-bytes (* 25 (count text))})
                              [:indexed :skipped :skipped-files :diagnostics])))
          (is (= ["codex-big" "codex-plain"] (sort (mapv :id (:items (index/sessions ix)))))))
        (testing "a skipped file that is deleted loses its row"
          (let [gone (compressed! root "archive/codex/gone.jsonl.zst"
                                  {:text (jsonl (codex "codex-gone" "/invented/project" "A long note.")) :repeat 10})]
            (is (= [{:kind :expanded-file-byte-budget :path gone :limit 200 :id "codex-gone"}]
                   (:skipped-files (refresh {:max-expanded-file-bytes 200}))))
            (io/delete-file gone)
            (is (= {:removed 1 :skipped 0 :skipped-files []}
                   (select-keys (refresh {:max-expanded-file-bytes 200}) [:removed :skipped :skipped-files])))))))))

(deftest an-indexed-archive-that-passes-the-limit-keeps-its-rows
  ;; Recording it as skipped would drop rows that are still worth searching,
  ;; so it is a diagnostic and tried again instead.
  (with-index decoder-tool
    (fn [root ix]
      (let [text (jsonl (codex "codex-big" "/invented/project" "A long note."))
            big (compressed! root "archive/codex/big.jsonl.zst" {:text text})
            expected {:fresh? false :indexed 0 :skipped 0 :skipped-files []
                      :diagnostics [{:kind :expanded-file-byte-budget :path big}]}
            refresh #(-> (index/refresh! ix {:max-expanded-file-bytes 300})
                         (update :diagnostics (partial mapv (fn [d] (dissoc d :message))))
                         (select-keys (keys expected)))]
        (is (= 1 (:indexed (index/refresh! ix {:max-expanded-file-bytes 300}))))
        (compressed! root "archive/codex/big.jsonl.zst" {:text text :repeat 10})
        (is (= expected (refresh)))
        (is (= ["codex-big"] (mapv :id (:items (index/sessions ix)))))
        (is (= 1 (count (:items (index/search ix "long")))))
        (is (= expected (refresh)) "tried again")))))
