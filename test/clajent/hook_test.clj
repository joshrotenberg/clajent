(ns clajent.hook-test
  (:require [clajent.cli.hook :as hook]
            [clajent.cli.init :as init]
            [clajent.cli.skills :as skills]
            [clajent.tools-test-support :refer [with-directory write!]]
            [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.java.shell :as shell]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn context-a [_] {:context "a" :message "m1"})
(defn context-b [_] {:context "b"})
(defn block-first [_] {:block "first"})
(defn block-second [_] {:block "second" :message "m2"})
(defn throws [_] (throw (ex-info "boom" {})))
(defn not-a-map [_] 42)

(defn- with-user-config
  "Run f with the user config dir at dir/user, holding a cj.edn unless missing?."
  [dir missing? f]
  (when-not missing? (write! dir "user/cj.edn" "{}"))
  (with-redefs [skills/config-dir (constantly (io/file dir "user"))]
    (f)))

(defn- parse [text] (some-> text json/read-str))

(deftest maps-names-and-events
  (is (= :session-start (hook/event-key "SessionStart")))
  (is (= :subagent-start (hook/event-key "SubagentStart")))
  (is (= :stop (hook/event-key "Stop")))
  (is (= {:hook-event-name "Stop" :stop-hook-active true :tool-input {:file-path "x"}}
         (hook/read-event "{\"hook_event_name\":\"Stop\",\"stop_hook_active\":true,\"tool_input\":{\"file_path\":\"x\"}}"))))

(deftest decisions-become-shared-fields
  (is (nil? (hook/output "Stop" {})))
  (is (= {"hookSpecificOutput" {"hookEventName" "SessionStart" "additionalContext" "c"}}
         (hook/output "SessionStart" {:context "c"})))
  (is (= {"hookSpecificOutput" {"hookEventName" "SubagentStart" "additionalContext" "c"}}
         (hook/output "SubagentStart" {:context "c"})))
  (is (nil? (hook/output "Stop" {:context "c"})) "Stop takes no additionalContext")
  (is (= {"decision" "block" "reason" "r" "systemMessage" "m"}
         (hook/output "Stop" {:block "r" :message "m"})))
  (is (= {"continue" false} (hook/output "Stop" {:continue false}))))

(deftest dispatches-configured-handlers
  (with-directory
    (fn [dir]
      (with-user-config dir false
        (fn []
          (let [event {:hook-event-name "Stop" :cwd dir}
                cfg {:hooks {:stop '[clajent.hook-test/context-a clajent.hook-test/block-first
                                     clajent.hook-test/block-second]}
                     :stop-ignored true}]
            (testing "messages join in order and the first block wins"
              (is (= {"decision" "block" "reason" "first" "systemMessage" "m1\nm2"}
                     (hook/handle event cfg))))
            (testing "contexts join on events that take them"
              (is (= "a\n\nb"
                     (get-in (hook/handle {:hook-event-name "UserPromptSubmit" :cwd dir}
                                          {:hooks {:user-prompt-submit '[clajent.hook-test/context-a
                                                                         clajent.hook-test/context-b]}})
                             ["hookSpecificOutput" "additionalContext"]))))
            (testing "an event without handlers prints nothing"
              (is (nil? (hook/handle {:hook-event-name "PostToolUse" :cwd dir} {}))))))))))

