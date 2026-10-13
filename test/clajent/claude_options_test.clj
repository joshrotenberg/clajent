(ns clajent.claude-options-test
  "Expanded native Claude option behavior, without invoking a provider."
  (:require [clajent.core :as core]
            [clajent.internal.request :as request]
            [clojure.data.json :as json]
            [clojure.edn :as edn]
            [clojure.test :refer [deftest is testing]]))

(def cwd (.getCanonicalPath (java.io.File. ".")))
(def prompt "--literal-prompt\nReview λ; $(not-a-shell-command).")
(def session-id "c5bcce9c-3562-4d6f-b665-447d9b410333")
(def new-session-id "fc033c22-1575-45fd-a918-91f14e8f6744")
(def base {:provider :claude :cwd cwd :prompt prompt})
(defn plan [options] (core/plan (assoc base :provider-options options)))
(defn argv [options] (:argv (plan options)))
(defn values-of [args flag]
  (mapv second (filter #(= flag (first %)) (partition 2 1 args))))
(defn present? [args flag] (boolean (some #{flag} args)))
(defn error-kind [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo e (:kind (ex-data e)))))
(defn invalid-options? [options]
  (= :invalid-input (error-kind #(plan options))))
(defn unsupported-options? [options]
  (= :unsupported-configuration (error-kind #(plan options))))

(deftest system-prompts-files-and-native-scalar-flags
  (let [options {:system-prompt "System text\nλ policy"
                 :system-prompt-file "/not-read-during-planning/system.txt"
                 :append-system-prompt "Append text"
                 :append-system-prompt-file "/not-read-during-planning/append.txt"
                 :append-subagent-system-prompt "Subagents inherit this"
                 :system-prompt-snapshot "off"
                 :effort "xhigh" :max-turns 5 :max-thinking-tokens 0 :max-budget-usd 0.25
                 :permission-mode "manual" :permission-prompts "host"
                 :permission-prompt-tool "mcp__permission__approve"
                 :fallback-model "sonnet,haiku" :agent "reviewer" :advisor "opus"
                 :name "Unicode review λ" :debug-filter "api,hooks"
                 :debug-file "/not-created-by-planning/debug.log"}
        p (plan options)
        args (:argv p)]
    (doseq [[flag expected] [["--system-prompt" "System text\nλ policy"]
                             ["--system-prompt-file" "/not-read-during-planning/system.txt"]
                             ["--append-system-prompt" "Append text"]
                             ["--append-system-prompt-file" "/not-read-during-planning/append.txt"]
                             ["--append-subagent-system-prompt" "Subagents inherit this"]
                             ["--system-prompt-snapshot" "off"] ["--effort" "xhigh"]
                             ["--max-turns" "5"] ["--max-thinking-tokens" "0"]
                             ["--max-budget-usd" "0.25"] ["--permission-mode" "manual"]
                             ["--permission-prompts" "host"]
                             ["--permission-prompt-tool" "mcp__permission__approve"]
                             ["--fallback-model" "sonnet,haiku"] ["--agent" "reviewer"]
                             ["--advisor" "opus"] ["--name" "Unicode review λ"]
                             ["--debug" "api,hooks"]
                             ["--debug-file" "/not-created-by-planning/debug.log"]]]
      (is (= [expected] (values-of args flag)) flag))
    (is (= prompt (:stdin p)))
    (is (= [] (:artifacts p)))
    (is (= p (edn/read-string (pr-str p)))))
  (is (= ["missing-subagent-prompt.txt"]
         (values-of (argv {:append-subagent-system-prompt-file "missing-subagent-prompt.txt"})
                    "--append-subagent-system-prompt-file"))))

(deftest repeated-values-stay-whole-argv-elements
  (let [patterns ["Read" "Bash(git diff -- *)" "Bash(echo a,b)"]
        configs [{"mcpServers" {"local" {"command" "example command" "args" ["λ"]}}}
                 "relative config.json"]
        args (argv {:allowed-tools patterns :disallowed-tools ["Write" "Bash(rm *)"]
                    :tools [] :mcp-config configs :add-dir ["/tmp/path with spaces" "/tmp/second"]
                    :files ["file_a:folder/a.txt" "file_b:b.txt"]
                    :plugin-dirs ["plugins/one" "plugins/two.zip"]
                    :plugin-urls ["https://example.invalid/one.zip" "https://example.invalid/two.zip"]})]
    (is (= patterns (values-of args "--allowed-tools")))
    (is (= ["Write" "Bash(rm *)"] (values-of args "--disallowed-tools")))
    (is (= [""] (values-of args "--tools")))
    (is (= (first configs) (json/read-str (first (values-of args "--mcp-config")))))
    (is (= (second configs) (second (values-of args "--mcp-config"))))
    (is (= ["/tmp/path with spaces" "/tmp/second"] (values-of args "--add-dir")))
    (is (= ["file_a:folder/a.txt" "file_b:b.txt"] (values-of args "--file")))
    (is (= ["plugins/one" "plugins/two.zip"] (values-of args "--plugin-dir")))
    (is (= ["https://example.invalid/one.zip" "https://example.invalid/two.zip"]
           (values-of args "--plugin-url"))))
  (let [args (argv {:add-dir "/tmp/one" :mcp-config "config.json" :tools ["Read" "Grep"]})]
    (is (= ["/tmp/one"] (values-of args "--add-dir")))
    (is (= ["config.json"] (values-of args "--mcp-config")))
    (is (= ["Read,Grep"] (values-of args "--tools"))))
  (is (= ["beta-a" "beta-b"] (values-of (argv {:betas ["beta-a" "beta-b"]}) "--betas")))
  (is (= ["beta-a"] (values-of (argv {:betas "beta-a"}) "--betas")))
  (is (= (argv {})
         (argv {:allowed-tools [] :disallowed-tools [] :mcp-config [] :add-dir []
                :files [] :plugin-dirs [] :plugin-urls [] :betas []}))))

(deftest leading-dash-native-values-remain-data
  (let [p (plan {:system-prompt "--bare" :append-system-prompt "--continue\nλ"
                 :name "--fork-session" :add-dir ["--literal-directory"]})
        args (:argv p)]
    (is (present? args "--system-prompt=--bare"))
    (is (present? args "--append-system-prompt=--continue\nλ"))
    (is (present? args "--name=--fork-session"))
    (is (present? args "--add-dir=--literal-directory"))
    (is (not-any? #{"--bare" "--continue" "--fork-session"} args))
    (is (= prompt (:stdin p)))))

(deftest settings-and-agent-definitions-preserve-provider-json
  (let [agents {"reviewer" {"description" "Read changes" "prompt" "Assess λ"
                           "future_native_field" {"enabled" true}}}
        settings {"env" {"CLAUDE_SAMPLE" "value"} "customKey" nil}
        args (argv {:agents agents :settings settings})]
    (is (= agents (json/read-str (first (values-of args "--agents")))))
    (is (= settings (json/read-str (first (values-of args "--settings"))))))
  (doseq [[key flag value] [[:agents "--agents" "agents.json"]
                            [:agents-json "--agents" "{\"reviewer\":{\"prompt\":\"raw\"}}"]
                            [:settings "--settings" "settings.json"]]]
    (is (= [value] (values-of (argv {key value}) flag)))))

(def ordinary-boolean-flags
  {:continue-session "--continue" :no-session-persistence "--no-session-persistence"
   :dangerously-skip-permissions "--dangerously-skip-permissions"
   :allow-dangerously-skip-permissions "--allow-dangerously-skip-permissions"
   :strict-mcp-config "--strict-mcp-config" :brief "--brief" :bare "--bare"
   :disable-slash-commands "--disable-slash-commands" :include-hook-events "--include-hook-events"
   :safe-mode "--safe-mode" :exclude-dynamic-system-prompt-sections "--exclude-dynamic-system-prompt-sections"
   :include-partial-messages "--include-partial-messages" :forward-subagent-text "--forward-subagent-text"
   :restricted "--restricted" :debug "--debug"})

(deftest boolean-polarity-and-worktree-modes
  (doseq [[key flag] ordinary-boolean-flags]
    (is (present? (argv {key true}) flag) (str key " enabled"))
    (is (not (present? (argv {key false}) flag)) (str key " omitted when false")))
  (is (present? (argv {:chrome true}) "--chrome"))
  (is (not (present? (argv {:chrome true}) "--no-chrome")))
  (is (present? (argv {:chrome false}) "--no-chrome"))
  (is (= ["true"] (values-of (argv {:prompt-suggestions true}) "--prompt-suggestions")))
  (is (= ["false"] (values-of (argv {:prompt-suggestions false}) "--prompt-suggestions")))
  (is (present? (argv {:worktree true}) "--worktree"))
  (is (not (present? (argv {:worktree false}) "--worktree")))
  (is (= ["named-worktree"] (values-of (argv {:worktree "named-worktree"}) "--worktree")))
  (is (= ["api"] (values-of (argv {:debug true :debug-filter "api"}) "--debug"))))

(deftest hermetic-preset-and-explicit-setting-sources
  (doseq [scope [true "full"]]
    (let [args (argv {:hermetic scope})]
      (is (= [""] (values-of args "--setting-sources")))
      (is (present? args "--strict-mcp-config"))
      (is (present? args "--exclude-dynamic-system-prompt-sections"))
      (is (not (present? args "--bare")))))
  (is (= ["user"] (values-of (argv {:hermetic "project"}) "--setting-sources")))
  (is (= (argv {}) (argv {:hermetic false})))
  (doseq [sources [[] "" ["user" "project"] "user,project"]]
    (is (= [(if (or (= sources []) (= sources "")) "" "user,project")]
           (values-of (argv {:setting-sources sources}) "--setting-sources"))))
  (let [args (argv {:hermetic "project" :setting-sources ["user"]
                    :strict-mcp-config true :exclude-dynamic-system-prompt-sections true})]
    (is (= 1 (count (values-of args "--setting-sources"))))
    (is (= 1 (count (filter #{"--strict-mcp-config"} args)))))
  (doseq [options [{:hermetic true :setting-sources ["user"]}
                   {:hermetic true :strict-mcp-config false}
                   {:hermetic "project" :exclude-dynamic-system-prompt-sections false}]]
    (is (unsupported-options? options) (pr-str options))))

(deftest exact-session-selection-and-forking
  (let [native (request/native-request :claude {:prompt prompt :cwd cwd :resume session-id
                                               :fork-session true :session-id new-session-id})
        args (:argv (core/plan native))]
    (is (= {:provider :claude :id session-id} (:session native)))
    (is (= [session-id] (values-of args "--resume")))
    (is (= [new-session-id] (values-of args "--session-id")))
    (is (present? args "--fork-session")))
  (let [args (argv {:continue-session true :fork-session true :session-id new-session-id})]
    (is (present? args "--continue"))
    (is (present? args "--fork-session"))
    (is (= [new-session-id] (values-of args "--session-id"))))
  (is (= [new-session-id] (values-of (argv {:session-id new-session-id}) "--session-id")))
  (doseq [options [{:fork-session true}
                   {:continue-session true :session-id new-session-id}]]
    (is (unsupported-options? options) (pr-str options)))
  (doseq [options [{:continue-session true} {:session-id new-session-id}]]
    (is (= :unsupported-configuration
           (error-kind #(core/plan (assoc base :session {:provider :claude :id session-id}
                                          :provider-options options)))))))

(deftest from-pr-cannot-silently-start-a-fresh-print-session
  (doseq [value ["42" "https://github.com/example/repo/pull/42" "search term"]]
    (is (unsupported-options? {:from-pr value}) (pr-str value)))
  (doseq [value [nil true ""]]
    (is (invalid-options? {:from-pr value}) (pr-str value)))
  (is (unsupported-options? {:from-pr "42" :fork-session true}))
  (is (unsupported-options? {:from-pr "42" :continue-session true}))
  (is (= :unsupported-configuration
         (error-kind #(request/native-request :claude {:prompt prompt :cwd cwd :from-pr "42"}))))
  (is (= :unsupported-configuration
         (error-kind #(core/plan (assoc base :session {:provider :claude :id session-id}
                                        :provider-options {:from-pr "42"}))))))

(deftest native-translation-shares-common-planner-and-preserves-scope
  (let [provider-options {:effort "high" :system-prompt "Native system" :permission-mode "dontAsk"
                          :tools [] :include-partial-messages true :max-budget-usd 1.5}
        shared {:prompt prompt :cwd cwd :model "sonnet" :timeout-ms 999 :metadata {:caller :test}}
        native (request/native-request :claude (merge shared provider-options))
        common (assoc shared :provider :claude :provider-options provider-options)]
    (is (= common native))
    (is (= (core/plan common) (core/plan native)))
    (is (= native (edn/read-string (pr-str native))))
    (is (= :invalid-input (error-kind #(core/plan (assoc base :effort "high")))))
    (is (= :unsupported-configuration
           (error-kind #(core/plan (assoc base :provider :codex :provider-options {:effort "high"})))))))

(deftest fixed-transport-options-do-not-duplicate-required-flags
  (let [args (argv {:output-format "stream-json" :input-format "text" :verbose true
                    :prompt-via-stdin true :replay-user-messages false :tmux false :ide false})]
    (is (= 1 (count (filter #{"--print"} args))))
    (is (= ["stream-json"] (values-of args "--output-format")))
    (is (= 1 (count (filter #{"--verbose"} args))))
    (is (not (present? args "--replay-user-messages")))
    (is (not (present? args "--tmux")))
    (is (not (present? args "--ide")))
    (is (not (present? args prompt))))
  (doseq [options [{:output-format "json"} {:output-format "text"}
                   {:input-format "stream-json"} {:verbose false} {:prompt-via-stdin false}
                   {:replay-user-messages true} {:tmux true} {:ide true} {:permission-prompt-tool "stdio"}
                   {:background true} {:sdk-url "https://example.invalid"} {:unknown-option true}]]
    (is (unsupported-options? options) (pr-str options))))

(deftest option-conflicts-are-rejected-before-execution
  (doseq [options [{:agents {} :agents-json "{}"}
                   {:append-subagent-system-prompt "inline" :append-subagent-system-prompt-file "file.txt"}
                   {:restricted true :permission-mode "bypassPermissions"}
                   {:restricted true :dangerously-skip-permissions true}
                   {:permission-prompts "none" :permission-prompt-tool "mcp__permission__approve"}
                   {:debug false :debug-filter "api"}
                   {:debug false :debug-file "debug.log"}
                   {:exclude-dynamic-system-prompt-sections true :system-prompt "custom"}
                   {:exclude-dynamic-system-prompt-sections true :system-prompt-file "custom.txt"}]]
    (is (unsupported-options? options) (pr-str options))))

(deftest native-enum-domains
  (doseq [[key flag values] [[:effort "--effort" ["low" "medium" "high" "xhigh" "max"]]
                             [:permission-mode "--permission-mode"
                              ["acceptEdits" "auto" "bypassPermissions" "manual" "dontAsk" "plan"]]
                             [:permission-prompts "--permission-prompts" ["host" "none"]]
                             [:system-prompt-snapshot "--system-prompt-snapshot" ["on" "off"]]]]
    (doseq [value values]
      (is (= [value] (values-of (argv {key value}) flag))))
    (is (invalid-options? {key :keyword}))
    (is (unsupported-options? {key "not-a-native-value"})))
  (is (unsupported-options? {:permission-mode "default"})))

(deftest autocompact-keeps-explicit-token-units
  (doseq [value [100000 500000 1000000 "auto" "100k" "1M" "0.5m"]]
    (is (= [(str value)] (values-of (argv {:autocompact value}) "--autocompact"))))
  (doseq [value [nil 200 99999 1000001 500000.5 ##Inf ##NaN
                "200" "200000" " auto" "auto " " 100k" "100k "
                "99k" "1.01m" "0k" "-100k" "100kb" "NaNm" "Infinitym" true]]
    (is (invalid-options? {:autocompact value}) (pr-str value))))

(deftest counters-do-not-round-through-native-javascript-numbers
  (doseq [[key flag] [[:max-turns "--max-turns"]
                      [:max-thinking-tokens "--max-thinking-tokens"]]]
    (is (= ["9007199254740991"]
           (values-of (argv {key 9007199254740991}) flag)))
    (doseq [value [9007199254740992 Long/MAX_VALUE 1000000000000000000000000000000N]]
      (is (invalid-options? {key value}) (str key " " value))))
  ;; The JVM/Babashka-owned deadline is independent of native numeric parsing.
  (is (= Long/MAX_VALUE
         (:timeout-ms (request/validate-data (assoc base :timeout-ms Long/MAX_VALUE))))))

(deftest nil-types-and-numeric-boundaries
  (doseq [key [:system-prompt :append-system-prompt :system-prompt-file :append-system-prompt-file
               :append-subagent-system-prompt :append-subagent-system-prompt-file
               :allowed-tools :disallowed-tools :tools :mcp-config :add-dir :files :plugin-dirs :plugin-urls
               :agents :agents-json :settings :chrome :prompt-suggestions :worktree :betas :setting-sources
               :hermetic :max-budget-usd :max-thinking-tokens :max-turns :effort :permission-mode
               :permission-prompts :system-prompt-snapshot :session-id :fallback-model :from-pr :agent
               :advisor :name :debug-filter :debug-file :permission-prompt-tool :fork-session
               :output-format :input-format :verbose :prompt-via-stdin :replay-user-messages :tmux :ide]]
    (is (invalid-options? {key nil}) (str key " nil")))
  (doseq [key (keys ordinary-boolean-flags)]
    (is (invalid-options? {key "true"}) (str key " boolean type")))
  (doseq [options [{:allowed-tools "Read"} {:allowed-tools [" "]}
                   {:disallowed-tools [nil]} {:tools ["Read,Grep"]}
                   {:mcp-config [42]} {:add-dir [false]} {:files "file_a:a.txt"}
                   {:plugin-dirs "one"} {:plugin-urls [""]}
                   {:agents {:keyword-key {}}} {:settings {:keyword-key "value"}}
                   {:agents-json {"x" {}}} {:chrome "false"} {:prompt-suggestions 1}
                   {:worktree ""} {:betas [false]} {:setting-sources 12}
                   {:hermetic :full} {:session-id "not-a-uuid"} {:from-pr true}
                   {:from-pr ""} {:system-prompt 1} {:debug-filter ""}]]
    (is (invalid-options? options) (pr-str options)))
  (doseq [value [0 -1 ##NaN ##Inf ##-Inf "1" 0.0]]
    (is (invalid-options? {:max-budget-usd value}) (str "budget " value)))
  (doseq [value [-1 0.5 "100" ##Inf]]
    (is (invalid-options? {:max-thinking-tokens value}) (str "thinking " value)))
  (doseq [value [0 -1 0.5 "1"]]
    (is (invalid-options? {:max-turns value}) (str "turns " value)))
  (is (= ["128"] (values-of (argv {:max-thinking-tokens 128}) "--max-thinking-tokens")))
  (is (unsupported-options? {:setting-sources ["unknown"]})))
