(ns clajent.summarize-test
  (:require [clajent.cli-support :refer [in-dir]]
            [clajent.cli.config :as config]
            [clajent.cli.recipes :as recipes]
            [clajent.cli.skills :as skills]
            [clajent.core]
            [clajent.tools-test-support :refer [with-directory write! error-data]]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- load! []
  (recipes/load-recipe! (str (skills/source-root) "/recipes/summarize.clj")))

(defn- var-of [sym] @(ns-resolve 'cj.recipes.summarize sym))

(defn- attrs [] (skills/ns-attrs (skills/ns-form (io/file (skills/source-root) "recipes" "summarize.clj"))))

(defn- args [argv] (recipes/parse-args (:cj/args (attrs)) argv))

(defn- summary-of [file]
  {"summary" (str "About " file ".") "key_points" [(str "Point of " file)]
   "decisions" (if (= "a.md" file) ["Use EDN"] []) "open_questions" []})

(defn- file-of
  "The file a per-file prompt is about, or :merge for the merge prompt."
  [prompt]
  (if (str/starts-with? prompt "These are summaries")
    :merge
    (second (re-find #"\nFile: (.+)\n\n<<<" prompt))))

(def ^:private merged
  {"summary" "Both files."
   "key_points" [{"point" "Shared point" "files" ["./a.md" "notes/b.md" "ghost.md" "a.md"]}
                 "not a map"]
   "decisions" [{"point" "Use EDN" "files" ["a.md"]}]
   "open_questions" [{"point" "Which glob?" "files" []}]})

(defn- provider
  "A clajent.core/run! that records each request and answers per-file prompts
  with summary-of and the merge prompt with merged; files in failing fail."
  [requests failing]
  (fn [request & _]
    (let [file (file-of (:prompt request))]
      (swap! requests conj request)
      (cond (contains? failing file) {:status :failed :text "partial" :error {:kind :timeout} :cost-usd 0.01M}
            (= :merge file) {:status :completed :data merged :cost-usd 0.2M}
            :else {:status :completed :data (summary-of file) :cost-usd 0.1M}))))

(deftest arguments
  (load!)
  (is (= {:path "docs" :concurrency 2} (args ["docs"])))
  (is (= {:path "docs" :glob "*.md" :concurrency 4 :markdown true}
         (args ["docs" "--glob" "*.md" "--concurrency" "4" "--markdown"])))
  (is (= :invalid-input (:kind (error-data #(args [])))))
  (is (= :default (:cj/tier (attrs)))))

(defn- strict? [schema]
  (cond
    (map? schema) (and (or (not= "object" (get schema "type"))
                           (and (false? (get schema "additionalProperties"))
                                (= (set (get schema "required")) (set (keys (get schema "properties"))))))
                       (every? strict? (vals schema)))
    (sequential? schema) (every? strict? schema)
    :else true))

(deftest schemas-ask-for-points-and-their-files
  (load!)
  (let [file-schema (var-of 'file-schema)
        brief-schema (var-of 'brief-schema)
        fields ["summary" "key_points" "decisions" "open_questions"]]
    (is (strict? file-schema))
    (is (strict? brief-schema))
    (is (= fields (get file-schema "required")))
    (is (= fields (get brief-schema "required")))
    (is (= "string" (get-in file-schema ["properties" "key_points" "items" "type"])))
    (is (= ["point" "files"] (get-in brief-schema ["properties" "decisions" "items" "required"])))))

(deftest prompts-carry-the-text-and-the-summaries
  (load!)
  (let [text ((var-of 'file-prompt) "notes/b.md" "# Notes\n\nWe chose EDN.")]
    (is (str/includes? text "do not modify anything"))
    (is (str/includes? text "key_points"))
    (is (str/ends-with? text "File: notes/b.md\n\n<<<\n# Notes\n\nWe chose EDN.\n>>>")))
  (let [text ((var-of 'merge-prompt) [["a.md" (summary-of "a.md")] ["notes/b.md" (summary-of "notes/b.md")]])]
    (is (str/includes? text "do not modify anything"))
    (is (str/includes? text "files lists every file the point came from"))
    (is (str/includes? text (str "File: a.md\nSummary: About a.md.\nKey points:\n- Point of a.md\n"
                                 "Decisions:\n- Use EDN\nOpen questions:\nnone")))
    (is (str/includes? text "File: notes/b.md\nSummary: About notes/b.md.\n"))
    (is (not (str/includes? text "<<<")) "the merge turn gets the summaries, not the file text")))

(defn- selected [path glob]
  (let [{:keys [files skipped]} ((var-of 'select-files) path glob)]
    {:files (mapv :file files) :skipped (mapv (juxt :file :reason) skipped)}))

(deftest glob-selection
  (load!)
  (with-directory
    (fn [dir]
      (doseq [path ["b.txt" "a.md" "notes/c.md" "notes/deep/d.md" ".hidden.md" ".git/x.md" "notes/.cache/y.md"]]
        (write! dir path (str "Text of " path)))
      (testing "every file in path order, leaving out hidden names"
        (is (= ["a.md" "b.txt" "notes/c.md" "notes/deep/d.md"] (:files (selected dir nil)))))
      (testing "a pattern without / matches the file name at any depth"
        (is (= ["a.md" "notes/c.md" "notes/deep/d.md"] (:files (selected dir "*.md")))))
      (testing "a pattern with / matches the path relative to the folder"
        (is (= ["notes/c.md"] (:files (selected dir "notes/*.md"))))
        (is (= ["notes/deep/d.md"] (:files (selected dir "notes/**/*.md"))))
        (is (= ["notes/c.md" "notes/deep/d.md"] (:files (selected dir "notes/**")))))
      (testing "files the glob leaves out are not listed as skipped"
        (is (= [] (:skipped (selected dir "*.txt")))))
      (testing "a bad pattern is invalid input"
        (is (= :invalid-input (:kind (error-data #(selected dir "{a"))))))
      (testing "a single file runs in its directory"
        (let [{:keys [dir files]} ((var-of 'select-files) (str dir "/notes/c.md") nil)]
          (is (str/ends-with? dir "/notes"))
          (is (= [{:file "c.md" :text "Text of notes/c.md" :bytes 18}] files)))))))

(deftest size-limits-and-the-skipped-list
  (load!)
  (with-directory
    (fn [dir]
      (write! dir "a.txt" "hello")
      (write! dir "b.txt" "twelve bytes")
      (write! dir "c.txt" "")
      (write! dir "d.bin" "ab\u0000c")
      (with-open [out (io/output-stream (io/file dir "e.bin"))]
        (.write out (byte-array [(unchecked-byte 0xff) (unchecked-byte 0xfe)])))
      (write! dir "f.txt" "ten bytes!")
      (write! dir "g.txt" "fives")
      (write! dir "h.txt" "abc")
      (testing "per file, in total, and text only"
        (with-redefs-fn {(ns-resolve 'cj.recipes.summarize 'file-bytes) 10
                         (ns-resolve 'cj.recipes.summarize 'total-bytes) 18}
          (fn []
            (let [{:keys [files skipped]} ((var-of 'select-files) dir nil)]
              (is (= ["a.txt" "f.txt" "h.txt"] (mapv :file files))
                  "a smaller file after one over the total still fits")
              (is (= 18 (reduce + (map :bytes files))))
              (is (= [{:file "b.txt" :reason :too-large :bytes 12}
                      {:file "c.txt" :reason :empty :bytes 0}
                      {:file "d.bin" :reason :not-text :bytes 4}
                      {:file "e.bin" :reason :not-text :bytes 2}
                      {:file "g.txt" :reason :over-total :bytes 5}]
                     skipped))))))
      (testing "past max-files"
        (with-redefs-fn {(ns-resolve 'cj.recipes.summarize 'max-files) 2}
          (fn []
            (is (= {:files ["a.txt" "b.txt"]
                    :skipped [["c.txt" :empty] ["d.bin" :too-many] ["e.bin" :too-many]
                              ["f.txt" :too-many] ["g.txt" :too-many] ["h.txt" :too-many]]}
                   (selected dir nil)))))))))

(deftest brief-files-are-the-summarized-ones
  (load!)
  (let [brief ((var-of 'normalize-brief) merged ["a.md" "notes/b.md"])]
    (is (= ["a.md" "notes/b.md"] (get-in brief ["key_points" 0 "files"])))
    (is (= 1 (count (get brief "key_points"))) "entries that are not points are dropped")
    (is (= [] (get-in brief ["open_questions" 0 "files"])))
    (is (nil? ((var-of 'normalize-brief) "text" ["a.md"]))))
  (is (= {"summary" "About a.md." "key_points" [{"point" "Point of a.md" "files" ["a.md"]}]
          "decisions" [{"point" "Use EDN" "files" ["a.md"]}] "open_questions" []}
         ((var-of 'file-brief) "a.md" (summary-of "a.md")))))

(deftest main-summarizes-each-file-then-merges
  (load!)
  (with-directory
    (fn [dir]
      (let [main (var-of '-main)
            requests (atom [])
            docs (io/file dir "docs")
            run (fn [opts & {:keys [failing] :or {failing #{}}}]
                  (reset! requests [])
                  (with-redefs [config/user-file (constantly (io/file dir "missing.edn"))
                                clajent.core/run! (provider requests failing)]
                    (in-dir dir #(main (merge {:path "docs" :tier :default :provider :claude :concurrency 2} opts)))))]
        (write! dir "docs/a.md" "# A\n\nWe use EDN.")
        (write! dir "docs/notes/b.md" "# B")
        (write! dir "docs/big.md" (apply str (repeat (inc (var-of 'file-bytes)) "x")))
        (testing "one read-only turn per file, then a merge turn, all in the folder"
          (let [result (run {})
                by-file (group-by (comp file-of :prompt) @requests)
                request (first (get by-file "a.md"))
                options (:provider-options request)]
            (is (= 3 (count @requests)))
            (is (= #{"a.md" "notes/b.md" :merge} (set (keys by-file))))
            (is (= :merge (file-of (:prompt (last @requests)))) "the merge turn runs last")
            (is (every? #(= (.getCanonicalPath docs) (:cwd %)) @requests))
            (is (str/includes? (:prompt request) "<<<\n# A\n\nWe use EDN.\n>>>"))
            (is (= (var-of 'file-schema) (:output-schema request)))
            (is (= (var-of 'brief-schema) (:output-schema (first (get by-file :merge)))))
            (is (= ["Read" "Grep" "Glob"] (:tools options)))
            (is (= "dontAsk" (:permission-mode options)))
            (is (str/includes? (pr-str (:settings options)) "deny-writes"))
            (is (= (.getCanonicalPath docs) (:path result)))
            (is (= ["a.md" "notes/b.md"] (:files result)))
            (is (= [{:file "big.md" :reason :too-large :bytes (inc (var-of 'file-bytes))}] (:skipped result)))
            (is (= :completed (:status result)))
            (is (= ["a.md" "notes/b.md"] (mapv :file (:summaries result))))
            (is (= (summary-of "notes/b.md") (:summary (second (:summaries result)))))
            (is (= :attached (:hooks (first (:summaries result)))))
            (is (= ["a.md" "notes/b.md"] (get-in result [:brief "key_points" 0 "files"])))
            (is (= :completed (get-in result [:merge :status])))
            (is (not (contains? (:merge result) :data)))
            (is (= 0.4M (:cost-usd result)))
            (is (= ["1 of 3 files were skipped; :skipped says why"] (:warnings result)))))
        (testing "--glob selects the files"
          (let [result (run {:glob "notes/*"})]
            (is (= ["notes/b.md"] (:files result)))
            (is (= [] (:skipped result)))
            (is (= "notes/*" (:glob result)))))
        (testing "a single file is one turn, its summary the brief"
          (let [result (run {:path "docs/a.md"})]
            (is (= 1 (count @requests)))
            (is (= (.getCanonicalPath docs) (:cwd (first @requests))))
            (is (= ["a.md"] (:files result)))
            (is (not (contains? result :merge)))
            (is (= ((var-of 'file-brief) "a.md" (summary-of "a.md")) (:brief result)))
            (is (= 0.1M (:cost-usd result)))))
        (testing "a failed file is left out and warned about; one summary needs no merge"
          (let [result (run {} :failing #{"notes/b.md"})]
            (is (= 2 (count @requests)))
            (is (= :completed (:status result)))
            (is (= ((var-of 'file-brief) "a.md" (summary-of "a.md")) (:brief result)))
            (is (= "partial" (:text (second (:summaries result)))))
            (is (some #{"No summary of notes/b.md: the turn ended failed (timeout)"} (:warnings result)))))
        (testing "a failed merge leaves no brief and fails the run"
          (let [result (run {} :failing #{:merge})]
            (is (= :failed (:status result)))
            (is (not (contains? result :brief)))
            (is (= 2 (count (filter :summary (:summaries result)))))
            (is (some #(str/starts-with? % "No brief from the merge turn") (:warnings result)))))
        (testing "--markdown prints the brief"
          (let [out (with-out-str (run {:markdown true}))]
            (is (str/starts-with? out "# Brief: docs\n\nBoth files.\n\n## Key points\n\n"))
            (is (str/includes? out "- Shared point (`a.md`, `notes/b.md`)"))
            (is (str/includes? out "## Decisions\n\n- Use EDN (`a.md`)"))
            (is (str/includes? out "## Open questions\n\n- Which glob?\n"))
            (is (str/includes? out "## Files\n\n- `a.md`\n- `notes/b.md`"))
            (is (str/includes? out (str "## Skipped\n\n- `big.md`: " (inc (var-of 'file-bytes)) " bytes, over "
                                        (var-of 'file-bytes))))))
        (testing "a budget stops turns once it is spent"
          (let [result (run {:concurrency 1 :budget-usd 0.15})]
            (is (= 2 (count @requests)) "the merge turn does not start")
            (is (= :failed (:status result)))
            (is (= :budget (get-in result [:merge :error :kind])))
            (is (= {:limit 0.15M :spent 0.2M} (:budget result)))))
        (testing "Codex gets the read-only sandbox"
          (let [result (run {:provider :codex :path "docs/a.md"})
                options (:provider-options (first @requests))]
            (is (= "read-only" (:sandbox options)))
            (is (true? (:skip-git-repo-check options)))
            (is (= :unsupported (:hooks (first (:summaries result)))))))
        (testing "bad input fails before any turn"
          (is (= :invalid-input (:kind (error-data #(run {:path "nope"})))))
          (is (= :invalid-input (:kind (error-data #(run {:path "docs/a.md" :glob "*.md"})))))
          (is (= :invalid-input (:kind (error-data #(run {:concurrency 0})))))
          (let [data (error-data #(run {:glob "*.txt"}))]
            (is (= :invalid-input (:kind data)))
            (is (= [] (:skipped data))))
          (let [data (error-data #(run {:glob "big.md"}))]
            (is (= [{:file "big.md" :reason :too-large :bytes (inc (var-of 'file-bytes))}] (:skipped data))))
          (is (empty? @requests)))))))
