(ns clajent.recall-test
  "Recall over fixture archives in a temp directory: never the real ones.
  Needs pod-sqlite and zstd on the PATH."
  (:require [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [clajent.internal.redact :refer [redact]]
            [clajent.internal.recall-projection :as p]
            [clajent.mcp.recall :as mcp-recall]
            [clajent.recall :as recall]
            [presa.client :as client]
            [presa.server :as server]))

(deftest redaction
  (testing "complete credential values (#350)"
    (doseq [[before after]
            [["PASSWORD=\"my secret pass phrase\"" "PASSWORD=\"[redacted:assignment]\""]
             ["postgres://admin:Sup3rS3cretPw@db.example.com/x"
              "postgres://admin:[redacted:url]@db.example.com/x"]
             ["curl -u admin:hunter2secret" "curl -u admin:[redacted:curl]"]
             ["Authorization: Basic YWRtaW46aHVudGVyMnNlY3JldA=="
              "Authorization: Basic [redacted:basic]"]
             ["{\"password\": \"hunter2 is my pw\"}" "{\"password\": \"[redacted:assignment]\"}"]
             ["PASSWORD='my secret; pass, phrase' next" "PASSWORD='[redacted:assignment]' next"]
             ["PASSWORD=`my secret; pass, phrase` next" "PASSWORD=`[redacted:assignment]` next"]
             ["{\\\"password\\\": \\\"hunter2 is my pw\\\"}"
              "{\\\"password\\\": \\\"[redacted:assignment]\\\"}"]
             ["PASSWORD=abcdef, then continue the sentence." "PASSWORD=[redacted:assignment], then continue the sentence."]
             ["PASSWORD=abcdef; then continue the sentence." "PASSWORD=[redacted:assignment]; then continue the sentence."]
             ["curl --user admin:hunter2secret https://example.com"
              "curl --user admin:[redacted:curl] https://example.com"]
             ["PASSWORD=\"sk_live_abcdefghijklmnopqrstuvwx and more\"" "PASSWORD=\"[redacted:assignment]\""]
             ["API_TOKEN=sk-ant-abcdefghijklmnopqrstuvwxyz0123" "API_TOKEN=[redacted:anthropic]"]]]
      (is (= after (redact before)) before)
      (is (= after (redact after)) "redaction is idempotent")))
  (testing "review follow-ups (#350)"
    (doseq [[before after]
            [["password: \"pa\\\"ss word\" next" "password: \"[redacted:assignment]\" next"]
             ["\\\"password\\\": \\\"a\\\\\\\"b\\\" next" "\\\"password\\\": \\\"[redacted:assignment]\\\" next"]
             ["password: \"abc def with no closing quote" "password: \"[redacted:assignment]"]
             ["password: \"abc def\nnext line" "password: \"[redacted:assignment]\nnext line"]
             ["curl -s https://x.io -u admin:hunter2secret" "curl -s https://x.io -u admin:[redacted:curl]"]
             ["curl --user=admin:hunter2secret https://x.io" "curl --user=admin:[redacted:curl] https://x.io"]
             ["curl -uadmin:hunter2secret https://x.io" "curl -uadmin:[redacted:curl] https://x.io"]
             ["redis://:hunter2secret@cache.local:6379" "redis://:[redacted:url]@cache.local:6379"]
             ["postgres://u:p@ss@h/db" "postgres://u:[redacted:url]@h/db"]
             ["Authorization: Basic YWRtaW46aHVudGVyMg==" "Authorization: Basic [redacted:basic]"]
             ["{\"Authorization\": \"Basic YWRtaW46aHVudGVyMg==\"}" "{\"Authorization\": \"Basic [redacted:basic]\"}"]
             ["curl -H 'Authorization: Basic YWRtaW46aHVudGVyMg==' x" "curl -H 'Authorization: Basic [redacted:basic]' x"]]]
      (is (= after (redact before)) before)
      (is (= after (redact after)) "redaction is idempotent")))
  (testing "third review (#350)"
    (doseq [[before after]
            [["Authorization: Basic dTpw" "Authorization: Basic [redacted:basic]"]
             ["PASSWORD=\"x\" SECRET_TAIL" "PASSWORD=\"[redacted:assignment]\" SECRET_TAIL"]
             ["{\"a\": \"{\\\"password\\\":\\\"hunter2 is my pw\\\"}\"}"
              "{\"a\": \"{\\\"password\\\":\\\"[redacted:assignment]\\\"}\"}"]
             ["\"{\\\"b\\\": \\\"{\\\\\\\"password\\\\\\\": \\\\\\\"hunter2 is my pw\\\\\\\"}\\\"}\""
              "\"{\\\"b\\\": \\\"{\\\\\\\"password\\\\\\\": \\\\\\\"[redacted:assignment]\\\\\\\"}\\\"}\""]
             ["curl -u 'admin:my secret password' https://x.io"
              "curl -u 'admin:[redacted:curl]' https://x.io"]
             ["curl -u \"admin:pw\" https://x.io" "curl -u \"admin:[redacted:curl]\" https://x.io"]
             ["curl -u admin:'my secret password' https://x.io" "curl -u admin:[redacted:curl] https://x.io"]
             ["curl -u :hunter2secret https://x.io" "curl -u :[redacted:curl] https://x.io"]
             ["curl -su admin:pw https://x.io" "curl -su admin:[redacted:curl] https://x.io"]
             ["curl -Lu admin:pw https://x.io" "curl -Lu admin:[redacted:curl] https://x.io"]
             ["curl --user=admin:pw https://x.io" "curl --user=admin:[redacted:curl] https://x.io"]
             ["curl -uadmin:pw https://x.io" "curl -uadmin:[redacted:curl] https://x.io"]
             ["curl -u a:one https://x.io -u b:two" "curl -u a:[redacted:curl] https://x.io -u b:[redacted:curl]"]
             ["curl 'https://x.io/?a=1&b=2' -u admin:pw" "curl 'https://x.io/?a=1&b=2' -u admin:[redacted:curl]"]
             ["x=1 && sudo FOO=bar curl https://x.io -u admin:pw" "x=1 && sudo FOO=bar curl https://x.io -u admin:[redacted:curl]"]
             ["echo $(curl -u admin:pw https://x.io)" "echo $(curl -u admin:[redacted:curl] https://x.io)"]
             ["curl -d 'a b' -H 'X: y' --compressed --retry 3 --max-time 5 https://x.io -u admin:pw"
              "curl -d 'a b' -H 'X: y' --compressed --retry 3 --max-time 5 https://x.io -u admin:[redacted:curl]"]]]
      (is (= after (redact before)) before)
      (is (= after (redact after)) "redaction is idempotent"))
    (let [secret (apply str (repeat 2001 "s"))]
      (is (= "PASSWORD=\"[redacted:assignment]\" SECRET_TAIL"
             (redact (str "PASSWORD=\"" secret "\" SECRET_TAIL")))
          "a long quoted secret is redacted whole")
      (is (= "PASSWORD=\"[redacted:assignment]" (redact (str "PASSWORD=\"" secret "SECRET_TAIL")))))
    (doseq [s ["Authorization: Basic username and password"
               "Basic standard headers are supported"
               "curl is a CLI. docker run -u 1000:1000 img"
               "echo curl; docker run -u 1000:1000 img"
               "docker run -u 1000:1000 img"]]
      (is (= s (redact s)) s)))
  (testing "linear time"
    (doseq [[label s] [["scheme-like prefix" (str (apply str (repeat 32768 "a-")) "://example.com")]
                       ["many @ in a password" (str "http://u:" (apply str (repeat 32768 "a@")) "x")]
                       ["many curl starts" (apply str (repeat 16384 ";a=b"))]]]
      (let [start (System/nanoTime)
            out (redact s)
            ms (/ (- (System/nanoTime) start) 1e6)]
        (is (string? out))
        (is (< ms 2000) (str label ": " ms " ms")))))
  (testing "fourth review (#350)"
    (let [start (System/nanoTime)
          out (redact (str (apply str (repeat 32768 "a-")) "SECRET=hunter2secret"))
          ms (/ (- (System/nanoTime) start) 1e6)]
      (is (str/ends-with? out "SECRET=[redacted:assignment]"))
      (is (not (str/includes? out "hunter2secret")))
      (is (< ms 2000) (str "long name: " ms " ms")))
    (doseq [n [65536 1048576]]
      (is (= "PASSWORD=[redacted:assignment]" (redact (str "PASSWORD=" (apply str (repeat n "a")))))
          (str n " characters")))
    (is (= "PASSWORD=[redacted:assignment], then" (redact "PASSWORD=abcdef, then")))
    (doseq [[before after]
            [["PASSWORD=\"123456\"" "PASSWORD=\"[redacted:assignment]\""]
             ["PASSWORD='123456'" "PASSWORD='[redacted:assignment]'"]
             ["PASSWORD=123456" "PASSWORD=123456"]
             ["max_tokens: 4000" "max_tokens: 4000"]
             ["{\"Authorization\":\"Basic dTpw\"}" "{\"Authorization\":\"Basic [redacted:basic]\"}"]
             ["{\\\"Authorization\\\":\\\"Basic dTpw\\\"}" "{\\\"Authorization\\\":\\\"Basic [redacted:basic]\\\"}"]
             ["{\\\\\\\"Authorization\\\\\\\":\\\\\\\"Basic dTpw\\\\\\\"}"
              "{\\\\\\\"Authorization\\\\\\\":\\\\\\\"Basic [redacted:basic]\\\\\\\"}"]]]
      (is (= after (redact before)) before)
      (is (= after (redact after)) "redaction is idempotent")))
  (testing "fifth review (#350)"
    (doseq [[before after]
            [["PASSWORD=abcdef;;SECRET=othersecret" "PASSWORD=[redacted:assignment];;SECRET=[redacted:assignment]"]
             ["PASSWORD=abcdef,,SECRET=othersecret" "PASSWORD=[redacted:assignment],,SECRET=[redacted:assignment]"]
             ["PASSWORD=abcdef;SECRET=othersecret" "PASSWORD=[redacted:assignment];SECRET=[redacted:assignment]"]
             ["PASSWORD=12;SECRET=othersecret" "PASSWORD=12;SECRET=[redacted:assignment]"]
             ["PASSWORD=abc;SECRET=othersecret" "PASSWORD=abc;SECRET=[redacted:assignment]"]]]
      (is (= after (redact before)) before)
      (is (= after (redact after)) "redaction is idempotent"))
    (testing "titles are redacted before they are cut"
      (let [prompt (str (apply str (repeat 150 "x")) " PASSWORD=" (apply str (repeat 100 "s")))]
        (doseq [t [(p/title {:type :user :text prompt})
                   (second (p/claude-title {"type" "custom-title" "customTitle" prompt}))
                   (second (p/claude-title {"type" "ai-title" "aiTitle" prompt}))]]
          (is (not (str/includes? t "ssss")))
          (is (str/includes? t "[redacted:assignment]"))))))
  (testing "a quote that never closes costs little"
    (let [s (apply str (repeat 131072 "token: \""))
          start (System/nanoTime)
          out (redact s)
          ms (/ (- (System/nanoTime) start) 1e6)]
      (is (not (str/includes? out "token: \"token")))
      (is (< ms 3000) (str ms " ms"))))
  (testing "nothing origin/main redacted survives (#350)"
    (doseq [[before secret]
            [["https://u:password=abc@host/path?code=Sensitive7z" "Sensitive7z"]
             ["Authorization: Basic dTpwAATOKEN=#Sensitive7z" "Sensitive7z"]
             ["PASSWORD=abcdef;SECRET=othersecret" "othersecret"]
             ["PASSWORD=abcdef,SECRET=othersecret" "othersecret"]
             ["API_KEY=abcdefgh;tail" "abcdefgh"]
             ["API_KEY=abcdefgh,tail" "abcdefgh"]
             ["API_KEY = abcdefgh" "abcdefgh"]
             ["API_KEY: abcdefgh" "abcdefgh"]
             ["API_KEY=;PASSWORD=abcdefgh" "abcdefgh"]
             ["glpat-production_API_KEY =hunter2secret" "hunter2secret"]
             ["sk_live_production_API_KEY=hunter2secret" "hunter2secret"]
             ["npm_production_API_KEY:hunter2secret" "hunter2secret"]
             ["\"glpat-production_API_KEY\": \"hunter2secret\"" "hunter2secret"]
             ["a=b;PASSWORD=hunter2secret;SECRET=othersecret" "hunter2secret"]
             ["a=b;PASSWORD=hunter2secret;SECRET=othersecret" "othersecret"]
             ["-eyJabcdefghijk.abcdefghijk.abcdefghijk" "eyJabcdefghijk"]
             [(str "eyJabcdefghijk." (apply str (repeat 600 "b")) ".abcdefghijk") "abcdefghijk"]
             [(str "eyJabcdefghijk.abcdefghijk." (apply str (repeat 5000 "c"))) "cccccccccc"]
             [(str "PASSWORD=\"" (apply str (repeat 2001 "s")) "\"") "ssssssssss"]
             [(str "PASSWORD=" (apply str (repeat 70000 "s"))) "ssssssssss"]
             ["PASSWORD=firstsecret SECRET=secondsecret TOKEN=thirdsecret" "secondsecret"]
             ["PASSWORD=firstsecret SECRET=secondsecret TOKEN=thirdsecret" "thirdsecret"]
             ["export A_PASSWORD=hunter2secret B_TOKEN=othersecret" "othersecret"]]]
      (let [out (redact before)]
        (is (not (str/includes? out secret)) (subs before 0 (min 60 (count before))))))
    ;; the secret part of the first (shorter) rows: the first assignment's value too
    (is (not (str/includes? (redact "PASSWORD=firstsecret SECRET=secondsecret") "firstsecret"))))
  (testing "prose, short unquoted words, and ordinary URLs stay unchanged"
    (doseq [s ["https://example.com/path?q=value" "Please change your password soon."
               "PASSWORD=short" "max_tokens: 4000"
               "docker run -u 1000:1000 img" "docker run --user root:root img"
               "http://example.com:8080?e=a@b.c" "http://example.com:8080/x@y.z"
               "Authorization: Basic authentication is used"
               "password: \"\"" "token: \"12345\"" "password=\"\""]]
      (is (= s (redact s)) s))))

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

(def an-hour-ago (- (System/currentTimeMillis) 3600000))

(defn- write-jsonl!
  "Write records to f, dated an hour ago so the session is not active."
  [^java.io.File f records]
  (io/make-parents f)
  (spit f (str (str/join "\n" (map json/write-str records)) "\n"))
  (.setLastModified f an-hour-ago))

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
      (.waitFor p)
      (.setLastModified (io/file (str zst ".zst")) an-hour-ago))
    {:dir dir :claude-file claude
     :roots [{:provider :claude :path (str (io/file dir "claude"))}
             {:provider :codex :path (str (io/file dir "codex"))}]}))

