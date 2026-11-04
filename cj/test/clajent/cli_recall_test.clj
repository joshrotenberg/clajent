(ns clajent.cli-recall-test
  (:require [clajent.cli :as cli]
            [clajent.cli.recall :as recall]
            [clajent.python-fixtures :as python]
            [clajent.tools-test-support :refer [with-directory write! error-data]]
            [clojure.data.json :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- fixture [path] (slurp (python/fixture-path (str "recall/" path)) :encoding "UTF-8"))

(defn- jsonl [records] (str (str/join "\n" (map json/write-str records)) "\n"))

(defn homes!
  "Claude and Codex homes under root from test/fixtures/recall, plus a Claude
  session in another project and a Codex session recorded in /invented/project.
  Returns a cj recall ctx for /invented/project without a pod (the scan)."
  [root]
  (write! root "claude/projects/-invented-project/root.jsonl" (fixture "claude/project/root.jsonl"))
  (write! root "claude/projects/-invented-project/invented-claude-root/subagents/agent-child.jsonl"
          (fixture "claude/project/invented-claude-root/subagents/agent-child.jsonl"))
  (write! root "claude/projects/-elsewhere/other.jsonl"
          (jsonl [{"type" "user" "sessionId" "claude-elsewhere" "cwd" "/elsewhere"
                   "timestamp" "2026-10-03T00:00:00Z" "message" {"content" "Elsewhere parser notes."}}]))
  (write! root "codex/archived_sessions/rollout.jsonl" (fixture "codex/archived_sessions/rollout.jsonl"))
  (write! root "codex/sessions/2026/10/04/rollout-here.jsonl"
          (jsonl [{"type" "session_meta" "timestamp" "2026-10-04T00:00:00Z"
                   "payload" {"id" "codex-here" "cwd" "/invented/project"}}
                  {"type" "response_item" "payload" {"type" "message" "role" "user"
                                                     "content" [{"type" "input_text" "text" "Rename the parser module."}]}}]))
  {:cwd "/invented/project" :home "/nonexistent"
   :env {"CLAUDE_CONFIG_DIR" (str root "/claude") "CODEX_HOME" (str root "/codex")}})

(defn- run [ctx & args] (recall/command ctx args))
(defn- ids [result] (mapv :id (:sessions result)))

(deftest homes-and-project-directory
  (is (= "-Users-me-src-my-app-v1-2" (recall/claude-project-dir "/Users/me/src/my_app.v1.2")))
  (is (= {:claude "/h/.claude" :codex "/h/.codex"} (recall/homes {:env {} :home "/h"})))
  (is (= {:claude "/c" :codex "/x"}
         (recall/homes {:env {"CLAUDE_CONFIG_DIR" "/c/" "CODEX_HOME" "/x"} :home "/h"}))))

(deftest list-scopes-per-provider
  (with-directory
    (fn [root]
      (let [ctx (homes! root)]
        (testing "project scope: this Claude project and Codex sessions recorded here, newest first"
          (let [r (run ctx "list")]
            (is (= ["codex-here" "invented-claude-root"] (ids r)))
            (is (true? (:complete? r))) (is (map? (:diagnostic-counts r))) (is (= :project (:scope r)))
            (is (= :scan (:engine r))) (is (not (contains? r :index)))
            (is (= {:id "invented-claude-root" :provider :claude :title "Please inspect the parser λ 🦀 tests."
                    :cwd "/invented/project" :started-at "2026-10-01T00:00:00Z"
                    :last-event-at "2026-10-01T00:00:00Z"}
                   (second (:sessions r))))))
        (testing "--all reads every project"
          (is (= ["codex-here" "claude-elsewhere" "invented-codex-root" "invented-claude-root"]
                 (ids (run ctx "list" "--all")))))
        (testing "--provider and --recent"
          (is (= ["codex-here"] (ids (run ctx "list" "--provider" "codex"))))
          (is (= ["invented-claude-root"] (ids (run ctx "list" "--provider" "claude"))))
          (let [r (run ctx "list" "--all" "--recent" "1")]
            (is (= ["codex-here"] (ids r))) (is (true? (:more-results? r)))))
        (testing "timestamps with offsets sort by instant, unparseable ones last"
          (write! root "claude/projects/-invented-project/offset.jsonl"
                  (jsonl [{"type" "user" "sessionId" "claude-offset" "cwd" "/invented/project"
                           "timestamp" "2026-10-04T01:00:00+02:00" "message" {"content" "Offset."}}]))
          (write! root "claude/projects/-invented-project/bad-time.jsonl"
                  (jsonl [{"type" "user" "sessionId" "claude-bad-time" "cwd" "/invented/project"
                           "timestamp" "yesterday" "message" {"content" "No time."}}]))
          (is (= ["codex-here" "claude-offset" "invented-claude-root" "claude-bad-time"] (ids (run ctx "list")))))
        (testing "missing homes give an empty complete result"
          (let [r (recall/command (assoc ctx :env {} :home (str root "/none")) ["list"])]
            (is (= [] (:sessions r))) (is (true? (:complete? r)))))))))

(deftest show-and-transcript
  (with-directory
    (fn [root]
      (let [ctx (homes! root)]
        (let [r (run ctx "show" "invented-claude-root")]
          (is (= :found (:state r))) (is (true? (:complete? r)))
          (is (= "/invented/project" (get-in r [:session :cwd]))))
        (testing "a Codex session from another directory is out of project scope"
          (is (= :not-found (:state (run ctx "show" "invented-codex-root"))))
          (is (= :found (:state (run ctx "show" "invented-codex-root" "--all")))))
        (testing "--provider limits the lookup to one provider"
          (is (= :found (:state (run ctx "show" "codex-here" "--provider" "codex"))))
          (is (= :not-found (:state (run ctx "show" "codex-here" "--provider" "claude")))))
        (let [r (run ctx "transcript" "invented-codex-root" "--all")]
          (is (= [2 3] (mapv :line (:items r))))
          (is (= ["Count the parser tests." "There are 12 parser tests."] (mapv :text (:items r))))
          (is (contains? r :diagnostic-counts)))
        (let [r (run ctx "transcript" "invented-claude-root" "--around" "2" "--limit" "1")]
          (is (= [{:type :assistant :line 2 :text "The parser tests pass." :text-truncated? false :timestamp nil}]
                 (mapv #(select-keys % [:type :line :text :text-truncated? :timestamp]) (:items r))))
          (is (true? (:more-before? r))) (is (false? (:more-after? r))))
        (let [r (run ctx "transcript" "no-such-id")]
          (is (= :not-found (:state r))) (is (= :project (:scope r))) (is (nil? (:note r))))
        (is (= :all (:scope (run ctx "transcript" "invented-codex-root" "--all"))))
        (testing "show and transcript add the same note when an incomplete scan finds nothing"
          (with-redefs [recall/scan-options {:max-files 1}]
            (doseq [sub ["show" "transcript"]]
              (let [r (run ctx sub "no-such-id" "--all")]
                (is (false? (:complete? r)) sub) (is (= recall/incomplete-note (:note r)) sub)))))))))

(deftest transcript-pages-past-one-page
  (with-directory
    (fn [root]
      (let [ctx (homes! root)]
        (write! root "claude/projects/-invented-project/long.jsonl"
                (jsonl (cons {"type" "mystery" "sessionId" "claude-long"}
                             (for [i (range 2 1202)]
                               {"type" "user" "sessionId" "claude-long" "cwd" "/invented/project"
                                "message" {"content" (str "Message " i ".")}}))))
        (let [r (run ctx "transcript" "claude-long" "--around" "1100" "--limit" "4")]
          (is (= [1098 1099 1100 1101] (mapv :line (:items r))))
          (is (= "Message 1100." (:text (nth (:items r) 2))))
          (is (true? (:more-before? r))) (is (true? (:more-after? r)))
          (is (pos? (get-in r [:diagnostic-counts :unknown-record])))
          (is (= (:diagnostic-counts (run ctx "transcript" "claude-long" "--around" "10" "--limit" "4"))
                 (:diagnostic-counts r))
              "every page reads the whole file, so its diagnostics are not counted per page"))
        (testing "an excerpts tail over two pages counts the file's diagnostics as one page does"
          (let [real recall/scan
                pages (atom 0)
                one-page (recall/excerpts ctx "claude-long" {:lines [10] :limit 4})]
            (with-redefs [recall/scan (fn [ctx op & more]
                                        (when (= :transcript op) (swap! pages inc))
                                        (apply real ctx op more))]
              (let [r (recall/excerpts ctx "claude-long" {:tail? true :limit 1100})]
                (is (= 2 @pages))
                (is (= (range 102 1202) (mapv :line (:items r))))
                (is (pos? (get-in r [:read :diagnostic-counts :unknown-record])))
                (is (= (:read one-page) (:read r)))
                (is (= (select-keys one-page [:complete? :diagnostic-counts])
                       (select-keys r [:complete? :diagnostic-counts])))))))
        (testing "a diagnostic only an earlier page saw is kept"
          (let [real recall/scan
                pages (atom 0)]
            (with-redefs [recall/scan (fn [ctx op & more]
                                        (cond-> (apply real ctx op more)
                                          (and (= :transcript op) (= 1 (swap! pages inc)))
                                          (-> (assoc :complete? false) (assoc-in [:diagnostic-counts :archive-changed] 1))))]
              (let [r (run ctx "transcript" "claude-long" "--around" "1100" "--limit" "4")]
                (is (= 2 @pages))
                (is (false? (:complete? r)))
                (is (= 1 (get-in r [:diagnostic-counts :archive-changed])))
                (is (pos? (get-in r [:diagnostic-counts :unknown-record]))))
              (reset! pages 0)
              (let [r (recall/excerpts ctx "claude-long" {:tail? true :limit 1100})]
                (is (= 2 @pages))
                (is (= {:complete? false :archive-changed 1}
                       {:complete? (:complete? (:read r)) :archive-changed (get-in r [:read :diagnostic-counts :archive-changed])})
                    "in a tail as well")))))))))

(deftest excerpts-read-windows-with-one-lookup
  (with-directory
    (fn [root]
      (let [ctx (homes! root)
            lookups (atom 0)
            reads (atom 0)
            real recall/scan
            lines #(mapv :line (:items %))]
        (write! root "claude/projects/-invented-project/long.jsonl"
                (jsonl (for [i (range 1 1201)]
                         {"type" "user" "sessionId" "claude-long" "cwd" "/invented/project"
                          "message" {"content" (str "Message " i ".")}})))
        (with-redefs [recall/scan (fn [ctx op & more]
                                    (case op :find (swap! lookups inc) :transcript (swap! reads inc) nil)
                                    (apply real ctx op more))]
          (let [r (recall/excerpts ctx "claude-long" {:provider :claude :lines [10 11 100 1100] :limit 4})]
            (is (= 1 @lookups) "one lookup for every window")
            (is (= (concat [8 9 10 11] [98 99 100 101] [1098 1099 1100 1101]) (lines r))
                "line 11 is in the window around line 10")
            (is (= {:state :found :complete? true :diagnostic-counts {} :engine :scan}
                   (select-keys r [:state :complete? :diagnostic-counts :engine])))
            (is (= "claude-long" (get-in r [:session :id])))
            (is (= "Message 1100." (:text (nth (:items r) 10))))
            (is (not (contains? r :missed-lines))))
          (reset! reads 0)
          (is (= [1197 1198 1199 1200] (lines (recall/excerpts ctx "claude-long" {:tail? true :limit 4}))))
          (is (= 1 @reads) "the tail of a session past one page is one read")
          (reset! reads 0)
          (is (= (range 101 1201) (lines (recall/excerpts ctx "claude-long" {:tail? true :limit 1100})))
              "a tail longer than a page is read a page at a time")
          (is (= 2 @reads)))
        (is (= [8 9 10 11 12 13 14] (lines (recall/excerpts ctx "claude-long" {:lines [10 13] :limit 4})))
            "line 13 is past the first window, so it has its own, and overlapping windows merge")
        (is (= [1 2] (lines (recall/excerpts ctx "invented-claude-root" {:tail? true :limit 30}))))
        (testing "a line past the items read gets no window, and is named"
          (let [r (recall/excerpts ctx "invented-claude-root" {:lines [2 999] :limit 4})]
            (is (= [1 2] (lines r)))
            (is (= [999] (:missed-lines r))))
          (is (= [50 999] (:missed-lines (recall/excerpts ctx "invented-claude-root" {:lines [999 2 50 999] :limit 4})))
              "once each, in line order")
          (is (= {:state :found :items [] :missed-lines [999]}
                 (select-keys (recall/excerpts ctx "invented-claude-root" {:lines [999] :limit 4})
                              [:state :items :missed-lines]))
              "not the last items read instead"))
        (testing "a Codex session recorded in another directory is out of project scope"
          (is (= {:state :not-found :items []}
                 (select-keys (recall/excerpts ctx "invented-codex-root" {:tail? true :limit 4}) [:state :items])))
          (is (= [2 3] (lines (recall/excerpts ctx "invented-codex-root" {:all? true :tail? true :limit 4})))))))))

(deftest search-scopes-and-hits
  (with-directory
    (fn [root]
      (let [ctx (homes! root)
            hits (fn [& args] (set (map (juxt :session :line) (:hits (apply run ctx "search" args)))))]
        (is (= #{["invented-claude-root" 1] ["invented-claude-root" 2] ["codex-here" 2]} (hits "parser")))
        (is (= #{["invented-claude-root" 1] ["invented-claude-root" 2] ["codex-here" 2]
                 ["claude-elsewhere" 1] ["invented-codex-root" 2] ["invented-codex-root" 3]}
               (hits "parser" "--all")))
        (is (= #{["codex-here" 2]} (hits "rename" "PARSER" "--provider" "codex")))
        (testing "project scope drops Codex hits recorded in another directory"
          (is (= #{} (hits "count" "parser")))
          (is (= #{["invented-codex-root" 2]} (hits "count" "parser" "--all"))))
        (testing "an argument with whitespace is one phrase"
          (is (= #{["invented-claude-root" 2]} (hits "parser tests")))
          (is (= #{["invented-claude-root" 1] ["invented-claude-root" 2]} (hits "parser" "tests"))))
        (let [r (run ctx "search" "parser" "--limit" "1")]
          (is (= 1 (count (:hits r)))) (is (true? (:more-results? r))) (is (true? (:complete? r)))
          (is (= #{:session :provider :line :type :timestamp :text :text-truncated?} (set (keys (first (:hits r)))))))
        (testing ":exclude-sessions leaves sessions out before the page of hits is taken"
          (is (= #{["codex-here" 2]}
                 (set (map (juxt :session :line)
                           (:hits (recall/search ctx ["parser"] {:exclude-sessions [{:provider :claude :id "invented-claude-root"}]}))))))
          (write! root "claude/projects/-invented-project/a-busy.jsonl"
                  (jsonl (for [_ (range 1001)]
                           {"type" "user" "sessionId" "claude-busy" "cwd" "/invented/project" "message" {"content" "zebra"}})))
          (write! root "claude/projects/-invented-project/z-quiet.jsonl"
                  (jsonl [{"type" "user" "sessionId" "claude-quiet" "cwd" "/invented/project" "message" {"content" "zebra"}}]))
          (is (= #{"claude-busy"} (set (map :session (:hits (recall/search ctx ["zebra"] {:limit 2000})))))
              "the busy session fills the scan's page")
          (is (= [["claude-quiet" 1]]
                 (mapv (juxt :session :line)
                       (:hits (recall/search ctx ["zebra"] {:exclude-sessions [{:provider :claude :id "claude-busy"}]}))))))
        (testing "an incomplete scan with no hits says the archive was not fully searched"
          (with-redefs [recall/scan-options {:max-files 1}]
            (let [r (run ctx "search" "nothing-matches-this" "--all")]
              (is (false? (:complete? r))) (is (= [] (:hits r)))
              (is (pos? (get-in r [:diagnostic-counts :file-budget])))
              (is (= recall/incomplete-note (:note r)))
              (is (str/includes? (:note r) "not fully searched")))))
        (is (nil? (:note (run ctx "search" "nothing-matches-this"))))))))

(deftest current-session
  (with-directory
    (fn [root]
      (let [ctx (homes! root)]
        (let [r (recall/command (assoc-in ctx [:env "CLAUDE_CODE_SESSION_ID"] "invented-claude-root") ["current"])]
          (is (= :found (:state r))) (is (= "CLAUDE_CODE_SESSION_ID" (:from r)))
          (is (= "invented-claude-root" (get-in r [:session :id]))))
        (let [r (recall/command (assoc-in ctx [:env "CODEX_THREAD_ID"] "codex-here") ["current"])]
          (is (= :codex (get-in r [:session :provider]))))
        (testing "a Codex subagent inside a Claude session sees its own thread"
          (let [r (recall/command (update ctx :env assoc "CLAUDE_CODE_SESSION_ID" "invented-claude-root"
                                          "CODEX_THREAD_ID" "codex-here") ["current"])]
            (is (= "CODEX_THREAD_ID" (:from r))) (is (= "codex-here" (get-in r [:session :id]))))
          (is (= [{:provider :codex :id "codex-here" :from "CODEX_THREAD_ID"}
                  {:provider :claude :id "invented-claude-root" :from "CLAUDE_CODE_SESSION_ID"}]
                 (recall/current-ids {"CLAUDE_CODE_SESSION_ID" "invented-claude-root" "CODEX_THREAD_ID" "codex-here"}))
              "current-ids names both, the inner one first")
          (is (= [] (recall/current-ids {"CODEX_THREAD_ID" ""}))))
        (testing "from a subdirectory the session is still found"
          (let [r (recall/command (-> ctx (assoc :cwd "/invented/project/sub/dir")
                                      (assoc-in [:env "CLAUDE_CODE_SESSION_ID"] "invented-claude-root"))
                                  ["current"])]
            (is (= :found (:state r))))
          (let [r (recall/command (-> ctx (assoc :cwd "/invented/project/sub/dir")
                                      (assoc-in [:env "CODEX_THREAD_ID"] "codex-here"))
                                  ["current"])]
            (is (= :found (:state r)))))
        (is (= :unknown (:state (run ctx "current"))))))))

(deftest invalid-arguments
  (with-directory
    (fn [root]
      (let [ctx (homes! root)]
        (doseq [args [[] ["nope"] ["show"] ["show" "a" "b"] ["list" "extra"] ["list" "--recent" "0"]
                      ["list" "--provider" "gpt"] ["list" "--bogus"] ["search"] ["search" "\"\""]
                      ["transcript" "x" "--around"] ["current" "extra"] ["current" "--all"]
                      ["index" "extra"] ["index" "--all"] ["list" "--rebuild"] ["search" "x" "--rebuild"]]]
          (is (= :invalid-input (:kind (error-data #(recall/command ctx args)))) (pr-str args)))))))

(deftest help-anywhere-in-the-arguments
  (doseq [args [["recall" "--help"] ["recall" "-h"] ["recall" "list" "--help"] ["recall" "search" "-h"]]]
    (is (= (str recall/usage "\n") (with-out-str (cli/dispatch args))) (pr-str args))))
