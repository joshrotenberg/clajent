(ns clajent.recall-test
  "Recall over fixture archives in a temp directory: never the real ones.
  Needs pod-sqlite and zstd on the PATH."
  (:require [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [clajent.mcp.recall :as mcp-recall]
            [clajent.recall :as recall]
            [presa.client :as client]
            [presa.server :as server]))

(defn- on-path? [cmd]
  (some #(.canExecute (io/file % cmd)) (str/split (or (System/getenv "PATH") "") #":")))

(def available?
  "Recall's index needs pod-sqlite (loaded as a babashka pod) and zstd."
  (and (System/getProperty "babashka.version") (on-path? "pod-sqlite") (on-path? "zstd")))

(defmacro deftest-recall
  "A deftest that is skipped, with a note, where recall cannot run."
  [name & body]
  `(deftest ~name
     (if available?
       (do ~@body)
       (println (str "skipping " '~name ": needs Babashka with pod-sqlite and zstd on the PATH")))))

(defn- temp-dir []
  (.toFile (java.nio.file.Files/createTempDirectory "recall" (make-array java.nio.file.attribute.FileAttribute 0))))

(defn- write-jsonl! [^java.io.File f records]
  (io/make-parents f)
  (spit f (str (str/join "\n" (map json/write-str records)) "\n")))

(def codex-id "019b1e96-6935-7a02-a61e-325504b0b832")
(def zst-id "019b1e96-6935-7a02-a61e-325504b0b833")

(defn- fixture
  "Archives under a temp directory: a Claude session, a Codex rollout and a
  compressed one. {:dir :roots :claude-file}."
  []
  (let [dir (temp-dir)
        claude (io/file dir "claude/proj/c1.jsonl")
        codex (io/file dir (str "codex/2026/11/01/rollout-2026-11-01T00-00-00-" codex-id ".jsonl"))
        zst (io/file dir (str "codex/2026/11/02/rollout-2026-11-02T00-00-00-" zst-id ".jsonl"))]
    (write-jsonl! claude
                  [{"type" "user" "sessionId" "c1" "cwd" "/work/presa" "timestamp" "2026-11-03T10:00:00Z"
                    "message" {"role" "user" "content" "find the flaky subscription test"}}
                   {"type" "assistant" "sessionId" "c1" "timestamp" "2026-11-03T10:00:05Z"
                    "message" {"content" [{"type" "text" "text" "The flaky one is in subscriptions_test."}
                                          {"type" "tool_use" "name" "Bash" "input" {"command" "grep -n listen test"}}]}}
                   {"type" "mystery-record"}])
    (write-jsonl! codex
                  [{"type" "session_meta" "timestamp" "2026-11-01T09:00:00Z" "payload" {"id" codex-id "cwd" "/work/clajent"}}
                   {"type" "response_item" "timestamp" "2026-11-01T09:00:01Z"
                    "payload" {"type" "message" "role" "user"
                               "content" [{"type" "input_text" "text" "<environment_context>cwd</environment_context>"}]}}
                   {"type" "response_item" "timestamp" "2026-11-01T09:00:02Z"
                    "payload" {"type" "message" "role" "user" "content" [{"type" "input_text" "text" "narrow main to the wrappers"}]}}
                   {"type" "response_item" "timestamp" "2026-11-01T09:00:09Z"
                    "payload" {"type" "message" "role" "assistant" "content" [{"type" "output_text" "text" "Done: 23 namespaces removed."}]}}])
    (write-jsonl! zst
                  [{"type" "session_meta" "timestamp" "2026-11-02T08:00:00Z" "payload" {"id" zst-id "cwd" "/work/presa"}}
                   {"type" "response_item" "timestamp" "2026-11-02T08:00:01Z"
                    "payload" {"type" "message" "role" "user"
                               "content" [{"type" "input_text" "text" "rotate the key sk-ant-abcdefghijklmnopqrstuvwxyz0123"}]}}])
    (let [p (.start (ProcessBuilder. ^java.util.List ["zstd" "-q" "--rm" (str zst)]))]
      (.waitFor p))
    {:dir dir :claude-file claude
     :roots [{:provider :claude :path (str (io/file dir "claude"))}
             {:provider :codex :path (str (io/file dir "codex"))}]}))

(deftest-recall indexing-and-reading
  (let [{:keys [dir roots claude-file]} (fixture)
        idx (recall/open {:db (str (io/file dir "recall.db")) :roots roots})]
    (try
      (is (= {:indexed 3 :removed 0 :pending 0 :fresh? true} (dissoc (recall/refresh! idx) :records)))
      (testing "a second refresh has nothing to do"
        (is (= 0 (:indexed (recall/refresh! idx)))))
      (testing "sessions, newest first, with ids, working directories and titles"
        (is (= [["c1" :claude "/work/presa" "find the flaky subscription test"]
                [zst-id :codex "/work/presa" "rotate the key [redacted:anthropic]"]
                [codex-id :codex "/work/clajent" "narrow main to the wrappers"]]
               (mapv (juxt :session_id :provider :cwd :title) (recall/sessions idx {}))))
        (is (= [codex-id] (mapv :session_id (recall/sessions idx {:cwd "/work/clajent"}))))
        (is (= ["c1"] (mapv :session_id (recall/sessions idx {:provider :claude})))))
      (testing "search: words and phrases, with the item index for the transcript"
        (let [[hit] (recall/search idx "flaky subscriptions_test" {})]
          (is (= "c1" (get-in hit [:session :session_id])))
          (is (= 1 (:index hit)))
          (is (re-find #"\[flaky\]" (:snippet hit))))
        (is (= [codex-id] (map #(get-in % [:session :session_id]) (recall/search idx "\"23 namespaces\"" {}))))
        (is (empty? (recall/search idx "flaky" {:exclude-session "c1"})))
        (is (empty? (recall/search idx "environment_context" {})) "Codex's injected blocks are not indexed")
        (testing "FTS5 syntax in a query is text"
          (is (empty? (recall/search idx "flaky OR NOT (" {})))))
      (testing "secrets are redacted in the index, not only in output"
        (is (empty? (recall/search idx "abcdefghijklmnopqrstuvwxyz0123" {})))
        (is (seq (recall/search idx "rotate" {}))))
      (testing "transcripts page by item and redact"
        (let [t (recall/transcript idx "c1" {:limit 2})]
          (is (= 3 (:total t)))
          (is (= 1 (:omitted t)) "an unknown record is counted, not dropped silently")
          (is (= [:user :assistant] (mapv :type (:items t))))
          (is (= 2 (:next-offset t))))
        (is (= :tool-call (:type (first (:items (recall/transcript idx "c1" {:offset 2}))))))
        (is (re-find #"\[redacted:anthropic\]" (:text (first (:items (recall/transcript idx (subs zst-id 0 12) {})))))
            "an id prefix finds the session, and a compressed rollout reads"))
      (testing "a changed file is reindexed and a deleted one forgotten"
        (spit claude-file (str (json/write-str {"type" "user" "sessionId" "c1" "timestamp" "2026-11-04T00:00:00Z"
                                                "message" {"role" "user" "content" "one more about websockets"}})
                               "\n")
              :append true)
        (.setLastModified claude-file (+ 5000 (System/currentTimeMillis)))
        (is (= 1 (:indexed (recall/refresh! idx))))
        (is (seq (recall/search idx "websockets" {})))
        (io/delete-file claude-file)
        (is (= 1 (:removed (recall/refresh! idx))))
        (is (empty? (recall/search idx "flaky" {})))
        (is (nil? (recall/find-session idx "c1"))))
      (finally (recall/close! idx)))))

(deftest-recall recall-tools
  (let [{:keys [dir roots]} (fixture)
        p (mcp-recall/part {:db (str (io/file dir "recall.db")) :roots roots})
        c (client/connect (client/in-process (server/server {:name "t" :version "1" :tools (:tools p)})))
        call (fn [tool args] (get (client/call-tool c tool args) "structuredContent"))]
    (try
      (is (= ["search" "sessions" "transcript"] (sort (map #(get % "name") (client/list-tools c)))))
      (is (= "c1" (get-in (call "search" {"query" "flaky"}) ["hits" 0 "session" "session_id"])))
      (is (true? (get-in (call "search" {"query" "flaky"}) ["index" "fresh?"])))
      (is (= 1 (count (get (call "sessions" {"provider" "claude"}) "sessions"))))
      (is (= "user" (get-in (call "transcript" {"session" "c1"}) ["items" 0 "type"])))
      (is (get (client/call-tool c "transcript" {"session" "nope"}) "isError"))
      (finally (client/close c) ((:close! p))))))

(deftest-recall what-is-not-indexed
  (let [dir (temp-dir)
        child-id "019b1e96-6935-7a02-a61e-325504b0b834"
        child (io/file dir (str "codex/2026/11/03/rollout-2026-11-03T00-00-00-" child-id ".jsonl"))
        claude (io/file dir "claude/proj/c2.jsonl")]
    (write-jsonl! child
                  [{"type" "session_meta" "payload" {"id" child-id "cwd" "/w" "forked_from_id" codex-id
                                                     "subagent_history_start_ordinal" 2
                                                     "source" {"subagent" {"thread_spawn" {"agent_nickname" "x"}}}}}
                   {"type" "response_item" "payload" {"type" "message" "role" "user"
                                                      "content" [{"type" "input_text" "text" "the parent's question"}]}}
                   {"type" "response_item" "payload" {"type" "message" "role" "user"
                                                      "content" [{"type" "input_text" "text" "the child's own task"}]}}])
    (write-jsonl! claude
                  [{"type" "user" "sessionId" "c2" "isMeta" true "message" {"role" "user" "content" "skill body text"}}
                   {"type" "user" "sessionId" "c2" "message" {"role" "user" "content" "what I typed"}}])
    (let [idx (recall/open {:db (str (io/file dir "recall.db"))
                            :roots [{:provider :claude :path (str (io/file dir "claude"))}
                                    {:provider :codex :path (str (io/file dir "codex"))}]})]
      (try
        (recall/refresh! idx)
        (testing "a forked child's copy of its parent's history is skipped"
          (is (empty? (recall/search idx "parent's" {:subagents? true})))
          (is (seq (recall/search idx "child's" {:subagents? true})))
          (is (= 1 (:inherited (recall/read-session {:provider :codex :path (str child) :root (str dir)})))))
        (testing "a session whose source names a subagent is one"
          (is (empty? (recall/sessions idx {:provider :codex})))
          (is (= [child-id] (mapv :session_id (recall/sessions idx {:provider :codex :subagents? true})))))
        (testing "Claude meta records are kept but not indexed, and do not title the session"
          (is (empty? (recall/search idx "skill" {})))
          (is (= "what I typed" (:title (recall/find-session idx "c2"))))
          (is (true? (:injected? (first (:items (recall/transcript idx "c2" {})))))))
        (finally (recall/close! idx))))))

(deftest-recall titles-without-injected-text
  (let [dir (temp-dir)
        codex-app-id "019b1e96-6935-7a02-a61e-325504b0b835"
        codex-plugins-id "019b1e96-6935-7a02-a61e-325504b0b836"
        claude (fn [n records] (write-jsonl! (io/file dir (str "claude/proj/" n ".jsonl")) records))
        user (fn [id text] {"type" "user" "sessionId" id "message" {"role" "user" "content" text}})]
    (claude "c3" [(user "c3" "fix the parser\n\n<system-reminder>\n<session-mentions>[[x]]</session-mentions>\n</system-reminder>")])
    (claude "c4" [(user "c4" "<system-reminder>context</system-reminder>")
                  (user "c4" "the second prompt")
                  {"type" "ai-title" "aiTitle" "Named by Claude Code" "sessionId" "c4"}
                  {"type" "custom-title" "customTitle" "first name" "sessionId" "c4"}
                  {"type" "custom-title" "customTitle" "named by me" "sessionId" "c4"}])
    (claude "c5" [(user "c5" "a prompt") {"type" "ai-title" "aiTitle" "Named by Claude Code" "sessionId" "c5"}])
    (write-jsonl! (io/file dir (str "codex/2026/11/05/rollout-2026-11-05T00-00-00-" codex-app-id ".jsonl"))
                  [{"type" "session_meta" "payload" {"id" codex-app-id "cwd" "/w"}}
                   {"type" "response_item"
                    "payload" {"type" "message" "role" "user"
                               "content" [{"type" "input_text" "text" "<external_codex_apps_open_page>{\"page_id\":null}</external_codex_apps_open_page>"}]}}
                   {"type" "response_item"
                    "payload" {"type" "message" "role" "user" "content" [{"type" "input_text" "text" "what I asked Codex"}]}}])
    (write-jsonl! (io/file dir (str "codex/2026/11/05/rollout-2026-11-05T00-00-01-" codex-plugins-id ".jsonl"))
                  [{"type" "session_meta" "payload" {"id" codex-plugins-id "cwd" "/w"}}
                   {"type" "response_item"
                    "payload" {"type" "message" "role" "user"
                               "content" [{"type" "input_text" "text" "<recommended_plugins>\nHere is a list of plugins that are available but not installed.\n\n- Slack (slack@curated)\n</recommended_plugins>"}
                                          {"type" "input_text" "text" "# AGENTS.md instructions for /w\n\n<INSTRUCTIONS>\nhouse rules\n</INSTRUCTIONS>"}
                                          {"type" "input_text" "text" "<environment_context>\n  <cwd>/w</cwd>\n</environment_context>"}]}}
                   {"type" "response_item"
                    "payload" {"type" "message" "role" "user"
                               "content" [{"type" "input_text" "text" "<turn_aborted>\nThe user interrupted the previous turn on purpose.\n</turn_aborted>"}]}}
                   {"type" "response_item"
                    "payload" {"type" "message" "role" "user" "content" [{"type" "input_text" "text" "what I asked next"}]}}])
    (let [idx (recall/open {:db (str (io/file dir "recall.db"))
                            :roots [{:provider :claude :path (str (io/file dir "claude"))}
                                    {:provider :codex :path (str (io/file dir "codex"))}]})
          title #(:title (recall/find-session idx %))]
      (try
        (recall/refresh! idx)
        (testing "a reminder after the prompt is cut from the title and not indexed"
          (is (= "fix the parser" (title "c3")))
          (is (empty? (recall/search idx "session-mentions" {})))
          (is (seq (recall/search idx "parser" {}))))
        (testing "a user item that is only reminders is injected and titles nothing"
          (is (true? (:injected? (first (:items (recall/transcript idx "c4" {})))))))
        (testing "the last custom-title wins, then the ai-title, then the first prompt"
          (is (= "named by me" (title "c4")))
          (is (= "Named by Claude Code" (title "c5"))))
        (testing "title records are not counted as omitted"
          (is (zero? (:omitted (recall/transcript idx "c4" {})))))
        (testing "Codex's apps page block is injected"
          (is (= "what I asked Codex" (title codex-app-id)))
          (is (empty? (recall/search idx "external_codex_apps_open_page" {}))))
        (testing "Codex's recommended plugins and aborted turn blocks are injected"
          (is (= "what I asked next" (title codex-plugins-id)))
          (is (empty? (recall/search idx "recommended_plugins" {})))
          (is (empty? (recall/search idx "turn_aborted" {}))))
        (finally (recall/close! idx))))))

(deftest-recall an-older-index-is-re-read
  (let [{:keys [dir roots]} (fixture)
        db (str (io/file dir "recall.db"))
        idx (recall/open {:db db :roots roots})]
    (recall/refresh! idx)
    ((requiring-resolve 'pod.joshrotenberg.sqlite/execute!) (:conn idx) "pragma user_version = 0" [])
    (recall/close! idx)
    (let [idx (recall/open {:db db :roots roots})]
      (try
        (is (= 3 (:indexed (recall/refresh! idx))) "every file is read again")
        (is (= 0 (:indexed (recall/refresh! idx))))
        (finally (recall/close! idx))))))

(deftest-recall the-index-is-owner-only
  (let [dir (temp-dir)
        db (io/file dir "kit/recall.db")
        mode #(java.nio.file.attribute.PosixFilePermissions/toString
               (java.nio.file.Files/getPosixFilePermissions (.toPath ^java.io.File %) (make-array java.nio.file.LinkOption 0)))
        idx (recall/open {:db (str db) :roots []})]
    (try
      (is (= "rw-------" (mode db)))
      (is (= "rwx------" (mode (.getParentFile db))))
      (finally (recall/close! idx)))
    (testing "an existing index is tightened"
      (java.nio.file.Files/setPosixFilePermissions
       (.toPath db) (java.nio.file.attribute.PosixFilePermissions/fromString "rw-r--r--"))
      (recall/close! (recall/open {:db (str db) :roots []}))
      (is (= "rw-------" (mode db))))))
