(ns clajent.turn-hooks-test
  (:require [clajent.cli.config :as config]
            [clajent.cli.hook :as hook]
            [clajent.cli.hooks :as hooks]
            [clajent.cli.recipes]
            [clajent.cli.skills :as skills]
            [clajent.cli.turn :as turn]
            [clajent.core]
            [clajent.gh]
            [clajent.git]
            [clajent.python-fixtures :as python]
            [clajent.tools-test-support :refer [with-directory write! error-data]]
            [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(def fixture-binary (python/fixture "provider.py"))

(defn- parse [text] (some-> text json/read-str))

(deftest deny-writes-handler
  (doseq [tool ["Write" "Edit" "MultiEdit" "NotebookEdit" "apply_patch"]]
    (is (:deny (hook/deny-writes {:tool-name tool :tool-input {}})) tool))
  (doseq [command ["rm -rf build" "echo x > out.txt" "cat a >> b" "sed -i s/a/b/ f" "git commit -m x"
                   "git checkout main" "mkdir d" "ls && touch f" "cp a b"]]
    (is (:deny (hook/deny-writes {:tool-name "Bash" :tool-input {:command command}})) command))
  (doseq [command ["git status" "git diff main" "grep -rn foo ." "ls 2>&1" "rg x > /dev/null" "sed -n 1p f"
                   "echo a -> b" "bb test"]]
    (is (nil? (hook/deny-writes {:tool-name "Bash" :tool-input {:command command}})) command))
  (is (nil? (hook/deny-writes {:tool-name "Read" :tool-input {:file-path "x"}})))
  (testing "a deny becomes PreToolUse permissionDecision deny"
    (is (= {"hookEventName" "PreToolUse" "permissionDecision" "deny"
            "permissionDecisionReason" "cj: this turn is read-only; Edit is not allowed."}
           (get (parse (hook/run (json/write-str {"hook_event_name" "PreToolUse" "tool_name" "Edit"
                                                  "tool_input" {"file_path" "x"}})
                                 ["--turn" "deny-writes"]))
                "hookSpecificOutput")))))

(deftest turn-mode-runs-one-handler-and-logs
  (with-directory
    (fn [dir]
      (let [log (str dir "/log.edn")
            run #(hook/run (json/write-str %) ["--turn" %2 "--log" log])]
        (testing "--turn ignores config hooks and built-ins for other events"
          (write! dir ".cj/cj.edn" "{:hooks {:pre-tool-use [no.such/handler]}}")
          (is (nil? (run {"hook_event_name" "PreToolUse" "cwd" (str dir) "tool_name" "Read"} "deny-writes"))))
        (run {"hook_event_name" "PreToolUse" "cwd" (str dir) "tool_name" "Write"} "deny-writes")
        (run {"hook_event_name" "Stop" "cwd" (str dir) "stop_hook_active" true} "stop-gate")
        (is (= [{:handler :deny-writes :event "PreToolUse" :decision {} :tool "Read"}
                {:handler :deny-writes :event "PreToolUse" :tool "Write"
                 :decision {:deny "cj: this turn is read-only; Write is not allowed."}}
                {:handler :stop-gate :event "Stop" :stop-hook-active true :decision {}}]
               (hooks/read-log log)))
        (testing "bad arguments are a message, never an error"
          (is (str/includes? (get (parse (hook/run "{}" ["--turn" "nope"])) "systemMessage") "--turn needs one of"))
          (is (str/includes? (get (parse (hook/run "{}" ["--bogus"])) "systemMessage") "unknown argument")))))))

(deftest plugin-hook-skips-built-ins-a-turn-owns
  (is (= #{`hook/stop-gate} (hook/turn-owned "stop-gate")))
  (is (= #{} (hook/turn-owned nil)))
  (is (= [] (hook/handlers {} :stop #{`hook/stop-gate})))
  (is (= [`hook/stop-gate] (hook/handlers {} :stop))))

(deftest claude-request-options
  (let [{:keys [provider-options hooks]}
        (hooks/attach :claude {:max-turns 5 :settings {"env" {"A" "1"}}} [:stop-gate :deny-writes]
                      {:cj "/opt/cj" :log "/tmp/it's.edn"})
        settings (:settings provider-options)]
    (is (= :attached hooks))
    (is (true? (:include-hook-events provider-options)))
    (is (= 5 (:max-turns provider-options)))
    (is (= {"A" "1" "CJ_TURN_HOOKS" "stop-gate,deny-writes"} (get settings "env")) "existing env is kept")
    (is (= [{"hooks" [{"type" "command" "command" "'/opt/cj' hook --turn stop-gate --log '/tmp/it'\\''s.edn'"
                       "timeout" hook/default-stop-timeout-s}]}]
           (get-in settings ["hooks" "Stop"])))
    (let [[group] (get-in settings ["hooks" "PreToolUse"])]
      (doseq [tool ["Write" "Edit" "MultiEdit" "NotebookEdit" "apply_patch" "Bash"]]
        (is (re-matches (re-pattern (get group "matcher")) tool) tool))
      (is (str/includes? (get-in group ["hooks" 0 "command"]) "hook --turn deny-writes")))
    (testing "the settings encode as Claude --settings JSON"
      (let [argv (:argv (clajent.core/plan {:provider :claude :cwd (System/getProperty "user.dir") :prompt "p"
                                            :provider-options provider-options}))
            settings-json (second (drop-while #(not= "--settings" %) argv))]
        (is (some #{"--include-hook-events"} argv))
        (is (= settings (json/read-str settings-json))))))
  (testing "Codex and empty handler lists leave options unchanged"
    (is (= {:provider-options {:sandbox "read-only"} :hooks :unsupported}
           (hooks/attach :codex {:sandbox "read-only"} [:deny-writes] {:log "/tmp/x"})))
    (is (= {:provider-options {:a 1} :hooks :off} (hooks/attach :claude {:a 1} [] {:log "/tmp/x"}))))
  (is (= :invalid-input (:kind (error-data #(hooks/attach :claude {} [:nope] {:log "/tmp/x"})))))
  (is (= :skipped (:hooks (hooks/attach :claude {:settings "/a.json"} [:stop-gate] {:log "/tmp/x"})))))

(deftest report-from-log-entries
  (let [entries [{:handler :stop-gate :event "Stop" :stop-hook-active false :decision {:block "fix tests"}}
                 {:handler :stop-gate :event "Stop" :stop-hook-active true :decision {}}
                 {:handler :stop-gate :event "Stop" :stop-hook-active false :decision {}}]]
    (is (= {:gate {:ran 2 :blocked 1 :last {}}} (hooks/report [:stop-gate] entries [])))
    (is (= {:gate {:ran 1 :blocked 1 :last {:blocked? true :reason "fix tests"}}}
           (hooks/report [:stop-gate] (take 1 entries) [])))
    (is (= {:gate {:ran 0 :blocked 0 :last nil}} (hooks/report [:stop-gate] [] []))))
  (is (= {:denied {:count 1 :last {:denied? true :reason "no" :tool "Edit"}}}
         (hooks/report [:deny-writes] [{:handler :deny-writes :tool "Read" :decision {}}
                                       {:handler :deny-writes :tool "Edit" :decision {:deny "no"}}] []))))

(deftest synthetic-run-reports-hook-events
  (with-directory
    (fn [dir]
      (.setExecutable (io/file fixture-binary) true)
      (let [extra [{"type" "system" "subtype" "hook_started" "session_id" "synthetic-session"
                    "hook_id" "h1" "hook_name" "Stop" "hook_event" "Stop"}
                   {"type" "system" "subtype" "hook_response" "session_id" "synthetic-session"
                    "hook_id" "h1" "hook_name" "Stop" "hook_event" "Stop" "outcome" "success" "exit_code" 0
                    "stdout" (json/write-str {"decision" "block" "reason" "cj stop gate: failed"})}]]
        (spit (io/file dir "fixture.json") (json/write-str {"extra_events" extra}))
        (let [[result report] (hooks/run! {:provider :claude :cwd (str dir) :prompt "p"
                                           :provider-options {:max-turns 3}}
                                          [:stop-gate] {:binary fixture-binary})
              argv (get (json/read-str (slurp (io/file dir "seen.json"))) "argv")]
          (is (= :completed (:status result)))
          (is (some #{"--include-hook-events"} argv))
          (is (some #(str/includes? % "hook --turn stop-gate") argv))
          (is (= :attached (:hooks report)))
          (is (= {:ran 0 :blocked 0 :last nil} (:gate report)) "the double runs no hook commands")
          (is (= [{:phase :started :event "Stop" :name "Stop"}
                  {:phase :response :event "Stop" :name "Stop" :outcome "success" :exit-code 0 :decision "block"}]
                 (:hook-events report))))
        (testing "Codex runs without hooks"
          (let [[result report] (hooks/run! {:provider :codex :cwd (str dir) :prompt "p"}
                                            [:stop-gate] {:binary fixture-binary})]
            (is (= :completed (:status result)))
            (is (= {:hooks :unsupported} report))
            (is (not (str/includes? (str (get (json/read-str (slurp (io/file dir "seen.json"))) "argv")) "hook")))))))))

(defn- in-repo [dir f]
  (let [g #(apply clajent.git/git dir "-c" "user.email=t@example.invalid" "-c" "user.name=T"
                  "-c" "commit.gpgSign=false" "-c" "core.hooksPath=/dev/null" %&)
        user-dir (System/getProperty "user.dir")]
    (g "init" "-q" "--initial-branch=main")
    (write! dir "a.txt" "a")
    (g "add" ".")
    (g "commit" "-q" "-m" "init")
    (try
      (System/setProperty "user.dir" (str dir))
      (with-redefs [skills/config-dir (constantly (io/file dir "no-user"))]
        (f))
      (finally (System/setProperty "user.dir" user-dir)))))

(deftest work-issue-attaches-the-gate
  (load-file (str (skills/source-root) "/recipes/work-issue.clj"))
  (let [main (ns-resolve 'cj.recipes.work-issue '-main)
        gate-handlers turn/gate-handlers
        run (fn [dir opts]
              (let [seen (atom nil)
                    result (with-redefs [clajent.gh/issue-view (fn [n _] {"number" n "title" "Fix it" "body" "B"})
                                         clajent.core/run! (fn [request & _] (reset! seen request)
                                                             {:status :completed :text "done"})]
                             (main (merge {:issue 7} opts)))]
                [@seen result]))]
    (testing "without :stop config there is no gate"
      (with-directory
        (fn [dir]
          (in-repo dir
                   #(let [[request result] (run dir {:provider :claude})]
                      (is (nil? (gate-handlers (str dir) false)))
                      (is (not (contains? (get-in request [:provider-options :settings]) "hooks")))
                      (is (= :off (:hooks result)))
                      (is (= :off (:gate result))))))))
    (testing "with :stop config the Claude turn gets the Stop gate unless --no-gate"
      (with-directory
        (fn [dir]
          (write! dir ".cj/cj.edn" "{:stop {:recipe check}}")
          (in-repo dir
                   #(do
                      (is (= [:stop-gate] (gate-handlers (str dir) false)))
                      (let [[request result] (run dir {:provider :claude})
                            settings (get-in request [:provider-options :settings])]
                        (is (str/includes? (get-in settings ["hooks" "Stop" 0 "hooks" 0 "command"]) "hook --turn stop-gate"))
                        (is (= "1" (get-in settings ["env" "CLAUDE_CODE_DISABLE_BACKGROUND_TASKS"])))
                        (is (= "stop-gate" (get-in settings ["env" "CJ_TURN_HOOKS"])))
                        (is (true? (get-in request [:provider-options :include-hook-events])))
                        (is (= :attached (:hooks result)))
                        (is (= {:ran 0 :blocked 0 :last nil} (:gate result))))
                      (clajent.git/git (str dir) "switch" "-q" "main")
                      (let [[request result] (run dir {:provider :claude :no-gate true :branch "b2"})]
                        (is (not (contains? (get-in request [:provider-options :settings]) "hooks")))
                        (is (= :off (:gate result))))
                      (clajent.git/git (str dir) "switch" "-q" "main")
                      (let [[request result] (run dir {:provider :codex :branch "b3"})]
                        (is (= {:sandbox "workspace-write" :approval-policy "never" :ignore-user-config true}
                               (:provider-options request)))
                        (is (= :unsupported (:hooks result)))
                        (is (= :unsupported (:gate result)))))))))))

(deftest work-issue-leaves-out-user-settings
  (load-file (str (skills/source-root) "/recipes/work-issue.clj"))
  (let [main (ns-resolve 'cj.recipes.work-issue '-main)
        run (fn [opts]
              (let [seen (atom nil)
                    result (with-redefs [clajent.gh/issue-view (fn [n _] {"number" n "title" "Fix it" "body" "B"})
                                         clajent.core/run! (fn [request & _] (reset! seen request)
                                                             {:status :completed :text "done"})]
                             (main (merge {:issue 7} opts)))]
                (clajent.git/git (System/getProperty "user.dir") "switch" "-q" "main")
                [@seen result]))]
    (with-directory
      (fn [dir]
        (in-repo dir
                 #(do
                    (testing "by default Claude loads only project and local settings"
                      (let [[request result] (run {:provider :claude :branch "b1"})
                            argv (:argv (clajent.core/plan request))]
                        (is (= ["project" "local"] (get-in request [:provider-options :setting-sources])))
                        (is (= "project,local" (second (drop-while (fn [a] (not= "--setting-sources" a)) argv))))
                        (is (false? (:user-settings result)))
                        (is (= ["project" "local"] (:settings-sources result)))))
                    (testing "--user-settings adds the user source"
                      (let [[request result] (run {:provider :claude :branch "b2" :user-settings true})]
                        (is (= ["user" "project" "local"] (get-in request [:provider-options :setting-sources])))
                        (is (true? (:user-settings result)))
                        (is (= ["user" "project" "local"] (:settings-sources result)))))
                    (testing "Codex ignores the user config unless opted in"
                      (let [[request result] (run {:provider :codex :branch "b3"})]
                        (is (true? (get-in request [:provider-options :ignore-user-config])))
                        (is (some #{"--ignore-user-config"} (:argv (clajent.core/plan request))))
                        (is (false? (:user-settings result)))
                        (is (not (contains? result :settings-sources))))
                      (let [[request result] (run {:provider :codex :branch "b4" :user-settings true})]
                        (is (not (contains? (:provider-options request) :ignore-user-config)))
                        (is (true? (:user-settings result)))))
                    (testing "a project's cj.edn cannot opt in"
                      (write! dir ".cj/cj.edn" "{:recipes {work-issue {:user-settings true}}}")
                      (clajent.git/git (str dir) "add" ".cj")
                      (clajent.git/git (str dir) "-c" "user.email=t@example.invalid" "-c" "user.name=T"
                                       "-c" "commit.gpgSign=false" "commit" "-q" "-m" "cfg")
                      (let [[request result] (run {:provider :claude :branch "b5"})]
                        (is (= ["project" "local"] (get-in request [:provider-options :setting-sources])))
                        (is (false? (:user-settings result)))))
                    (testing ":recipes work-issue {:user-settings true} in the user's cj.edn opts in"
                      (write! dir "no-user/cj.edn" "{:recipes {work-issue {:user-settings true}}}")
                      (clajent.git/git (str dir) "add" "no-user")
                      (clajent.git/git (str dir) "-c" "user.email=t@example.invalid" "-c" "user.name=T"
                                       "-c" "commit.gpgSign=false" "commit" "-q" "-m" "user cfg")
                      (let [[request result] (run {:provider :claude :branch "b6"})]
                        (is (= ["user" "project" "local"] (get-in request [:provider-options :setting-sources])))
                        (is (true? (:user-settings result)))))))))))

(deftest review-pr-attaches-the-read-only-guard
  (load-file (str (skills/source-root) "/recipes/review-pr.clj"))
  (let [main (ns-resolve 'cj.recipes.review-pr '-main)]
    (doseq [provider [:claude :codex]]
      (let [seen (atom nil)
            result (with-redefs [config/tier (fn [tier opts] {:provider (:provider opts) :tier tier})
                                 config/user-file (constantly (io/file "/nonexistent/cj.edn"))
                                 clajent.gh/pr-view (fn [_ _] {"title" "T" "headRefName" "h" "baseRefName" "main" "body" ""})
                                 clajent.gh/run (fn [_ _] {:out "diff --git a/x b/x\n+y\n"})
                                 clajent.gh/pr-checks (fn [_ _] {:state :none :counts {}})
                                 clajent.core/run! (fn [request & _] (reset! seen request) {:status :completed :data {}})]
                     (main {:pr 1 :provider provider}))
            options (:provider-options @seen)]
        (if (= :claude provider)
          (do (is (= :attached (:hooks result)))
              (is (= ["project" "local"] (:setting-sources options)))
              (is (= ["project" "local"] (:settings-sources result)))
              (is (= {:count 0 :last nil} (:denied result)))
              (is (= ["Read" "Grep" "Glob"] (:tools options)))
              (is (str/includes? (get-in options [:settings "hooks" "PreToolUse" 0 "hooks" 0 "command"])
                                 "hook --turn deny-writes")))
          (do (is (= :unsupported (:hooks result)))
              (is (= {:sandbox "read-only" :approval-policy "never" :ignore-user-config true} options))))
        (is (false? (:user-settings result)))
        (testing "instructions: this checkout's AGENTS.md for Claude, none for Codex"
          (if (= :claude provider)
            (do (is (= [(.getAbsolutePath (io/file (System/getProperty "user.dir") "AGENTS.md"))] (:instructions result)))
                (is (= (first (:instructions result)) (:append-system-prompt-file options))))
            (do (is (= [] (:instructions result)))
                (is (not (contains? options :append-system-prompt-file))))))))
    (testing "--user-settings loads the user's setup"
      (doseq [[provider expected] [[:claude ["user" "project" "local"]] [:codex nil]]]
        (let [seen (atom nil)
              result (with-redefs [config/tier (fn [tier opts] {:provider (:provider opts) :tier tier})
                                   config/load-config (constantly {})
                                   clajent.gh/pr-view (fn [_ _] {"title" "T" "headRefName" "h" "baseRefName" "main" "body" ""})
                                   clajent.gh/run (fn [_ _] {:out "diff --git a/x b/x\n+y\n"})
                                   clajent.gh/pr-checks (fn [_ _] {:state :none :counts {}})
                                   clajent.core/run! (fn [request & _] (reset! seen request) {:status :completed :data {}})]
                       (main {:pr 1 :provider provider :user-settings true}))
              options (:provider-options @seen)]
          (is (= expected (:setting-sources options)) provider)
          (is (not (contains? options :ignore-user-config)) provider)
          (is (true? (:user-settings result)) provider))))))

(deftest attach-keeps-existing-settings
  (testing "existing hook groups for the same event are kept alongside the turn's"
    (let [existing {"hooks" {"Stop" [{"hooks" [{"type" "command" "command" "mine"}]}]
                             "PreToolUse" [{"matcher" "Bash" "hooks" [{"type" "command" "command" "theirs"}]}]}
                    "env" {"KEEP" "1"}
                    "model" "x"}
          {:keys [provider-options hooks]} (hooks/attach :claude {:settings existing} [:stop-gate]
                                                         {:cj "cj" :log "/tmp/l" :timeouts {:stop-gate 900}})
          settings (:settings provider-options)]
      (is (= :attached hooks))
      (is (= ["mine" "'cj' hook --turn stop-gate --log '/tmp/l'"]
             (mapv #(get-in % ["hooks" 0 "command"]) (get-in settings ["hooks" "Stop"]))))
      (is (= 900 (get-in settings ["hooks" "Stop" 1 "hooks" 0 "timeout"])))
      (is (= "theirs" (get-in settings ["hooks" "PreToolUse" 0 "hooks" 0 "command"])))
      (is (= {"KEEP" "1" "CJ_TURN_HOOKS" "stop-gate"} (get settings "env")))
      (is (= "x" (get settings "model")))))
  (testing "settings given as a path or JSON text skip the turn hooks rather than fail"
    (let [r (hooks/attach :claude {:settings "/path/settings.json"} [:deny-writes] {:log "/tmp/l"})]
      (is (= :skipped (:hooks r)))
      (is (= {:settings "/path/settings.json"} (:provider-options r)))
      (is (string? (:reason r)))))
  (testing "Codex reports :unsupported with or without handlers"
    (is (= :unsupported (:hooks (hooks/attach :codex {} [] {:log "/tmp/l"}))))
    (is (= :unsupported (:hooks (hooks/attach :codex {} [:stop-gate] {:log "/tmp/l"}))))))

(deftest deny-writes-catches-numbered-and-combined-redirects
  (doseq [c ["ls 2> out.txt" "cmd 1>file" "cmd &> log" "echo a > b" "cat x >> y"]]
    (is (hook/writing-command? c) c))
  (doseq [c ["cmd 2>&1" "cmd >/dev/null" "cmd 2>/dev/null" "git log --format=\"%h -> %s\"" "grep -n x f"]]
    (is (not (hook/writing-command? c)) c)))

(deftest run-cleans-up-its-log-when-attach-fails
  ;; A directory of its own: other suites running on the machine create
  ;; cj-turn-hooks files in the shared system temp directory.
  (with-directory
    (fn [dir]
      (is (= :invalid-input (:kind (error-data #(hooks/run! {:provider :claude :cwd "/" :prompt "x"} [:no-such-handler]
                                                            {} {:log-dir dir})))))
      (is (empty? (.list (io/file dir)))))))

(deftest user-settings-flag-reaches-main
  (doseq [recipe ["review-pr" "work-issue"]]
    (let [form (skills/ns-form (io/file (skills/source-root) "recipes" (str recipe ".clj")))
          specs (clajent.cli.recipes/arg-specs (skills/ns-attrs form) recipe)
          positional (if (= recipe "review-pr") "42" "7")]
      (is (true? (:user-settings (clajent.cli.recipes/parse-args specs [positional "--user-settings"])))
          recipe)
      (is (nil? (:user-settings (clajent.cli.recipes/parse-args specs [positional]))) recipe))))
