(ns cj.recipes.summarize
  "Summarize a file or a folder of documents into a brief with read-only provider turns; print it as EDN or markdown. Changes nothing.

  The recipe:

  1. Selects the files. PATH is a file or a folder, relative to the current
     directory or absolute. For a folder it takes every file below it in path
     order, leaving out files and directories whose names start with a dot
     and not following symlinked directories. --glob PATTERN keeps the files
     that match a Java NIO glob: a pattern without / matches the file name at
     any depth (*.md), one with / matches the path relative to the folder
     (notes/**/*.md; * stays within a directory, ** crosses directories).
  2. Reads each file and puts its text in the prompt. It skips a file that
     is empty, larger than file-bytes (100,000 bytes), past max-files (100),
     that would take the text of all files over total-bytes (1,000,000
     bytes), or that is not UTF-8 text, and lists it under :skipped with the
     reason. A smaller file after one over the total can still fit. When no
     file is left it fails before any turn.
  3. Runs one turn per file, --concurrency at a time (default 2), each giving
     the file's summary, key_points, decisions and open_questions (see
     file-schema). With two or more summaries, one merge turn over them (not
     the file text) gives the brief, with the files each point came from (see
     brief-schema). With one, as for a single file, the brief is that
     summary, each point citing its file, and there is no merge turn.

     The turns run in the folder (for a single file, its directory) with the
     provider and model of the recipe's tier, with read-only tools: Claude
     gets Read, Grep and Glob with dontAsk and the deny-writes PreToolUse
     hook; Codex gets the read-only sandbox with never approval and the git
     repository check skipped, so the folder need not be a checkout (:hooks
     :unsupported). Turns are hermetic unless --ambient (see cj doc
     work-issue), with the instruction files of the folder; --user-settings,
     or :recipes summarize {:user-settings true} in the user's
     ~/.config/cj/cj.edn, loads the user's provider settings. The tier comes
     from the cj config of the current directory, not the folder.
     --budget-usd N, or :budget-usd under :recipes summarize or on the tier
     in the user's cj.edn, caps the spend of all the turns together; a turn
     that would start after it is spent fails with :error {:kind :budget}.
  4. Returns:

     {:path \"/abs/docs\" :glob \"*.md\"      ; :glob only when given
      :files [\"a.md\" \"notes/b.md\"]       ; summarized, relative to the folder
      :skipped [{:file \"big.md\" :reason :too-large :bytes 250000}]
                ; :reason is :empty, :too-large, :too-many, :over-total or :not-text
      :status :completed                 ; :failed when there is no brief
      :provider :claude :tier :default
      :brief {\"summary\" \"...\"
              \"key_points\" [{\"point\" \"...\" \"files\" [\"a.md\"]}]
              \"decisions\" [{\"point\" \"...\" \"files\" [\"notes/b.md\"]}]
              \"open_questions\" [{\"point\" \"...\" \"files\" [\"a.md\" \"notes/b.md\"]}]}
      :summaries [{:file \"a.md\" :status :completed :provider :claude
                   :summary {\"summary\" \"...\" \"key_points\" [\"...\"]
                             \"decisions\" [] \"open_questions\" []}
                   :hooks :attached :denied {:count 0 :last nil}
                   :context {:mode :hermetic ...} :cost-usd 0.01}]
      :merge {:status :completed ...}     ; the merge turn, when it ran
      :cost-usd 0.04                     ; every turn together
      :budget {:limit 1M :spent 0.04M}   ; only with a budget; BigDecimal
      :warnings []}

     A brief's files are only files that were summarized. A file whose turn
     failed, or threw, has no summary and the result warns; the brief covers
     the others. A turn without structured data has :text, and :error when
     it failed.

  --markdown prints the brief as markdown (see markdown) instead of EDN. When
  there is no brief the EDN result is printed as usual.

  The brief is provider output. Check it against the files before relying on it."
  {:cj/args [{:name :path :positional true :required true :doc "File or folder to summarize"}
             {:name :glob :type :string :doc "Only the files in the folder that match this glob"}
             {:name :concurrency :type :int :default 2 :doc "Per-file turns run at once"}
             {:name :markdown :type :boolean :doc "Print the brief as markdown instead of EDN"}
             {:name :provider :type :keyword :doc "claude or codex; overrides the tier's provider"}
             {:name :model :type :string :doc "Provider model name; overrides the tier's model"}
             {:name :user-settings :type :boolean :doc "Load the user's personal Claude settings or Codex config in the turns"}
             {:name :ambient :type :boolean :doc "Run the turns with the machine's ambient context instead of hermetic"}
             {:name :budget-usd :type :number :doc "Spend cap in US dollars for all the turns together"}]
   :cj/tier :default
   :cj/examples ["cj run summarize docs"
                 "cj run summarize docs --glob '*.md' --markdown"
                 "cj run summarize notes/meeting.md"
                 "cj run summarize docs --concurrency 4 --provider codex --budget-usd 1"]}
  (:require [clajent.cli.config :as config]
            [clajent.cli.hooks :as hooks]
            [clajent.cli.turn :as turn]
            [clajent.run :as run]
            [clajent.task :as task]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import [java.nio ByteBuffer]
           [java.nio.charset CharacterCodingException CodingErrorAction StandardCharsets]
           [java.nio.file FileSystems Files]))

(def file-bytes "Largest file the recipe reads, in bytes." 100000)
(def total-bytes "Most bytes of file text across all the turns." 1000000)
(def max-files "Most files summarized." 100)
(def max-concurrency "task/map!'s limit." 256)

;; Strict form, as Codex requires: every object sets additionalProperties
;; false and lists all of its properties in required.
(def file-schema
  "Output schema of a per-file turn."
  (let [strings {"type" "array" "items" {"type" "string"}}]
    {"type" "object"
     "additionalProperties" false
     "required" ["summary" "key_points" "decisions" "open_questions"]
     "properties" {"summary" {"type" "string"}
                   "key_points" strings
                   "decisions" strings
                   "open_questions" strings}}))

(def brief-schema
  "Output schema of the merge turn."
  (let [points {"type" "array"
                "items" {"type" "object"
                         "additionalProperties" false
                         "required" ["point" "files"]
                         "properties" {"point" {"type" "string"}
                                       "files" {"type" "array" "items" {"type" "string"}}}}}]
    {"type" "object"
     "additionalProperties" false
     "required" ["summary" "key_points" "decisions" "open_questions"]
     "properties" {"summary" {"type" "string"}
                   "key_points" points
                   "decisions" points
                   "open_questions" points}}))

(defn file-prompt [file text]
  (str "Summarize this file from the current directory. Its text is below; work from it "
       "and do not modify anything.\n\n"
       "Return:\n"
       "- summary: what the file is about, in a few sentences.\n"
       "- key_points: the main points it makes.\n"
       "- decisions: what it records as decided.\n"
       "- open_questions: what it leaves open or undecided.\n"
       "Use an empty list when there are none.\n\n"
       "File: " file "\n\n"
       "<<<\n" text "\n>>>"))

(defn- section [title items]
  (str title ":\n" (if (seq items) (str/join "\n" (map #(str "- " %) items)) "none")))

(defn merge-prompt
  "The merge turn's prompt over summaries, [file summary] pairs in file order."
  [summaries]
  (str "These are summaries of files in the current directory, one per file. Merge them "
       "into one brief. Work from the summaries below; do not modify anything.\n\n"
       "Return:\n"
       "- summary: what the files together cover, in a paragraph or two.\n"
       "- key_points, decisions, open_questions: each point once, combining points that "
       "several files share. files lists every file the point came from, written exactly "
       "as below. Use an empty list when there are none.\n\n"
       (str/join "\n\n"
                 (for [[file {:strs [summary key_points decisions open_questions]}] summaries]
                   (str "File: " file "\n"
                        "Summary: " summary "\n"
                        (section "Key points" key_points) "\n"
                        (section "Decisions" decisions) "\n"
                        (section "Open questions" open_questions))))))

;; Read and search only. Tiers may tune the model but not loosen these. The
;; sandbox is read-only, so skipping Codex's git repository check is safe.
(def provider-options
  {:claude {:tools ["Read" "Grep" "Glob"] :permission-mode "dontAsk" :max-turns 30}
   :codex {:sandbox "read-only" :approval-policy "never" :skip-git-repo-check true}})

;; Second guard for Claude: a PreToolUse hook that denies edits and writing Bash.
(def turn-handlers [:deny-writes])

(defn glob-fn
  "A predicate over paths relative to the folder: a pattern without / matches
  the file name, one with / the whole path."
  [pattern]
  (let [matcher (try (.getPathMatcher (FileSystems/getDefault) (str "glob:" pattern))
                     (catch Exception e
                       (throw (ex-info (str "Invalid --glob: " pattern) {:kind :invalid-input :argument :glob} e))))
        name-only? (not (str/includes? pattern "/"))]
    (fn [path]
      (let [p (.toPath (io/file path))]
        (.matches matcher (if name-only? (.getFileName p) p))))))

(defn- hidden? [^java.io.File f] (str/starts-with? (.getName f) "."))

(defn- folder-files
  "[relative-path file] for every file below root in path order, leaving out
  hidden names and symlinked directories."
  [^java.io.File root]
  (->> (tree-seq #(and (.isDirectory ^java.io.File %) (not (Files/isSymbolicLink (.toPath ^java.io.File %))))
                 #(remove hidden? (.listFiles ^java.io.File %))
                 root)
       (filter #(.isFile ^java.io.File %))
       (map (fn [^java.io.File f] [(str (.relativize (.toPath root) (.toPath f))) f]))
       (sort-by first)))

(defn- utf8-text
  "bytes as a string, or nil when they are not UTF-8 text or hold a NUL."
  [^bytes bytes]
  (try
    (let [text (str (.decode (-> StandardCharsets/UTF_8 .newDecoder
                                 (.onMalformedInput CodingErrorAction/REPORT)
                                 (.onUnmappableCharacter CodingErrorAction/REPORT))
                             (ByteBuffer/wrap bytes)))]
      (when-not (str/includes? text "\u0000") text))
    (catch CharacterCodingException _ nil)))

(defn select-files
  "The files to summarize at path, a canonical file or folder, with glob (nil
  for every file). Returns {:dir :files :skipped}: dir is the folder the turns
  run in, files {:file :text :bytes} in path order, and skipped {:file
  :reason :bytes} for each file left out (see the docstring)."
  [path glob]
  (let [root (io/file path)
        folder? (.isDirectory root)
        keep? (if glob (glob-fn glob) (constantly true))
        candidates (if folder?
                     (filter (comp keep? first) (folder-files root))
                     [[(.getName root) root]])
        step (fn [{:keys [files total] :as acc} [file ^java.io.File f]]
               (let [bytes (.length f)
                     skip #(update acc :skipped conj {:file file :reason % :bytes bytes})]
                 (cond
                   (zero? bytes) (skip :empty)
                   (< file-bytes bytes) (skip :too-large)
                   (<= max-files (count files)) (skip :too-many)
                   (< total-bytes (+ total bytes)) (skip :over-total)
                   :else (if-let [text (utf8-text (Files/readAllBytes (.toPath f)))]
                           (-> acc
                               (update :files conj {:file file :text text :bytes bytes})
                               (update :total + bytes))
                           (skip :not-text)))))]
    (-> (reduce step {:files [] :skipped [] :total 0} candidates)
        (dissoc :total)
        (assoc :dir (.getPath (if folder? root (.getParentFile root)))))))

(defn- turn!
  "Run one read-only turn in dir and return its report, with :data when it
  returned structured output. A spent budget gives a :failed report."
  [dir prompt schema {:keys [fragment user-settings ambient budget]}]
  (let [provider (:provider fragment)]
    (if (turn/exhausted? budget)
      {:status :failed :provider provider :error (turn/budget-error budget)}
      (let [context (config/turn-context dir {:ambient ambient :user-settings user-settings})
            options (merge (:provider-options fragment) (provider-options provider)
                           (:provider-options (config/isolation provider dir context user-settings))
                           (turn/budget-options provider budget))
            [result turn-hooks] (hooks/run! (merge fragment
                                                   {:cwd dir
                                                    :prompt prompt
                                                    :output-schema schema
                                                    :timeout-ms 600000
                                                    :context context
                                                    :provider-options options})
                                            turn-handlers)]
        (turn/spend! budget result)
        (cond-> {:status (:status result) :provider provider
                 :hooks (:hooks turn-hooks) :cost-usd (:cost-usd result)}
          (:hooks-reason turn-hooks) (assoc :hooks-reason (:hooks-reason turn-hooks))
          (:denied turn-hooks) (assoc :denied (:denied turn-hooks))
          (:context result) (assoc :context (:context result))
          (contains? result :data) (assoc :data (:data result))
          (not (contains? result :data)) (assoc :text (:text result))
          (:error result) (assoc :error (:error result)))))))

(defn- thrown [e]
  (cond-> {:class (.getName (class e)) :message (or (ex-message e) "")}
    (ex-data e) (assoc :data (ex-data e))))

(defn- summarize-file! [dir {:keys [file text]} opts]
  (try
    (let [{:keys [data] :as report} (turn! dir (file-prompt file text) file-schema opts)]
      (cond-> (assoc (dissoc report :data) :file file)
        (and (= :completed (:status report)) (map? data)) (assoc :summary data)))
    (catch Throwable e
      {:file file :status :failed :provider (:provider (:fragment opts)) :error (thrown e)})))

(defn summarize-files!
  "One turn per file of files in dir, concurrency at a time; reports in file
  order."
  [dir files concurrency opts]
  (let [record (run/run! {:name "summarize" :input (mapv :file files)}
                         #(task/map! % {:concurrency concurrency} (fn [_ f] (summarize-file! dir f opts)) files))]
    (when-not (= :completed (:status record))
      (throw (ex-info "summarize run did not complete" {:kind :run-failed :run (select-keys record [:status :error])})))
    (:value record)))

(defn- points [v] (if (sequential? v) v []))

(defn file-brief
  "The brief of a single file: its summary with file as each point's source."
  [file summary]
  (let [cite (fn [k] (vec (for [p (points (get summary k)) :when (string? p)] {"point" p "files" [file]})))]
    {"summary" (str (get summary "summary"))
     "key_points" (cite "key_points")
     "decisions" (cite "decisions")
     "open_questions" (cite "open_questions")}))

(defn normalize-brief
  "The merge turn's brief with each point's files limited to files, the
  summarized paths, without a leading ./ and once each."
  [brief files]
  (when (map? brief)
    (let [known (set files)
          clean (fn [k]
                  (vec (for [p (points (get brief k))
                             :when (and (map? p) (string? (get p "point")))]
                         {"point" (get p "point")
                          "files" (->> (points (get p "files"))
                                       (filter string?)
                                       (map #(str/replace (str/trim %) #"^\./" ""))
                                       (filter known)
                                       distinct
                                       vec)})))]
      {"summary" (str (get brief "summary"))
       "key_points" (clean "key_points")
       "decisions" (clean "decisions")
       "open_questions" (clean "open_questions")})))

(defn- failure [{:keys [status error]}]
  (cond
    (= :budget (:kind error)) "the budget was spent before its turn started"
    (:class error) (str "the turn threw " (:class error)
                        (when-not (str/blank? (:message error)) (str ": " (:message error))))
    (= :completed status) "the turn returned no structured data"
    :else (str "the turn ended " (name (or status :unknown))
               (when (keyword? (:kind error)) (str " (" (name (:kind error)) ")")))))

(defn summarize!
  "Summarize path, a canonical file or folder, and return the result map.
  fragment is the resolved tier; budget is nil or (clajent.cli.turn/budget
  limit)."
  [path {:keys [glob concurrency fragment tier budget] :as opts}]
  (let [{:keys [dir files skipped]} (select-files path glob)]
    (when (empty? files)
      (throw (ex-info (str "No files to summarize in " path) {:kind :invalid-input :path path :skipped skipped})))
    (let [reports (summarize-files! dir files concurrency opts)
          summaries (vec (for [r reports :when (:summary r)] [(:file r) (:summary r)]))
          merged (when (< 1 (count summaries))
                   (try (turn! dir (merge-prompt summaries) brief-schema opts)
                        (catch Throwable e {:status :failed :provider (:provider fragment) :error (thrown e)})))
          brief (cond
                  merged (when (= :completed (:status merged))
                           (normalize-brief (:data merged) (map first summaries)))
                  (seq summaries) (apply file-brief (first summaries)))]
      (turn/with-budget
       (cond-> {:path path
                :files (mapv :file files)
                :skipped skipped
                :status (if brief :completed :failed)
                :provider (:provider fragment) :tier tier
                :summaries reports
                :cost-usd (reduce + 0 (keep :cost-usd (cons merged reports)))
                :warnings (vec (concat
                                (when (seq skipped)
                                  [(str (count skipped) " of " (+ (count files) (count skipped))
                                        " files were skipped; :skipped says why")])
                                (for [r reports :when (not (:summary r))]
                                  (str "No summary of " (:file r) ": " (failure r)))
                                (when (and merged (not brief))
                                  [(str "No brief from the merge turn: " (failure merged)
                                        "; :summaries has each file's summary")])))}
         glob (assoc :glob glob)
         brief (assoc :brief brief)
         merged (assoc :merge (dissoc merged :data)))
       budget [(:provider fragment)]))))

(defn- code [path] (str "`" path "`"))

(defn- reason [{:keys [reason bytes]}]
  (case reason
    :empty "empty"
    :too-large (str bytes " bytes, over " file-bytes)
    :too-many (str "past the first " max-files " files")
    :over-total (str bytes " bytes, over the " total-bytes "-byte total")
    :not-text "not UTF-8 text"
    (name reason)))

(defn markdown
  "The brief of a result as markdown: a title, the summary, Key points,
  Decisions and Open questions sections (each point with its files), then
  Files and Skipped, leaving out empty sections."
  [{:keys [path brief files skipped]}]
  (let [section (fn [title lines] (when (seq lines) (str "## " title "\n\n" (str/join "\n" lines))))
        point (fn [{:strs [point files]}]
                (str "- " (str/replace (str/trim point) "\n" "\n  ")
                     (when (seq files) (str " (" (str/join ", " (map code files)) ")"))))]
    (str (str/join "\n\n"
                   (remove nil?
                           [(str "# Brief: " (.getName (io/file path)))
                            (when-not (str/blank? (get brief "summary")) (str/trim (get brief "summary")))
                            (section "Key points" (map point (get brief "key_points")))
                            (section "Decisions" (map point (get brief "decisions")))
                            (section "Open questions" (map point (get brief "open_questions")))
                            (section "Files" (map #(str "- " (code %)) files))
                            (section "Skipped" (map #(str "- " (code (:file %)) ": " (reason %)) skipped))]))
         "\n")))

(defn -main [{:keys [path glob concurrency provider model tier user-settings ambient budget-usd]
              markdown? :markdown :or {concurrency 2}}]
  (let [cwd (System/getProperty "user.dir")
        ;; PATH is relative to where cj ran; library calls get an absolute path.
        file (.getCanonicalFile (if (.isAbsolute (io/file path)) (io/file path) (io/file cwd path)))
        fragment (config/tier tier {:provider provider :model model})]
    (turn/check-provider! (:provider fragment))
    (when-not (.exists file)
      (throw (ex-info (str "No such file or folder: " file) {:kind :invalid-input :path (.getPath file)})))
    (when (and glob (not (.isDirectory file)))
      (throw (ex-info "--glob needs a folder" {:kind :invalid-input :argument :glob})))
    (when-not (<= 1 concurrency max-concurrency)
      (throw (ex-info (str "--concurrency must be from 1 to " max-concurrency)
                      {:kind :invalid-input :argument :concurrency})))
    (let [result (summarize! (.getPath file)
                             {:glob glob :concurrency concurrency :fragment fragment :tier tier
                              :ambient ambient
                              :user-settings (config/user-settings? "summarize" user-settings)
                              :budget (turn/budget (config/budget-usd "summarize" tier budget-usd))})]
      (if (and markdown? (:brief result))
        (print (markdown result))
        result))))
