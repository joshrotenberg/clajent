(ns clajent.cli-recall-index-test
  "cj recall on the index engine (clajent.recall-index through pod-sqlite), the
  fallback to the scan, and the pod and index lookups that choose between them.
  Tests that need the pod are skipped with a message when CLAJENT_POD_SQLITE is
  unset."
  (:require [clajent.cli :as cli]
            [clajent.cli.config :as config]
            [clajent.cli.recall :as recall]
            [clajent.cli-recall-test :refer [homes!]]
            [clajent.cli-support :refer [in-dir]]
            [clajent.python-fixtures :as python]
            [clajent.recall-index :as index]
            [clajent.recall-index-test :refer [pod-binary]]
            [clajent.tools-test-support :refer [with-directory write! error-data]]
            [clojure.data.json :as json] [clojure.java.io :as io] [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- jsonl [records] (str (str/join "\n" (map json/write-str records)) "\n"))

(defn- claude-record [id text]
  {"type" "user" "sessionId" id "cwd" "/invented/project" "timestamp" "2026-10-06T00:00:00Z"
   "message" {"content" text}})

(defn- run [ctx & args] (recall/command ctx args))
(defn- ids [result] (mapv :id (:sessions result)))

(defn- executable! [dir path]
  (let [file (write! dir path "#!/bin/sh\n")]
    (.setExecutable (io/file file) true)
    file))

(defn- decoder! [root] (python/script! (io/file root "bin" "zstd") (python/fixture-path "recall_decoder.py")))

(defn- with-ctx
  "Call f with root and homes!'s ctx on the index engine, its index under
  root/state."
  [f]
  (when-let [binary (pod-binary)]
    (with-directory
      (fn [root]
        (f root (-> (homes! root) (assoc :pod binary) (assoc-in [:env "XDG_STATE_HOME"] (str root "/state"))))))))

(deftest pod-sqlite-comes-from-the-environment-then-path
  (with-directory
    (fn [dir]
      (let [bin (str dir "/bin")
            on-path (executable! dir "bin/pod-sqlite")
            named (executable! dir "other/my-pod")]
        (is (= {:binary named :from :env} (recall/pod-sqlite {"CLAJENT_POD_SQLITE" (str " " named "\n") "PATH" bin})))
        (is (= {:binary on-path :from :env} (recall/pod-sqlite {"CLAJENT_POD_SQLITE" "pod-sqlite" "PATH" bin})))
        (is (= {:binary on-path :from :path} (recall/pod-sqlite {"CLAJENT_POD_SQLITE" " " "PATH" bin})))
        (is (= {:binary on-path :from :path} (recall/pod-sqlite {"PATH" bin})))
        (is (nil? (recall/pod-sqlite {"PATH" "/nonexistent"})))
        (testing "a CLAJENT_POD_SQLITE that names no executable is an error, not a fallback to PATH"
          (doseq [v [(str dir "/missing") "other/my-pod" (write! dir "plain" "")]]
            (is (= :pod-unavailable (:kind (error-data #(recall/pod-sqlite {"CLAJENT_POD_SQLITE" v "PATH" bin}))))
                v)))))))

(deftest the-index-lives-under-xdg-state-home
  (is (= "/h/.local/state/cj/recall/index.sqlite" (recall/index-path {:env {} :home "/h"})))
  (is (= "/s/cj/recall/index.sqlite" (recall/index-path {:env {"XDG_STATE_HOME" "/s/"} :home "/h"})))
  (is (= "/h/.local/state/cj/recall/index.sqlite"
         (recall/index-path {:env {"XDG_STATE_HOME" "relative"} :home "/h"}))))

(deftest without-a-pod-cj-recall-scans
  (with-directory
    (fn [root]
      (let [ctx (homes! root)]
        (is (= :scan (recall/engine ctx)))
        (doseq [args [["list"] ["show" "invented-claude-root"] ["transcript" "invented-claude-root"]
                      ["search" "parser"]]]
          (let [r (apply run ctx args)]
            (is (= :scan (:engine r)) (pr-str args))
            (is (not (contains? r :index)) (pr-str args))))
        (let [e (error-data #(run ctx "index"))]
          (is (= :pod-unavailable (:kind e)))
          (is (= recall/pod-hint (:hint e))))))))

(deftest doctor-reports-the-pod-and-the-index-file
  (with-directory
    (fn [dir]
      (let [bin (str dir "/bin")
            pod (executable! dir "bin/pod-sqlite")
            env {"PATH" bin "XDG_STATE_HOME" (str dir "/state")}
            file (str dir "/state/cj/recall/index.sqlite")]
        (is (= {:pod pod :from :path :path file :exists? false} (recall/index-doctor env "/nonexistent")))
        (write! dir "state/cj/recall/index.sqlite" "0123456789")
        (let [r (recall/index-doctor env "/nonexistent")]
          (is (= {:pod pod :path file :exists? true :bytes 10} (select-keys r [:pod :path :exists? :bytes])))
          (is (nat-int? (:age-s r))))
        (is (= {:pod nil :hint recall/pod-hint :path "/h/.local/state/cj/recall/index.sqlite" :exists? false}
               (recall/index-doctor {"PATH" "/nonexistent"} "/h")))
        (let [r (recall/index-doctor {"CLAJENT_POD_SQLITE" (str dir "/missing") "PATH" bin} "/h")]
          (is (= {:pod nil :from :env} (select-keys r [:pod :from])))
          (is (str/includes? (:problem r) "CLAJENT_POD_SQLITE")))))))

(deftest the-pod-hint-and-recall-md-give-the-install-command
  (is (str/starts-with? recall/pod-install "cargo install --git https://github.com/joshrotenberg/babashka-pod "))
  (is (str/ends-with? recall/pod-install " pod-sqlite"))
  (is (str/includes? recall/pod-hint recall/pod-install))
  (is (str/includes? (slurp "../docs/RECALL.md") recall/pod-install)))

(deftest cj-recall-passes-the-pod-and-prints-progress-to-stderr
  (with-directory
    (fn [root]
      (let [seen (atom nil)]
        (with-redefs [config/user-file (constantly (io/file root "user" "cj.edn"))
                      recall/pod-sqlite (constantly {:binary "/invented/pod-sqlite" :from :path})
                      recall/command (fn [ctx _] (reset! seen ctx) nil)]
          (in-dir root #(cli/dispatch ["recall" "index"])))
        (is (= "/invented/pod-sqlite" (:pod @seen)))
        (let [err (java.io.StringWriter.)]
          (binding [*err* err] ((:progress @seen) "indexed 1 files (2 items), 0 pending"))
          (is (= "cj: recall index: indexed 1 files (2 items), 0 pending\n" (str err))))))))

(deftest list-reads-the-index
  (with-ctx
    (fn [root ctx]
      (let [r (run ctx "list")]
        (is (= {:engine :index :index {:fresh? true :pending 0} :complete? true :diagnostic-counts {}
                :scope :project}
               (select-keys r [:engine :index :complete? :diagnostic-counts :scope])))
        (is (= ["codex-here" "invented-claude-root"] (ids r)))
        (is (= {:id "invented-claude-root" :provider :claude :title "Please inspect the parser λ 🦀 tests."
                :cwd "/invented/project" :started-at "2026-10-01T00:00:00Z"
                :last-event-at "2026-10-01T00:00:00Z"}
               (second (:sessions r)))))
      (is (.isFile (io/file root "state/cj/recall/index.sqlite")))
      (is (= ["codex-here" "claude-elsewhere" "invented-codex-root" "invented-claude-root"]
             (ids (run ctx "list" "--all"))))
      (is (= ["codex-here"] (ids (run ctx "list" "--provider" "codex"))))
      (let [r (run ctx "list" "--all" "--recent" "1")]
        (is (= ["codex-here"] (ids r))) (is (true? (:more-results? r))))
      (testing "the project is the sessions recorded in this directory or below it"
        (is (= ["codex-here" "invented-codex-root" "invented-claude-root"]
               (ids (run (assoc ctx :cwd "/invented") "list"))))
        (is (= [] (ids (run (assoc ctx :cwd "/invented/project/sub") "list"))))))))

(deftest show-transcript-and-current-look-sessions-up-in-the-index
  (with-ctx
    (fn [root ctx]
      (let [r (run ctx "show" "invented-claude-root")]
        (is (= {:engine :index :state :found :complete? true} (select-keys r [:engine :state :complete?])))
        (is (= (str root "/claude/projects/-invented-project/root.jsonl") (get-in r [:session :path]))))
      (is (= :not-found (:state (run ctx "show" "invented-codex-root"))))
      (is (= :found (:state (run ctx "show" "invented-codex-root" "--all"))))
      (is (= :not-found (:state (run ctx "show" "codex-here" "--provider" "claude"))))
      (testing "a child session is found by its own id"
        (is (= {:subagent? true :parent {:id "invented-claude-root" :basis :native-session-id}}
               (select-keys (:session (run ctx "show" "invented-claude-child" "--all")) [:subagent? :parent]))))
      (testing "transcript reads the archive file the index names"
        (let [r (run ctx "transcript" "invented-codex-root" "--all")]
          (is (= {:engine :index :state :found :complete? true} (select-keys r [:engine :state :complete?])))
          (is (= [2 3] (mapv :line (:items r))))
          (is (= ["Count the parser tests." "There are 12 parser tests."] (mapv :text (:items r)))))
        (let [r (run ctx "transcript" "invented-claude-root" "--around" "2" "--limit" "1")]
          (is (= [2] (mapv :line (:items r))))
          (is (true? (:more-before? r))) (is (false? (:more-after? r))))
        (is (= {:state :not-found :items []} (select-keys (run ctx "transcript" "no-such-id") [:state :items]))))
      (testing "current finds the session from any directory"
        (let [r (recall/command (-> ctx (assoc :cwd "/elsewhere") (assoc-in [:env "CODEX_THREAD_ID"] "codex-here"))
                                ["current"])]
          (is (= {:engine :index :state :found :from "CODEX_THREAD_ID"} (select-keys r [:engine :state :from])))))
      (testing "two archive files with one id are ambiguous"
        (write! root "claude/projects/-invented-project/copy.jsonl"
                (slurp (str root "/claude/projects/-invented-project/root.jsonl")))
        (is (= :ambiguous (:state (run ctx "show" "invented-claude-root"))))))))

(deftest search-ranks-hits-from-the-index
  (with-ctx
    (fn [root ctx]
      (let [hits (fn [& args] (set (map (juxt :session :line) (:hits (apply run ctx "search" args)))))]
        (is (= #{["invented-claude-root" 1] ["invented-claude-root" 2] ["codex-here" 2]} (hits "parser")))
        (is (= #{["invented-claude-root" 1] ["invented-claude-root" 2] ["codex-here" 2]
                 ["claude-elsewhere" 1] ["invented-codex-root" 2] ["invented-codex-root" 3]}
               (hits "parser" "--all")))
        (is (= #{["codex-here" 2]} (hits "rename" "PARSER" "--provider" "codex")))
        (is (= #{} (hits "count" "parser")) "a Codex session recorded in another directory")
        (is (= #{["invented-claude-root" 2]} (hits "parser tests")))
        (is (= #{["invented-claude-root" 1] ["invented-claude-root" 2]} (hits "parser" "tests"))))
      (is (= [{:session "invented-codex-root" :provider :codex :line 2 :item 0 :type :user :timestamp nil
               :text "[Count] the [parser] tests."}]
             (:hits (run ctx "search" "count" "parser" "--all"))))
      (let [r (run ctx "search" "parser" "--limit" "1")]
        (is (= 1 (count (:hits r)))) (is (true? (:more-results? r))) (is (= :index (:engine r))))
      (testing "bm25 order, with punctuation as text rather than query syntax"
        (write! root "claude/projects/-invented-project/sparse.jsonl"
                (jsonl [(claude-record "claude-sparse" (str "run work-issues once among "
                                                            (str/join " " (repeat 40 "filler"))))]))
        (write! root "claude/projects/-invented-project/dense.jsonl"
                (jsonl [(claude-record "claude-dense" "work-issues work-issues work-issues")]))
        (is (= ["claude-dense" "claude-sparse"] (mapv :session (:hits (run ctx "search" "work-issues")))))))))

(deftest each-query-refreshes-the-index
  (with-ctx
    (fn [root ctx]
      (let [found #(mapv :session (:hits (run ctx "search" %)))]
        (is (= [] (found "quartz")))
        (let [added (write! root "claude/projects/-invented-project/added.jsonl"
                            (jsonl [(claude-record "claude-added" "a quartz note")]))]
          (testing "add"
            (is (= ["claude-added"] (found "quartz"))))
          (testing "change"
            (spit added (jsonl [(claude-record "claude-added" "a basalt note")]) :append true)
            (is (= ["claude-added"] (found "basalt")))
            (is (= ["claude-added"] (found "quartz")) "no duplicate rows"))
          (testing "delete"
            (io/delete-file added)
            (is (= [] (found "quartz")))
            (is (= :not-found (:state (run ctx "show" "claude-added"))))))))))

(deftest a-bounded-refresh-says-what-is-pending
  (with-ctx
    (fn [_ ctx]
      (with-redefs [recall/refresh-options {:max-files 1 :max-bytes 67108864}]
        (let [r (run ctx "search" "nothing-matches-this" "--all")]
          (is (= {:fresh? false :pending 4 :hint recall/pending-hint} (:index r)))
          (is (false? (:complete? r)))
          (is (= recall/index-note (:note r))))
        (testing "an id the index has not reached yet is inconclusive, not absent"
          (is (= :inconclusive (:state (run ctx "show" "codex-here" "--all")))))
        (let [r (run ctx "list" "--all")]
          (is (= {:fresh? false :pending 2} (select-keys (:index r) [:fresh? :pending])))
          (is (= ["claude-elsewhere" "invented-claude-root"] (ids r)))
          (is (nil? (:note r)) "results were found"))))))

(deftest index-command-builds-the-whole-index-with-progress
  (with-ctx
    (fn [root ctx]
      (let [lines (atom [])
            file (str root "/state/cj/recall/index.sqlite")
            r (with-redefs [recall/refresh-options {:max-files 2 :max-bytes 67108864}]
                (recall/command (assoc ctx :progress #(swap! lines conj %)) ["index"]))]
        (is (= {:engine :index :path file :rebuilt? false :complete? true :diagnostic-counts {}
                :index {:fresh? true :pending 0} :files 5 :indexed 5 :items 7 :removed 0 :skipped 0
                :skipped-files [] :diagnostics []}
               r))
        (is (= [(str "indexing into " file) "indexed 2 files (2 items), 3 pending"
                "indexed 4 files (6 items), 1 pending" "indexed 5 files (7 items), 0 pending"]
               @lines)))
      (is (= {:indexed 0 :removed 0} (select-keys (run ctx "index") [:indexed :removed])) "nothing changed")
      (is (= {:rebuilt? true :indexed 5 :items 7 :index {:fresh? true :pending 0}}
             (select-keys (run ctx "index" "--rebuild") [:rebuilt? :indexed :items :index])))
      (is (= ["codex-here" "invented-claude-root"] (ids (run ctx "list")))))))

(deftest index-command-reads-a-file-that-cannot-be-read-once
  ;; refresh! retries a failed file at its place in path order every call, so
  ;; cj recall index leaves it out of later batches.
  (with-ctx
    (fn [root ctx]
      (doseq [n (range 2)]
        (write! root (str "codex/archived_sessions/a-" n ".jsonl.zst") (json/write-str {:text "{}\n" :exit 3})))
      (let [log (str root "/decoded.log")
            zstd (write! root "bin/logging-zstd" (str "#!/bin/sh\necho \"$6\" >> " (python/sh-quote log) "\nexec "
                                                      (python/sh-quote (decoder! root)) " \"$@\"\n"))
            _ (.setExecutable (io/file zstd) true)
            lines (atom [])
            r (with-redefs [recall/refresh-options {:max-files 1 :max-bytes 67108864}]
                (recall/command (assoc ctx :zstd zstd :progress #(swap! lines conj %)) ["index"]))]
        (is (= {:files 7 :indexed 5 :complete? false :diagnostic-counts {:decompression-failed 2}
                :index {:fresh? false :pending 0}}
               (select-keys r [:files :indexed :complete? :diagnostic-counts :index])))
        (is (= [:decompression-failed :decompression-failed] (mapv :kind (:diagnostics r))))
        (is (= 8 (count @lines)) "one line to start and one per file")
        (is (= {(str root "/codex/archived_sessions/a-0.jsonl.zst") 1 (str root "/codex/archived_sessions/a-1.jsonl.zst") 1}
               (frequencies (str/split-lines (slurp log)))))))))

(deftest index-rebuild-without-archives-deletes-the-index-file
  (with-directory
    (fn [root]
      (let [ctx {:cwd "/invented/project" :home "/nonexistent" :pod "/invented/pod-sqlite"
                 :env {"CLAUDE_CONFIG_DIR" (str root "/claude") "CODEX_HOME" (str root "/codex")
                       "XDG_STATE_HOME" (str root "/state")}}
            file (write! root "state/cj/recall/index.sqlite" "stale")]
        (is (= {:rebuilt? false :files 0} (select-keys (run ctx "index") [:rebuilt? :files])))
        (is (.isFile (io/file file)))
        (is (= {:rebuilt? true :files 0} (select-keys (run ctx "index" "--rebuild") [:rebuilt? :files])))
        (is (not (.exists (io/file file))))))))

(deftest queries-fall-back-to-the-scan-when-the-index-cannot-be-opened
  (with-directory
    (fn [root]
      (let [seen (atom nil)
            ctx (-> (homes! root) (assoc :pod "/invented/pod-sqlite" :zstd "/invented/zstd")
                    (assoc-in [:env "XDG_STATE_HOME"] (str root "/state")))
            file (str root "/state/cj/recall/index.sqlite")]
        (with-redefs [index/open (fn [options]
                                   (reset! seen options)
                                   (throw (ex-info "pod-sqlite failed to load" {:kind :pod-unavailable})))]
          (doseq [[ctx args] [[ctx ["list"]] [ctx ["show" "invented-claude-root"]]
                              [ctx ["transcript" "invented-claude-root"]] [ctx ["search" "parser"]]
                              [(assoc-in ctx [:env "CODEX_THREAD_ID"] "codex-here") ["current"]]]]
            (let [r (recall/command ctx args)]
              (is (= :scan (:engine r)) (pr-str args))
              (is (= {:path file :hint "cj doctor"} (select-keys (:index r) [:path :hint])) (pr-str args))
              (is (str/includes? (get-in r [:index :problem]) "pod-sqlite failed to load") (pr-str args))))
          (is (= ["codex-here" "invented-claude-root"] (ids (run ctx "list"))))
          (is (= {:binary "/invented/zstd" :deadline-ms recall/query-deadline-ms} (:zstd @seen))
              "a query bounds each decompression")
          (testing "cj recall index has nothing to fall back to"
            (is (= {:kind :index-unavailable :path file :hint "cj doctor"}
                   (select-keys (error-data #(run ctx "index")) [:kind :path :hint])))
            (is (= {:binary "/invented/zstd"} (:zstd @seen)) "with the library's deadline")))))))

(deftest queries-in-one-answer-share-one-index
  (with-directory
    (fn [root]
      (let [calls (atom {})
            count! #(swap! calls update % (fnil inc 0))
            ctx (-> (homes! root) (assoc :pod "/invented/pod-sqlite")
                    (assoc-in [:env "XDG_STATE_HOME"] (str root "/state")))
            list! #(recall/list-sessions % {})
            fresh {:fresh? true :pending 0 :skipped-files [] :diagnostics []}]
        (with-redefs [index/open (fn [_] (count! :open) {})
                      index/refresh! (fn [& _] (count! :refresh) fresh)
                      index/sessions (fn [& _] {:items [] :more-results? false})
                      index/close! (fn [_] (count! :close))]
          (is (= [:index :index] (mapv :engine (recall/answer ctx (fn [ctx] [(list! ctx) (list! ctx)])))))
          (is (= {:open 1 :refresh 1 :close 1} @calls) "opened and refreshed by the first query, closed after the last")
          (reset! calls {})
          (is (= :stop (:kind (error-data #(recall/answer ctx (fn [ctx] (list! ctx) (throw (ex-info "stop" {:kind :stop}))))))))
          (is (= {:open 1 :refresh 1 :close 1} @calls) "closed when f throws")
          (reset! calls {})
          (let [r (recall/answer ctx (fn [ctx]
                                       (if (:pod ctx)
                                         (do (list! ctx) (throw (ex-info "gone" {:kind :index-unavailable})))
                                         (list! ctx))))]
            (is (= :scan (:engine r))) (is (= "gone" (get-in r [:index :problem]))))
          (is (= {:open 1 :refresh 1 :close 1} @calls) "closed before the fallback")
          (reset! calls {})
          (list! ctx) (list! ctx)
          (is (= {:open 2 :refresh 2 :close 2} @calls) "outside answer each query opens and closes its own"))
        (testing "a refresh that throws closes the index"
          (reset! calls {})
          (with-redefs [index/open (fn [_] (count! :open) {})
                        index/refresh! (fn [& _] (count! :refresh) (throw (ex-info "disk gone" {:kind :io})))
                        index/close! (fn [_] (count! :close))]
            (is (= :io (:kind (error-data #(recall/answer ctx list!)))))
            (is (= {:open 1 :refresh 1 :close 1} @calls))))))))

(deftest a-corrupt-index-file-falls-back-to-the-scan
  (with-ctx
    (fn [root ctx]
      (let [file (write! root "state/cj/recall/index.sqlite" (apply str (repeat 200 "not a database ")))
            r (run ctx "list")]
        (is (= ["codex-here" "invented-claude-root"] (ids r)))
        (is (= {:engine :scan :index {:path file :hint (str "Delete " file " and run cj recall index.")}}
               (update (select-keys r [:engine :index]) :index dissoc :problem)))
        (is (= :index-unavailable (:kind (error-data #(run ctx "index")))))
        (io/delete-file file)
        (is (= :index (:engine (run ctx "list"))))))))

(deftest a-home-whose-sessions-is-a-symlink-shares-the-index
  ;; A hermetic Codex turn's CODEX_HOME links sessions/ to the user's, and has
  ;; no archived_sessions/.
  (with-ctx
    (fn [root ctx]
      (is (= 5 (:indexed (run ctx "index"))))
      (.mkdirs (io/file root "hermetic"))
      (java.nio.file.Files/createSymbolicLink (.toPath (io/file root "hermetic/sessions"))
                                              (.toPath (io/file root "codex/sessions"))
                                              (make-array java.nio.file.attribute.FileAttribute 0))
      (let [hermetic (assoc-in ctx [:env "CODEX_HOME"] (str root "/hermetic"))
            r (run hermetic "list" "--all")]
        (is (= ["codex-here" "claude-elsewhere" "invented-claude-root"] (ids r)))
        (is (= {:fresh? true :pending 0} (:index r)))
        (is (= {:state :found :from "CODEX_THREAD_ID"}
               (select-keys (recall/command (assoc-in hermetic [:env "CODEX_THREAD_ID"] "codex-here") ["current"])
                            [:state :from])))
        (is (= {:indexed 0 :removed 0} (select-keys (run hermetic "index") [:indexed :removed]))))
      (is (= {:indexed 0 :removed 0} (select-keys (run ctx "index") [:indexed :removed])) "no rows were dropped")
      (is (= ["codex-here" "claude-elsewhere" "invented-codex-root" "invented-claude-root"]
             (ids (run ctx "list" "--all")))))))

(deftest a-file-that-cannot-be-indexed-is-no-reason-to-run-cj-recall-index
  (with-ctx
    (fn [root ctx]
      (write! root "codex/archived_sessions/broken.jsonl.zst" (json/write-str {:text "{}\n" :exit 3}))
      (let [r (run (assoc ctx :zstd (decoder! root)) "search" "nothing-matches-this")]
        (is (= {:fresh? false :pending 0} (:index r)))
        (is (= {:decompression-failed 1} (:diagnostic-counts r)))
        (is (= recall/unindexed-note (:note r))))
      (testing "nor is a compressed file without zstd"
        (let [r (run ctx "search" "nothing-matches-this")]
          (is (= recall/unindexed-note (:note r)))
          (is (= (recall/compressed-hint) (:hint r))))))))

(deftest a-file-over-the-expanded-limit-is-read-once-and-reported
  ;; It is recorded as skipped, so queries neither decompress it again nor
  ;; count it as pending and ask for cj recall index.
  (with-ctx
    (fn [root ctx]
      (let [big (write! root "codex/archived_sessions/rollout-big.jsonl.zst"
                        (json/write-str {:text (jsonl [{"type" "session_meta" "timestamp" "2026-10-07T00:00:00Z"
                                                        "payload" {"id" "codex-big" "cwd" "/invented/project"}}])
                                         :repeat 10}))
            log (str root "/decoded.log")
            zstd (write! root "bin/logging-zstd" (str "#!/bin/sh\necho \"$6\" >> " (python/sh-quote log) "\nexec "
                                                      (python/sh-quote (decoder! root)) " \"$@\"\n"))
            _ (.setExecutable (io/file zstd) true)
            ctx (assoc ctx :zstd zstd)]
        (with-redefs [recall/refresh-options (assoc recall/refresh-options :max-expanded-file-bytes 200)]
          (doseq [args [["search" "nothing-matches-this"] ["list"] ["show" "codex-big"]]]
            (let [r (apply run ctx args)]
              (is (= {:index {:fresh? true :pending 0} :complete? false
                      :diagnostic-counts {:expanded-file-byte-budget 1}}
                     (select-keys r [:index :complete? :diagnostic-counts]))
                  (pr-str args))))
          (is (= recall/unindexed-note (:note (run ctx "search" "nothing-matches-this"))))
          (is (= ["codex-here" "invented-claude-root"] (ids (run ctx "list"))))
          (testing "a lookup is inconclusive only for the skipped session's id"
            (is (= :inconclusive (:state (run ctx "show" "codex-big"))))
            (is (= {:state :not-found :complete? true} (select-keys (run ctx "show" "no-such-id") [:state :complete?])))
            (is (= {:state :found :complete? true} (select-keys (run ctx "show" "codex-here") [:state :complete?]))))
          (let [r (run ctx "index")]
            (is (= {:index {:fresh? true :pending 0} :complete? false :indexed 0 :skipped 1 :diagnostics []}
                   (select-keys r [:index :complete? :indexed :skipped :diagnostics])))
            (is (= [{:kind :expanded-file-byte-budget :path big :limit 200 :id "codex-big"}]
                   (mapv #(dissoc % :message) (:skipped-files r))))
            (is (nil? (:hint r)) "zstd was found"))
          (is (= [big] (str/split-lines (slurp log))) "decompressed once")
          (testing "or for any id while a skipped file's id was not read"
            (write! root "codex/archived_sessions/rollout-long.jsonl.zst"
                    (json/write-str {:text (str (apply str (repeat 300 "x")) "\n")}))
            (is (= {:state :inconclusive :complete? false}
                   (select-keys (run ctx "show" "no-such-id") [:state :complete?])))))))))

(defn- long-session!
  "A Claude session in the project of 3000 lines of about 1 KiB, then line
  3001 with zircon."
  [root]
  (write! root "claude/projects/-invented-project/long.jsonl"
          (jsonl (concat (for [n (range 3000)]
                           (claude-record "claude-long" (str "filler " n " " (apply str (repeat 1000 "x")))))
                         [(claude-record "claude-long" "the zircon line")]))))

(deftest transcripts-are-read-past-two-mib
  (let [at-the-hit #(mapv (fn [item] (select-keys item [:line :text]))
                          (:items (run % "transcript" "claude-long" "--around" "3001" "--limit" "1")))]
    (with-directory
      (fn [root]
        (let [ctx (homes! root)]
          (long-session! root)
          (is (= [{:line 3001 :text "the zircon line"}] (at-the-hit ctx)) "on the scan"))))
    (with-ctx
      (fn [root ctx]
        (long-session! root)
        (is (= {:session "claude-long" :line 3001} (select-keys (first (:hits (run ctx "search" "zircon")))
                                                                [:session :line])))
        (let [r (run ctx "transcript" "claude-long" "--around" "3001" "--limit" "1")]
          (is (true? (:complete? r)))
          (is (= [{:line 3001 :text "the zircon line"}] (at-the-hit ctx))))
        (testing "a line past what could be read says so"
          (with-redefs [recall/transcript-options (assoc recall/transcript-options :max-file-bytes 65536)]
            (let [r (run ctx "transcript" "claude-long" "--around" "3001" "--limit" "1")]
              (is (false? (:complete? r)))
              (is (str/includes? (:note r) "No item at or after line 3001")))))))))

(deftest the-index-reads-compressed-archives-with-zstd
  (with-ctx
    (fn [root ctx]
      (write! root "codex/archived_sessions/rollout-packed.jsonl.zst"
              (json/write-str
                {:text (jsonl [{"type" "session_meta" "timestamp" "2026-10-07T00:00:00Z"
                                "payload" {"id" "codex-packed" "cwd" "/invented/project"}}
                               {"type" "response_item"
                                "payload" {"type" "message" "role" "user"
                                           "content" [{"type" "input_text" "text" "A compressed topaz note."}]}}])}))
      (testing "without zstd it is skipped, and the result says so"
        (let [r (run ctx "list")]
          (is (= ["codex-here" "invented-claude-root"] (ids r)))
          (is (false? (:complete? r)))
          (is (= {:compressed-unsupported 1} (:diagnostic-counts r)))
          (is (= (recall/compressed-hint) (:hint r))))
        (let [r (run ctx "index")]
          (is (= {:skipped 1 :skipped-files []} (select-keys r [:skipped :skipped-files])))
          (is (= (recall/compressed-hint) (:hint r)) "cj recall index says so too")))
      (testing "with zstd it is indexed"
        (let [r (run (assoc ctx :zstd (decoder! root)) "list")]
          (is (= ["codex-packed" "codex-here" "invented-claude-root"] (ids r)))
          (is (true? (:complete? r)))
          (is (nil? (:hint r))))))))
