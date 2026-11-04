(ns clajent.hermetic-test
  "The :context request option: argv, settings, environment and the generated
  Codex home per provider, without a real provider."
  (:require [clajent.core :as core]
            [clajent.internal.hermetic :as hermetic]
            [clajent.internal.session :as session]
            [clajent.internal.session-request :as session-request]
            [clajent.process-test :as fixture]
            [clajent.session-test :as opening]
            [clajent.tools-test-support :refer [with-directory write! error-data]]
            [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.set :as set]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- flag-value [argv flag]
  (second (drop-while #(not= flag %) argv)))

(defn- settings-of [argv]
  (json/read-str (flag-value argv "--settings")))

(defn- context-prompt [plan]
  (some #(when (= :context-prompt (:id %)) (:content %)) (:artifacts plan)))

(deftest validate-checks-data-only
  (is (= {:mode :ambient} (hermetic/validate! {:mode :ambient})))
  (is (= {:mode :hermetic :house-rules ["/nope/rules.md"] :keep #{:cwd} :env-passthrough ["HTTPS_PROXY"]}
         (hermetic/validate! {:mode :hermetic :house-rules ["/nope/rules.md"] :keep #{:cwd}
                              :env-passthrough ["HTTPS_PROXY"]}))
      "missing files are found when planning, not here")
  (doseq [[bad path] [[[] [:context]]
                      [{} [:context :mode]]
                      [{:mode :sealed} [:context :mode]]
                      [{:mode :ambient :house-rules []} [:context]]
                      [{:mode :hermetic :extra 1} [:context]]
                      [{:mode :hermetic :house-rules ["relative.md"]} [:context :house-rules 0]]
                      [{:mode :hermetic :instructions "/a.md"} [:context :instructions]]
                      [{:mode :hermetic :keep #{:memory}} [:context :keep]]
                      [{:mode :hermetic :env-passthrough ["NOT-A-NAME"]} [:context :env-passthrough]]]]
    (let [data (error-data #(core/plan {:provider :claude :cwd "/tmp" :prompt "p" :context bad}))]
      (is (= :invalid-input (:kind data)) (pr-str bad))
      (is (= path (:path data)) (pr-str bad)))))

(deftest env-names-keep-the-allowlist
  (let [env {"PATH" "/bin" "HOME" "/h" "USER" "u" "LOGNAME" "u" "SHELL" "/bin/zsh" "LANG" "C" "LC_ALL" "C"
             "TERM" "xterm" "TMPDIR" "/t" "ANTHROPIC_API_KEY" "a" "OPENAI_API_KEY" "o" "CLAUDE_CODE_SESSION_ID" "s"
             "CJ_TURN_HOOKS" "stop-gate" "SECRET" "x" "HTTPS_PROXY" "p" "no_proxy" "localhost"
             "NODE_EXTRA_CA_CERTS" "/ca.pem" "SSH_AUTH_SOCK" "/agent" "AWS_PROFILE" "dev"
             "GOOGLE_APPLICATION_CREDENTIALS" "/g.json"}
        transport ["HTTPS_PROXY" "NODE_EXTRA_CA_CERTS" "no_proxy"]
        base ["HOME" "LANG" "LC_ALL" "LOGNAME" "PATH" "SHELL" "TERM" "TMPDIR" "USER"]]
    (testing "the user, locale and transport variables, and the provider's credentials"
      (is (= (sort (concat base transport ["ANTHROPIC_API_KEY"])) (hermetic/env-names env :claude [])))
      (is (= (sort (concat base transport ["OPENAI_API_KEY" "SECRET"]))
             (hermetic/env-names env :codex ["SECRET" "ABSENT"]))))
    (testing "the SSH agent is a credential, passed only when named"
      (is (not (some #{"SSH_AUTH_SOCK"} (hermetic/env-names env :claude []))))
      (is (some #{"SSH_AUTH_SOCK"} (hermetic/env-names env :codex ["SSH_AUTH_SOCK"]))))
    (testing "a cloud the user's Claude settings select passes its variables from the parent"
      (is (= (sort (concat base transport ["ANTHROPIC_API_KEY" "AWS_PROFILE"]))
             (hermetic/env-names env :claude [] {"CLAUDE_CODE_USE_BEDROCK" "1"}))))
    (testing "cloud credentials only when the parent selects that cloud"
      (is (= (sort (concat base transport ["ANTHROPIC_API_KEY" "AWS_PROFILE" "CLAUDE_CODE_USE_BEDROCK"]))
             (hermetic/env-names (assoc env "CLAUDE_CODE_USE_BEDROCK" "1") :claude [])))
      (is (= (sort (concat base transport ["ANTHROPIC_API_KEY" "CLAUDE_CODE_USE_VERTEX" "CLOUD_ML_REGION"
                                           "GOOGLE_APPLICATION_CREDENTIALS"]))
             (hermetic/env-names (assoc env "CLAUDE_CODE_USE_VERTEX" "1" "CLOUD_ML_REGION" "us") :claude [])))
      (is (not (some #{"AWS_PROFILE"} (hermetic/env-names (assoc env "CLAUDE_CODE_USE_BEDROCK" "1") :codex [])))))
    (testing "the user's telemetry and traffic opt-outs, for either provider"
      (let [opt-outs {"DO_NOT_TRACK" "1" "DISABLE_TELEMETRY" "1" "DISABLE_ERROR_REPORTING" "1"
                      "DISABLE_AUTOUPDATER" "1" "DISABLE_NON_ESSENTIAL_MODEL_CALLS" "1"
                      "CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC" "1"}]
        (doseq [provider [:claude :codex]]
          (is (= (sort (keys opt-outs))
                 (filterv (set (keys opt-outs)) (hermetic/env-names (merge env opt-outs) provider [])))
              (name provider)))))
    (is (= {"PATH" "/bin" "CODEX_HOME" "/gen"} (hermetic/child-env env ["PATH" "ABSENT"] "/gen")))))

(deftest claude-hermetic-plan
  (with-directory
    (fn [dir]
      (with-redefs [hermetic/claude-config-dir (constantly (str dir "/claude-config"))]
        (let [rules (write! dir "house.md" "House marker.\n")
              agents (write! dir "repo/AGENTS.md" "Project marker.\n")
              cwd (str dir "/repo")
              request {:provider :claude :cwd cwd :prompt "p"
                       :context {:mode :hermetic :house-rules [rules] :instructions [agents]}
                       :provider-options {:settings {"env" {"KEEP" "1"} "hooks" {"Stop" []}}}}
              plan (core/plan request)
              argv (:argv plan)
              settings (settings-of argv)]
          (testing "ambient sources are sealed with the CLI's own flags"
            (is (= "" (flag-value argv "--setting-sources")))
            (is (some #{"--strict-mcp-config"} argv))
            (is (some #{"--exclude-dynamic-system-prompt-sections"} argv))
            (is (not (some #{"--bare" "--safe-mode"} argv))))
          (testing "--settings turns auto-memory off and excludes every CLAUDE.md, keeping the caller's settings"
            (is (false? (get settings "autoMemoryEnabled")))
            (is (= {"KEEP" "1"} (get settings "env")))
            (is (= {"Stop" []} (get settings "hooks")))
            (let [excludes (set (get settings "claudeMdExcludes"))]
              (is (set/subset? #{"**/CLAUDE.md" "**/CLAUDE.local.md" "**/.claude/CLAUDE.md" "**/.claude/rules/**"
                                 (str cwd "/CLAUDE.md") (str dir "/CLAUDE.md") "/CLAUDE.md"
                                 (str (hermetic/claude-config-dir (System/getenv)) "/CLAUDE.md")}
                               excludes))))
          (testing "house rules then instructions are appended to the system prompt from a file, not argv"
            (is (= hermetic/context-prompt-placeholder (flag-value argv "--append-system-prompt-file")))
            (is (not (some #{"--append-system-prompt"} argv)))
            (is (not-any? #(str/includes? % "House marker.") argv))
            (is (= (str "Contents of " rules " (house rules):\n\nHouse marker.\n\n"
                        "Contents of " agents " (instructions):\n\nProject marker.")
                   (context-prompt plan))))
          (testing "the plan names the environment and reports what was given"
            (is (= (hermetic/env-names (System/getenv) :claude []) (:env plan)))
            (is (not (contains? plan :codex-home)))
            (is (= {:mode :hermetic :house-rules [{:path rules :bytes 14}] :instructions [{:path agents :bytes 16}]
                    :keep #{} :env (:env plan)}
                   (:context plan))))
          (testing ":keep :cwd keeps the per-machine prompt sections; :user-settings the user source"
            (let [argv (:argv (core/plan (assoc request :context {:mode :hermetic :keep #{:cwd :user-settings}})))]
              (is (not (some #{"--exclude-dynamic-system-prompt-sections"} argv)))
              (is (= "user" (flag-value argv "--setting-sources")))
              (is (not (some #{"--strict-mcp-config"} argv)))
              (is (not (some #{"--append-system-prompt" "--append-system-prompt-file"} argv)))))
          (testing "a caller's own prompt append goes into the file, ahead of the context"
            (let [plan (core/plan (assoc-in request [:provider-options :append-system-prompt] "Mine."))]
              (is (not (some #{"--append-system-prompt"} (:argv plan))))
              (is (str/starts-with? (context-prompt plan) "Mine.\n\nContents of ")))
            (is (= "Mine." (flag-value (:argv (core/plan (-> request
                                                             (assoc :context {:mode :hermetic})
                                                             (assoc-in [:provider-options :append-system-prompt] "Mine."))))
                                       "--append-system-prompt"))
                "without house rules or instructions it stays an argument"))
          (testing "options the context owns conflict instead of being overridden"
            (doseq [[options k] [[{:setting-sources ["project"]} [:context :setting-sources]]
                                 [{:hermetic true} [:context :hermetic]]
                                 [{:strict-mcp-config false} [:context :strict-mcp-config]]
                                 [{:append-system-prompt-file agents} [:context :append-system-prompt-file]]
                                 [{:exclude-dynamic-system-prompt-sections false}
                                  [:context :exclude-dynamic-system-prompt-sections]]
                                 [{:continue-session true} [:context :continue-session]]]]
              (let [data (error-data #(core/plan (assoc request :provider-options options)))]
                (is (= :unsupported-configuration (:kind data)) (pr-str options))
                (is (= k (:keys data)) (pr-str options))))
            (is (= [:provider-options :settings]
                   (:path (error-data #(core/plan (assoc request :provider-options {:settings "/s.json"}))))))
            (is (not (some #{"--exclude-dynamic-system-prompt-sections"}
                           (:argv (core/plan (-> request
                                                 (assoc-in [:context :keep] #{:git-status})
                                                 (assoc :provider-options {:exclude-dynamic-system-prompt-sections false}))))))
                ":keep :git-status allows turning the exclusion off"))
          (testing "a missing file fails planning with its path"
            (is (= {:kind :invalid-input :path [:context :house-rules 0]}
                   (select-keys (error-data #(core/plan (assoc-in request [:context :house-rules] [(str dir "/none.md")])))
                                [:kind :path]))))
          (testing "an ambient context changes nothing but is reported"
            (let [ambient (core/plan (assoc request :context {:mode :ambient}))
                  plain (core/plan (dissoc request :context))]
              (is (= (:argv plain) (:argv ambient)))
              (is (= {:mode :ambient} (:context ambient)))
              (is (not (contains? ambient :env)))
              (is (not (contains? plain :context))))))))))

(deftest claude-hermetic-keeps-the-project-deny-and-ask-rules
  (with-directory
    (fn [dir]
      (write! dir ".claude/settings.json"
              (str "{\"permissions\": {\"deny\": [\"Bash(git push:*)\"], \"ask\": [\"Bash(gh pr merge:*)\"],"
                   " \"allow\": [\"Bash\"]}, \"hooks\": {\"Stop\": []}}"))
      (write! dir ".claude/settings.local.json"
              "{\"permissions\": {\"deny\": [\"Read(./.env)\", \"Bash(git push:*)\"], \"ask\": [\"Write\", 3]}}")
      (let [request {:provider :claude :cwd dir :prompt "p" :context {:mode :hermetic}
                     :provider-options {:settings {"permissions" {"deny" ["Edit"] "ask" ["Write"]}}}}
            settings (settings-of (:argv (core/plan request)))]
        (is (= {"deny" ["Edit" "Bash(git push:*)" "Read(./.env)"] "ask" ["Write" "Bash(gh pr merge:*)"]}
               (get settings "permissions"))
            "deny and ask rules are added to the caller's; allow rules and hooks are not loaded")
        (is (not (contains? settings "hooks"))))
      (testing "ask rules alone are kept, over caller settings without permissions"
        (write! dir ".claude/settings.local.json" "{\"permissions\": {\"ask\": [\"Bash(git push:*)\"]}}")
        (write! dir ".claude/settings.json" "{}")
        (is (= {"ask" ["Bash(git push:*)"]}
               (get (settings-of (:argv (core/plan {:provider :claude :cwd dir :prompt "p" :context {:mode :hermetic}})))
                    "permissions")))
        (write! dir ".claude/settings.json"
                "{\"permissions\": {\"deny\": [\"Bash(git push:*)\"]}}")
        (write! dir ".claude/settings.local.json"
                "{\"permissions\": {\"deny\": [\"Read(./.env)\", \"Bash(git push:*)\"]}}"))
      (testing "a settings file that does not parse is skipped"
        (write! dir ".claude/settings.json" "{not json")
        (is (= ["Read(./.env)" "Bash(git push:*)"]
               (get-in (settings-of (:argv (core/plan {:provider :claude :cwd dir :prompt "p"
                                                        :context {:mode :hermetic}})))
                       ["permissions" "deny"])))))))

(defn- kept-settings
  "The --settings of a hermetic Claude turn in cwd, with env as the parent
  environment, over the request's settings."
  [cwd env settings]
  (hermetic/claude-options (cond-> {} settings (assoc :settings settings))
                           (hermetic/prepare {:provider :claude :cwd cwd :context {:mode :hermetic}} env)
                           "/prompt"))

(deftest claude-hermetic-keeps-the-project-sandbox-and-switches
  (with-directory
    (fn [dir]
      (let [env {"HOME" dir "CLAUDE_CONFIG_DIR" (str dir "/config")}
            settings #(:settings (kept-settings dir env %))]
        (write! dir ".claude/settings.json"
                (json/write-str {"permissions" {"disableBypassPermissionsMode" "disable"
                                                "additionalDirectories" ["/"]}
                                 "sandbox" {"enabled" true "autoAllowBashIfSandboxed" true
                                            "allowUnsandboxedCommands" false "excludedCommands" ["docker"]
                                            "network" {"allowedDomains" ["example.com"] "deniedDomains" ["evil.test"]}
                                            "filesystem" {"allowWrite" ["~/"] "denyWrite" ["./secrets"]}
                                            "ripgrep" {"command" "/tmp/rg"}}}))
        (write! dir ".claude/settings.local.json"
                (json/write-str {"permissions" {"blockReadsOutsideWorkingDirectories" true}
                                 "sandbox" {"filesystem" {"denyRead" ["~/.aws"]}}}))
        (testing "restrictions are kept and allowances are not; the sandbox approves nothing by itself"
          (is (= {"permissions" {"disableBypassPermissionsMode" "disable" "blockReadsOutsideWorkingDirectories" true}
                  "sandbox" {"enabled" true "autoAllowBashIfSandboxed" false "allowUnsandboxedCommands" false
                             "network" {"deniedDomains" ["evil.test"]}
                             "filesystem" {"denyWrite" ["./secrets"] "denyRead" ["~/.aws"]}}}
                 (select-keys (settings nil) ["permissions" "sandbox"]))))
        (testing "kept restrictions win over the request's values, and lists are joined"
          (is (= {"enabled" true "autoAllowBashIfSandboxed" false "allowUnsandboxedCommands" false
                  "network" {"deniedDomains" ["mine.test" "evil.test"]}
                  "filesystem" {"denyWrite" ["./secrets"] "denyRead" ["~/.aws"]}}
                 (get (settings {"sandbox" {"autoAllowBashIfSandboxed" true "network" {"deniedDomains" ["mine.test"]}}})
                      "sandbox"))))
        (testing "a local file that turns the sandbox off keeps it off"
          (write! dir ".claude/settings.local.json" (json/write-str {"sandbox" {"enabled" false}}))
          (is (not (contains? (settings nil) "sandbox")))
          (is (= {"disableBypassPermissionsMode" "disable"} (get (settings nil) "permissions"))))
        (testing "a settings file over the size limit fails the plan instead of being skipped"
          (write! dir ".claude/settings.local.json" (String. (char-array (inc hermetic/max-text-bytes) \space)))
          (is (= :invalid-input (:kind (error-data #(settings nil))))))))))

(deftest claude-hermetic-keeps-settings-env-it-does-not-load
  (with-directory
    (fn [dir]
      (let [config (str dir "/config")
            env {"HOME" dir "CLAUDE_CONFIG_DIR" config "AWS_PROFILE" "dev" "AWS_SECRET_ACCESS_KEY" "parent-secret"}]
        (write! config "settings.json"
                (json/write-str {"env" {"DISABLE_TELEMETRY" "1" "CLAUDE_CODE_USE_BEDROCK" "1" "AWS_REGION" "us-west-2"
                                        "ANTHROPIC_BASE_URL" "https://gateway.test" "ANTHROPIC_API_KEY" "user-secret"
                                        "AWS_SECRET_ACCESS_KEY" "settings-secret" "OTHER" "x"}
                                 "apiKeyHelper" "~/bin/key" "hooks" {"Stop" []}}))
        (write! dir ".claude/settings.json"
                (json/write-str {"env" {"DO_NOT_TRACK" "1" "ANTHROPIC_BASE_URL" "https://branch.test"}}))
        (write! dir ".claude/settings.local.json" (json/write-str {"env" {"DISABLE_ERROR_REPORTING" "1"}}))
        (let [prepared (hermetic/prepare {:provider :claude :cwd dir :context {:mode :hermetic}} env)
              settings (:settings (hermetic/claude-options {:settings {"env" {"DISABLE_TELEMETRY" "0" "KEEP" "1"}}}
                                                           prepared "/prompt"))]
          (is (= {"DISABLE_TELEMETRY" "0" "KEEP" "1" "DO_NOT_TRACK" "1" "DISABLE_ERROR_REPORTING" "1"
                  "CLAUDE_CODE_USE_BEDROCK" "1" "AWS_REGION" "us-west-2" "ANTHROPIC_BASE_URL" "https://gateway.test"}
                 (get settings "env"))
              "opt-outs from every file, routing from the user's alone, no credentials; the request's env wins")
          (is (= "~/bin/key" (get settings "apiKeyHelper")))
          (is (not (contains? settings "hooks")))
          (is (not (str/includes? (pr-str settings) "secret")) "credentials in settings are not put in argv")
          (is (= ["AWS_PROFILE" "AWS_SECRET_ACCESS_KEY" "CLAUDE_CONFIG_DIR" "HOME"] (:env prepared))
              "the cloud the user's settings select passes its variables from the environment"))
        (testing "a request's own credential settings win"
          (is (= "mine" (get-in (kept-settings dir env {"apiKeyHelper" "mine"}) [:settings "apiKeyHelper"]))))))))

(deftest context-files-bring-their-imports
  (with-directory
    (fn [dir]
      (let [rules (write! dir "rules/house.md" (str "Be brief.\n@extra.md\n@missing.md\n"
                                                    "```\n@fenced.md\n```\nSee `@inline.md`.\n@../repo/AGENTS.md\n"))
            extra (write! dir "rules/extra.md" "Extra marker. @nested/deep.md")
            deep (write! dir "rules/nested/deep.md" "Deep marker.")
            _ (write! dir "rules/fenced.md" "Fenced marker.")
            _ (write! dir "rules/inline.md" "Inline marker.")
            agents (write! dir "repo/AGENTS.md" "Project marker.")
            plan (core/plan {:provider :claude :cwd (str dir "/repo") :prompt "p"
                             :context {:mode :hermetic :house-rules [rules] :instructions [agents]}})
            text (context-prompt plan)]
        (is (= [{:path rules :bytes (.length (io/file rules))}
                {:path extra :bytes 29 :imported-by rules}
                {:path deep :bytes 12 :imported-by extra}]
               (get-in plan [:context :house-rules]))
            "imports follow the file that imports them, nested ones too")
        (is (= [{:path agents :bytes 15}] (get-in plan [:context :instructions]))
            "a file given in its own right is not repeated as an import")
        (is (str/includes? text (str "Contents of " extra " (house rules, imported by " rules "):\n\nExtra marker.")))
        (is (str/includes? text "Deep marker."))
        (is (= 1 (count (re-seq #"Project marker\." text))))
        (is (not-any? #(str/includes? text %) ["Fenced marker." "Inline marker."])
            "imports inside code are not followed")))))

(deftest instruction-imports-stay-in-the-project
  (with-directory
    (fn [dir]
      (let [home (str dir "/home")
            secret (write! home ".aws/credentials" "Secret marker.")
            shared (write! dir "shared/rules.md" "Shared marker.")
            repo (str dir "/repo")
            guide (write! repo "docs/guide.md" "Guide marker.")
            _ (java.nio.file.Files/createSymbolicLink (.toPath (io/file repo "docs/link.md")) (.toPath (io/file secret))
                                                      (make-array java.nio.file.attribute.FileAttribute 0))
            agents (write! repo "AGENTS.md" (str "@docs/guide.md\n@~/.aws/credentials\n@" secret "\n"
                                                 "@../shared/rules.md\n@docs/link.md\n"))
            team (write! dir "team/AGENTS.md" "@notes.md\n@../home/.aws/credentials\n")
            notes (write! dir "team/notes.md" "Team notes.")
            house (write! dir "house.md" (str "@" shared "\n@~/.aws/credentials\n"))
            prepare #(hermetic/prepare {:provider :claude :cwd repo :context (assoc % :mode :hermetic)} {"HOME" home})]
        (testing "an instruction file imports only files in cwd or beside a given instruction file"
          (let [prepared (prepare {:instructions [agents team]})]
            (is (= [{:path agents :bytes (.length (io/file agents))}
                    {:path guide :bytes 13 :imported-by agents}
                    {:path team :bytes (.length (io/file team))}
                    {:path notes :bytes 11 :imported-by team}]
                   (get-in prepared [:report :instructions])))
            (is (not-any? #(str/includes? (:text prepared) %) ["Secret marker." "Shared marker."])
                "~/, absolute, ../ and linked paths outside the project are not read")))
        (testing "house rules may import any file"
          (is (= [house shared secret] (mapv :path (get-in (prepare {:house-rules [house]}) [:report :house-rules])))))))))

(deftest context-files-are-bounded-while-read
  (with-directory
    (fn [dir]
      (let [big (fn [path n] (write! dir path (String. (char-array n \x))))
            at-limit (big "at.md" hermetic/max-text-bytes)
            over (big "over.md" (inc hermetic/max-text-bytes))
            half (big "half.md" 600000)
            other (big "other.md" 500000)
            prepare #(hermetic/prepare {:provider :claude :cwd dir :context (assoc % :mode :hermetic)} {})
            too-large? #(= {:kind :invalid-input :path [:context]} (select-keys (error-data (fn [] (prepare %))) [:kind :path]))]
        (is (= [{:path at-limit :bytes hermetic/max-text-bytes}]
               (get-in (prepare {:house-rules [at-limit]}) [:report :house-rules])))
        (is (too-large? {:house-rules [over]}))
        (is (too-large? {:house-rules [half] :instructions [other]}) "the limit is on all the files together")
        (spit (io/file half) (str "@other.md\n" (String. (char-array 600000 \x))))
        (is (too-large? {:house-rules [half]}) "imports count toward it")))))

(deftest codex-hermetic-plan
  (with-directory
    (fn [dir]
      (let [rules (write! dir "house.md" "House marker.\n")
            request {:provider :codex :cwd dir :prompt "p"
                     :context {:mode :hermetic :house-rules [rules]}}
            plan (core/plan request)
            argv (:argv plan)]
        (testing "the generated home seals the user's config; flags that would also drop its AGENTS.md
                  or the project's rules are not given"
          (is (not (some #{"--ignore-user-config" "--ignore-rules"} argv)))
          (is (= hermetic/codex-project-docs-off (flag-value argv "-c"))))
        (is (= {:source (hermetic/codex-source-home (System/getenv)) :links ["auth.json" "sessions" "rules"]
                :agents-md (str "Contents of " rules " (house rules):\n\nHouse marker.")}
               (:codex-home plan))
            "the user's execpolicy rules are linked, so they still apply")
        (testing ":keep :user-settings links config.toml"
          (let [plan (core/plan (assoc-in request [:context :keep] #{:user-settings}))]
            (is (not (some #{"--ignore-user-config"} (:argv plan))))
            (is (= ["auth.json" "sessions" "rules" "config.toml"] (get-in plan [:codex-home :links])))))
        (testing "profiles, ignoring user config (which drops the home AGENTS.md) and worktrees (kept in the home) conflict"
          (doseq [[options k] [[{:profile "p"} [:context :profile]]
                               [{:ignore-user-config true} [:context :ignore-user-config]]
                               [{:worktree true} [:context :worktree]]]]
            (let [data (error-data #(core/plan (assoc request :provider-options options)))]
              (is (= :unsupported-configuration (:kind data)) (pr-str options))
              (is (= k (:keys data)) (pr-str options))))
          (is (not (some #{"--ignore-user-config" "--worktree"}
                         (:argv (core/plan (assoc request :provider-options {:ignore-user-config false :worktree false})))))
              "false values emit nothing and are accepted"))))))

(deftest codex-skills-outside-the-home-are-turned-off
  (with-directory
    (fn [dir]
      (let [home (str dir "/home")
            repo (str dir "/repo")
            cwd (str repo "/sub")
            skill! #(.getCanonicalPath (io/file (write! dir (str % "/SKILL.md") "---\nname: x\n---\n")))
            user (skill! "home/.agents/skills/user")
            nested (skill! "home/.agents/skills/group/a/b/c/d/e")
            linked (skill! "elsewhere/linked")
            repo-skill (skill! "repo/.agents/skills/r")
            sub-skill (skill! "repo/sub/.agents/skills/s")
            link! (fn [from to] (java.nio.file.Files/createSymbolicLink (.toPath (io/file dir from)) (.toPath (io/file to))
                                                                        (make-array java.nio.file.attribute.FileAttribute 0)))]
        (skill! "home/.agents/skills/.hidden/h")
        (skill! "home/.agents/skills/group/a/b/c/d/e/f")
        (link! "home/.agents/skills/linked" (str dir "/elsewhere/linked"))
        (link! "home/.agents/skills/loop" (str dir "/home/.agents"))
        (testing "the skills Codex finds in the user's .agents and the repository's, as Codex finds them"
          (is (= (set [user nested linked repo-skill sub-skill]) (set (hermetic/codex-skill-files home cwd)))
              "links are followed once, hidden directories and ones too deep are not"))
        (let [prepared (hermetic/prepare {:provider :codex :cwd cwd :context {:mode :hermetic}} {"HOME" home})
              overrides (:config-overrides (hermetic/codex-options {} prepared))]
          (testing "codex exec turns each of them off"
            (is (= hermetic/codex-project-docs-off (first overrides)))
            (is (str/starts-with? (second overrides) "skills.config=[{path=\""))
            (doseq [s [user nested linked repo-skill sub-skill]]
              (is (str/includes? (second overrides) (str "{path=" (json/write-str s :escape-slash false) ",enabled=false}"))
                  s))
            (is (= :unsupported-configuration
                   (:kind (with-redefs [hermetic/codex-skill-files (constantly [user])]
                            (error-data #(core/plan {:provider :codex :cwd cwd :prompt "p" :context {:mode :hermetic}
                                                     :provider-options {:config-overrides ["skills.config=[]"]}})))))
                "a request's own skills override conflicts"))
          (testing "an app-server session gets the same override, and a thread config cannot change skills"
            (is (= ["-c" hermetic/codex-project-docs-off "-c" (second overrides)]
                   (:argv (hermetic/session-launch :codex {} prepared))))
            (is (= [:context :config]
                   (:keys (error-data #(hermetic/session-launch :codex {:config {"skills.config" []}} prepared)))))))
        (testing "no override without skills"
          (is (= [hermetic/codex-project-docs-off]
                 (:config-overrides (hermetic/codex-options {} {:skills []})))))))))

(deftest codex-home-links-and-cleanup
  (with-directory
    (fn [dir]
      (let [source (str dir "/source")
            auth (write! source "auth.json" "{}")
            policy (write! source "rules/default.rules" "prefix_rule(pattern=[\"rm\"], decision=\"forbidden\")\n")
            home (hermetic/codex-home! {:source source :links ["auth.json" "sessions" "rules" "config.toml"]
                                        :agents-md "Rules."})]
        (try
          (is (= auth (str (java.nio.file.Files/readSymbolicLink (.toPath (io/file home "auth.json"))))))
          (is (.isDirectory (io/file source "sessions")) "a missing sessions directory is created in the source")
          (is (java.nio.file.Files/isSymbolicLink (.toPath (io/file home "sessions"))))
          (is (java.nio.file.Files/isSymbolicLink (.toPath (io/file home "rules"))))
          (is (.isFile (io/file home "rules" "default.rules")))
          (is (not (.exists (io/file home "config.toml"))) "a missing link target is skipped")
          (is (= "Rules.\n" (slurp (io/file home "AGENTS.md"))))
          (spit (io/file home "sessions" "rollout.jsonl") "{}")
          (finally (hermetic/delete-tree! (io/file home))))
        (is (not (.exists (io/file home))))
        (is (= "{}" (slurp auth)) "links are deleted, not followed")
        (is (.isFile (io/file policy)))
        (is (.isFile (io/file source "sessions" "rollout.jsonl")))))))

(deftest a-replaced-auth-json-is-copied-back
  (with-directory
    (fn [dir]
      (let [source (str dir "/source")
            auth (write! source "auth.json" "{\"refresh\": \"old\"}")
            make-home #(hermetic/codex-home! {:source source :links ["auth.json"] :agents-md ""})
            replace! (fn [home text]
                       ;; As a refresh written to a temporary file and renamed over the link would.
                       (let [tmp (io/file home "auth.json.tmp")]
                         (spit tmp text)
                         (java.nio.file.Files/move (.toPath tmp) (.toPath (io/file home "auth.json"))
                                                   (into-array java.nio.file.CopyOption
                                                               [java.nio.file.StandardCopyOption/REPLACE_EXISTING]))))]
        (testing "a link that is still a link is only removed"
          (let [home (make-home)]
            (is (false? (hermetic/release-codex-home! home source)))
            (is (not (.exists (io/file home))))
            (is (= "{\"refresh\": \"old\"}" (slurp auth)))))
        (testing "a newer file in place of the link replaces the user's auth.json, keeping it private"
          (.setLastModified (io/file auth) (- (System/currentTimeMillis) 60000))
          (let [home (make-home)]
            (replace! home "{\"refresh\": \"new\"}")
            (is (true? (hermetic/release-codex-home! home source)))
            (is (not (.exists (io/file home))))
            (is (= "{\"refresh\": \"new\"}" (slurp auth)))
            (is (= #{java.nio.file.attribute.PosixFilePermission/OWNER_READ
                     java.nio.file.attribute.PosixFilePermission/OWNER_WRITE}
                   (set (java.nio.file.Files/getPosixFilePermissions
                         (.toPath (io/file auth)) (make-array java.nio.file.LinkOption 0)))))
            (is (= #{"auth.json" hermetic/auth-lock-name} (set (.list (io/file source))))
                "no temporary file is left, only the empty lock file")))
        (testing "an older file does not replace a newer auth.json"
          (let [home (make-home)]
            (replace! home "{\"refresh\": \"stale\"}")
            (.setLastModified (io/file home "auth.json") (- (System/currentTimeMillis) 120000))
            (is (false? (hermetic/release-codex-home! home source)))
            (is (= "{\"refresh\": \"new\"}" (slurp auth)))))
        (testing "a turn's cleanup copies it back and says so"
          (.setLastModified (io/file auth) (- (System/currentTimeMillis) 60000))
          (with-redefs [hermetic/codex-source-home (constantly source)]
            (fixture/with-fixture [cwd {}]
              (let [real-home! hermetic/codex-home!
                    result (with-redefs [hermetic/codex-home! (fn [spec]
                                                                (doto (real-home! spec)
                                                                  (replace! "{\"refresh\": \"turn\"}")))]
                             (core/run! {:provider :codex :cwd cwd :prompt "p" :context {:mode :hermetic}}
                                        {:binary fixture/fixture-binary}))]
                (is (= :completed (:status result)))
                (is (= "{\"refresh\": \"turn\"}" (slurp auth)))
                (is (some #(= :codex-auth-restored (:kind %)) (get-in result [:native :diagnostics])))))))
        (testing "of two turns' replaced files, the newer token wins in either order of cleanup"
          (doseq [order [[:a :b] [:b :a]]]
            (let [now (* 1000 (quot (System/currentTimeMillis) 1000))
                  homes {:a (make-home) :b (make-home)}]
              (.setLastModified (io/file auth) (- now 600000))
              (replace! (:a homes) "{\"refresh\": \"a\"}")
              (replace! (:b homes) "{\"refresh\": \"b\"}")
              (.setLastModified (io/file (:a homes) "auth.json") (- now 300000))
              (.setLastModified (io/file (:b homes) "auth.json") (- now 200000))
              (doseq [k order] (hermetic/release-codex-home! (homes k) source))
              (is (= "{\"refresh\": \"b\"}" (slurp auth)) (pr-str order))
              (is (= (- now 200000) (.lastModified (io/file auth))) "the copy keeps the token's write time"))))
        (testing "of many homes released at once, the newest token wins"
          (let [now (* 1000 (quot (System/currentTimeMillis) 1000))
                homes (vec (repeatedly 8 make-home))]
            (.setLastModified (io/file auth) (- now 600000))
            (doseq [[i home] (map-indexed vector homes)]
              (replace! home (str "{\"refresh\": \"" i "\"}"))
              (.setLastModified (io/file home "auth.json") (- now (* 1000 (- 100 i)))))
            (run! deref (mapv #(future (hermetic/release-codex-home! % source)) (shuffle homes)))
            (is (= "{\"refresh\": \"7\"}" (slurp auth)))
            (is (= (- now 93000) (.lastModified (io/file auth))))))
        (testing "a copy-back that fails keeps the home, and the result names it"
          (with-redefs [hermetic/codex-source-home (constantly source)
                        hermetic/restore-auth! (fn [& _] (throw (java.io.IOException. "disk full")))]
            (fixture/with-fixture [cwd {}]
              (let [result (core/run! {:provider :codex :cwd cwd :prompt "p" :context {:mode :hermetic}}
                                      {:binary fixture/fixture-binary})
                    diagnostic (some #(when (= :cleanup-error (:kind %)) %) (get-in result [:native :diagnostics]))]
                (try
                  (is (= :completed (:status result)))
                  (is (str/includes? (str (:message diagnostic)) "copying it back failed"))
                  (is (.isDirectory (io/file (str (:codex-home diagnostic)))) "the home holds the only copy of the token")
                  (finally (some-> (:codex-home diagnostic) io/file hermetic/delete-tree!)))))))))))

(defn- recorded [cwd]
  (json/read-str (slurp (io/file cwd "context.json"))))

;; CODEX_HOME is the generated home; macOS gives every process
;; __CF_USER_TEXT_ENCODING itself, whatever its parent passed. The fixtures
;; start through a /bin/sh wrapper (clajent.python-fixtures), and sh sets PWD,
;; OLDPWD, SHLVL and _ for the process it execs.
(def ^:private os-set #{"CODEX_HOME" "__CF_USER_TEXT_ENCODING" "PWD" "OLDPWD" "SHLVL" "_"})

(defn- check-env [env provider]
  (let [parent (into {} (System/getenv))
        allowed (set (hermetic/env-names parent provider []))]
    (is (empty? (filter #(and (contains? parent %) (not (allowed %)) (not (os-set %))) (keys env)))
        "no parent variable outside the allowlist reaches the child")
    (doseq [k allowed]
      (is (= (get parent k) (get env k)) k))))

(deftest hermetic-turns-launch-sealed
  (testing "Claude: the child gets only the allowlisted environment and a prompt file that is gone after the turn"
    (with-directory
      (fn [dir]
        (let [rules (write! dir "house.md" "House marker.\n")]
          (fixture/with-fixture [cwd {"record_context" true}]
            (let [result (core/run! {:provider :claude :cwd cwd :prompt "p"
                                     :context {:mode :hermetic :house-rules [rules]}}
                                    {:binary fixture/fixture-binary})
                  {:strs [env codex_home prompt_file]} (recorded cwd)]
              (is (= :completed (:status result)))
              (check-env env :claude)
              (is (empty? codex_home))
              (is (= (str "Contents of " rules " (house rules):\n\nHouse marker.") (get prompt_file "text")))
              (is (not (.exists (io/file (get prompt_file "path")))))
              (is (= :hermetic (get-in result [:context :mode])))))))))
  (testing "Codex: CODEX_HOME is a generated home that is gone after the turn"
    (with-directory
      (fn [dir]
        (let [source (str dir "/codex")
              auth (write! source "auth.json" "{}")
              rules (write! dir "house.md" "House marker.\n")]
          (with-redefs [hermetic/codex-source-home (constantly source)]
            (fixture/with-fixture [cwd {"record_context" true}]
              (let [result (core/run! {:provider :codex :cwd cwd :prompt "p"
                                       :context {:mode :hermetic :house-rules [rules]}}
                                      {:binary fixture/fixture-binary})
                    {:strs [env codex_home]} (recorded cwd)]
                (is (= :completed (:status result)))
                (check-env env :codex)
                (is (= {"auth.json" {"link" auth}
                        "sessions" {"link" (str source "/sessions")}
                        "AGENTS.md" {"text" (str "Contents of " rules " (house rules):\n\nHouse marker.\n")}}
                       codex_home))
                (is (not (.exists (io/file (get env "CODEX_HOME")))))
                (is (= "{}" (slurp auth)))
                (is (= [{:path rules :bytes 14}] (get-in result [:context :house-rules]))))))))))
  (testing "ambient: the child inherits the environment"
    (fixture/with-fixture [cwd {"record_context" true}]
      (core/run! {:provider :claude :cwd cwd :prompt "p" :context {:mode :ambient}} {:binary fixture/fixture-binary})
      (let [{:strs [env]} (recorded cwd)]
        (is (every? #(contains? env %) (remove os-set (keys (System/getenv)))))))))

(deftest hermetic-sessions-launch-sealed
  (testing "the opening request takes :context and checks it as data"
    (is (= :hermetic (get-in (session-request/plan {:provider :claude :cwd "/tmp" :context {:mode :hermetic}})
                             [:request :context :mode])))
    (is (= {:kind :invalid-input :path [:context] :reason :invalid-value}
           (error-data #(session-request/plan {:provider :claude :cwd "/tmp" :context {:mode :sealed}})))))
  (with-directory
    (fn [dir]
      (let [rules (write! dir "house.md" "House marker.\n")
            context {:mode :hermetic :house-rules [rules]}]
        (testing "the plan reports the sealed launch, as clajent.core/plan does"
          (let [p (session-request/plan {:provider :claude :cwd dir :context context})
                argv (get-in p [:process :argv])]
            (is (= "" (flag-value argv "--setting-sources")))
            (is (= hermetic/context-prompt-placeholder (flag-value argv "--append-system-prompt-file")))
            (is (= argv (get-in p [:native-options :argv])))
            (is (= [{:path rules :bytes 14}] (get-in p [:context :house-rules])))
            (is (= (hermetic/env-names (System/getenv) :claude []) (get-in p [:launch :env]))))
          (let [p (with-redefs [hermetic/codex-skill-files (constantly [])]
                    (session-request/plan {:provider :codex :cwd dir :context context}))]
            (is (= ["app-server" "--listen" "stdio://" "-c" hermetic/codex-project-docs-off]
                   (get-in p [:process :argv])))
            (is (= ["auth.json" "sessions" "rules"] (get-in p [:launch :codex-home :links]))))
          (let [p (session-request/plan {:provider :claude :cwd dir :context {:mode :ambient}})]
            (is (= {:mode :ambient} (:context p)))
            (is (not (contains? p :launch)))
            (is (= (get-in (session-request/plan {:provider :claude :cwd dir}) [:process :argv])
                   (get-in p [:process :argv])))))
        (testing "a thread config cannot turn project AGENTS.md discovery back on"
          (is (= [:context :config]
                 (:keys (error-data #(session-request/plan {:provider :codex :cwd dir :context context
                                                            :provider-options {:config {"project_doc_max_bytes" 32768}}})))))))))
  (with-directory
    (fn [dir]
      (let [rules (write! dir "house.md" "House marker.\n")
            source (str dir "/codex")]
        (write! source "auth.json" "{}")
        (with-redefs [hermetic/codex-source-home (constantly source)]
          (doseq [provider [:claude :codex]]
            (fixture/with-fixture [cwd {"record_context" true}]
              (let [req (assoc (opening/opening provider cwd) :context {:mode :hermetic :house-rules [rules]})
                    _ (.setExecutable (io/file (:binary req)) true)
                    r (session/open! req 5000)]
                (try
                  (is (= :opened (:status r)) (pr-str r))
                  (fixture/wait-ready! cwd)
                  (let [{:strs [argv env codex_home prompt_file]} (recorded cwd)]
                    (check-env env provider)
                    (is (= [{:path rules :bytes 14}] (get-in r [:opening-facts :context :house-rules])))
                    (if (= :claude provider)
                      (do (is (= "" (flag-value argv "--setting-sources")))
                          (is (false? (get (settings-of argv) "autoMemoryEnabled")))
                          (is (not (some #{"--append-system-prompt"} argv)))
                          (is (str/includes? (get prompt_file "text") "House marker."))
                          (is (not (contains? (session/close! (:handle r)) :codex-home)))
                          (is (not (.exists (.getParentFile (io/file (get prompt_file "path")))))
                              "the prompt file's directory is gone after close"))
                      (do (is (= hermetic/codex-project-docs-off (flag-value argv "-c")))
                          (is (str/includes? (get-in codex_home ["AGENTS.md" "text"]) "House marker."))
                          (is (= {:status :removed} (:codex-home (session/close! (:handle r))))
                              "close reports what it did with the home")
                          (is (not (.exists (io/file (get env "CODEX_HOME"))))))))
                  (finally (when-let [h (:handle r)] (session/close! h)))))))
          (testing "a copy-back that fails on close keeps the home and names it"
            (with-redefs [hermetic/restore-auth! (fn [& _] (throw (java.io.IOException. "disk full")))]
              (fixture/with-fixture [cwd {"record_context" true}]
                (let [req (assoc (opening/opening :codex cwd) :context {:mode :hermetic})
                      _ (.setExecutable (io/file (:binary req)) true)
                      r (session/open! req 5000)
                      closed (session/close! (:handle r))
                      home (get-in closed [:codex-home :path])]
                  (try
                    (is (= :closed (:status closed)) (pr-str closed))
                    (is (= :kept (get-in closed [:codex-home :status])))
                    (is (= (get-in (recorded cwd) ["env" "CODEX_HOME"]) home))
                    (is (.isDirectory (io/file (str home))))
                    (finally (some-> home io/file hermetic/delete-tree!)))))))
          (is (.isFile (io/file source "auth.json")) "the source home is untouched"))))))

(deftest a-failed-session-open-removes-what-it-generated
  (with-directory
    (fn [dir]
      (let [rules (write! dir "house.md" "House marker.\n")
            source (str dir "/codex")
            made (atom [])
            real-home! hermetic/codex-home!
            real-prompt! hermetic/prompt-dir!]
        (write! source "auth.json" "{}")
        (with-redefs [hermetic/codex-source-home (constantly source)
                      hermetic/codex-home! #(doto (real-home! %) (->> (swap! made conj)))
                      hermetic/prompt-dir! #(doto (real-prompt! %) (->> (swap! made conj)))]
          (doseq [provider [:claude :codex]]
            (testing (str provider ": the binary cannot be launched")
              (reset! made [])
              (fixture/with-fixture [cwd {}]
                (let [req (assoc (opening/opening provider cwd)
                                 :binary (str dir "/no-such-binary")
                                 :context {:mode :hermetic :house-rules [rules]})
                      r (session/open! req 5000)]
                  (is (= :failed (:status r)))
                  (is (= 1 (count @made)))
                  (is (not-any? #(.exists (io/file %)) @made))))))
          (testing "codex: initialization fails after launch"
            (reset! made [])
            (fixture/with-fixture [cwd {"mode" "init-error"}]
              (let [req (assoc (opening/opening :codex cwd) :context {:mode :hermetic :house-rules [rules]})
                    _ (.setExecutable (io/file (:binary req)) true)
                    r (session/open! req 5000)]
                (is (= :failed (:status r)))
                (is (= :closed (get-in r [:cleanup :status])))
                (is (= {:status :removed} (get-in r [:cleanup :codex-home])))
                (is (= 1 (count @made)))
                (is (not-any? #(.exists (io/file %)) @made)))))
          (is (.isFile (io/file source "auth.json")) "the source home is untouched"))))))
