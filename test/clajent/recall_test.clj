(ns clajent.recall-test
  (:require [clajent.recall :as recall] [clajent.recall-example :as example]
            [clajent.tools-test-support :refer [with-directory write! error-data]]
            [clojure.data.json :as json] [clojure.java.io :as io] [clojure.string :as str]
            [clojure.test :refer [deftest is testing]])
  (:import [java.nio.file Files] [java.nio.file.attribute FileAttribute]))
(defn jsonl [records] (str (str/join "\n" (map json/write-str records)) "\n"))
(defn put! [root path records] (write! root path (jsonl records)))
(defn cfg [root] (recall/archive {:roots [{:provider :claude :path (str root "/claude")}
                                        {:provider :codex :path (str root "/codex")}]}))
(defn claude [id content]
  {"type" "user" "sessionId" id "cwd" "/invented/project" "timestamp" "2026-10-01T00:00:00Z"
   "message" {"content" content}})
(defn codex [id]
  [{"type" "session_meta" "timestamp" "2026-10-02T00:00:00Z" "payload" {"id" id "cwd" "/invented/codex"}}
   {"type" "response_item" "payload" {"type" "message" "role" "user"
                                      "content" [{"type" "input_text" "text" "parser λ 🦀 tests [literal]"}]}}
   {"type" "response_item" "payload" {"type" "function_call" "name" "test" "arguments" "{}"}}
   {"type" "response_item" "payload" {"type" "function_call_output" "output" "12 passed"}}])
(defn fixtures! [root]
  (put! root "claude/project/filename.jsonl"
        [(claude "claude-a" "parser change λ 🦀")
         {"type" "assistant" "sessionId" "claude-a" "message" {"content"
           [{"type" "thinking" "thinking" "consider parser tests"}
            {"type" "tool_use" "name" "Bash" "input" {"command" "printf literal"}}
            {"type" "text" "text" "parser tests are ready"}]}}])
  (put! root "claude/project/claude-a/subagents/agent-child.jsonl"
        [(assoc (claude "claude-a" "child parser tests") "agentId" "child-a" "isSidechain" true)])
  (put! root "codex/archived_sessions/filename.jsonl" (codex "codex-a"))
  root)
(defn reference [config provider id]
  (recall/session-ref (first (:items (recall/find-session config {:provider provider :id id})))) )

(deftest executable-search-to-reference-example
  (let [result (example/demo (.getCanonicalPath (io/file ".")))]
    (is (= :completed (:status result)))
    (is (= :history-read (get-in result [:value :acceptance])))
    (is (false? (get-in result [:value :provider-started?])))))

