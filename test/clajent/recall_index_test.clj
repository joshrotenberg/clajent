(ns clajent.recall-index-test
  (:require [clajent.recall-index :as index]
            [clajent.tools-test-support :refer [with-directory write! error-data]]
            [clojure.data.json :as json] [clojure.edn :as edn] [clojure.java.io :as io] [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn pod-binary
  "The pod-sqlite binary from CLAJENT_POD_SQLITE, or nil after printing why
  the pod tests are skipped."
  []
  (let [binary (System/getenv "CLAJENT_POD_SQLITE")]
    (cond
      (str/blank? binary)
      (println "SKIP clajent.recall-index-test: set CLAJENT_POD_SQLITE to a pod-sqlite binary")
      (nil? (try (requiring-resolve 'babashka.pods/load-pod) (catch Exception _ nil)))
      (println "SKIP clajent.recall-index-test: babashka.pods is not on the classpath")
      :else binary)))

(defn- copy-fixtures! [root]
  (let [from (io/file "test/fixtures/recall")]
    (doseq [file (file-seq from) :when (.isFile file)]
      (let [target (io/file root "archive" (str (.relativize (.toPath from) (.toPath file))))]
        (io/make-parents target)
        (io/copy file target)))))

(defn- jsonl [records] (str (str/join "\n" (map json/write-str records)) "\n"))
(defn- claude-record [id cwd text]
  {"type" "user" "sessionId" id "cwd" cwd "timestamp" "2026-10-03T00:00:00Z" "message" {"content" text}})

(def ^:private agents-block
  "# AGENTS.md instructions for /invented/codex\n\n<INSTRUCTIONS>\nInvented house rules.\n</INSTRUCTIONS>")
(defn- injected-codex
  "A Codex session whose first user message is the AGENTS.md and environment
  blocks Codex injects, then a prompt."
  [id prompt]
  [{"type" "session_meta" "timestamp" "2026-10-03T00:00:00Z" "payload" {"id" id "cwd" "/invented/injected"}}
   {"type" "response_item" "payload" {"type" "message" "role" "user"
                                      "content" [{"type" "input_text" "text" agents-block}
                                                 {"type" "input_text" "text" "<environment_context>\n  <cwd>/invented/injected</cwd>\n</environment_context>"}]}}
   {"type" "response_item" "payload" {"type" "message" "role" "user"
                                      "content" [{"type" "input_text" "text" prompt}]}}])

(defn- with-index [f]
  (when-let [binary (pod-binary)]
    (with-directory
      (fn [root]
        (copy-fixtures! root)
        (let [ix (index/open {:path (str root "/state/index.sqlite") :pod binary
                              :roots [{:provider :claude :path (str root "/archive/claude")}
                                      {:provider :codex :path (str root "/archive/codex")}]})]
          (try (f root ix) (finally (index/close! ix))))))))

(defn- hit-paths [result] (mapv #(get-in % [:source :path]) (:items result)))

(deftest match-expression-quotes-terms
  (is (= "\"work-issues\"" (index/match-expression "work-issues")))
  (is (= "\"parser\" \"edge cases\"" (index/match-expression "parser \"edge cases\"")))
  (is (= "\"a:b\" \"c*\"" (index/match-expression "a:b c*")))
  (is (= :invalid-input (:kind (error-data #(index/match-expression "  "))))))

(deftest open-rejects-invalid-input-before-loading-the-pod
  (let [roots [{:provider :claude :path "/invented/claude"}]]
    (doseq [bad [{:path "relative.sqlite" :pod "/invented/pod" :roots roots}
                 {:path "/invented/index.sqlite" :pod "relative" :roots roots}
                 {:path "/invented/index.sqlite" :pod "/invented/pod" :roots []}
                 {:path "/invented/index.sqlite" :pod "/invented/pod" :roots roots :extra true}]]
      (is (= :invalid-input (:kind (error-data #(index/open bad))))))
    (with-directory
      (fn [root]
        (is (= :pod-unavailable
               (:kind (error-data #(index/open {:path (str root "/index.sqlite") :pod (str root "/missing-pod")
                                                :roots roots})))))))))

(deftest build-search-and-sessions
  (with-index
    (fn [root ix]
      (let [built (index/refresh! ix)]
        (is (= {:fresh? true :pending 0 :indexed 3 :items 5 :removed 0 :files 3 :skipped 0 :skipped-files []
                :diagnostics []}
               built))
        (is (= {:fresh? true :pending 0 :indexed 0 :items 0 :removed 0 :files 3 :skipped 0 :skipped-files []
                :diagnostics []}
               (index/refresh! ix))))
      (testing "search returns refs, line and item provenance, and snippets"
        (let [result (index/search ix "count parser")
              hit (first (:items result))]
          (is (= :index (:engine result)))
          (is (= 1 (count (:items result))))
          (is (= {:provider :codex :id "invented-codex-root" :root (str root "/archive/codex")
                  :path (str root "/archive/codex/archived_sessions/rollout.jsonl")}
                 (:session hit)))
          (is (= {:line 2 :item 0} (select-keys (:source hit) [:line :item])))
          (is (= :user (:type hit)))
          (is (= "[Count] the [parser] tests." (:text hit)))))
      (testing "subagents are excluded unless asked for"
        (is (empty? (:items (index/search ix "edge"))))
        (is (= 1 (count (:items (index/search ix "edge" {:include-subagents true}))))))
      (testing ":exclude-sessions leaves those sessions' hits out"
        (is (empty? (:items (index/search ix "count parser"
                                          {:exclude-sessions [{:provider :claude :id "invented-claude-root"}
                                                              {:provider :codex :id "invented-codex-root"}]}))))
        (is (= 1 (count (:items (index/search ix "count parser"
                                              {:exclude-sessions [{:provider :claude :id "invented-codex-root"}]}))))
            "an identity names a provider and an id")
        (is (= :invalid-input (:kind (error-data #(index/search ix "parser" {:exclude-sessions [{:id "x"}]})))))
        (is (= :invalid-input (:kind (error-data #(index/sessions ix {:exclude-sessions []}))))
            "sessions takes no :exclude-sessions"))
      (testing "sessions"
        (let [listed (index/sessions ix)]
          (is (= ["invented-codex-root" "invented-claude-root"] (mapv :id (:items listed))))
          (is (= "Please inspect the parser λ 🦀 tests." (:title (second (:items listed))))))
        (let [child (first (filter :subagent? (:items (index/sessions ix {:include-subagents true}))))]
          (is (= {:id "invented-claude-root" :basis :native-session-id} (:parent child))))
        (is (= ["invented-claude-root"] (mapv :id (:items (index/sessions ix {:provider :claude})))))
        (is (:more-results? (index/sessions ix {:limit 1}))))
      (testing "sessions by exact native id"
        (is (= ["invented-codex-root"] (mapv :id (:items (index/sessions ix {:id "invented-codex-root"})))))
        (is (empty? (:items (index/sessions ix {:id "invented-codex"}))) "no prefix match")
        (is (= ["invented-claude-child"]
               (mapv :id (:items (index/sessions ix {:id "invented-claude-child" :include-subagents true})))))
        (is (= :invalid-input (:kind (error-data #(index/sessions ix {:id " "})))))
        (is (= :invalid-input (:kind (error-data #(index/search ix "parser" {:id "invented-codex-root"})))))))))

(deftest exclude-sessions-keeps-sessions-without-an-id
  (with-index
    (fn [root ix]
      (write! root "archive/claude/other/no-id.jsonl"
              (jsonl [{"type" "user" "cwd" "/invented/no-id" "timestamp" "2026-10-03T00:00:00Z"
                       "message" {"content" "a quartz note"}}]))
      (index/refresh! ix)
      (let [ids #(mapv (comp :id :session) (:items (index/search ix "quartz" %)))]
        (is (= [nil] (ids {})))
        (is (= [nil] (ids {:exclude-sessions [{:provider :claude :id "invented-claude-root"}]}))
            "a session without a native id is not one of the excluded")))))

(deftest cwd-filter-matches-the-directory-and-below
  (with-index
    (fn [_ ix]
      (index/refresh! ix)
      (is (= 4 (count (:items (index/search ix "parser" {:cwd "/invented"})))))
      (is (= 2 (count (:items (index/search ix "parser" {:cwd "/invented/codex"})))))
      (is (empty? (:items (index/search ix "parser" {:cwd "/invented/co"}))))
      (is (= ["invented-claude-root"] (mapv :id (:items (index/sessions ix {:cwd "/invented/project/"})))))
      (is (= :invalid-input (:kind (error-data #(index/search ix "parser" {:cwd "relative"}))))))))

(deftest incremental-refresh-adds-changes-and-deletes
  (with-index
    (fn [root ix]
      (index/refresh! ix)
      (let [added (write! root "archive/claude/other/new.jsonl"
                          (jsonl [(claude-record "added" "/invented/added" "a quartz note")]))]
        (testing "add"
          (is (= {:indexed 1 :removed 0 :files 4} (select-keys (index/refresh! ix) [:indexed :removed :files])))
          (is (= [added] (hit-paths (index/search ix "quartz")))))
        (testing "an appended line is read on its own"
          (spit added (jsonl [(claude-record "added" "/invented/added" "a basalt note")]) :append true)
          (is (= {:indexed 1 :items 1} (select-keys (index/refresh! ix) [:indexed :items])))
          (is (= [added added] (hit-paths (index/search ix "note"))))
          (is (= [added] (hit-paths (index/search ix "quartz"))) "no duplicate quartz row")
          (is (= {:line 2 :item 0} (select-keys (:source (first (:items (index/search ix "basalt")))) [:line :item]))))
        (testing "a rewrite replaces the file's rows"
          (spit added (jsonl [(claude-record "added" "/invented/added" "an onyx note")
                              (claude-record "added" "/invented/added" "a jasper note")
                              (claude-record "added" "/invented/added" "a garnet note")]))
          (is (= {:indexed 1 :items 3} (select-keys (index/refresh! ix) [:indexed :items])))
          (is (= [added added added] (hit-paths (index/search ix "note"))))
          (is (empty? (:items (index/search ix "quartz")))))
        (testing "delete"
          (io/delete-file added)
          (is (= {:indexed 0 :removed 1 :files 3} (select-keys (index/refresh! ix) [:indexed :removed :files])))
          (is (empty? (:items (index/search ix "note"))))
          (is (= 2 (count (:items (index/sessions ix))))))))))

(deftest a-growing-file-is-read-from-its-last-whole-line
  ;; A live session is appended to while it is queried; only the new lines are
  ;; read, and a last line without \n is read again once it is finished.
  (with-index
    (fn [root ix]
      (index/refresh! ix)
      (let [record #(assoc (claude-record "grow" "/invented/grow" %1) "timestamp" %2)
            file (write! root "archive/claude/grow/grow.jsonl"
                         (str (jsonl [(record "first quartz" "2026-10-03T00:00:00Z")])
                              (json/write-str (record "unfinished basalt" "2026-10-03T00:01:00Z"))))
            lines #(mapv (fn [hit] (get-in hit [:source :line])) (:items (index/search ix %)))
            session #(select-keys (first (:items (index/sessions ix {:cwd "/invented/grow"})))
                                  [:title :last-event-at :items])]
        (is (= {:indexed 1 :items 2} (select-keys (index/refresh! ix) [:indexed :items])))
        (is (= [2] (lines "basalt")))
        (testing "the line without \n is read again with what follows it"
          (spit file (str "\n" (jsonl [(record "a garnet note" "2026-10-03T00:02:00Z")])) :append true)
          (is (= {:indexed 1 :items 2} (select-keys (index/refresh! ix) [:indexed :items])))
          (is (= [2] (lines "basalt")) "no duplicate row")
          (is (= [3] (lines "garnet")))
          (is (= {:title "first quartz" :last-event-at "2026-10-03T00:02:00Z" :items 3} (session))))
        (testing "a half-written line is indexed once it is finished"
          (let [whole (json/write-str (record "a jasper note" "2026-10-03T00:03:00Z"))]
            (spit file (subs whole 0 20) :append true)
            (is (= {:indexed 1 :items 0} (select-keys (index/refresh! ix) [:indexed :items])))
            (spit file (str (subs whole 20) "\n") :append true)
            (is (= {:indexed 1 :items 1} (select-keys (index/refresh! ix) [:indexed :items])))
            (is (= [4] (lines "jasper")))
            (is (= {:title "first quartz" :last-event-at "2026-10-03T00:03:00Z" :items 4} (session)))))
        (testing "a file whose last read line changed is read in full"
          (let [text (slurp file)]
            (spit file (str (str/replace text "jasper" "zircon")
                            (jsonl [(record "an onyx note" "2026-10-03T00:04:00Z")])))
            (is (= {:indexed 1 :items 5} (select-keys (index/refresh! ix) [:indexed :items])))
            (is (empty? (:items (index/search ix "jasper"))))
            (is (= [4] (lines "zircon")))
            (is (= [2] (lines "basalt")))))))))

(deftest appended-claude-records-keep-the-root-session
  ;; A read from the last line goes on knowing the session has root content,
  ;; so a child marker appended later is skipped as in a full read.
  (with-index
    (fn [root ix]
      (index/refresh! ix)
      (let [file (write! root "archive/claude/mixed/mixed.jsonl"
                         (jsonl [(claude-record "root" "/invented/mixed" "root garnet")]))
            listed #(mapv (fn [s] (select-keys s [:id :subagent? :parent :items]))
                          (:items (index/sessions ix {:cwd "/invented/mixed" :include-subagents true})))]
        (index/refresh! ix)
        (spit file (jsonl [(assoc (claude-record "root" "/invented/mixed" "child garnet")
                                  "isSidechain" true "agentId" "child")])
              :append true)
        (is (= {:indexed 1 :items 0} (select-keys (index/refresh! ix) [:indexed :items])))
        (is (= [{:id "root" :subagent? false :parent nil :items 1}] (listed)))
        (spit file (jsonl [(claude-record "root" "/invented/mixed" "later garnet")]) :append true)
        (is (= {:indexed 1 :items 1} (select-keys (index/refresh! ix) [:indexed :items])))
        (is (= [{:id "root" :subagent? false :parent nil :items 2}] (listed)))
        (is (= [file file] (hit-paths (index/search ix "garnet"))))))))

(deftest a-replaced-file-that-grew-is-read-in-full
  ;; A file written to a temporary file and renamed over the old one has a new
  ;; file key, so its earlier lines are read again even when they are the same.
  (with-index
    (fn [root ix]
      (index/refresh! ix)
      (let [before (jsonl [(claude-record "swap" "/invented/swap" "a quartz note")])
            file (write! root "archive/claude/swap/swap.jsonl" before)]
        (index/refresh! ix)
        (let [temp (write! root "archive/claude/swap/swap.jsonl.tmp"
                           (str before (jsonl [(claude-record "swap" "/invented/swap" "a basalt note")])))]
          (is (.renameTo (io/file temp) (io/file file))))
        (is (= {:indexed 1 :items 2} (select-keys (index/refresh! ix) [:indexed :items])))
        (is (= [file file] (hit-paths (index/search ix "note"))))
        (is (= [file] (hit-paths (index/search ix "quartz"))) "no duplicate row")))))

(deftest a-grown-file-counts-only-its-new-bytes-toward-max-bytes
  (with-index
    (fn [root ix]
      (index/refresh! ix)
      (let [grown (write! root "archive/claude/budget/a.jsonl"
                          (jsonl [(claude-record "a" "/invented/budget" (str "a long note " (apply str (repeat 2000 "x"))))]))]
        (index/refresh! ix)
        (spit grown (jsonl [(claude-record "a" "/invented/budget" "a short note")]) :append true)
        (write! root "archive/claude/budget/b.jsonl" (jsonl [(claude-record "b" "/invented/budget" "a short note")]))
        (is (< 600 (.length (io/file grown))))
        (is (= {:fresh? true :pending 0 :indexed 2 :items 2}
               (select-keys (index/refresh! ix {:max-bytes 600}) [:fresh? :pending :indexed :items])))))))

(deftest a-row-rewritten-while-its-file-is-read-is-not-counted
  ;; Another process read the new lines first, so this read writes nothing.
  (with-index
    (fn [root ix]
      (index/refresh! ix)
      (let [file (write! root "archive/claude/race/race.jsonl"
                         (jsonl [(claude-record "race" "/invented/race" "a quartz note")]))
            read-archive @#'index/read-archive
            raced (atom false)]
        (index/refresh! ix)
        (spit file (jsonl [(claude-record "race" "/invented/race" "a basalt note")]) :append true)
        (with-redefs-fn {#'index/read-archive
                         (fn [& args]
                           (let [r (apply read-archive args)]
                             (when (compare-and-set! raced false true)
                               (is (= {:indexed 1 :items 1} (select-keys (index/refresh! ix) [:indexed :items]))))
                             r))}
          #(is (= {:indexed 0 :items 0} (select-keys (index/refresh! ix) [:indexed :items]))))
        (is (= [file] (hit-paths (index/search ix "basalt"))) "no duplicate row")
        (is (= 2 (:items (first (:items (index/sessions ix {:cwd "/invented/race"}))))))))))

(deftest refresh-is-bounded-and-reports-pending
  (with-index
    (fn [_ ix]
      (is (= {:fresh? false :pending 2 :indexed 1} (select-keys (index/refresh! ix {:max-files 1}) [:fresh? :pending :indexed])))
      (is (= {:fresh? false :pending 1 :indexed 1} (select-keys (index/refresh! ix {:max-bytes 1}) [:fresh? :pending :indexed])))
      (is (= {:fresh? true :pending 0 :indexed 1} (select-keys (index/refresh! ix) [:fresh? :pending :indexed])))
      (is (= :invalid-input (:kind (error-data #(index/refresh! ix {:max-files 0}))))))))

(deftest refresh-and-reads-keep-to-the-open-roots
  ;; One index file is shared by callers with different roots, such as cj runs
  ;; with another CODEX_HOME; none may drop or see the others' rows.
  (with-index
    (fn [root ix]
      (index/refresh! ix)
      (let [claude-only (index/open (assoc (select-keys ix [:path :pod])
                                           :roots [{:provider :claude :path (str root "/archive/claude")}]))]
        (try
          (is (= {:fresh? true :pending 0 :indexed 0 :removed 0 :files 2}
                 (select-keys (index/refresh! claude-only) [:fresh? :pending :indexed :removed :files])))
          (is (= ["invented-claude-root"] (mapv :id (:items (index/sessions claude-only)))))
          (is (= #{:claude} (set (map #(get-in % [:session :provider]) (:items (index/search claude-only "parser"))))))
          (is (empty? (:items (index/sessions claude-only {:id "invented-codex-root"}))))
          (finally (index/close! claude-only))))
      (is (= {:indexed 0 :removed 0} (select-keys (index/refresh! ix) [:indexed :removed])))
      (is (= ["invented-codex-root" "invented-claude-root"] (mapv :id (:items (index/sessions ix)))))
      (testing "rebuild! drops the rows under every root"
        (let [claude-only (index/open (assoc (select-keys ix [:path :pod])
                                             :roots [{:provider :claude :path (str root "/archive/claude")}]))]
          (try (index/rebuild! claude-only) (finally (index/close! claude-only))))
        (is (= {:indexed 1 :removed 0} (select-keys (index/refresh! ix) [:indexed :removed])))))))

(deftest sessions-are-ordered-by-time
  (with-index
    (fn [root ix]
      (doseq [[id timestamp] [["offset" "2026-10-05T01:00:00+02:00"] ["zulu" "2026-10-04T23:30:00Z"]
                              ["unparseable" "yesterday"] ["tie-b" "2026-10-04T12:00:00Z"]
                              ["tie-a" "2026-10-04T14:00:00+02:00"]]]
        (write! root (str "archive/claude/order/" id ".jsonl")
                (jsonl [(assoc (claude-record id "/invented/order" "an order note") "timestamp" timestamp)])))
      (index/refresh! ix)
      (is (= ["zulu" "offset" "tie-a" "tie-b" "unparseable"]
             (mapv :id (:items (index/sessions ix {:cwd "/invented/order"}))))))))

(deftest an-index-from-an-older-schema-is-recreated-empty
  (with-index
    (fn [_ ix]
      (index/refresh! ix)
      ((requiring-resolve 'pod.joshrotenberg.sqlite/execute!) (:connection ix) "pragma user_version = 1" [])
      (let [again (index/open (select-keys ix [:path :pod :roots]))]
        (try (is (empty? (:items (index/sessions again))))
             (is (= 3 (:indexed (index/refresh! again))))
             (finally (index/close! again)))))))

(deftest a-version-2-index-is-migrated-in-place
  ;; Its rows are kept, so a large index is not built again. They have nothing
  ;; to resume from, so a file that grows is read in full once.
  (with-index
    (fn [root ix]
      (let [file (write! root "archive/claude/grow/grow.jsonl"
                         (jsonl [(claude-record "grow" "/invented/grow" "a quartz note")]))
            query (requiring-resolve 'pod.joshrotenberg.sqlite/query)
            version #(:user_version (first (query (:connection %) "pragma user_version" [])))
            columns #(mapv :name (query (:connection %) "pragma table_info(sessions)" []))
            _ (index/refresh! ix)
            before (index/sessions ix {:include-subagents true})]
        ((requiring-resolve 'pod.joshrotenberg.sqlite/execute-batch!) (:connection ix)
         "alter table sessions drop column resume_at; alter table sessions drop column resume;
          alter table sessions drop column skipped; pragma user_version = 2;")
        (is (not-any? #{"resume_at" "resume" "skipped"} (columns ix)))
        (let [again (index/open (select-keys ix [:path :pod :roots]))]
          (try (is (= 4 (version again)))
               (is (= ["resume_at" "resume" "skipped"] (take-last 3 (columns again))))
               (is (= before (index/sessions again {:include-subagents true})))
               (is (= {:fresh? true :indexed 0} (select-keys (index/refresh! again) [:fresh? :indexed])))
               (is (= [file] (hit-paths (index/search again "quartz"))))
               (testing "a second migration, as by a process that opened it too, finds it done"
                 (#'index/migrate! again)
                 (is (= 4 (version again))))
               (testing "a file that grows is read in full once, then from its last line"
                 (spit file (jsonl [(claude-record "grow" "/invented/grow" "a basalt note")]) :append true)
                 (is (= {:indexed 1 :items 2} (select-keys (index/refresh! again) [:indexed :items])))
                 (spit file (jsonl [(claude-record "grow" "/invented/grow" "a garnet note")]) :append true)
                 (is (= {:indexed 1 :items 1} (select-keys (index/refresh! again) [:indexed :items])))
                 (is (= [file file file] (hit-paths (index/search again "note")))))
               (finally (index/close! again))))))))

(deftest codex-sessions-are-titled-by-their-first-prompt
  (with-index
    (fn [root ix]
      (let [records (injected-codex "injected" "Count the quartz tests.")
            file (write! root "archive/codex/injected/injected.jsonl" (jsonl (take 2 records)))
            session #(select-keys (first (:items (index/sessions ix {:id "injected"}))) [:title :items])]
        (index/refresh! ix)
        (is (= {:title nil :items 1} (session)) "the injected message alone gives no title")
        (testing "a prompt appended later titles the session"
          (spit file (jsonl (drop 2 records)) :append true)
          (is (= {:indexed 1 :items 1} (select-keys (index/refresh! ix) [:indexed :items])))
          (is (= {:title "Count the quartz tests." :items 2} (session))))
        (testing "the injected message stays searchable"
          (is (= [{:path file :line 2 :item 0}]
                 (mapv #(select-keys (:source %) [:path :line :item]) (:items (index/search ix "\"house rules\""))))))))))

(deftest a-version-3-index-retitles-codex-sessions
  ;; Version 3 titled a Codex session with the injected instructions, in the
  ;; title column and in the session a read resumes from.
  (with-index
    (fn [root ix]
      (let [file (write! root "archive/codex/injected/injected.jsonl"
                         (jsonl (injected-codex "injected" "Count the quartz tests.")))
            query (requiring-resolve 'pod.joshrotenberg.sqlite/query)
            execute! (requiring-resolve 'pod.joshrotenberg.sqlite/execute!)
            title #(:title (first (:items (index/sessions % {:id "injected"}))))
            _ (index/refresh! ix)
            ;; The first part had leading whitespace, which version 3 kept.
            stale (str "\n  " agents-block "\n<environment_context>")
            {:keys [resume]} (first (query (:connection ix) "select resume from sessions where native_id = ?"
                                           ["injected"]))]
        (execute! (:connection ix) "update sessions set title = ?, resume = ? where native_id = ?"
                  [stale (pr-str (assoc-in (edn/read-string resume) [:session :title] stale)) "injected"])
        (execute! (:connection ix) "pragma user_version = 3" [])
        ;; It grows before the next refresh, so a read from its resume point would keep the stale title.
        (spit file (jsonl [(last (injected-codex "injected" "a basalt note"))]) :append true)
        (let [again (index/open (select-keys ix [:path :pod :roots]))]
          (try (is (= 4 (:user_version (first (query (:connection again) "pragma user_version" [])))))
               (is (= stale (title again)) "the title is derived again on refresh, not on open")
               (is (= {:fresh? true :indexed 1 :items 3}
                      (select-keys (index/refresh! again) [:fresh? :indexed :items]))
                   "only that file is read again, and in full")
               (is (= "Count the quartz tests." (title again)))
               (finally (index/close! again))))))))

(deftest refresh-leaves-excluded-files-alone
  (with-index
    (fn [root ix]
      (let [codex (str root "/archive/codex/archived_sessions/rollout.jsonl")]
        (is (= {:fresh? true :pending 0 :indexed 2}
               (select-keys (index/refresh! ix {:exclude [codex]}) [:fresh? :pending :indexed])))
        (is (empty? (:items (index/sessions ix {:provider :codex}))))
        (is (= {:indexed 1} (select-keys (index/refresh! ix) [:indexed]))))))
  (doseq [bad ["/a" ["/a" 1]]]
    (is (= :invalid-input (:kind (error-data #(index/refresh! {} {:exclude bad})))) (pr-str bad))))

(deftest quoting-and-ranking
  (with-index
    (fn [root ix]
      (let [dense (write! root "archive/claude/rank/dense.jsonl"
                          (jsonl [(claude-record "dense" "/invented/rank" "work-issues work-issues work-issues")]))
            sparse (write! root "archive/claude/rank/sparse.jsonl"
                           (jsonl [(claude-record "sparse" "/invented/rank"
                                                  (str "run work-issues once among "
                                                       (str/join " " (repeat 40 "filler")) " words"))]))]
        (index/refresh! ix)
        (is (= [dense sparse] (hit-paths (index/search ix "work-issues"))))
        (is (= [dense sparse] (hit-paths (index/search ix "\"work issues\""))))
        (is (empty? (:items (index/search ix "\"once work\""))))
        (is (empty? (:items (index/search ix "NOT OR AND"))))
        (is (re-find #"^\[work-issues\]" (:text (first (:items (index/search ix "work-issues"))))))))))

(deftest rebuild-recreates-the-index
  (with-index
    (fn [root ix]
      (index/refresh! ix)
      (is (= {:fresh? true :pending 0 :indexed 3 :items 5 :removed 0 :files 3 :skipped 0 :skipped-files []
              :diagnostics []}
             (index/rebuild! ix)))
      (is (= 0 (:indexed (index/refresh! ix))))
      (is (= 4 (count (:items (index/search ix "parser")))))
      (testing "an index file reopens with its rows"
        (let [again (index/open (select-keys ix [:path :pod :roots]))]
          (try (is (= 0 (:indexed (index/refresh! again))))
               (is (= 2 (count (:items (index/sessions again)))))
               (finally (index/close! again))))))))

(deftest mixed-inline-claude-sidechain-keeps-the-root-session
  (with-index
    (fn [root ix]
      (let [file (write! root "archive/claude/mixed/mixed.jsonl"
                         (jsonl [(claude-record "root" "/invented/mixed" "root garnet")
                                 (assoc (claude-record "root" "/invented/mixed" "child garnet")
                                        "isSidechain" true "agentId" "child")]))]
        (index/refresh! ix)
        (is (= [{:id "root" :subagent? false :parent nil :items 1}]
               (mapv #(select-keys % [:id :subagent? :parent :items])
                     (:items (index/sessions ix {:cwd "/invented/mixed" :include-subagents true})))))
        (is (= [file] (hit-paths (index/search ix "garnet"))))))))

(deftest lines-end-at-newline-bytes-only
  (with-index
    (fn [root ix]
      (let [file (write! root "archive/claude/cr/cr.jsonl"
                         (str (json/write-str (claude-record "cr" "/invented/cr" "first"))
                              "\r"
                              "\n"
                              "{\"type\":\"user\",\r\"sessionId\":\"cr\",\"message\":{\"content\":\"onyx\"}}\n"))]
        (index/refresh! ix)
        (is (= [{:path file :line 2 :item 0}]
               (mapv #(select-keys (:source %) [:path :line :item]) (:items (index/search ix "onyx")))))))))

(deftest cwd-filter-counts-characters-outside-the-bmp
  (with-index
    (fn [root ix]
      (write! root "archive/claude/crab/crab.jsonl"
              (jsonl [(claude-record "crab" "/invented/🦀/child" "a jasper note")]))
      (index/refresh! ix)
      (is (= 1 (count (:items (index/search ix "jasper" {:cwd "/invented/🦀"})))))
      (is (empty? (:items (index/search ix "jasper" {:cwd "/invented/🦀/chi"})))))))

(deftest close-is-idempotent
  (when-let [binary (pod-binary)]
    (with-directory
      (fn [root]
        (.mkdirs (io/file root "archive"))
        (let [options {:pod binary :roots [{:provider :claude :path (str root "/archive")}]}
              first-ix (index/open (assoc options :path (str root "/a.sqlite")))
              second-ix (index/open (assoc options :path (str root "/b.sqlite")))]
          (try
            (is (nil? (index/close! first-ix)))
            (is (nil? (index/close! first-ix)))
            (is (= {:fresh? true :files 0} (select-keys (index/refresh! second-ix) [:fresh? :files])))
            (finally (index/close! second-ix))))))))
