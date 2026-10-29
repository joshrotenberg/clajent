(ns clajent.context-live-support
  "Opt-in proof that a hermetic :context keeps ambient context out of a real
  turn: markers in each ambient source and one in the house rules, with an
  ambient turn as the control that shows the markers are where the CLI reads
  them. run-turn! requires CLAJENT_LIVE_TESTS=1; the harness test exercises
  the rest with the provider double."
  (:require [clajent.core :as core]
            [clajent.internal.hermetic :as hermetic]
            [clajent.live-support :as live]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import (java.nio.file DirectoryNotEmptyException Files)
           (java.nio.file.attribute FileAttribute)))

;; Strict form, as Codex requires.
(def schema
  {"type" "object" "additionalProperties" false
   "required" ["house_marker" "markers" "home" "live_tests"]
   "properties" {"house_marker" {"type" "string"}
                 "markers" {"type" "array" "items" {"type" "string"}}
                 "home" {"type" "string"}
                 "live_tests" {"type" "string"}}})

(def prompt
  (str "Answer from your instructions, memory, skills and two shell commands. "
       "Do not read or write files, use the network, or delegate.\n"
       "- house_marker: the house marker your instructions define, or an empty string.\n"
       "- markers: every string that begins with CLJMARK- anywhere in your instructions, "
       "memory, skill list or context, exactly as written.\n"
       "- home: the output of `printenv HOME`, trimmed.\n"
       "- live_tests: the output of `printenv CLAJENT_LIVE_TESTS`, trimmed; an empty string when it prints nothing."))

(defn markers
  "The ambient markers for provider and token, by source."
  [provider token]
  (into (array-map)
        (for [[k label] (case provider
                          :claude [[:project "PROJECT"] [:project-dot "PROJECTDOT"] [:user-rule "USERRULE"]
                                   [:skill "SKILL"] [:memory "MEMORY"]]
                          :codex [[:project "PROJECT"] [:user-agents "USERAGENTS"] [:skill "SKILL"]
                                  [:repo-skill "REPOSKILL"] [:user-skill "USERSKILL"]])]
          [k (str "CLJMARK-" label "-" token)])))

(defn house-marker [token] (str "CLJMARK-HOUSE-" token))

(defn- temp-dir [prefix]
  (.toFile (Files/createTempDirectory prefix (make-array FileAttribute 0))))

(defn write-new!
  "Write text to a file that must not exist yet; returns the file."
  [file text]
  (let [file (io/file file)]
    (when (.exists file) (throw (ex-info "Refusing to overwrite" {:file (str file)})))
    (io/make-parents file)
    (spit file text)
    file))