(deftest passive-config-and-invalid-input
  (with-directory
    (fn [root]
      (let [missing (str root "/missing") config {:roots [{:provider :claude :path missing}]}]
        (is (= config (recall/archive config))) (is (not (.exists (io/file missing))))
        (doseq [bad [nil {} {:roots []} {:roots [{:provider :other :path missing}]}
                     {:roots [{:provider :claude :path "relative"}]} {:roots [{:provider :codex :path (str root "/x/../y")}]}]]
          (is (= :invalid-input (:kind (error-data #(recall/archive bad))))))
        (doseq [bad [{:limit 0} {:max-files nil} {:max-scan-bytes -1} {:max-records 0}
                     {:include-subagents nil} {:provider :x} {:unknown true}]]
          (is (= :invalid-input (:kind (error-data #(recall/sessions config bad))))))))))

(deftest native-identities-provenance-and-subagents
  (with-directory
    (fn [root]
      (fixtures! root)
      (let [config (cfg root) listed (recall/sessions config) all (recall/sessions config {:include-subagents true})
            child (first (filter :subagent? (:items all)))]
        (is (:complete? listed)) (is (= #{"claude-a" "codex-a"} (set (map :id (:items listed)))))
        (is (= 3 (count (:items all))))
        (is (= {:id "claude-a" :basis :native-session-id} (:parent child)))
        (is (= "child-a" (:id child)))
        (is (every? #(= :native (:identity-source %)) (:items all)))
        (is (= ["codex-a"] (mapv :id (:items (recall/sessions config {:provider :codex})))))
        (is (str/includes? (:path (first (:items listed))) "filename.jsonl"))
        (is (every? #(= (get-in % [:observation :before]) (get-in % [:observation :after])) (:items all)))))))

(defn codex-user [& texts]
  {"type" "response_item" "payload" {"type" "message" "role" "user"
                                     "content" (mapv #(hash-map "type" "input_text" "text" %) texts)}})
(def agents-block "# AGENTS.md instructions\n\n<INSTRUCTIONS>\nInvented house rules.\n</INSTRUCTIONS>")
(def environment-block "<environment_context>\n  <cwd>/invented/codex</cwd>\n</environment_context>")
(def between "<environment_context>old</environment_context>\nPlease compare these contexts.\n<environment_context>new</environment_context>")
(def unopened "# AGENTS.md instructions\n\nCompare these rules.\n</INSTRUCTIONS>")

(deftest codex-titles-skip-injected-instruction-messages
  (with-directory
    (fn [root]
      (let [session-meta (first (codex "c"))]
        (put! root "codex/injected.jsonl"
              [(assoc-in session-meta ["payload" "id"] "injected") (codex-user agents-block environment-block)
               (codex-user environment-block) (codex-user "Count the parser tests.")])
        (put! root "codex/mixed.jsonl"
              [(assoc-in session-meta ["payload" "id"] "mixed") (codex-user agents-block "Count the parser tests.")])
        (put! root "codex/joined.jsonl"
              [(assoc-in session-meta ["payload" "id"] "joined")
               (codex-user (str "\n " agents-block "\n" environment-block "\n")) (codex-user "Count the parser tests.")])
        (put! root "codex/between.jsonl"
              [(assoc-in session-meta ["payload" "id"] "between") (codex-user between)])
        (put! root "codex/unopened.jsonl"
              [(assoc-in session-meta ["payload" "id"] "unopened") (codex-user unopened)])
        (put! root "claude/project/agents.jsonl" [(claude "claude-agents" agents-block)])
        (let [config (cfg root)
              titles (into {} (map (juxt :id :title)) (:items (recall/sessions config)))
              items (:items (recall/transcript config (reference config :codex "injected")))]
          (is (= "Count the parser tests." (titles "injected")))
          (is (= "Count the parser tests." (titles "joined")) "one part can hold several whole blocks")
          (is (= (str agents-block "\nCount the parser tests.") (titles "mixed"))
              "a message with a prompt besides the injected blocks still titles the session")
          (is (= between (titles "between")) "a prompt between two blocks titles the session")
          (is (= unopened (titles "unopened")) "an AGENTS.md header without <INSTRUCTIONS> is not a block")
          (is (= agents-block (titles "claude-agents")) "only Codex messages are skipped")
          (testing "the injected messages stay in the transcript"
            (is (= [(str agents-block "\n" environment-block) environment-block "Count the parser tests."]
                   (mapv :text items)))
            (is (not-any? #(contains? % :clajent.internal.recall-projection/injected?) items))))))))

(deftest exact-lookups-do-not-claim-absence-or-uniqueness-from-partial-scans
  (with-directory
    (fn [root]
      (fixtures! root)
      (let [config (cfg root)]
        (is (= :found (:state (recall/find-session config {:provider :codex :id "codex-a"})) ))
        (is (= :not-found (:state (recall/find-session config {:provider :codex :id "codex"}))))
        (is (= :inconclusive (:state (recall/find-session config {:provider :codex :id "codex-a"} {:max-scan-bytes 1}))))
        (put! root "codex/copy.jsonl" (codex "codex-a"))
        (is (= :ambiguous (:state (recall/find-session config {:provider :codex :id "codex-a"}))))
        (is (= :invalid-input (:kind (error-data #(recall/find-session config {:provider :codex :id "x"} {:provider :claude})))))))))

(deftest transcript-windows-keep-multiple-items-on-one-line
  (with-directory
    (fn [root]
      (fixtures! root)
      (let [config (cfg root) ref (reference config :claude "claude-a")
            a (recall/transcript config ref {:limit 2})
            b (recall/transcript config ref {:offset (:next-offset a) :limit 2})]
        (is (= [:user :reasoning] (mapv :type (:items a))))
        (is (= [:tool-call :assistant] (mapv :type (:items b))))
        (is (= [1 2 2 2] (mapv #(get-in % [:source :line]) (concat (:items a) (:items b)))))
        (is (= [0 0 1 2] (mapv #(get-in % [:source :item]) (concat (:items a) (:items b)))))
        (is (not (:more-results? b))) (is (nil? (:next-offset b)))
        (is (empty? (:items (recall/transcript config (assoc ref :id "wrong")))))
        (testing ":tail starts that many items before the end"
          (is (= [:tool-call :assistant] (mapv :type (:items (recall/transcript config ref {:tail 2})))))
          (is (nil? (:next-offset (recall/transcript config ref {:tail 2}))))
          (let [c (recall/transcript config ref {:tail 3 :limit 1})]
            (is (= [:reasoning] (mapv :type (:items c)))) (is (= 2 (:next-offset c))))
          (is (= 4 (count (:items (recall/transcript config ref {:tail 10})))))
          (doseq [bad [{:tail 0} {:tail 2 :offset 0} {:tail "2"}]]
            (is (= :invalid-input (:kind (error-data #(recall/transcript config ref bad)))) (pr-str bad))))))))

(deftest search-literal-terms-phrases-and-unicode
  (with-directory
    (fn [root]
      (fixtures! root)
      (let [config (cfg root) found (recall/search config "λ 🦀")]
        (is (= 2 (count (:items found))))
        (is (= ["parser tests"] (recall/query-terms "\"PARSER TESTS\"")))
        (is (= 1 (count (:items (recall/search config "[literal]")))))
        (is (empty? (:items (recall/search config "nonexistent"))))
        (is (= 1 (count (:items (recall/search config "\"parser tests\" ready")))))
        (doseq [hit (:items found)]
          (let [window (recall/transcript config (:session hit))]
            (is (some #(and (= (:source hit) (:source %)) (str/includes? (:text %) (:text hit))) (:items window)))))
        (is (= 1 (count (:items (recall/search config "parser" {:limit 1})))))
        (is (:more-results? (recall/search config "parser" {:limit 1})))
        (is (= :invalid-input (:kind (error-data #(recall/search config " \"\" ")))))
        (testing ":exclude-sessions leaves those sessions' hits out before :limit"
          (is (= #{"claude-a" "codex-a"} (set (map (comp :id :session) (:items (recall/search config "parser"))))))
          (let [r (recall/search config "parser" {:exclude-sessions [{:provider :claude :id "claude-a"}] :limit 1})]
            (is (= ["codex-a"] (mapv (comp :id :session) (:items r))))
            (is (not (:more-results? r))))
          (is (= (:items (recall/search config "parser"))
                 (:items (recall/search config "parser" {:exclude-sessions [{:provider :codex :id "claude-a"}]})))
              "an identity names a provider and an id")
          (doseq [bad [{:provider :claude} [{:provider :other :id "x"}] [{:provider :claude :id 1}] "claude-a"]]
            (is (= :invalid-input (:kind (error-data #(recall/search config "parser" {:exclude-sessions bad}))))
                (pr-str bad))))))))

(deftest malformed-and-truncated-records-are-visible-and-do-not-erase-good-items
  (with-directory
    (fn [root]
      (write! root "a.jsonl" (str (jsonl [(claude "a" "good")]) "{bad}\n[]\n{\"incomplete\":"))
      (let [config {:roots [{:provider :claude :path root}]} result (recall/search config "good")]
        (is (= 1 (count (:items result)))) (is (false? (:complete? result)))
        (is (= 1 (get-in result [:diagnostic-counts :malformed-record])))
        (is (= 1 (get-in result [:diagnostic-counts :non-object-record])))
        (is (= 1 (get-in result [:diagnostic-counts :truncated-record])))
        (is (= 1 (get-in result [:diagnostic-counts :unterminated-tail])))))))

(deftest record-source-byte-limits-and-strict-utf8
  (with-directory
    (fn [root]
      (let [file (io/file root "a.jsonl") good (.getBytes (jsonl [(claude "a" "λ good")]) "UTF-8")]
        (with-open [out (io/output-stream file)]
          (.write out (byte-array [(unchecked-byte 255) 10])) (.write out good))
        (let [config {:roots [{:provider :claude :path root}]}
              result (recall/search config "good") narrow (recall/search config "good" {:max-record-bytes 3})]
          (is (= 1 (count (:items result))))
          (is (= 1 (get-in result [:diagnostic-counts :malformed-record])))
          (is (empty? (:items narrow)))
          (is (= 1 (get-in narrow [:diagnostic-counts :record-byte-budget])))
          (is (= (.length file) (get-in result [:scanned :bytes]))))))))

(deftest every-entry-counts-and-byte-record-file-budgets-stay-visible
  (with-directory
    (fn [root]
      (fixtures! root)
      (let [config (cfg root)]
        (doseq [[options counter maximum] [[{:max-entries 1} :entries 1] [{:max-files 1} :files 1]
                                            [{:max-scan-bytes 10} :bytes 10] [{:max-records 1} :records 1]]]
          (let [result (recall/sessions config options)]
            (is (false? (:complete? result))) (is (<= (get-in result [:scanned counter]) maximum))))
        (let [result (recall/search config "parser" {:max-file-bytes 20})]
          (is (false? (:complete? result))) (is (empty? (:items result))))))))

(deftest compressed-files-are-explicitly-unsupported-without-hidden-dependencies
  (with-directory
    (fn [root]
      (write! root "a.jsonl.zst" "invented compressed bytes")
      (let [before (set (map str (file-seq (io/file root))))
            result (recall/sessions {:roots [{:provider :codex :path root}]})]
        (is (false? (:complete? result)))
        (is (= 1 (get-in result [:diagnostic-counts :compressed-unsupported])))
        (is (= 0 (get-in result [:scanned :bytes])))
        (is (= before (set (map str (file-seq (io/file root))))))))))

(deftest symlinks-cannot-expand-an-explicit-root-or-transcript-reference
  (with-directory
    (fn [root]
      (let [outside (str root "/outside") inside (str root "/inside")
            _ (put! outside "secret.jsonl" [(claude "secret" "outside-only")])
            _ (.mkdirs (io/file inside))
            _ (Files/createSymbolicLink (.toPath (io/file inside "linked")) (.toPath (io/file outside)) (make-array FileAttribute 0))
            config {:roots [{:provider :claude :path inside}]}
            ref {:provider :claude :root inside :path (str inside "/linked/secret.jsonl") :id "secret"}]
        (is (empty? (:items (recall/search config "outside-only"))))
        (is (empty? (:items (recall/transcript config ref))))
        (is (= :invalid-input (:kind (error-data #(recall/transcript config (assoc ref :path (str outside "/secret.jsonl")))))))))))

(deftest unknown-records-and-diagnostics-are-bounded
  (with-directory
    (fn [root]
      (put! root "a.jsonl" (concat [(claude "a" "known")] (repeat 120 {"type" "future-thing"})))
      (let [result (recall/sessions {:roots [{:provider :claude :path root}]})]
        (is (= "a" (:id (first (:items result)))))
        (is (= 100 (count (:diagnostics result))))
        (is (= 20 (:diagnostics-omitted result)))
        (is (= 120 (get-in result [:diagnostic-counts :unknown-record])))))))

(deftest malformed-tool-payloads-and-conflicting-identities-are-visible
  (with-directory
    (fn [root]
      (put! root "a.jsonl" [(claude "a" "first") (claude "b" "second")
                            {"type" "assistant" "message" {"content" [{"type" "tool_use" "name" 4 "input" {}}]}}])
      (let [config {:roots [{:provider :claude :path root}]}
            result (recall/transcript config {:provider :claude :root root :path (str root "/a.jsonl") :id "a"})]
        (is (false? (:complete? result)))
        (is (= 1 (get-in result [:diagnostic-counts :identity-conflict])))
        (is (= 1 (get-in result [:diagnostic-counts :unsupported-content])))))))

(deftest unicode-clipping-never-produces-an-unpaired-surrogate
  (with-directory
    (fn [root]
      (put! root "a.jsonl" [(claude "a" "🦀x")])
      (let [config {:roots [{:provider :claude :path root}]} ref (reference config :claude "a")
            item (first (:items (recall/transcript config ref {:max-chars 1})))]
        (is (= "" (:text item))) (is (:text-truncated? item))))))

(deftest archives-without-observed-identities-do-not-prove-absence
  (with-directory
    (fn [root]
      (put! root "not-an-identity.jsonl" [{"type" "system"}])
      (let [config {:roots [{:provider :claude :path root}]}]
        (is (nil? (:id (first (:items (recall/sessions config)))))
        (is (= :inconclusive (:state (recall/find-session config {:provider :claude :id "not-an-identity"})))))))))

(deftest single-file-roots-and-native-codex-lineage
  (with-directory
    (fn [root]
      (let [records (codex "codex-child")
            records (assoc-in records [0 "payload" "source"] {"subagent" {"thread_spawn" {"parent_thread_id" "codex-parent"}}})
            path (put! root "one.jsonl" records)
            config {:roots [{:provider :codex :path path}]}
            result (recall/sessions config {:include-subagents true}) session (first (:items result))]
        (is (:complete? result)) (is (:subagent? session))
        (is (= {:id "codex-parent" :basis :native} (:parent session)))
        (is (= "codex-child" (:id session)))
        (is (= :found (:state (recall/find-session config {:provider :codex :id "codex-child"}))))
        (is (= 3 (count (:items (recall/transcript config (recall/session-ref session))))))))))

(deftest changed-archives-and-read-errors-retain-observable-facts-and-byte-accounting
  (with-directory
    (fn [root]
      (let [path (put! root "a.jsonl" [(claude "a" "first")])
            original @#'clajent.recall/prefix config {:roots [{:provider :claude :path root}]}
            changed (with-redefs-fn {#'clajent.recall/prefix
                                     (fn [p length state]
                                       (let [value (original p length state)]
                                         (spit path "{unfinished" :append true) value))}
                      #(recall/sessions config))]
        (is (false? (:complete? changed)))
        (is (= 1 (get-in changed [:diagnostic-counts :archive-changed])))
        (is (not= (get-in changed [:items 0 :observation :before]) (get-in changed [:items 0 :observation :after])))
        (put! root "b.jsonl" [(claude "b" "second")])
        (let [failed (with-redefs-fn {#'clajent.recall/prefix
                                     (fn [p length state]
                                       (original p (min 10 length) state)
                                       (throw (java.io.IOException. "synthetic read failure")))}
                       #(recall/sessions config {:max-scan-bytes 15}))]
          (is (= 15 (get-in failed [:scanned :bytes])))
          (is (false? (:complete? failed)))
          (is (= 2 (get-in failed [:diagnostic-counts :unreadable-file]))))))))

(deftest exact-lookup-is-independent-of-child-listing-visibility
  (with-directory
    (fn [root]
      (fixtures! root)
      (let [config (cfg root)]
        (is (= :found (:state (recall/find-session config {:provider :claude :id "child-a"}))))
        (put! root "claude/project/collision.jsonl" [(claude "child-a" "root with same native id")])
        (is (= :ambiguous (:state (recall/find-session config {:provider :claude :id "child-a"}))))))))

(deftest explicitly-selected-unsupported-root-file-is-inconclusive
  (with-directory
    (fn [root]
      (let [path (put! root "copied.log" (codex "a")) config {:roots [{:provider :codex :path path}]}
            result (recall/find-session config {:provider :codex :id "a"})]
        (is (= :inconclusive (:state result)))
        (is (= 1 (get-in result [:diagnostic-counts :unsupported-root-file])))))))

(deftest same-provider-overlapping-roots-are-rejected
  (with-directory
    (fn [root]
      (let [options {:roots [{:provider :codex :path root} {:provider :codex :path (str root "/sessions")}]}]
        (is (= :invalid-input (:kind (error-data #(recall/archive options)))))))))

(deftest search-excerpts-keep-original-coordinates-after-simple-unicode-fold
  (with-directory
    (fn [root]
      (put! root "a.jsonl" [(claude "a" (str (apply str (repeat 200 "İ")) " needle finish"))])
      (let [config {:roots [{:provider :claude :path root}]} result (recall/search config "needle" {:max-chars 20})]
        (is (= 1 (count (:items result))))
        (is (str/includes? (get-in result [:items 0 :text]) "needle"))))))

(deftest observed-lineage-does-not-silently-change
  (with-directory
    (fn [root]
      (let [child (fn [parent] (assoc (claude parent "child") "agentId" "c"))
            records (codex "c")
            meta-child (fn [parent] (assoc-in (first records) ["payload" "source"] {"subagent" {"thread_spawn" {"parent_thread_id" parent}}}))]
        (put! root "claude/project/parent/subagents/c.jsonl" [(child "first") (child "second")])
        (put! root "codex/c.jsonl" [(meta-child "first") (meta-child "second")])
        (let [result (recall/sessions (cfg root) {:include-subagents true})]
          (is (false? (:complete? result)))
          (is (= 2 (get-in result [:diagnostic-counts :lineage-conflict])))
          (is (= ["first" "first"] (mapv #(get-in % [:parent :id]) (:items result)))))))))

(deftest literal-search-folds-greek-sigma-without-word-context
  (with-directory
    (fn [root]
      (put! root "a.jsonl" [(claude "a" "ΟΔΟΣΑ") (claude "a" "ΟΣ")])
      (let [config {:roots [{:provider :claude :path root}]}]
        (is (= 1 (count (:items (recall/search config "ΟΔΟΣ")))))
        (is (= 2 (count (:items (recall/search config "Σ")))))))))

(deftest exact-lookup-requires-explicit-provider-coverage
  (with-directory
    (fn [root]
      (let [config {:roots [{:provider :claude :path root}]}]
        (is (= :invalid-input (:kind (error-data #(recall/find-session config {:provider :codex :id "a"})))))))))

(deftest nul-paths-are-rejected-before-constructing-a-native-path
  (is (= :invalid-input
         (:kind (error-data #(recall/archive {:roots [{:provider :claude :path "/invented/\u0000bad"}]}))))))