(deftest errors-become-messages
  (with-directory
    (fn [dir]
      (with-user-config dir false
        (fn []
          (let [run (fn [cfg] (hook/handle {:hook-event-name "Stop" :cwd dir} cfg))]
            (is (= {"systemMessage" "cj hook: clajent.hook-test/throws failed: boom"}
                   (run {:hooks {:stop '[clajent.hook-test/throws]}})))
            (is (str/includes? (get (run {:hooks {:stop '[clajent.hook-test/not-a-map]}}) "systemMessage")
                               "clajent.hook-test/not-a-map failed: returned 42"))
            (is (str/includes? (get (run {:hooks {:stop '[no.such.ns/handler]}}) "systemMessage")
                               "no.such.ns/handler failed"))
            (testing "a throwing handler does not stop the others"
              (is (= "first" (get (run {:hooks {:stop '[clajent.hook-test/throws clajent.hook-test/block-first]}})
                                  "reason"))))
            (testing "a config that does not parse is a message, not an exit"
              (write! dir ".cj/cj.edn" "{:hooks")
              (let [out (parse (hook/run (json/write-str {"hook_event_name" "Stop" "cwd" dir})))]
                (is (str/starts-with? (get out "systemMessage") "cj hook: config: Invalid EDN"))
                (is (not (contains? out "decision")))))
            (testing "invalid stdin is a message"
              (is (str/starts-with? (get (parse (hook/run "not json")) "systemMessage")
                                    "cj hook: could not read the event"))
              (is (str/starts-with? (get (parse (hook/run "[1]")) "systemMessage")
                                    "cj hook: could not read the event")))))))))

(deftest the-command-exits-zero
  (let [r (shell/sh "bin/cj" "hook" :in "not json")]
    (is (zero? (:exit r)))
    (is (str/includes? (get (parse (:out r)) "systemMessage") "could not read the event"))))

(deftest brief
  (with-directory
    (fn [dir]
      (testing "silent outside a project with no warnings"
        (with-user-config dir false
          #(is (nil? (hook/brief {:hook-event-name "SessionStart" :cwd dir})))))
      (testing "a missing user config is a warning even outside a project"
        (with-user-config (str dir "/none") true
          #(is (str/includes? (:context (hook/brief {:cwd dir})) "cj config init"))))
      (write! dir "work/.cj/recipes/gate.clj" "(ns t.gate \"Gate.\")")
      (write! dir "work/.cj/skills/house/SKILL.md" "---\nname: house\ndescription: d\n---\n")
      (write! dir "work/.cj/src/misplaced.clj" "(ns misplaced)")
      (write! dir "work/.cj/src/project/uses.clj" "(ns project.uses (:require [user.mine]))")
      (write! dir "user/recipes/mine.clj" "(ns u.mine \"Mine.\")")
      (with-user-config dir false
        (fn []
          (let [text (:context (hook/brief {:cwd (str dir "/work")}))]
            (is (str/starts-with? text "cj is available"))
            (is (str/includes? text "Project recipes: gate"))
            (is (str/includes? text "Project skills: house"))
            (is (str/includes? text "User recipes: mine"))
            (is (str/includes? text ":wrong-prefix"))
            (is (str/includes? text ":project-requires-user"))
            (is (not (str/includes? text "cj config init"))))
          (testing "the brief is at most brief-limit characters"
            (doseq [i (range 200)]
              (write! dir (str "work/.cj/recipes/a-long-recipe-name-" i ".clj") "(ns t.x)"))
            (let [text (:context (hook/brief {:cwd (str dir "/work")}))]
              (is (= hook/brief-limit (count text)))
              (is (str/ends-with? text "..."))))
          (testing "SessionStart output carries it as additionalContext"
            (is (str/starts-with? (get-in (hook/handle {:hook-event-name "SessionStart" :cwd (str dir "/work")} {})
                                          ["hookSpecificOutput" "additionalContext"])
                                  "cj is available"))))))))

(defn- git! [dir & args] (apply shell/sh "git" (concat args [:dir dir])))

(defn- gate-project!
  "A git work tree at dir/name with one recipe whose body is body and a :stop config."
  [dir project-name stop body]
  (let [root (str dir "/" project-name)
        ns-name (str "t.gate-" project-name)]
    (write! root ".cj/recipes/gate.clj" (str "(ns " ns-name " \"Gate.\")\n(defn -main [& args] " body ")"))
    (write! root ".cj/cj.edn" (pr-str {:stop stop}))
    (git! root "init" "-q")
    (git! root "add" ".")
    (git! root "-c" "user.name=t" "-c" "user.email=t@t" "commit" "-q" "-m" "init")
    root))

(deftest stop-gate
  (with-directory
    (fn [dir]
      (with-user-config dir false
        (fn []
          (let [failing "{:ok? false :failed [:bb-test] :steps {:bb-test {:ok? false :out \"FAIL in x\"}} :args (vec args)}"
                stop (fn [root & {:as more}] (hook/stop-gate (merge {:hook-event-name "Stop" :cwd root} more)))]
            (testing "off without config"
              (write! dir "plain/.cj/recipes/gate.clj" "(ns t.gate-plain)\n(defn -main [& _] {:ok? false :failed [:x]})")
              (is (nil? (stop (str dir "/plain")))))
            (let [root (gate-project! dir "fails" {:recipe 'gate :args ["--skip-jvm"]} failing)]
              (testing "blocks on :ok? false with the failed steps and an excerpt"
                (let [{:keys [block]} (stop root)]
                  (is (str/includes? block "`cj run gate --skip-jvm` failed: :bb-test"))
                  (is (str/includes? block "FAIL in x"))))
              (testing "skipped when stop_hook_active"
                (is (nil? (stop root :stop-hook-active true))))
              (testing "the block reaches the hook output"
                (is (= "block" (get (hook/handle {:hook-event-name "Stop" :cwd root} {}) "decision")))))
            (let [root (gate-project! dir "dirty" {:recipe "gate" :when :dirty} failing)]
              (testing "skipped on a clean worktree"
                (is (nil? (stop root))))
              (testing "runs when the worktree has changes"
                (write! root "new.txt" "x")
                (is (:block (stop root)))))
            (testing "never blocks on errors or results without :ok?"
              (doseq [[project-name body] [["throws" "(throw (ex-info \"kaput\" {}))"]
                                           ["odd" "{:failed [:x]}"]
                                           ["passes" "{:ok? true :failed []}"]]
                      :let [root (gate-project! dir project-name {:recipe 'gate} body)
                            decision (stop root)]]
                (is (not (:block decision)) project-name)
                (if (= "passes" project-name)
                  (is (nil? decision))
                  (is (:message decision) project-name)))
              (let [root (gate-project! dir "missing" {:recipe 'no-such} "nil")]
                (is (str/includes? (:message (stop root)) "no recipe named no-such"))))))))))

(deftest stop-gate-edge-cases
  (with-directory
    (fn [dir]
      (with-user-config dir false
        (fn []
          (testing "recipe output goes to stderr; stdout holds only the hook's JSON"
            (let [root (gate-project! dir "noisy" {:recipe 'gate}
                                      "(do (println \"progress line\") (prn {:debug 1}) {:ok? false :failed [:lint] :steps {:lint {:out \"bad\"}}})")
                  stdout (with-out-str
                           (binding [*err* (java.io.StringWriter.)]
                             (print (hook/run (json/write-str {"hook_event_name" "Stop" "cwd" root})))))]
              (is (= "block" (get (parse stdout) "decision")))
              (is (not (str/includes? stdout "progress line")))))
          (testing ":ok? false without :failed still says what came back"
            (let [root (gate-project! dir "bare" {:recipe 'gate} "{:ok? false :why \"tests failed\"}")
                  {:keys [block]} (hook/stop-gate {:hook-event-name "Stop" :cwd root})]
              (is (str/includes? block "returned :ok? false"))
              (is (str/includes? block "tests failed"))))
          (testing ":args as one string is one argument; anything else is a message"
            (let [root (gate-project! dir "string-args" {:recipe 'gate :args "--skip-jvm"} "{:ok? false :failed [:x] :args (vec args)}")]
              (is (str/includes? (:block (hook/stop-gate {:hook-event-name "Stop" :cwd root})) "`cj run gate --skip-jvm`")))
            (let [root (gate-project! dir "bad-args" {:recipe 'gate :args 42} "{:ok? false :failed [:x]}")]
              (is (str/includes? (:message (hook/stop-gate {:hook-event-name "Stop" :cwd root})) ":args must be a vector")))))))))

(deftest stop-gate-skips-an-unchanged-tree
  (with-directory
    (fn [dir]
      (with-user-config dir false
        (fn []
          (let [runs (str dir "/runs")
                fail-flag (str dir "/fail")
                ;; Counts runs outside the tree; fails while fail-flag exists.
                body (str "(do (spit " (pr-str runs) " \"x\" :append true)"
                          " (if (.exists (java.io.File. " (pr-str fail-flag) "))"
                          " {:ok? false :failed [:x]} {:ok? true}))")
                root (gate-project! dir "fingerprint" {:recipe 'gate} body)
                count-runs #(count (slurp runs))
                stop #(hook/stop-gate {:hook-event-name "Stop" :cwd root})]
            (with-redefs [hook/plugin-data-dir (constantly (str dir "/data"))]
              (testing "a pass records the tree and the next stop skips the recipe"
                (is (nil? (stop)))
                (is (nil? (stop)))
                (is (= 1 (count-runs))))
              (testing "a tracked change runs it"
                (write! root ".cj/recipes/gate.clj" (str (slurp (io/file root ".cj/recipes/gate.clj")) "\n"))
                (stop)
                (stop)
                (is (= 2 (count-runs))))
              (testing "a new untracked file runs it, and so does a change to its contents"
                (write! root "new.txt" "a")
                (stop)
                (write! root "new.txt" "b")
                (stop)
                (stop)
                (is (= 4 (count-runs))))
              (testing "ignored files do not count"
                (write! root ".gitignore" "out/\n")
                (stop)
                (write! root "out/log" "x")
                (stop)
                (is (= 5 (count-runs))))
              (testing "a failed run is never skipped and clears the last pass"
                (spit fail-flag "")
                (write! root "new.txt" "c")
                (is (:block (stop)))
                (is (:block (stop)))
                (is (= 7 (count-runs)))
                (io/delete-file fail-flag)
                (is (nil? (stop)))
                (is (nil? (stop)))
                (is (= 8 (count-runs))))
              (testing "the record is per project, in the plugin data directory"
                (is (= 1 (count (.listFiles (io/file dir "data" "stop-gate")))))))
            (testing "outside a plugin hook every stop runs the recipe"
              (with-redefs [hook/plugin-data-dir (constantly nil)]
                (stop)
                (stop)
                (is (= 10 (count-runs)))))))))))

(deftest fingerprint-covers-head-diff-untracked-and-command
  (with-directory
    (fn [dir]
      (let [root (gate-project! dir "fp" {:recipe 'gate} "nil")
            fp #(:fingerprint (hook/fingerprint root %))
            base (fp "cj run gate")]
        (is (= base (fp "cj run gate")))
        (is (not= base (fp "cj run gate --skip-jvm")) "the command is part of it")
        (git! root "-c" "user.name=t" "-c" "user.email=t@t" "commit" "-q" "--allow-empty" "-m" "two")
        (is (not= base (fp "cj run gate")) "HEAD is part of it")
        (.mkdirs (io/file dir "plain"))
        (is (nil? (hook/fingerprint (str dir "/plain") "x")) "nil outside a work tree")))))

(deftest the-shim
  (with-directory
    (fn [dir]
      (let [shim (.getCanonicalPath (io/file "plugin/cj/bin/cj-hook"))
            env {"PATH" "/usr/bin:/bin" "HOME" dir}]
        (testing "a missing cj is a message and exit 0"
          (let [r (shell/sh shim :in "{}" :env env)]
            (is (zero? (:exit r)))
            (is (str/includes? (get (parse (:out r)) "systemMessage") "bbin install"))))
        (testing "CJ_BIN wins and gets the event on stdin"
          (let [fake (write! dir "fake-cj" "#!/bin/sh\necho \"args=$*\"\ncat\nexit 3\n")]
            (.setExecutable (io/file fake) true)
            (let [r (shell/sh shim :in "{\"x\":1}" :env (assoc env "CJ_BIN" fake))]
              (is (zero? (:exit r)) "exits 0 even when cj does not")
              (is (= "args=hook\n{\"x\":1}" (:out r))))))
        (testing "~/.local/bin/cj is found without PATH"
          (let [fake (write! dir ".local/bin/cj" "#!/bin/sh\necho local\n")]
            (.setExecutable (io/file fake) true)
            (is (= "local\n" (:out (shell/sh shim :in "{}" :env env))))))))))

(deftest plugin-registers-hooks
  (let [hooks (json/read-str (slurp "plugin/cj/hooks/hooks.json"))
        command #(get-in hooks ["hooks" % 0 "hooks" 0 "command"])]
    (is (= #{"SessionStart" "SubagentStart" "Stop"} (set (keys (get hooks "hooks")))))
    (is (= "startup|resume|clear|compact|fork" (get-in hooks ["hooks" "SessionStart" 0 "matcher"])))
    (is (every? #(str/includes? (command %) "/bin/cj-hook") ["SessionStart" "SubagentStart" "Stop"]))
    (is (= 600 (get-in hooks ["hooks" "Stop" 0 "hooks" 0 "timeout"])))
    (is (.canExecute (io/file "plugin/cj/bin/cj-hook")))
    (is (not (.exists (io/file "plugin/cj/plugin.json"))) "no root plugin.json")
    (is (= "./hooks/hooks.json" (get (json/read-str (slurp "plugin/cj/.codex-plugin/plugin.json")) "hooks")))
    (is (= 600 init/default-stop-timeout-s))))

(deftest init-copies-hooks-with-the-stop-timeout
  (with-directory
    (fn [dir]
      (let [data (str dir "/data")]
        (init/init! {:dir data :hosts #{} :stop-timeout-s 120})
        (is (.canExecute (io/file data "cj/bin/cj-hook")))
        (let [hooks (json/read-str (slurp (io/file data "cj/hooks/hooks.json")))]
          (is (= 120 (get-in hooks ["hooks" "Stop" 0 "hooks" 0 "timeout"])))
          (is (= 10 (get-in hooks ["hooks" "SessionStart" 0 "hooks" 0 "timeout"]))))))))

(deftest init-writes-hooks-only-when-they-change
  (with-directory
    (fn [dir]
      (let [data (str dir "/data")
            hooks-file (io/file data "cj/hooks/hooks.json")
            bytes-of #(vec (java.nio.file.Files/readAllBytes (.toPath hooks-file)))]
        (testing "the default timeout leaves the copy byte-identical to the plugin's"
          (is (:hooks-changed? (init/init! {:dir data :hosts #{}})) "a first install is a change")
          (is (= (vec (java.nio.file.Files/readAllBytes (.toPath (io/file "plugin/cj/hooks/hooks.json"))))
                 (bytes-of))))
        (testing "re-running with the same timeout leaves hooks.json byte-identical"
          (let [before (bytes-of)
                report (init/init! {:dir data :hosts #{}})]
            (is (false? (:hooks-changed? report)))
            (is (str/includes? (:hooks report) "unchanged"))
            (is (= before (bytes-of)))))
        (testing "a new timeout changes it, says Codex will ask again, and then holds"
          (let [report (init/init! {:dir data :hosts #{} :stop-timeout-s 120})]
            (is (true? (:hooks-changed? report)))
            (is (str/includes? (:hooks report) "/hooks")))
          (let [before (bytes-of)]
            (is (false? (:hooks-changed? (init/init! {:dir data :hosts #{} :stop-timeout-s 120}))))
            (is (= before (bytes-of)))))))))

(deftest fingerprint-edges
  (with-directory
    (fn [dir]
      (testing "an unborn HEAD uses the staged and worktree diffs"
        (let [root (str dir "/unborn")]
          (write! root "a.txt" "1")
          (git! root "init" "-q")
          (git! root "add" "a.txt")
          (let [staged (:fingerprint (hook/fingerprint root "c"))]
            (is (string? staged))
            (write! root "a.txt" "2")
            (is (not= staged (:fingerprint (hook/fingerprint root "c")))))))
      (testing "a staged-only change changes it"
        (let [root (gate-project! dir "staged" {:recipe 'gate} "nil")
              base (:fingerprint (hook/fingerprint root "c"))]
          (write! root "s.txt" "x")
          (git! root "add" "s.txt")
          (is (not= base (:fingerprint (hook/fingerprint root "c"))))))
      (testing "the recipe's source is part of it even outside the repository"
        (let [root (gate-project! dir "outside" {:recipe 'gate} "nil")
              recipe (write! dir "user-layer/gate.clj" "(ns u) (defn -main [] 1)")
              base (:fingerprint (hook/fingerprint root "c" [recipe]))]
          (spit recipe "(ns u) (defn -main [] 2)")
          (is (not= base (:fingerprint (hook/fingerprint root "c" [recipe]))))))
      (testing "two working directories in one repository get different records"
        (let [root (gate-project! dir "mono" {:recipe 'gate} "nil")]
          (.mkdirs (io/file root "sub"))
          (is (not= (:key (hook/fingerprint root "c")) (:key (hook/fingerprint (str root "/sub") "c")))))))))

(deftest stop-gate-runs-when-fingerprinting-fails
  (with-directory
    (fn [dir]
      (with-user-config dir false
        (fn []
          (let [root (gate-project! dir "unreadable" {:recipe 'gate} "{:ok? false :failed [:x]}")]
            (with-redefs [hook/plugin-data-dir (constantly (str dir "/data"))
                          hook/fingerprint (fn [& _] (throw (ex-info "unreadable file" {})))]
              (is (:block (hook/stop-gate {:hook-event-name "Stop" :cwd root}))
                  "the gate still runs and blocks"))))))))
