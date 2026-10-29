(ns clajent.cli.hook
  "cj hook: one entry point for Claude Code and Codex hook events. Reads one event
  as JSON on stdin, dispatches on hook_event_name and writes one JSON object (or
  nothing) to stdout.

  A handler is a function from an event map (keyword keys, kebab-case, for
  example :hook-event-name and :stop-hook-active) to a decision map or nil:

    {:context \"...\"}   hookSpecificOutput.additionalContext, on events that take it
    {:block \"reason\"}  decision \"block\" with reason
    {:message \"...\"}   systemMessage
    {:continue false}   continue false
    {:deny \"reason\"}   PreToolUse permissionDecision \"deny\" with reason

  Handlers are the built-ins (the brief at SessionStart and SubagentStart, the
  Stop gate) followed by :hooks in the merged cj.edn, a map of kebab-case event
  keyword to a vector of qualified symbols, for example
  {:hooks {:stop [project.hooks/my-check]}}. The user and project source roots
  are on the classpath when they resolve. Contexts and messages join in order;
  the first block wins. Errors never escape: each becomes a systemMessage naming
  its source, and the command always exits 0.

  cj hook --turn NAME runs only the turn handler NAME (see turn-handlers), for
  hooks a recipe attaches to one provider turn (clajent.cli.hooks). --log PATH
  appends one EDN line per invocation with the handler's decision. While a turn
  owns a handler, CJ_TURN_HOOKS names it, and the plain cj hook (the plugin's)
  skips that built-in so it does not run twice."
  (:require [clajent.cli.config :as config]
            [clajent.cli.skills :as skills]
            [clajent.cli.src :as src]
            [clojure.data.json :as json]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.java.shell :as shell]
            [clojure.string :as str]))

(def brief-limit "Most characters of additionalContext the brief produces." 1500)

(def default-stop-timeout-s 600)

(def context-events
  "Events whose hookSpecificOutput takes additionalContext in both hosts."
  #{"SessionStart" "SubagentStart" "UserPromptSubmit" "PostToolUse"})

(defn event-key
  "The kebab-case keyword for a hook event name: \"SessionStart\" -> :session-start."
  [event-name]
  (keyword (str/lower-case (str/replace (str event-name) #"(?<=[a-z0-9])(?=[A-Z])" "-"))))

(defn read-event
  "The event map for JSON text, with kebab-case keyword keys. Throws when the text
  is not one JSON object."
  [text]
  (let [value (json/read-str text :key-fn #(keyword (str/replace % "_" "-")))]
    (when-not (map? value)
      (throw (ex-info "The hook event must be a JSON object" {:kind :invalid-input})))
    value))

(defn- error-text [^Throwable e]
  (or (ex-message e) (str (class e))))

;; Built-in: the brief

(defn- names [entries] (str/join ", " (map :name entries)))

(defn- warning-line [{:keys [kind path expected requires]}]
  (case kind
    :wrong-prefix (str "- " path " is outside " expected " (:wrong-prefix)")
    :project-requires-user (str "- " path " requires " (str/join ", " requires)
                                " (:project-requires-user; project code cannot rely on one user's namespaces)")
    (str "- " (pr-str kind) " " path)))

(defn brief-text
  "The brief for a working directory, or nil outside a project with no warnings.
  At most brief-limit characters. Reads files only."
  [cwd]
  (let [project (io/file cwd ".cj")
        project? (.isDirectory project)
        layer-roots [[:project project] [:user (skills/config-dir)]]
        listed (for [[layer root] layer-roots
                     kind [:recipes :skills]
                     :let [entries (skills/all-entries kind [[layer root]])]
                     :when (seq entries)]
                 (str (str/capitalize (name layer)) " " (name kind) ": " (names entries)))
        warnings (concat
                  (when-not (.isFile (config/user-file))
                    ["- No user config. Run cj config init (--dry-run to preview) to choose providers and tiers."])
                  (map warning-line (src/warnings (src/roots cwd) (io/file project "recipes"))))]
    (when (or project? (seq warnings))
      (let [text (str/join "\n" (concat ["cj is available: `cj run` and `cj skills` list recipes and skills, `cj skills cj` is the guide."]
                                        (when project? listed)
                                        (when (seq warnings) (cons "cj doctor warnings:" warnings))))]
        (if (> (count text) brief-limit)
          (str (subs text 0 (- brief-limit 3)) "...")
          text)))))

(defn brief
  "Built-in SessionStart and SubagentStart handler."
  [event]
  (when-let [text (brief-text (:cwd event))]
    {:context text}))

;; Built-in: the Stop gate

(defn dirty?
  "True when git status --porcelain prints anything in cwd. False outside a work tree."
  [cwd]
  (let [r (shell/sh "git" "status" "--porcelain" :dir cwd)]
    (and (zero? (:exit r)) (not (str/blank? (:out r))))))

(defn- excerpt [step]
  (let [text (str/trim (if (map? step)
                         (str/join "\n" (remove str/blank? [(:out step) (:err step)]))
                         ""))
        text (if (str/blank? text) (pr-str step) text)]
    (if (> (count text) 600) (str "..." (subs text (- (count text) 600))) text)))

(defn gate-reason
  "The block reason for a failed gate result."
  [command result]
  (if (seq (:failed result))
    (str/join "\n\n"
              (cons (str "cj stop gate: `" command "` failed: " (str/join ", " (map pr-str (:failed result)))
                         ". Fix these before stopping.")
                    (for [k (:failed result)]
                      (str (pr-str k) ":\n" (excerpt (get-in result [:steps k]))))))
    (str "cj stop gate: `" command "` returned :ok? false. Fix this before stopping.\n\n"
         (excerpt result))))

(defn plugin-data-dir
  "The plugin's data directory from the host: CLAUDE_PLUGIN_DATA, else PLUGIN_DATA
  (Codex). nil outside a plugin hook."
  []
  (some #(let [v (System/getenv %)] (when-not (str/blank? v) v))
        ["CLAUDE_PLUGIN_DATA" "PLUGIN_DATA"]))

(defn- git-out [cwd & args]
  (let [r (apply shell/sh "git" (concat args [:dir cwd :out-enc :bytes]))]
    (when (zero? (:exit r)) (:out r))))

(defn- sha256-hex [^bytes bs]
  (format "%064x" (BigInteger. 1 (.digest (java.security.MessageDigest/getInstance "SHA-256") bs))))

(defn- hash-file!
  "Feed a file's contents to digest in chunks, so a large file is never held in memory."
  [^java.security.MessageDigest digest ^java.io.File f]
  (with-open [in (io/input-stream f)]
    (let [buf (byte-array 65536)]
      (loop []
        (let [n (.read in buf)]
          (when (pos? n)
            (.update digest buf 0 n)
            (recur)))))))

(defn fingerprint
  "A hash of what a gate run tests: the command, the files it runs (the recipe's
  source, wherever it lives), HEAD, the content diff of tracked files against it,
  and the paths and contents of untracked files that are not ignored.
  Returns {:root :key :fingerprint}; :key names the record for this repository
  root and working directory. nil outside a Git work tree, or when Git fails, so
  a failure never yields a fingerprint that could match a recorded pass."
  ([cwd command] (fingerprint cwd command []))
  ([cwd command files]
   (when-let [top (git-out cwd "rev-parse" "--show-toplevel")]
     (let [root (str/trim (String. ^bytes top "UTF-8"))
           head (git-out root "rev-parse" "--verify" "-q" "HEAD")
           diff-args ["diff" "--binary" "--no-ext-diff" "--no-textconv" "--no-color"]
           diffs (if head
                   [(apply git-out root (concat diff-args ["HEAD" "--"]))]
                   [(apply git-out root (concat diff-args ["--cached" "--"])) (apply git-out root (concat diff-args ["--"]))])
           listing (git-out root "ls-files" "-z" "--others" "--exclude-standard")]
       (when (and (every? some? diffs) listing)
         (let [untracked (->> (str/split (String. ^bytes listing "UTF-8") #"\u0000") (remove str/blank?) sort)
               cwd (.getCanonicalPath (io/file cwd))
               digest (java.security.MessageDigest/getInstance "SHA-256")
               add! (fn [x] (.update digest ^bytes (if (bytes? x) x (.getBytes (str x) "UTF-8"))) (.update digest (byte 0)))]
           (add! command)
           (add! cwd)
           (doseq [f files :let [f (io/file f)]]
             (add! (.getCanonicalPath f))
             (if (.isFile f) (hash-file! digest f) (add! "")))
           (add! (or head ""))
           (doseq [diff diffs] (add! diff))
           (doseq [path untracked :let [f (io/file root path)]]
             (add! path)
             (if (.isFile f) (hash-file! digest f) (add! "")))
           {:root root
            :key (sha256-hex (.getBytes (str root "\u0000" cwd) "UTF-8"))
            :fingerprint (format "%064x" (BigInteger. 1 (.digest digest)))}))))))

(defn- pass-file
  "The file recording the last passing gate fingerprint for a record key."
  [data-dir k]
  (io/file data-dir "stop-gate" (str k ".edn")))

(defn- last-pass [data-dir k]
  (let [f (pass-file data-dir k)]
    (when (.isFile f)
      (try (:fingerprint (edn/read-string (slurp f))) (catch Throwable _ nil)))))

(defn- record-pass! [data-dir {:keys [root fingerprint] k :key} passed?]
  (let [f (pass-file data-dir k)]
    (if passed?
      (do (io/make-parents f)
          (spit f (pr-str {:root root :fingerprint fingerprint})))
      (io/delete-file f true))))

(defn- run-in! [cwd f]
  ;; Recipes read user.dir for their working directory, as under cj run.
  (let [before (System/getProperty "user.dir")]
    (System/setProperty "user.dir" cwd)
    (try (f) (finally (System/setProperty "user.dir" before)))))

(defn stop-gate
  "Built-in Stop handler. Off unless the project's cj.edn has :stop {:recipe NAME}.
  Optional :args (strings) and :when :dirty. Does nothing when :stop-hook-active.
  Blocks only when the recipe returns :ok? false; anything else is a message.

  In a plugin hook (plugin-data-dir is set), a passing run records the tree's
  fingerprint there, and the recipe is skipped while the fingerprint matches.
  Any other result clears the record."
  [{:keys [cwd stop-hook-active]}]
  (let [{:keys [recipe args] :as stop} (:stop (config/read-file (io/file cwd ".cj" config/file-name)))
        recipe (some-> recipe name)
        args (cond (nil? args) [] (string? args) [args] (sequential? args) (mapv str args) :else ::invalid)
        command (str/join " " (concat ["cj run" recipe] (when (vector? args) args)))]
    (when (and recipe (not stop-hook-active)
               (or (not= :dirty (:when stop)) (dirty? cwd)))
      (if (= ::invalid args)
        {:message (str "cj stop gate: :stop :args must be a vector of strings, got " (pr-str (:args stop)) "; not blocking.")}
        (let [data-dir (plugin-data-dir)
              tree (atom nil)
              record! (fn [passed?]
                        (when @tree
                          (try (record-pass! data-dir @tree passed?) (catch Throwable _ nil))))]
          (try
            (let [entry (skills/find-entry (skills/discover cwd :recipes) recipe)
                  _ (when-not entry
                      (throw (ex-info (str "no recipe named " recipe) {:kind :not-found})))
                  ;; A fingerprint failure only disables the cache; the gate still runs.
                  _ (when data-dir
                      (reset! tree (try (fingerprint cwd command [(:path entry)]) (catch Throwable _ nil))))
                  cached? (and @tree (= (:fingerprint @tree)
                                        (try (last-pass data-dir (:key @tree)) (catch Throwable _ nil))))]
              (when-not cached?
                (let [run-recipe (requiring-resolve 'clajent.cli.recipes/run-recipe)
                      result (run-in! cwd #(do (src/add-to-classpath! (src/roots cwd))
                                               (run-recipe entry args)))
                      passed? (and (map? result) (true? (:ok? result)))]
                  (record! passed?)
                  (cond
                    (and (map? result) (false? (:ok? result))) {:block (gate-reason command result)}
                    passed? nil
                    :else {:message (str "cj stop gate: `" command "` returned no :ok?; not blocking.")}))))
            (catch Throwable e
              (record! false)
              {:message (str "cj stop gate: `" command "` failed to run: " (error-text e) "; not blocking.")})))))))

;; Turn handler: read-only guard

(def write-tools
  "Tools deny-writes refuses outright."
  #{"Write" "Edit" "MultiEdit" "NotebookEdit" "apply_patch"})

(def shell-tools "Tools whose :command deny-writes inspects." #{"Bash" "shell"})

(def ^:private write-command
  ;; A second guard, not a sandbox: common file-writing commands, in-place edits,
  ;; git commands that change the worktree or history, and output redirection
  ;; other than to /dev/null or another descriptor.
  (re-pattern
   (str "(?:^|[;&|(]|\\s)(?:rm|rmdir|mv|cp|mkdir|touch|tee|chmod|chown|ln|truncate|dd|patch|install)(?:\\s|$)"
        "|\\b(?:sed|perl)\\s+(?:-[a-zA-Z]*i|--in-place)"
        "|\\bgit\\s+(?:add|commit|push|checkout|switch|reset|restore|apply|am|merge|rebase|cherry-pick|revert|stash|clean|rm|mv|tag|init|clone)\\b"
        "|(?:^|[^>-])(?:\\d+|&)?>>?(?!\\s*(?:&|/dev/null))")))

(defn writing-command?
  "True when a shell command looks like it writes files or changes the repository."
  [command]
  (boolean (and (string? command) (re-find write-command command))))

(defn deny-writes
  "Turn PreToolUse handler for read-only turns: denies edit tools and shell
  commands that writing-command? matches."
  [{:keys [tool-name tool-input]}]
  (cond
    (write-tools tool-name)
    {:deny (str "cj: this turn is read-only; " tool-name " is not allowed.")}
    (and (shell-tools tool-name) (writing-command? (:command tool-input)))
    {:deny (str "cj: this turn is read-only; this command looks like it writes: " (:command tool-input))}))

;; Dispatch

(def built-ins
  {:session-start [`brief]
   :subagent-start [`brief]
   :stop [`stop-gate]})

(def turn-handlers
  "Handlers a recipe can attach to one turn, by name: cj hook --turn NAME."
  {"stop-gate" `stop-gate
   "deny-writes" `deny-writes})

(def turn-env
  "Environment variable naming the turn handlers a driven turn attached, comma-separated."
  "CJ_TURN_HOOKS")

(defn turn-owned
  "Built-in handler symbols the current turn attached itself, from CJ_TURN_HOOKS."
  ([] (turn-owned (System/getenv turn-env)))
  ([value]
   (into #{} (keep (comp turn-handlers str/trim)) (str/split (or value "") #","))))

(defn handlers
  "Handler symbols for an event key: built-ins not in owned, then config :hooks."
  ([config k] (handlers config k #{}))
  ([config k owned]
   (let [configured (get-in config [:hooks k])]
     (into (vec (remove owned (get built-ins k [])))
           (if (sequential? configured) configured (some-> configured vector))))))

(defn- call [handler event]
  (try
    (let [f (if (symbol? handler)
              (or (requiring-resolve handler) (throw (ex-info "not found" {})))
              handler)
          ;; The host reads stdout as one JSON object, so anything a handler or
          ;; a recipe it runs prints goes to stderr instead.
          decision (binding [*out* *err*] (f event))]
      (when-not (or (nil? decision) (map? decision))
        (throw (ex-info (str "returned " (pr-str decision) ", not a map or nil") {})))
      decision)
    (catch Throwable e
      {:message (str "cj hook: " handler " failed: " (error-text e))})))

(defn combine
  "One decision from decisions in handler order: contexts and messages joined,
  the first block, continue false when any says so."
  [decisions]
  (let [ds (remove nil? decisions)
        joined (fn [k sep] (some->> (seq (keep k ds)) (str/join sep)))
        block (some :block ds)]
    (cond-> {}
      (joined :context "\n\n") (assoc :context (joined :context "\n\n"))
      (joined :message "\n") (assoc :message (joined :message "\n"))
      block (assoc :block block)
      (some :deny ds) (assoc :deny (some :deny ds))
      (some #(false? (:continue %)) ds) (assoc :continue false))))

(defn output
  "The JSON-ready map for a decision on an event name, or nil for no output.
  Uses only fields both hosts share."
  [event-name {:keys [context block message deny] :as decision}]
  (let [context (when (and context (context-events event-name)) context)
        deny (when (= "PreToolUse" event-name) deny)
        out (cond-> {}
              context (assoc "hookSpecificOutput" {"hookEventName" event-name "additionalContext" context})
              deny (assoc "hookSpecificOutput" {"hookEventName" event-name "permissionDecision" "deny"
                                                "permissionDecisionReason" deny})
              block (assoc "decision" "block" "reason" block)
              message (assoc "systemMessage" message)
              (false? (:continue decision)) (assoc "continue" false))]
    (when (seq out) out)))

(defn decide
  "The combined decision for an event. config is the merged cj.edn, or an
  exception from reading it; built-ins still run when it is. Built-ins in owned
  are skipped."
  ([event config] (decide event config #{}))
  ([event config owned]
   (let [event (update event :cwd #(or % (System/getProperty "user.dir")))
         config-error (when (instance? Throwable config) config)
         config (if config-error {} config)
         hs (handlers config (event-key (:hook-event-name event)) owned)]
     (when (some symbol? (remove (set (mapcat val built-ins)) hs))
       (src/add-to-classpath! (src/roots (:cwd event))))
     (combine (cons (when config-error {:message (str "cj hook: config: " (error-text config-error))})
                    (map #(call % event) hs))))))

(defn handle
  "The output map for an event, or nil. See decide."
  ([event config] (handle event config #{}))
  ([event config owned]
   (output (:hook-event-name event) (decide event config owned))))

(defn parse-args
  "Options for cj hook arguments: {:turn NAME :log PATH}. Throws on anything else."
  [args]
  (loop [args args opts {}]
    (if-let [[a v & more] (seq args)]
      (case a
        "--turn" (if (turn-handlers v)
                   (recur more (assoc opts :turn v))
                   (throw (ex-info (str "--turn needs one of " (str/join ", " (sort (keys turn-handlers)))
                                        ", got " (pr-str v)) {})))
        "--log" (if (str/blank? v)
                  (throw (ex-info "--log needs a path" {}))
                  (recur more (assoc opts :log v)))
        (throw (ex-info (str "unknown argument " (pr-str a)) {})))
      opts)))

(defn- log! [path entry]
  (spit path (str (pr-str entry) "\n") :append true))

(defn- run-turn [event {:keys [turn log]}]
  (let [event (update event :cwd #(or % (System/getProperty "user.dir")))
        decision (combine [(call (turn-handlers turn) event)])]
    (when log
      (log! log (cond-> {:handler (keyword turn) :event (:hook-event-name event) :decision decision}
                  (contains? event :stop-hook-active) (assoc :stop-hook-active (:stop-hook-active event))
                  (:tool-name event) (assoc :tool (:tool-name event)))))
    (output (:hook-event-name event) decision)))

(defn run
  "Read an event from text and return the JSON string to print, or nil. Never
  throws. args are cj hook's arguments (see parse-args)."
  ([text] (run text []))
  ([text args]
   (try
     (let [opts (parse-args args)
           event (try (read-event text)
                      (catch Throwable e
                        (throw (ex-info (str "could not read the event: " (error-text e)) {}))))
           cwd (or (:cwd event) (System/getProperty "user.dir"))]
       (some-> (if (:turn opts)
                 (run-turn event opts)
                 (handle event (try (config/load-config cwd) (catch Throwable e e)) (turn-owned)))
               json/write-str))
     (catch Throwable e
       (json/write-str {"systemMessage" (str "cj hook: " (error-text e))})))))

(defn main!
  "cj hook [--turn NAME [--log PATH]]: read stdin, print the result, exit 0."
  [args]
  (let [result (run (try (slurp *in*) (catch Throwable _ "")) args)]
    (when result (println result))
    (flush)
    (System/exit 0)))
