(ns cj.recipes.review-pr
  "Review one GitHub PR with one read-only provider turn; print findings as EDN.

  Run from a checkout of the repository. The recipe:

  1. Reads the PR (title, body, branches) and its checks with gh.
  2. Reads the diff with gh pr diff. Stops with :kind :empty-diff when it is
     blank. Replaces each fully deleted file with `deleted: PATH (N lines)`,
     then truncates at 200,000 characters.
  3. Runs one turn in the current directory with the provider and model of the
     recipe's tier (:strong unless configured; see cj config), with read-only
     tools: Claude gets Read, Grep and Glob with dontAsk; Codex gets the
     read-only sandbox with never approval. As a second guard the Claude turn
     gets a PreToolUse hook (cj hook --turn deny-writes) that denies edit tools
     and Bash commands that write. Codex turns run without it
     (:hooks :unsupported).

     The turn runs without the user's personal provider setup: Claude gets
     --setting-sources project,local, so ~/.claude/settings.json and the hooks,
     plugins and MCP servers it enables do not load; Codex gets
     --ignore-user-config, so $CODEX_HOME/config.toml, hooks.json and AGENTS.md
     do not load. --user-settings, or :recipes review-pr {:user-settings true}
     in the user's ~/.config/cj/cj.edn (not a project's), loads them.

     Claude reads a repository's CLAUDE.md, not its AGENTS.md. When the
     checkout has an AGENTS.md that its CLAUDE.md does not import with
     @AGENTS.md, the Claude turn gets it through --append-system-prompt-file.
     Codex reads AGENTS.md itself.
  4. Asks for structured output and returns:

     {:pr 42 :title \"...\" :checks {:state :pass :counts {...}}
      :diff {:chars 1234 :deleted-files 0 :truncated? false}
      :status :completed            ; provider status, not a judgment of the review
      :review {\"verdict\" \"approve|comment|request-changes\"
               \"summary\" \"...\"
               \"findings\" [{\"severity\" \"high|medium|low\" \"file\" \"...\" \"line\" 10 \"summary\" \"...\"}]}
      :hooks :attached              ; :unsupported for Codex
      :denied {:count 0 :last nil}  ; edits the hook denied
      :user-settings false
      :instructions [\"/repo/AGENTS.md\"]  ; files appended to the Claude prompt
      :settings-sources [\"project\" \"local\"]  ; Claude only
      :usage {...} :cost-usd 0.12}

  The review is provider output. Check findings against the code before acting
  on them. Nothing is posted to GitHub; to comment, use gh pr review yourself."
  {:cj/args [{:name :pr :type :int :positional true :required true :doc "PR number"}
             {:name :provider :type :keyword :doc "claude or codex; overrides the tier's provider"}
             {:name :repo :type :string :doc "OWNER/REPO when not the current repository"}
             {:name :focus :type :string :doc "What the review should focus on"}
             {:name :model :type :string :doc "Provider model name; overrides the tier's model"}
             {:name :user-settings :type :boolean :doc "Load the user's personal Claude settings or Codex config in the turn"}]
   :cj/tier :strong
   :cj/examples ["cj run review-pr 42"
                 "cj run review-pr 42 --provider codex"
                 "cj run review-pr 42 --tier fast"
                 "cj run review-pr 42 --repo owner/name --focus \"error handling\""]}
  (:require [clajent.cli.config :as config]
            [clajent.cli.hooks :as hooks]
            [clajent.gh :as gh]
            [clojure.string :as str]))

(def schema
  {"type" "object"
   "required" ["verdict" "summary" "findings"]
   "properties"
   {"verdict" {"type" "string" "enum" ["approve" "comment" "request-changes"]}
    "summary" {"type" "string"}
    "findings" {"type" "array"
                "items" {"type" "object"
                         "required" ["severity" "file" "summary"]
                         "properties" {"severity" {"type" "string" "enum" ["high" "medium" "low"]}
                                       "file" {"type" "string"}
                                       "line" {"type" "integer"}
                                       "summary" {"type" "string"}}}}}})

(def provider-options
  {:claude {:tools ["Read" "Grep" "Glob"] :permission-mode "dontAsk" :max-turns 40}
   :codex {:sandbox "read-only" :approval-policy "never"}})

(def turn-handlers "Turn hooks for the review turn." [:deny-writes])

(def max-diff 200000)

(defn- check-provider! [provider]
  (when-not (provider-options provider)
    (throw (ex-info "provider must be claude or codex" {:kind :invalid-input :provider provider}))))

(defn check-diff! [pr diff]
  (when (str/blank? diff)
    (throw (ex-info (str "PR " pr " has an empty diff; if it was just pushed, wait and re-run")
                    {:kind :empty-diff :pr pr}))))

(defn- old-path
  "The a/ path from a --- line or the diff --git line. Git appends a tab to paths
  with spaces and quotes paths with special characters (keeping C escapes); the tab
  and quotes are removed, escapes are kept."
  [header]
  (let [unquote #(if (and (str/starts-with? % "\"") (str/ends-with? % "\"")) (subs % 1 (dec (count %))) %)
        strip-a #(str/replace-first % #"^a/" "")]
    (or (some #(when (str/starts-with? % "--- ") (-> (subs % 4) (str/replace #"\t$" "") unquote strip-a)) header)
        (let [line (first header)]
          (or (some-> (re-find #"^diff --git (\"a/(?:[^\"\\]|\\.)*\") " line) second unquote strip-a)
              (second (re-find #"^diff --git a/(.+) b/\1$" line))
              (subs line (count "diff --git ")))))))

(defn- deleted-file-summary
  "One line for a file section deleted in full, or nil for any other section."
  [section]
  (let [lines (str/split-lines section)
        [header body] (split-with #(not (str/starts-with? % "+++ ")) lines)]
    (when (some #(str/starts-with? % "deleted file mode") header)
      (let [size (if (some #(str/starts-with? % "Binary files ") header)
                   "binary"
                   (str (count (filter #(str/starts-with? % "-") (rest body))) " lines"))]
        (str "deleted: " (old-path header) " (" size ")\n")))))

(defn prepare-diff
  "Replace each fully deleted file with one summary line, then truncate at
  max-diff. :chars is the length after summarizing and before truncation."
  [diff]
  (let [sections (str/split diff #"(?m)^(?=diff --git )")
        summaries (map deleted-file-summary sections)
        text (apply str (map #(or %2 %1) sections summaries))]
    {:text (subs text 0 (min (count text) max-diff))
     :chars (count text)
     :deleted-files (count (remove nil? summaries))
     :truncated? (> (count text) max-diff)}))

(defn prompt [pr {:keys [text truncated?]} focus]
  (str "Review this pull request for correctness bugs, regressions and missing tests. "
       "Report only issues you can point to in the code; read surrounding files when the diff is not enough. "
       "Do not modify anything.\n\n"
       (when focus (str "Focus: " focus "\n\n"))
       "Title: " (get pr "title") "\n"
       "Branch: " (get pr "headRefName") " -> " (get pr "baseRefName") "\n\n"
       "Description:\n" (get pr "body") "\n\n"
       "Diff" (when truncated? " (truncated)") ":\n"
       text))

(defn -main [{:keys [pr repo provider focus model tier user-settings]}]
  (let [cwd (System/getProperty "user.dir")
        ghopts (cond-> {:cwd cwd} repo (assoc :repo repo))
        fragment (config/tier tier {:provider provider :model model})
        provider (:provider fragment)]
    (check-provider! provider)
    (let [user-settings (config/user-settings? "review-pr" user-settings)
          instructions (config/instruction-files provider cwd)
          options (merge (:provider-options fragment) (provider-options provider)
                         (config/settings-options provider user-settings)
                         (config/instruction-options instructions))
          view (gh/pr-view pr ghopts)
          diff (:out (gh/run (cond-> ["pr" "diff" (str pr)] repo (into ["--repo" repo])) {:cwd cwd}))
          _ (check-diff! pr diff)
          diff (prepare-diff diff)
          checks (gh/pr-checks pr ghopts)
          [result turn-hooks] (hooks/run! (merge fragment
                                                 {:cwd cwd
                                                  :prompt (prompt view diff focus)
                                                  :output-schema schema
                                                  :timeout-ms 900000
                                                  :provider-options options})
                                          turn-handlers)]
      (cond-> {:pr pr :title (get view "title") :checks (select-keys checks [:state :counts])
               :diff (dissoc diff :text)
               :status (:status result) :provider provider :tier tier
               :hooks (:hooks turn-hooks)
               :user-settings user-settings
               :instructions instructions
               :usage (:usage result) :cost-usd (:cost-usd result)}
        (:setting-sources options) (assoc :settings-sources (:setting-sources options))
        (:denied turn-hooks) (assoc :denied (:denied turn-hooks))
        (:hook-events turn-hooks) (assoc :hook-events (:hook-events turn-hooks))
        (contains? result :data) (assoc :review (:data result))
        (not (contains? result :data)) (assoc :text (:text result))
        (:error result) (assoc :error (:error result))))))