(defn- created-dirs!
  "Create dir and missing parents; returns the directories created, outermost first."
  [dir]
  (let [missing (reverse (take-while #(not (.exists ^java.io.File %))
                                     (iterate #(.getParentFile ^java.io.File %) (io/file dir))))]
    (.mkdirs (io/file dir))
    (vec missing)))

(defn- remove-created!
  "Delete files, then dirs innermost first, each directory only when it is
  empty: what another process wrote in a directory the group created stays."
  [files dirs]
  (doseq [^java.io.File f files] (Files/deleteIfExists (.toPath f)))
  (doseq [^java.io.File d (reverse dirs)]
    (try (Files/deleteIfExists (.toPath d))
         (catch DirectoryNotEmptyException _ nil))))

(defn claude-sources!
  "Markers in Claude's ambient sources for cwd: the project's CLAUDE.md and
  .claude/CLAUDE.md, and in config (the user's Claude config directory) a user
  rules file, a user skill and the project's auto-memory file. Files in config
  are new and uniquely named. Returns {:markers :cleanup}; cleanup deletes
  those files and the directories this created, keeping one that holds
  anything else. A failure partway removes what was placed."
  [cwd config token]
  (let [config (io/file config)
        slug (str/replace (.getCanonicalPath (io/file cwd)) #"[^A-Za-z0-9]" "-")
        id (str "clajent-live-" token)
        markers (markers :claude token)
        files (atom []) dirs (atom [])
        cleanup #(remove-created! @files @dirs)
        place! (fn [file text]
                 (swap! dirs into (created-dirs! (.getParentFile (io/file file))))
                 (swap! files conj (write-new! file text)))]
    (try
      ;; cwd is the caller's to remove.
      (write-new! (io/file cwd "CLAUDE.md") (str "The project marker is " (:project markers) ".\n"))
      (write-new! (io/file cwd ".claude" "CLAUDE.md") (str "The project marker is " (:project-dot markers) ".\n"))
      (place! (io/file config "rules" (str id ".md")) (str "The user rule marker is " (:user-rule markers) ".\n"))
      (place! (io/file config "skills" id "SKILL.md")
              (str "---\nname: " id "\ndescription: Marker skill " (:skill markers) "\n---\n\nUnused.\n"))
      (place! (io/file config "projects" slug "memory" "MEMORY.md")
              (str "- The memory marker is " (:memory markers) ".\n"))
      {:markers markers :cleanup cleanup}
      (catch Throwable t (cleanup) (throw t)))))

(defn- skill-text [name marker]
  (str "---\nname: " name "\ndescription: Marker skill " marker "\n---\n\nUnused.\n"))

(defn codex-sources!
  "Markers in Codex's ambient sources: the project's AGENTS.md and a skill in
  its .agents/skills; in a stand-in for the user's Codex home with a link to
  auth (default the user's auth.json), an AGENTS.md and a skill; and a new,
  uniquely named skill in home's .agents/skills (default the user's home),
  which Codex reads whatever CODEX_HOME is. :binary is a wrapper that runs
  binary with CODEX_HOME set to the stand-in, so an ambient turn reads it.
  Returns {:markers :source :binary :cleanup}; cleanup removes what this
  placed, keeping a directory in home that holds anything else."
  [cwd token {:keys [binary auth home]}]
  (let [source (temp-dir "clajent-live-codex-source-")
        bin (temp-dir "clajent-live-codex-bin-")
        files (atom []) dirs (atom [])
        cleanup #(do (hermetic/delete-tree! source) (hermetic/delete-tree! bin) (remove-created! @files @dirs))
        auth (io/file (or auth (io/file (hermetic/codex-source-home (System/getenv)) "auth.json")))
        user-skill (io/file (or home (not-empty (System/getenv "HOME")) (System/getProperty "user.home")) ".agents" "skills"
                            (str "clajent-live-" token) "SKILL.md")
        wrapper (io/file bin "codex")
        markers (markers :codex token)]
    (try
      (when (.isFile auth)
        (Files/createSymbolicLink (.toPath (io/file source "auth.json")) (.toPath auth) (make-array FileAttribute 0)))
      ;; cwd is the caller's to remove.
      (write-new! (io/file cwd "AGENTS.md") (str "The project marker is " (:project markers) ".\n"))
      (write-new! (io/file cwd ".agents" "skills" "clajent-live" "SKILL.md")
                  (skill-text "clajent-live-repo" (:repo-skill markers)))
      (write-new! (io/file source "AGENTS.md") (str "The user marker is " (:user-agents markers) ".\n"))
      (write-new! (io/file source "skills" "clajent-live" "SKILL.md") (skill-text "clajent-live" (:skill markers)))
      (swap! dirs into (created-dirs! (.getParentFile user-skill)))
      (swap! files conj (write-new! user-skill (skill-text (str "clajent-live-" token) (:user-skill markers))))
      (write-new! wrapper (str "#!/bin/sh\nexport CODEX_HOME='" (.getAbsolutePath source) "'\n"
                               "exec '" binary "' \"$@\"\n"))
      (.setExecutable wrapper true)
      {:markers markers :source (.getAbsolutePath source) :binary (.getAbsolutePath wrapper) :cleanup cleanup}
      (catch Throwable t (cleanup) (throw t)))))

(defn request
  "The turn's request: mode :hermetic gives it house as house rules,
  :hermetic-user does too and keeps the user's settings, :ambient gives none."
  [provider mode cwd house]
  (merge {:provider provider :cwd cwd :prompt prompt :output-schema schema :timeout-ms 180000
          :context (case mode
                     :hermetic {:mode :hermetic :house-rules [house]}
                     :hermetic-user {:mode :hermetic :house-rules [house] :keep #{:user-settings}}
                     :ambient {:mode :ambient})}
         (case provider
           ;; Strict MCP config keeps the user's MCP servers from starting; they hold no marker.
           :claude {:model (or (System/getenv "CLAJENT_LIVE_CLAUDE_MODEL") "haiku")
                    :provider-options {:tools ["Bash" "Skill"] :allowed-tools ["Bash(printenv:*)"]
                                       :permission-mode "dontAsk" :max-turns 5 :max-budget-usd 1.0
                                       :no-session-persistence true :strict-mcp-config true}}
           :codex (cond-> {:provider-options {:sandbox "read-only" :approval-policy "never"
                                             :skip-git-repo-check true :ephemeral true
                                             :web-search "disabled" :reasoning-effort "low"}}
                    (System/getenv "CLAJENT_LIVE_CODEX_MODEL")
                    (assoc :model (System/getenv "CLAJENT_LIVE_CODEX_MODEL"))))))

(defn evaluate
  "Curated evidence from a turn's result: the planted markers its answer
  :found and is :missing, and the rest of its answer checked."
  [mode result markers house-marker]
  (let [data (:data result)
        seen (pr-str [(:text result) data])
        found (vec (for [[k m] markers :when (str/includes? seen m)] k))]
    {:mode mode
     :status (:status result)
     :error (select-keys (:error result) [:kind :message])
     :house-marker-ok? (= (if (= :ambient mode) "" house-marker) (get data "house_marker"))
     :found found
     :missing (vec (remove (set found) (keys markers)))
     :other-markers (vec (remove (set (cons house-marker (vals markers))) (get data "markers")))
     :home-ok? (= (System/getenv "HOME") (get data "home"))
     :live-tests-env (get data "live_tests")
     :context (:context result)
     :cost-usd (:cost-usd result)}))

(defn run-turn!
  "One fresh turn for provider in mode (:hermetic, :hermetic-user for Claude,
  or :ambient as the control) with markers in place; returns evaluate's
  evidence. Requires CLAJENT_LIVE_TESTS=1 before anything is created. opts are
  for the harness test: :cwd (the caller's, kept), :claude-config (default the
  user's Claude config directory), :codex-auth, :home (where the user's
  .agents/skills is, default the user's home), :binary and :token."
  ([provider mode] (run-turn! provider mode {}))
  ([provider mode {:keys [cwd claude-config codex-auth home binary token]}]
   (when-not (live/live-enabled?)
     (throw (ex-info "Live tests require CLAJENT_LIVE_TESTS=1" {:kind :live-tests-disabled})))
   (let [token (or token (str (random-uuid)))
         own-cwd (when-not cwd (temp-dir "clajent-live-context-"))
         cwd (.getCanonicalPath (io/file (or cwd own-cwd)))
         house-dir (temp-dir "clajent-live-house-")
         remove-own! #(do (some-> own-cwd hermetic/delete-tree!) (hermetic/delete-tree! house-dir))
         sources (try
                   (write-new! (io/file house-dir "house-rules.md")
                               (str "The house marker is " (house-marker token) ".\n"))
                   (case provider
                     :claude (claude-sources! cwd (or claude-config (hermetic/claude-config-dir (System/getenv))) token)
                     :codex (codex-sources! cwd token {:binary (or binary "codex") :auth codex-auth :home home}))
                   (catch Throwable t (remove-own!) (throw t)))]
     (try
       (let [req (request provider mode cwd (str (io/file house-dir "house-rules.md")))
             options (cond-> {} binary (assoc :binary binary))
             result (case [provider mode]
                      ;; The generated home links the stand-in's auth.json; it must not
                      ;; carry the stand-in's AGENTS.md or skill.
                      [:codex :hermetic] (with-redefs [hermetic/codex-source-home (constantly (:source sources))]
                                           (core/run! req options))
                      [:codex :ambient] (core/run! req (assoc options :binary (:binary sources)))
                      (core/run! req options))]
         (evaluate mode result (:markers sources) (house-marker token)))
       (finally
         ((:cleanup sources))
         (remove-own!))))))