(deftest-recall indexing-and-reading
  (let [{:keys [dir roots claude-file]} (fixture)
        idx (recall/open {:db (str (io/file dir "recall.db")) :roots roots})]
    (try
      (is (= {:indexed 3 :removed 0 :failed 0 :store-failed 0 :failed-total 0 :errors [] :pending 0 :fresh? true} (dissoc (recall/refresh! idx) :records)))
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
        (is (empty? (recall/search idx "websockets" {})) "a file written just now is active")
        (is (seq (recall/search idx "websockets" {:active? true})))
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
      (testing "filters and regex"
        (is (= #{"c1"} (set (map #(get-in % ["session" "session_id"])
                           (get (call "search" {"query" "flak+y" "regex" true}) "hits")))))
        (is (true? (get (call "search" {"query" "flak+y" "regex" true}) "complete")))
        (is (empty? (get (call "sessions" {"since" "2030-01-01"}) "sessions"))))
      (finally (client/close c) ((:close! p))))))

(deftest-recall redaction-happens-before-truncation
  (let [dir (temp-dir)
        file (io/file dir "claude/proj/t1.jsonl")
        ;; a cut inside the password would otherwise remove the @ that marks it
        text (fn [pad] (str (apply str (repeat pad "x")) " https://u:" (apply str (repeat 5000 "P")) "@host/db tail"))]
    (write-jsonl! file (concat
                        (for [[i pad] (map-indexed vector [100 1500 3900])]
                          {"type" "user" "sessionId" "t1" "timestamp" (str "2026-11-03T10:00:0" i "Z")
                           "message" {"role" "user" "content" (text pad)}})))
    (let [idx (recall/open {:db (str (io/file dir "recall.db"))
                            :roots [{:provider :claude :path (str (io/file dir "claude"))}]})]
      (try
        (recall/refresh! idx)
        (doseq [max-chars [600 2000]
                item (:items (recall/transcript idx "t1" {:max-chars max-chars}))]
          (is (not (str/includes? (:text item) "PPP")) (str max-chars " chars")))
        (is (seq (recall/search idx "host" {})) "the rows are indexed")
        (is (empty? (recall/search idx "PPP" {:regex? true})) "the index holds no part of the password")
        (finally (recall/close! idx))))))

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
        (finally (recall/close! idx))))))

