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

(defn- decoder! [root] (python/script! (io/file root "bin" "zstd") "test/fixtures/recall_decoder.py"))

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
                :diagnostics []}
               r))
        (is (= [(str "indexing into " file) "indexed 2 files (2 items), 3 pending"
                "indexed 4 files (6 items), 1 pending" "indexed 5 files (7 items), 0 pending"]
               @lines)))
      (is (= {:indexed 0 :removed 0} (select-keys (run ctx "index") [:indexed :removed])) "nothing changed")
      (is (= {:rebuilt? true :indexed 5 :items 7 :index {:fresh? true :pending 0}}
             (select-keys (run ctx "index" "--rebuild") [:rebuilt? :indexed :items :index])))
      (is (= ["codex-here" "invented-claude-root"] (ids (run ctx "list")))))))

(deftest index-command-finishes-past-files-that-cannot-be-read
  ;; A file that fails stays pending and is read again in every batch; with
  ;; batches of one, these two would otherwise hold the rest back for ever.
  (with-ctx
    (fn [root ctx]
      (doseq [n (range 2)]
        (write! root (str "codex/archived_sessions/a-" n ".jsonl.zst") (json/write-str {:text "{}\n" :exit 3})))
      (let [r (with-redefs [recall/refresh-options {:max-files 1 :max-bytes 67108864}]
                (run (assoc ctx :zstd (decoder! root)) "index"))]
        (is (= {:files 7 :indexed 5 :complete? false :diagnostic-counts {:decompression-failed 2}
                :index {:fresh? false :pending 0}}
               (select-keys r [:files :indexed :complete? :diagnostic-counts :index])))
        (is (= [:decompression-failed :decompression-failed] (mapv :kind (:diagnostics r))))))))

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
          (is (= (recall/compressed-hint) (:hint r)))))
      (testing "with zstd it is indexed"
        (let [r (run (assoc ctx :zstd (decoder! root)) "list")]
          (is (= ["codex-packed" "codex-here" "invented-claude-root"] (ids r)))
          (is (true? (:complete? r)))
          (is (nil? (:hint r))))))))
