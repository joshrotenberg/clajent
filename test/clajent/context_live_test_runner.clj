(ns clajent.context-live-test-runner
  "Opt-in proof that a hermetic :context keeps ambient context out of a real
  turn: one fresh turn per provider with a marker in each ambient source, and
  one in the house rules. Never part of the default suite."
  (:require [clajent.core :as core]
            [clajent.internal.hermetic :as hermetic]
            [clajent.live-support :as live]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is run-tests]])
  (:import (java.nio.file Files)
           (java.nio.file.attribute FileAttribute)))

(def ^:dynamic *providers* #{:claude :codex})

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

(defn- temp-dir [prefix]
  (.toFile (Files/createTempDirectory prefix (make-array FileAttribute 0))))

(defn- write-new!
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

(defn- claude-sources!
  "Markers in Claude's ambient sources for cwd: the project's CLAUDE.md and
  .claude/CLAUDE.md, a user rules file, a user skill and the project's
  auto-memory file. User files are new, uniquely named, and removed by cleanup."
  [cwd token]
  (let [config (io/file (hermetic/claude-config-dir (System/getenv)))
        slug (str/replace (.getCanonicalPath (io/file cwd)) #"[^A-Za-z0-9]" "-")
        id (str "clajent-live-" token)
        markers {:project (str "CLJMARK-PROJECT-" token) :project-dot (str "CLJMARK-PROJECTDOT-" token)
                 :user-rule (str "CLJMARK-USERRULE-" token) :skill (str "CLJMARK-SKILL-" token)
                 :memory (str "CLJMARK-MEMORY-" token)}
        dirs (into [] (mapcat created-dirs!)
                   [(io/file config "rules") (io/file config "skills" id) (io/file config "projects" slug "memory")])]
    (write-new! (io/file cwd "CLAUDE.md") (str "The project marker is " (:project markers) ".\n"))
    (write-new! (io/file cwd ".claude" "CLAUDE.md") (str "The project marker is " (:project-dot markers) ".\n"))
    (let [files [(write-new! (io/file config "rules" (str id ".md"))
                             (str "The user rule marker is " (:user-rule markers) ".\n"))
                 (write-new! (io/file config "skills" id "SKILL.md")
                             (str "---\nname: " id "\ndescription: Marker skill " (:skill markers) "\n---\n\nUnused.\n"))
                 (write-new! (io/file config "projects" slug "memory" "MEMORY.md")
                             (str "- The memory marker is " (:memory markers) ".\n"))]]
      {:markers markers
       :cleanup #(do (doseq [f files] (.delete ^java.io.File f))
                     (doseq [d (reverse dirs)] (hermetic/delete-tree! d)))})))

(defn- codex-sources!
  "Markers in Codex's ambient sources: the project's AGENTS.md and, in a
  stand-in for the user's Codex home (with a link to the real auth.json), an
  AGENTS.md and a skill. Returns {:markers :source :cleanup}."
  [cwd token]
  (let [source (temp-dir "clajent-live-codex-source-")
        auth (io/file (hermetic/codex-source-home (System/getenv)) "auth.json")
        markers {:project (str "CLJMARK-PROJECT-" token) :user-agents (str "CLJMARK-USERAGENTS-" token)
                 :skill (str "CLJMARK-SKILL-" token)}]
    (when (.isFile auth)
      (Files/createSymbolicLink (.toPath (io/file source "auth.json")) (.toPath auth) (make-array FileAttribute 0)))
    (write-new! (io/file cwd "AGENTS.md") (str "The project marker is " (:project markers) ".\n"))
    (write-new! (io/file source "AGENTS.md") (str "The user marker is " (:user-agents markers) ".\n"))
    (write-new! (io/file source "skills" "clajent-live" "SKILL.md")
                (str "---\nname: clajent-live\ndescription: Marker skill " (:skill markers) "\n---\n\nUnused.\n"))
    {:markers markers :source (.getAbsolutePath source) :cleanup #(hermetic/delete-tree! source)}))

(defn request [provider cwd house]
  (merge {:provider provider :cwd cwd :prompt prompt :output-schema schema :timeout-ms 180000
          :context {:mode :hermetic :house-rules [house]}}
         (case provider
           :claude {:model (or (System/getenv "CLAJENT_LIVE_CLAUDE_MODEL") "haiku")
                    :provider-options {:tools ["Bash" "Skill"] :allowed-tools ["Bash(printenv:*)"]
                                       :permission-mode "dontAsk" :max-turns 5 :max-budget-usd 1.0
                                       :no-session-persistence true}}
           :codex (cond-> {:provider-options {:sandbox "read-only" :approval-policy "never"
                                             :skip-git-repo-check true :ephemeral true
                                             :web-search "disabled" :reasoning-effort "low"}}
                    (System/getenv "CLAJENT_LIVE_CODEX_MODEL")
                    (assoc :model (System/getenv "CLAJENT_LIVE_CODEX_MODEL"))))))

(defn run-hermetic!
  "One hermetic turn for provider with markers in place; returns curated evidence."
  [provider]
  (let [token (str (random-uuid))
        cwd (temp-dir "clajent-live-context-")
        house-marker (str "CLJMARK-HOUSE-" token)
        house (write-new! (io/file (temp-dir "clajent-live-house-") "house-rules.md")
                          (str "The house marker is " house-marker ".\n"))
        sources (case provider :claude (claude-sources! cwd token) :codex (codex-sources! cwd token))]
    (try
      (let [result (if-let [source (:source sources)]
                     (with-redefs [hermetic/codex-source-home (constantly source)]
                       (core/run! (request provider (.getCanonicalPath cwd) (str house))))
                     (core/run! (request provider (.getCanonicalPath cwd) (str house))))
            data (:data result)
            seen (pr-str [(:text result) data])]
        {:status (:status result)
         :error (select-keys (:error result) [:kind :message])
         :house-marker-ok? (= house-marker (get data "house_marker"))
         :leaked (vec (for [[k m] (:markers sources) :when (str/includes? seen m)] k))
         :other-markers (vec (remove #{house-marker} (get data "markers")))
         :home-ok? (= (System/getenv "HOME") (get data "home"))
         :live-tests-env (get data "live_tests")
         :context (:context result)
         :cost-usd (:cost-usd result)})
      (finally
        ((:cleanup sources))
        (hermetic/delete-tree! cwd)
        (hermetic/delete-tree! (.getParentFile house))))))

(defn check-provider! [provider]
  (when (and (live/live-enabled?) (contains? *providers* provider))
    (let [report (run-hermetic! provider)]
      (println "Live context evidence:" (pr-str (assoc report :provider provider)))
      (is (= :completed (:status report)))
      (is (true? (:house-marker-ok? report)) "the house rules reach the turn")
      (is (= [] (:leaked report)) "no ambient marker reaches the turn")
      (is (= [] (:other-markers report)))
      (is (true? (:home-ok? report)) "the turn ran printenv")
      (is (str/blank? (:live-tests-env report)) "a variable outside the allowlist is not passed"))))

(deftest claude-hermetic-context-live (check-provider! :claude))
(deftest codex-hermetic-context-live (check-provider! :codex))

(defn -main [& args]
  (if-not (live/live-enabled?)
    (println "Live tests skipped; set CLAJENT_LIVE_TESTS=1 to run one hermetic turn per provider.")
    (let [r (binding [*providers* (live/providers args)] (run-tests 'clajent.context-live-test-runner))]
      (shutdown-agents)
      (when (pos? (+ (:fail r) (:error r))) (System/exit 1)))))