(deftest-recall an-older-index-is-re-read
  (let [{:keys [dir roots]} (fixture)
        db (str (io/file dir "recall.db"))
        idx (recall/open {:db db :roots roots})]
    (recall/refresh! idx)
    ((requiring-resolve 'pod.joshrotenberg.sqlite/execute!) (:conn idx) "pragma user_version = 3" [])
    (recall/close! idx)
    (let [idx (recall/open {:db db :roots roots})]
      (try
        (is (= 3 (:indexed (recall/refresh! idx))) "every file is read again")
        (is (= 0 (:indexed (recall/refresh! idx))))
        (finally (recall/close! idx))))))

(deftest-recall a-derivation-change-drops-rows-of-deleted-files
  (let [{:keys [dir roots claude-file]} (fixture)
        db (str (io/file dir "recall.db"))
        idx (recall/open {:db db :roots roots})]
    (recall/refresh! idx)
    (is (seq (recall/search idx "flaky" {})))
    ((requiring-resolve 'pod.joshrotenberg.sqlite/execute!) (:conn idx) "pragma user_version = 3" [])
    (recall/close! idx)
    (io/delete-file claude-file)
    (let [idx (recall/open {:db db :roots roots})]
      (try
        (is (= {:indexed 2 :removed 1} (select-keys (recall/refresh! idx) [:indexed :removed])))
        (is (empty? (recall/search idx "flaky" {})) "the deleted file's rows are gone")
        (finally (recall/close! idx))))))

(deftest-recall the-index-is-owner-only
  (let [dir (temp-dir)
        db (io/file dir "app/recall.db")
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

(deftest-recall filters
  (let [dir (temp-dir)
        exec-id "019b1e96-6935-7a02-a61e-325504b0b836"
        claude (fn [n records] (write-jsonl! (io/file dir (str "claude/proj/" n ".jsonl")) records))
        user (fn [id ts entry text] {"type" "user" "sessionId" id "timestamp" ts "entrypoint" entry
                                     "message" {"role" "user" "content" text}})]
    (claude "old" [(user "old" "2026-10-01T00:00:00Z" "cli" "an old question about parsers")])
    (claude "new" [(user "new" "2026-11-04T12:00:00Z" "claude-desktop" "a new question about parsers, error E1234")])
    (claude "sdk" [(user "sdk" "2026-11-04T13:00:00Z" "sdk-cli" "an automated run about parsers")])
    (write-jsonl! (io/file dir (str "codex/2026/11/04/rollout-2026-11-04T00-00-00-" exec-id ".jsonl"))
                  [{"type" "session_meta" "timestamp" "2026-11-04T14:00:00Z"
                    "payload" {"id" exec-id "cwd" "/w" "source" "exec" "originator" "codex_exec"}}
                   {"type" "response_item" "timestamp" "2026-11-04T14:00:01Z"
                    "payload" {"type" "message" "role" "user" "content" [{"type" "input_text" "text" "codex exec about parsers"}]}}])
    (let [idx (recall/open {:db (str (io/file dir "recall.db"))
                            :roots [{:provider :claude :path (str (io/file dir "claude"))}
                                    {:provider :codex :path (str (io/file dir "codex"))}]})
          ids (fn [rows] (set (map :session_id rows)))
          hit-ids (fn [hits] (set (map #(get-in % [:session :session_id]) hits)))]
      (try
        (recall/refresh! idx)
        (testing "automated sessions are left out unless asked for, with their origin kept"
          (is (= #{"old" "new"} (ids (recall/sessions idx {}))))
          (is (= #{"old" "new" "sdk" exec-id} (ids (recall/sessions idx {:automated? true}))))
          (is (= #{"old" "new"} (hit-ids (recall/search idx "parsers" {}))))
          (is (= {"sdk" ["sdk-cli" true] exec-id ["exec" true] "new" ["claude-desktop" false]}
                 (into {} (keep (fn [r] (when (#{"sdk" exec-id "new"} (:session_id r))
                                          [(:session_id r) [(:origin r) (:automated r)]])))
                       (recall/sessions idx {:automated? true})))))
        (testing "since and until bound the last event"
          (is (= #{"new"} (ids (recall/sessions idx {:since "2026-11-01"}))))
          (is (= #{"old"} (ids (recall/sessions idx {:until "2026-11-01"}))))
          (is (= #{"old" "new"} (ids (recall/sessions idx {:since "3650d"})))))
        (testing "an active session is left out unless asked for"
          (.setLastModified (io/file dir "claude/proj/new.jsonl") (System/currentTimeMillis))
          (recall/refresh! idx)
          (is (= #{"old"} (ids (recall/sessions idx {}))))
          (is (= #{"old" "new"} (ids (recall/sessions idx {:active? true})))))
        (testing "regex search"
          (let [hits (recall/search idx "E\\d{4}" {:regex? true :active? true})]
            (is (= #{"new"} (hit-ids hits)))
            (is (re-find #"\[E1234\]" (:snippet (first hits))))
            (is (true? (:complete? (meta hits)))))
          (is (= #{"old"} (hit-ids (recall/search idx "OLD question" {:regex? true}))) "case-insensitive")
          (is (thrown-with-msg? Exception #"invalid regex" (recall/search idx "(" {:regex? true}))))
        (finally (recall/close! idx))))))

(deftest-recall runs-started-inside-the-desktop-app-are-automated
  (let [dir (temp-dir)
        claude (fn [n turn-origin] (write-jsonl! (io/file dir (str "claude/proj/" n ".jsonl"))
                                                 [{"type" "user" "sessionId" n "timestamp" "2026-11-05T10:00:00Z"
                                                   "entrypoint" "claude-desktop" "promptSource" "sdk" "turnOrigin" turn-origin
                                                   "message" {"role" "user" "content" (str "prompt of " n)}}]))]
    (claude "typed" "human")
    (claude "scripted" "sdk")
    ;; a typed first prompt, then a scripted follow-up: launched by a person
    (write-jsonl! (io/file dir "claude/proj/mixed.jsonl")
                  [{"type" "user" "sessionId" "mixed" "isMeta" true "turnOrigin" "sdk"
                    "message" {"role" "user" "content" "injected skill body"}}
                   {"type" "user" "sessionId" "mixed" "entrypoint" "claude-desktop" "turnOrigin" "human"
                    "message" {"role" "user" "content" "what I typed"}}
                   {"type" "user" "sessionId" "mixed" "turnOrigin" "sdk"
                    "message" {"role" "user" "content" "a scripted follow-up"}}])
    (let [idx (recall/open {:db (str (io/file dir "recall.db"))
                            :roots [{:provider :claude :path (str (io/file dir "claude"))}]})]
      (try
        (recall/refresh! idx)
        (is (= #{"typed" "mixed"} (set (map :session_id (recall/sessions idx {})))))
        (is (= #{"typed" "scripted" "mixed"} (set (map :session_id (recall/sessions idx {:automated? true})))))
        (is (= {"typed" "human" "scripted" "sdk" "mixed" "human"}
               (into {} (map (juxt :session_id :turn_origin)) (recall/sessions idx {:automated? true})))
            "the first real prompt decides, and the evidence is kept")
        (finally (recall/close! idx))))))

(deftest-recall messages-typed-during-a-turn-are-searchable
  (let [dir (temp-dir)]
    (write-jsonl! (io/file dir "claude/proj/q.jsonl")
                  [{"type" "user" "sessionId" "q" "turnOrigin" "human" "message" {"role" "user" "content" "start the review"}}
                   {"type" "attachment" "sessionId" "q"
                    "attachment" {"type" "queued_command" "commandMode" "prompt" "prompt" "also check the websocket path"}}
                   {"type" "attachment" "sessionId" "q" "attachment" {"type" "total_tokens_reminder" "content" "tokens used"}}
                   {"type" "api-request" "sessionId" "q"}
                   {"type" "atis-latch" "sessionId" "q"}])
    (let [idx (recall/open {:db (str (io/file dir "recall.db"))
                            :roots [{:provider :claude :path (str (io/file dir "claude"))}]})]
      (try
        (recall/refresh! idx)
        (is (seq (recall/search idx "websocket" {})) "the queued message is indexed")
        (is (empty? (recall/search idx "tokens" {})) "other attachments are not")
        (let [t (recall/transcript idx "q" {})]
          (is (= [:user :user] (mapv :type (:items t))))
          (is (zero? (:omitted t)) "bookkeeping records are not counted as omitted"))
        (finally (recall/close! idx))))))

(deftest automated-origins
  (is (true? (recall/automated? :claude "sdk-cli")))
  (is (true? (recall/automated? :claude "claude-desktop" "sdk")))
  (is (false? (recall/automated? :claude "claude-desktop" "human")))
  (is (false? (recall/automated? :claude nil nil)))
  (is (true? (recall/automated? :codex "exec")))
  (is (false? (recall/automated? :codex "vscode" "sdk"))))

(deftest roots-from-the-environment
  (is (= ["/c/projects" "/x/sessions" "/x/archived_sessions"]
         (mapv :path (recall/default-roots "/h" {"CLAUDE_CONFIG_DIR" "/c" "CODEX_HOME" "/x"}))))
  (is (= ["/h/.claude/projects" "/h/.codex/sessions" "/h/.codex/archived_sessions"]
         (mapv :path (recall/default-roots "/h" {})))))

(deftest regex-literals
  (testing "runs every match must contain, lowercased"
    (is (= ["presa" "part"] (recall/regex-literals "presa\\.part")))
    (is (= ["clajent"] (recall/regex-literals "(?i)Clajent")))
    (is (= ["hello_world"] (recall/regex-literals "[xyz]hello_world+"))))
  (testing "nothing optional or alternative"
    (is (= [] (recall/regex-literals "foo|bar")))
    (is (= ["colo" "scheme"] (recall/regex-literals "colou?r scheme")))
    (is (= ["defg"] (recall/regex-literals "(abc)?defg")))
    (is (= [] (recall/regex-literals "E\\d{4}x{9}")))))

(defn- zstd-compress!
  "Replace f (a .jsonl.zst) with the compressed records."
  [^java.io.File f records]
  (let [plain (io/file (str f ".plain"))]
    (spit plain (str (str/join "\n" (map json/write-str records)) "\n"))
    (.waitFor (.start (ProcessBuilder. ^java.util.List ["zstd" "-qf" "-o" (str f) (str plain)])))
    (.delete plain)))

(defn- user-record [id text]
  {"type" "user" "sessionId" id "timestamp" "2026-11-04T12:00:00Z"
   "message" {"role" "user" "content" text}})

(deftest-recall corrupt-files-are-reported-and-not-retried
  (let [dir (temp-dir)
        good (io/file dir "claude/proj/good.jsonl")
        zst (io/file dir "codex/2026/11/02/broken.jsonl.zst")
        roots [{:provider :claude :path (str (io/file dir "claude"))}
               {:provider :codex :path (str (io/file dir "codex"))}]
        idx (recall/open {:db (str (io/file dir "recall.db")) :roots roots})]
    (write-jsonl! good [(user-record "good" "a readable session")])
    (io/make-parents zst)
    (spit zst "this is not zstd data")
    (.setLastModified zst an-hour-ago)
    (try
      (let [r (recall/refresh! idx)]
        (is (= {:indexed 1 :failed 1 :failed-total 1 :pending 0 :fresh? false}
               (select-keys r [:indexed :failed :failed-total :pending :fresh?])))
        (is (= ["zstd-failed"] (map :kind (:errors r))))
        (testing "listed sessions leave the failed file out"
          (is (= ["good"] (mapv :session_id (recall/sessions idx {}))))))
      (testing "an unchanged failed file is not read again, and keeps the status not fresh"
        (let [r2 (recall/refresh! idx)]
          (is (= {:indexed 0 :failed 0 :failed-total 1 :fresh? false}
                 (select-keys r2 [:indexed :failed :failed-total :fresh?])))))
      (testing "a changed file is retried"
        (zstd-compress! zst [(user-record "fixed" "now readable")])
        (.setLastModified zst (- an-hour-ago 1000))
        (let [r3 (recall/refresh! idx)]
          (is (= {:indexed 1 :failed 0 :failed-total 0 :fresh? true}
                 (select-keys r3 [:indexed :failed :failed-total :fresh?]))))
        (is (= 2 (count (recall/sessions idx {})))))
      (finally (recall/close! idx)))))

(deftest-recall permission-denied-file-is-a-failed-file
  (let [dir (temp-dir)
        bad (io/file dir "claude/proj/bad.jsonl")
        idx (recall/open {:db (str (io/file dir "recall.db"))
                          :roots [{:provider :claude :path (str (io/file dir "claude"))}]})]
    (write-jsonl! bad [(user-record "bad" "an unreadable session")])
    (.setReadable bad false)
    (try
      (if (.canRead bad)
        (println "skipping the permission test: files are readable here (running as root?)")
        (let [r (recall/refresh! idx)]
          (is (= {:failed 1 :failed-total 1 :fresh? false} (select-keys r [:failed :failed-total :fresh?])))
          (is (= ["FileNotFoundException"] (map :kind (:errors r))))))
      (finally (.setReadable bad true) (recall/close! idx)))))

(deftest-recall a-store-error-is-not-a-read-failure
  (let [dir (temp-dir)
        f (io/file dir "claude/proj/s.jsonl")
        idx (recall/open {:db (str (io/file dir "recall.db"))
                          :roots [{:provider :claude :path (str (io/file dir "claude"))}]})
        real @#'recall/store!
        thrown (atom false)]
    (write-jsonl! f [(user-record "s1" "first version of the session")])
    (try
      (recall/refresh! idx)
      (spit f (str (json/write-str (user-record "s1" "second version of the session")) "\n"))
      (.setLastModified f (- an-hour-ago 1000))
      (with-redefs [recall/store! (fn [& args]
                                    (if (compare-and-set! thrown false true)
                                      (throw (ex-info "disk I/O error" {}))
                                      (apply real args)))]
        (let [r (recall/refresh! idx)]
          (is (= {:indexed 0 :failed 0 :store-failed 1 :failed-total 0 :fresh? false}
                 (select-keys r [:indexed :failed :store-failed :failed-total :fresh?])))
          (is (= ["store-failed"] (map :kind (:errors r))))
          (testing "the file's existing records are left alone"
            (is (= 1 (count (recall/search idx "first" {})))))
          (testing "the next refresh retries it"
            (let [r2 (recall/refresh! idx)]
              (is (= {:indexed 1 :failed 0 :store-failed 0 :fresh? true}
                     (select-keys r2 [:indexed :failed :store-failed :fresh?])))
              (is (= 1 (count (recall/search idx "second" {}))))
              (is (= 0 (count (recall/search idx "first" {}))))))))
      (finally (recall/close! idx)))))

(deftest-recall zstd-failing-mid-file-is-a-failed-file
  (let [{:keys [roots]} (fixture)
        zst (first (filter #(str/ends-with? (:path %) ".zst") (recall/archive-files roots)))
        f (io/file (:path zst))
        whole (java.nio.file.Files/readAllBytes (.toPath f))]
    (is (= 1 (count (:items (recall/read-session zst)))) "an intact file reads")
    (with-open [o (java.io.FileOutputStream. f)]
      (.write o whole 0 (- (count whole) 6)))
    (is (thrown-with-msg? Exception #"zstd exited" (recall/read-session zst))
        "a truncated stream is an error, not a short session")))

(defn- options-fixture
  "Four Claude sessions: interactive, subagent, automated, and an old one."
  []
  (let [dir (temp-dir)
        write (fn [n records mtime]
                (let [f (io/file dir (str "claude/proj/" n ".jsonl"))]
                  (write-jsonl! f records)
                  (.setLastModified f mtime)))
        user (fn [id entry text extra] (merge {"type" "user" "sessionId" id "timestamp" "2026-11-04T12:00:00Z"
                                               "entrypoint" entry "message" {"role" "user" "content" text}}
                                              extra))]
    (write "human" [(user "human" "cli" "interactive talk about widgets" {})] an-hour-ago)
    (write "sub" [(user "sub" "cli" "subagent talk about widgets" {"isSidechain" true "agentId" "sub"})] an-hour-ago)
    (write "auto" [(user "auto" "sdk-cli" "automated talk about widgets" {})] an-hour-ago)
    (write "old" [(user "old" "cli" "ancient talk about widgets" {})] (- (System/currentTimeMillis) (* 40 86400000)))
    {:dir dir :db (str (io/file dir "recall.db"))
     :roots [{:provider :claude :path (str (io/file dir "claude"))}]}))

(deftest-recall index-options
  (let [{:keys [db roots]} (options-fixture)
        open #(recall/open (merge {:db db :roots roots} %))
        ids (fn [rows] (set (map :session_id rows)))
        hit-ids (fn [hits] (set (map #(get-in % [:session :session_id]) hits)))
        all {:subagents? true :automated? true}
        with-idx (fn [opts f] (let [idx (open opts)] (try (f idx) (finally (recall/close! idx)))))]
    (testing "everything is indexed by default"
      (with-idx {} (fn [idx]
                     (recall/refresh! idx)
                     (is (= #{"human" "sub" "auto" "old"} (hit-ids (recall/search idx "widgets" (assoc all :since "3650d"))))))))
    (testing "turning options on removes records on the next refresh; files stay listed and readable"
      (with-idx {:index-subagents? false :index-automated? false :max-age-days 30}
        (fn [idx]
          (let [r (recall/refresh! idx)]
            (is (= 0 (:failed r))))
          (is (= #{"human"} (hit-ids (recall/search idx "widgets" (assoc all :since "3650d")))))
          (is (= #{"human" "sub" "auto" "old"} (ids (recall/sessions idx (assoc all :since "3650d")))))
          (is (= "subagent talk about widgets" (:text (first (:items (recall/transcript idx "sub" {}))))))
          (is (= 1 (:total (recall/transcript idx "auto" {}))))
          (is (= :vacuumed (recall/vacuum! idx)))
          (is (= #{"human"} (hit-ids (recall/search idx "widgets" (assoc all :since "3650d")))))
          (testing "search says what is not indexed"
            (is (re-find #"subagent and automated sessions are not indexed"
                         (:note (meta (recall/search idx "widgets" all)))))
            (is (nil? (:note (meta (recall/search idx "widgets" {}))))))
          (testing "each option alone"
            nil))))
    (testing "options one at a time"
      (doseq [[opts expected]
              [[{:index-subagents? false} #{"human" "auto" "old"}]
               [{:index-automated? false} #{"human" "sub" "old"}]
               [{:max-age-days 30} #{"human" "sub" "auto"}]]]
        (with-idx opts (fn [idx]
                         (recall/refresh! idx)
                         (is (= expected (hit-ids (recall/search idx "widgets" (assoc all :since "3650d")))) (str opts))))))
    (testing "widening the options indexes the files again"
      (with-idx {} (fn [idx]
                     (is (= 1 (:indexed (recall/refresh! idx))) "only the file left out by the last options is read")
                     (is (= #{"human" "sub" "auto" "old"} (hit-ids (recall/search idx "widgets" (assoc all :since "3650d")))))
                     (is (= 0 (:indexed (recall/refresh! idx)))))))))

(deftest-recall index-options-through-the-tools
  (let [{:keys [db roots]} (options-fixture)
        p (mcp-recall/part {:db db :roots roots :index-subagents? false})
        c (client/connect (client/in-process (server/server {:name "t" :version "1" :tools (:tools p)})))
        call (fn [tool args] (get (client/call-tool c tool args) "structuredContent"))]
    (try
      (is (re-find #"subagent sessions are not indexed" (get (call "search" {"query" "widgets" "include_subagents" true}) "note")))
      (is (nil? (get (call "search" {"query" "widgets"}) "note")))
      (finally (client/close c) ((:close! p))))))

(deftest-recall options-apply-to-invalidated-rows-and-exhausted-budgets
  (let [{:keys [db roots]} (options-fixture)
        hit-ids (fn [hits] (set (map #(get-in % [:session :session_id]) hits)))
        all {:subagents? true :automated? true :since "3650d"}
        idx (recall/open {:db db :roots roots})]
    (recall/refresh! idx)
    (recall/close! idx)
    (let [idx (recall/open {:db db :roots roots :index-subagents? false :index-automated? false :max-age-days 30})]
      (try
        ;; a derivation change, as `open` does for an older index
        ((resolve 'clajent.recall/x!) idx "update files set mtime = -1")
        (let [r (recall/refresh! idx {:budget-ms 0})]
          (is (= 4 (:pending r)) "the budget ran out before any rebuild")
          (is (= #{"human"} (hit-ids (recall/search idx "widgets" all)))
              "excluded sessions are not searchable while their rebuild is pending"))
        (let [r (recall/refresh! idx)]
          (is (= {:pending 0 :fresh? true} (select-keys r [:pending :fresh?])))
          (is (= #{"human"} (hit-ids (recall/search idx "widgets" all)))))
        (finally (recall/close! idx))))))

(deftest-recall failures-are-visible-through-the-tools
  (let [dir (temp-dir)
        zst (io/file dir "codex/2026/11/02/broken.jsonl.zst")
        _ (do (write-jsonl! (io/file dir "claude/proj/good.jsonl") [(user-record "good" "a readable session")])
              (io/make-parents zst)
              (spit zst "this is not zstd data")
              (.setLastModified zst an-hour-ago))
        p (mcp-recall/part {:db (str (io/file dir "recall.db"))
                            :roots [{:provider :claude :path (str (io/file dir "claude"))}
                                    {:provider :codex :path (str (io/file dir "codex"))}]})
        c (client/connect (client/in-process (server/server {:name "t" :version "1" :tools (:tools p)})))
        call (fn [tool args] (get (client/call-tool c tool args) "structuredContent"))]
    (try
      (testing "the pass that finds the failure reports it"
        (let [index (get (call "search" {"query" "readable"}) "index")]
          (is (= false (get index "fresh?" (get index "fresh"))))
          (is (= 1 (get index "failed")))
          (is (= 1 (get index "failed-total" (get index "failed_total"))))
          (is (= ["zstd-failed"] (map #(get % "kind") (get index "errors"))))))
      (testing "later calls still show the cached failure"
        (let [index (get (call "sessions" {}) "index")]
          (is (= false (get index "fresh?" (get index "fresh"))))
          (is (= 1 (get index "failed-total" (get index "failed_total"))))))
      (finally (client/close c) ((:close! p))))))
