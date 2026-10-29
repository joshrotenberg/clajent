(ns clajent.cli-recall-test
  (:require [clajent.cli.recall :as recall]
            [clajent.tools-test-support :refer [with-directory write! error-data]]
            [clojure.data.json :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- fixture [path] (slurp (str "test/fixtures/recall/" path) :encoding "UTF-8"))

(defn- jsonl [records] (str (str/join "\n" (map json/write-str records)) "\n"))

(defn- homes!
  "Claude and Codex homes under root from test/fixtures/recall, plus a Claude
  session in another project and a Codex session recorded in /invented/project."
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
        (let [r (run ctx "transcript" "invented-codex-root" "--all")]
          (is (= [2 3] (mapv :line (:items r))))
          (is (= ["Count the parser tests." "There are 12 parser tests."] (mapv :text (:items r))))
          (is (contains? r :diagnostic-counts)))
        (let [r (run ctx "transcript" "invented-claude-root" "--around" "2" "--limit" "1")]
          (is (= [{:type :assistant :line 2 :text "The parser tests pass." :text-truncated? false :timestamp nil}]
                 (mapv #(select-keys % [:type :line :text :text-truncated? :timestamp]) (:items r))))
          (is (true? (:more-before? r))) (is (false? (:more-after? r))))
        (is (= :not-found (:state (run ctx "transcript" "no-such-id"))))))))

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
        (let [r (run ctx "search" "parser" "--limit" "1")]
          (is (= 1 (count (:hits r)))) (is (true? (:more-results? r))) (is (true? (:complete? r)))
          (is (= #{:session :provider :line :type :timestamp :text :text-truncated?} (set (keys (first (:hits r)))))))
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
        (is (= :unknown (:state (run ctx "current"))))))))

(deftest invalid-arguments
  (with-directory
    (fn [root]
      (let [ctx (homes! root)]
        (doseq [args [[] ["nope"] ["show"] ["show" "a" "b"] ["list" "extra"] ["list" "--recent" "0"]
                      ["list" "--provider" "gpt"] ["list" "--bogus"] ["search"] ["search" "\"\""]
                      ["transcript" "x" "--around"]]]
          (is (= :invalid-input (:kind (error-data #(recall/command ctx args)))) (pr-str args)))))))
