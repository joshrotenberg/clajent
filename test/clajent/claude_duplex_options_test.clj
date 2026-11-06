(ns clajent.claude-duplex-options-test
  (:require [clojure.test :refer [deftest is]]
            [clojure.java.io :as io]
            [clojure.data.json :as json]
            [clojure.string :as str]
            [clajent.internal.claude-duplex :as duplex]
            [clajent.internal.claude-options :as options]
            [clajent.internal.claude-turn :as turn]
            [clajent.claude-duplex-test :as peer]
            [clajent.claude-turn-test :as turns]
            [clajent.claude-control-test :as controls]
            [clajent.claude-permission-test :as permissions]
            [clajent.process-test :as fixture]))

(def base ["--print" "--verbose" "--output-format" "stream-json" "--input-format" "stream-json"])
(defmacro with-options [[conn cwd settings launch] & body]
  `(fixture/with-fixture [~cwd ~settings]
     (.setExecutable (io/file peer/binary) true)
     (let [~conn (duplex/open! (merge {:binary peer/binary :cwd ~cwd} ~launch))]
       (try (fixture/wait-ready! ~cwd) ~@body
            (finally (duplex/close! ~conn) (deref (:done ~conn) 5000 nil))))))

(deftest spawn-model-prompts-omission-empty-and-attached-values
  (is (= base (duplex/argv {})))
  (let [p {:system-prompt "--output-format=text" :append-system-prompt "line one\nλ $(literal)"}]
    (is (= (into (conj base "--model" "custom-model")
                 (concat (options/argv p {}) ["--permission-prompt-tool" "stdio"]))
           (duplex/argv (assoc p :model "custom-model" :permission-prompts? true))))
    (is (= "--system-prompt=--output-format=text" (nth (duplex/argv p) 6))))
  (is (= (into base ["--system-prompt" "" "--append-system-prompt" " "])
         (duplex/argv {:system-prompt "" :append-system-prompt " "})))
  (is (= (into base ["--model" "sonnet"])
         (duplex/argv {:model "sonnet" :permission-prompts? false}))))

(deftest invalid-and-unsupported-settings-fail-before-launch
  (fixture/with-fixture [cwd {}]
    (doseq [[setting key] [[{:model nil} :model] [{:model ""} :model] [{:model " "} :model]
                          [{:model 1} :model] [{:model :sonnet} :model]
                          [{:model "--permission-mode=bypassPermissions"} :model]
                          [{:model "bad\u0000model"} :model]
                          [{:system-prompt nil} :system-prompt] [{:system-prompt {}} :system-prompt]
                          [{:system-prompt "bad\u0000prompt"} :system-prompt]
                          [{:append-system-prompt nil} :append-system-prompt]
                          [{:append-system-prompt []} :append-system-prompt]
                          [{:append-system-prompt "bad\u0000append"} :append-system-prompt]]]
      (let [error (peer/cause #(duplex/open! (merge {:binary peer/binary :cwd cwd} setting)))]
        (is (= :invalid-input (:kind error)))
        (is (= [key] (:path error)))))
    (doseq [setting [{:steer "unsupported"} {:queue true} {:append "unsupported"}
                     {:set-model "unsupported"} {:provider-options {:model "wrong-level"}}
                     {:argv ["--input-format" "text"]} {:resume-selector "unsupported"}]]
      (is (= :invalid-input (:kind (peer/cause #(duplex/open! (merge {:binary peer/binary :cwd cwd} setting)))))))
    (is (not (.exists (io/file cwd "pid"))))))

(deftest fixture-launch-retains-literal-settings-across-managed-turns
  (with-options [conn cwd {"managed" true "turn_cases" [{} {}]}
                {:model "fixture-model" :system-prompt "line one\nλ $(literal)"
                 :append-system-prompt "--verbose=false" :permission-prompts? true}]
    (is (= (into base ["--model" "fixture-model" "--system-prompt" "line one\nλ $(literal)"
                      "--append-system-prompt=--verbose=false" "--permission-prompt-tool" "stdio"])
           (json/read-str (slurp (io/file cwd "argv.json")))))
    (is (not (.exists (io/file cwd "seen.jsonl"))))
    (doseq [prompt ["first turn" "second turn"]]
      (let [op (turn/start! conn prompt) r (deref (:result op) 2000 ::stuck)]
        (is (= :written (:status @(:written op))))
        (is (= :completed (:status r)))
        (is (= "synthetic-session" (get-in r [:session :id])))
        (is (= "Final managed answer" (:text r)))))
    (is (= 2 (count (turns/seen cwd))))
    (is (= ["first turn" "second turn"] (mapv #(get-in % ["message" "content"]) (turns/seen cwd))))
    (is (every? #(= #{"type" "message" "parent_tool_use_id"} (set (keys %))) (turns/seen cwd)))
    (is (= :ready (:phase (duplex/snapshot conn))))))

(deftest active-user-append-and-raw-steer-remain-rejected-with-no-write
  (with-options [conn cwd {"managed" true "turn_cases" [{"mode" "controlled"}]}
                {:model "fixture-model" :system-prompt "configured once"}]
    (let [op (controls/start! conn cwd) before (count (turns/seen cwd))]
      (is (= :busy (:kind (peer/cause #(turn/start! conn "second prompt during active turn")))))
      (is (= :busy (:kind (peer/cause #(duplex/write! conn {"type" "user"
                       "message" {"role" "user" "content" "raw append"} "parent_tool_use_id" nil})))))
      (is (= :busy (:kind (peer/cause #(duplex/write! conn {"type" "control_request" "request_id" "invented-steer"
                                                       "request" {"subtype" "steer"}})))))
      (is (= before (count (turns/seen cwd))))
      (is (= ::waiting (deref (:result op) 30 ::waiting)))
      (controls/finish! cwd)
      (is (= :completed (:status (deref (:result op) 2000 ::stuck))))
      (is (= before (count (turns/seen cwd)))))))

(deftest spawn-tools-patterns-and-permission-mode-parity
  (is (= base (duplex/argv {:allowed-tools [] :disallowed-tools []})))
  (is (= (into base ["--tools" ""]) (duplex/argv {:tools []})))
  (doseq [mode ["acceptEdits" "auto" "bypassPermissions" "manual" "dontAsk" "plan"]]
    (is (= (into base ["--permission-mode" mode]) (duplex/argv {:permission-mode mode}))))
  (let [settings {:tools ["Read" "Bash"] :allowed-tools ["Read" "Bash(git diff *)" "mcp__review__*"]
                  :disallowed-tools ["Bash(rm *)"] :permission-mode "plan"
                  :system-prompt "Session policy"}]
    (is (= (into base (concat (options/argv settings {}) ["--permission-prompt-tool" "stdio"]))
           (duplex/argv (assoc settings :permission-prompts? true))))
    (is (= (into base (options/argv settings {}))
           (duplex/argv (assoc settings :permission-prompts? false)))))
  ;; Availability, filters and mode are independent native selections. Do not
  ;; synthesize policy conflicts or turn stdio exposure into automatic approval.
  (let [settings {:tools [] :allowed-tools ["Read"] :disallowed-tools ["Read"] :permission-mode "dontAsk"}]
    (is (= (into base (concat (options/argv settings {}) ["--permission-prompt-tool" "stdio"]))
           (duplex/argv (assoc settings :permission-prompts? true))))))

(deftest invalid-tool-and-policy-values-fail-before-process-start
  (fixture/with-fixture [cwd {}]
    (doseq [[settings key] [[{:tools nil} :tools] [{:tools "Read"} :tools] [{:tools '("Read")} :tools]
                           [{:tools [nil]} :tools] [{:tools [" "]} :tools] [{:tools ["Read,Bash"]} :tools]
                           [{:tools ["--permission-mode"]} :tools] [{:tools ["Bash command"]} :tools]
                           [{:tools ["bad\u0000tool"]} :tools]
                           [{:allowed-tools nil} :allowed-tools] [{:allowed-tools "Read"} :allowed-tools]
                           [{:allowed-tools [1]} :allowed-tools] [{:allowed-tools ["--tools"]} :allowed-tools]
                           [{:allowed-tools ["Bash(\ncommand)"]} :allowed-tools]
                           [{:disallowed-tools nil} :disallowed-tools] [{:disallowed-tools [""]} :disallowed-tools]
                           [{:disallowed-tools ["bad\u0000pattern"]} :disallowed-tools]
                           [{:permission-mode nil} :permission-mode] [{:permission-mode :plan} :permission-mode]
                           [{:permission-mode true} :permission-mode]]]
      (let [e (peer/cause #(duplex/open! (merge {:binary peer/binary :cwd cwd} settings)))]
        (is (= :invalid-input (:kind e)))
        (is (= [key] (:path e)))))
    (doseq [mode ["default" "unknown" "" "--tools"]]
      (let [e (peer/cause #(duplex/open! {:binary peer/binary :cwd cwd :permission-mode mode}))]
        (is (= :unsupported-configuration (:kind e)))
        (is (= [:permission-mode] (:path e)))))
    (doseq [settings [{:permission-prompt-tool "stdio"} {:permission-prompts "none"}
                     {:tools [] :argv ["--tools" "default"]}]]
      (is (= :invalid-input (:kind (peer/cause #(duplex/open! (merge {:binary peer/binary :cwd cwd} settings)))))))
    (is (not (.exists (io/file cwd "pid"))))))

(deftest actual-argv-omission-empty-tools-and-independent-stdio-exposure
  (doseq [settings [{} {:tools [] :permission-mode "dontAsk"}
                    {:tools ["Read" "Bash"] :allowed-tools ["Bash(git diff *)"]
                     :disallowed-tools ["Bash(rm *)"] :permission-mode "plan" :permission-prompts? true}]]
    (with-options [conn cwd {} settings]
      (is (= (duplex/argv settings) (json/read-str (slurp (io/file cwd "argv.json")))))
      (is (not (.exists (io/file cwd "seen.jsonl"))))
      (let [frames (peer/drain! conn)]
        (is (= (if (:permission-prompts? settings) 1 0)
               (count (filter #(= :control-request (:type %)) frames)))))
      (is (= :ready (:phase (duplex/snapshot conn)))))))

(deftest configured-policy-retains-explicit-permission-and-control-outcomes
  (with-options [conn cwd {"managed" true "turn_cases" [{"mode" "controlled" "permissions" [{}]}
                                                      {"mode" "controlled"}]}
                {:tools ["Read"] :allowed-tools ["Read"] :disallowed-tools ["Bash(*)"]
                 :permission-mode "plan" :permission-prompts? true}]
    (peer/wait-startup-frames! conn 4)
    (let [op (controls/start! conn cwd)
          request (loop [n 0]
                    (when (< n 50)
                      (let [frame (turn/next-message! op 30)]
                        (if (and (= "can_use_tool" (:subtype frame)) (= "permission-1-0" (:id frame)))
                          frame (recur (inc n))))))]
      (is (= "permission-1-0" (:id request)))
      (is (= :permission-not-pending
             (:reason (peer/cause #(turn/respond-permission! conn op "permission-1"
                                                {:behavior "deny" :message "Unowned startup request"})))))
      (is (= 1 (get-in (turn/snapshot op) [:permissions :pending-count])))
      (is (empty? (filter #(= "control_response" (get % "type")) (turns/seen cwd))))
      (is (= :written (:status (deref (:result (turn/respond-permission! conn op (:id request)
                                                       {:behavior "deny" :message "Fixture denial"})) 2000 ::stuck))))
      (is (= ::waiting (deref (:result op) 30 ::waiting)))
      (controls/finish! cwd)
      (is (= :completed (:status (deref (:result op) 2000 ::stuck)))))
    (let [op (controls/start! conn cwd) stop (turn/interrupt! conn op)]
      (is (= :acknowledged (:status (deref (:result stop) 2000 ::stuck))))
      (is (= ::waiting (deref (:result op) 30 ::waiting)))
      (controls/finish! cwd)
      (let [r (deref (:result op) 2000 ::stuck)]
        (is (= :failed (:status r)))
        (is (= "error_during_execution" (get-in r [:native :terminal "subtype"])))))
    (is (= 2 (count (filter #(= "user" (get % "type")) (turns/seen cwd)))))
    (is (= 1 (count (filter #(= "control_response" (get % "type")) (turns/seen cwd)))))
    (is (= 1 (count (controls/controls cwd))))))

(deftest numeric-launch-budgets-and-shared-emission-boundaries
  (is (= base (duplex/argv {})))
  (doseq [turns [1 9007199254740991]]
    (is (= (into base ["--max-turns" (str turns)]) (duplex/argv {:max-turns turns}))))
  (doseq [thinking [0 1 9007199254740991]]
    (is (= (into base ["--max-thinking-tokens" (str thinking)])
           (duplex/argv {:max-thinking-tokens thinking}))))
  (doseq [amount [0.125M 2 1.0 1.0e-10 Double/MIN_VALUE]]
    (let [args (duplex/argv {:max-budget-usd amount})]
      (is (= "--max-budget-usd" (nth args 6)))
      (is (== (double amount) (double (json/read-str (nth args 7)))))))
  (let [settings {:max-turns 3 :max-thinking-tokens 0 :max-budget-usd 0.25M
                  :tools [] :permission-mode "dontAsk" :system-prompt "Session instructions"}]
    (is (= (into (conj base "--model" "fixture-model")
                 (concat (options/argv settings {}) ["--permission-prompt-tool" "stdio"]))
           (duplex/argv (assoc settings :model "fixture-model" :permission-prompts? true))))))

(deftest invalid-budget-values-reject-before-child-launch
  (fixture/with-fixture [cwd {}]
    (doseq [[key values] [[:max-turns [nil 0 -1 9007199254740992 1.0 1/2 true "3"]]
                         [:max-thinking-tokens [nil -1 9007199254740992 0.0 false "0" 1/2]]
                         [:max-budget-usd [nil 0 0.0 -0.1 "0.25" true 1/2
                                           Double/NaN Double/POSITIVE_INFINITY Double/NEGATIVE_INFINITY
                                           1E1000M 1E-1000M]]]
            value values]
      (let [e (peer/cause #(duplex/open! {:binary peer/binary :cwd cwd key value}))]
        (is (= :invalid-input (:kind e)))
        (is (= [key] (:path e)))))
    (doseq [settings [{:timeout-ms 1000} {:thinking "disabled"} {:budget-usd 0.25}
                     {:max-turns 1 :argv ["--max-turns" "100"]}]]
      (is (= :invalid-input (:kind (peer/cause #(duplex/open! (merge {:binary peer/binary :cwd cwd} settings)))))))
    (is (not (.exists (io/file cwd "pid"))))))

(deftest requested-budgets-are-not-host-timeouts-or-observed-accounting
  (with-options [conn cwd {"managed" true "turn_cases" [{} {}]}
                {:max-turns 1 :max-budget-usd 0.25M :max-thinking-tokens 0 :tools []}]
    (is (= (into base ["--tools" "" "--max-turns" "1" "--max-budget-usd" "0.25"
                      "--max-thinking-tokens" "0"])
           (json/read-str (slurp (io/file cwd "argv.json")))))
    (doseq [[index prompt] [[0 "first"] [1 "second"]]]
      (let [op (turn/start! conn prompt) r (deref (:result op) 2000 ::stuck)]
        (is (= :completed (:status r)))
        (is (= index (:turn-index r)))
        (is (nil? (:usage r)))
        (is (nil? (:cost-usd r)))))
    (is (= 2 (count (turns/seen cwd))))
    (is (every? #(= #{"type" "message" "parent_tool_use_id"} (set (keys %))) (turns/seen cwd)))
    (is (not (contains? (duplex/snapshot conn) :timeout-ms)))
    (is (= :ready (:phase (duplex/snapshot conn))))))

(deftest native-cap-terminals-retain-provider-evidence-without-host-relabeling
  (doseq [subtype ["error_max_turns" "error_max_budget_usd"]]
    (with-options [conn cwd {"managed" true "turn_cases" [{"subtype" subtype "is_error" true} {}]}
                  {:max-turns 1 :max-budget-usd 0.25 :max-thinking-tokens 0}]
      (let [r (deref (:result (turn/start! conn "cap fixture")) 2000 ::stuck)]
        (is (= :failed (:status r)))
        (is (= :provider (get-in r [:error :kind])))
        (is (= subtype (get-in r [:error :native-subtype])))
        (is (= subtype (get-in r [:native :terminal "subtype"])))
        (is (= ["synthetic provider failure"] (get-in r [:error :native-errors])))
        (is (nil? (:usage r)))
        (is (nil? (:cost-usd r))))
      (is (= :ready (:phase (duplex/snapshot conn))))
      (is (= :completed (:status (deref (:result (turn/start! conn "explicit next turn")) 2000 ::stuck)))))))

(deftest effort-and-fallback-model-spawn-parity
  (is (= base (duplex/argv {})))
  (doseq [effort ["low" "medium" "high" "xhigh" "max"]]
    (is (= (into base ["--effort" effort]) (duplex/argv {:effort effort}))))
  (doseq [model ["haiku" "model-a,model-b" "custom model\nλ $(literal)"]]
    (is (= (into base ["--fallback-model" model]) (duplex/argv {:fallback-model model}))))
  (is (= (conj base "--fallback-model=--permission-mode=bypassPermissions")
         (duplex/argv {:fallback-model "--permission-mode=bypassPermissions"})))
  (let [settings {:effort "max" :fallback-model "haiku" :max-thinking-tokens 0
                  :max-budget-usd 0.25 :tools [] :permission-mode "dontAsk"}]
    (is (= (into (conj base "--model" "primary-model")
                 (concat (options/argv settings {}) ["--permission-prompt-tool" "stdio"]))
           (duplex/argv (assoc settings :model "primary-model" :permission-prompts? true))))))

(deftest effort-and-fallback-errors-are-top-level-and-before-launch
  (fixture/with-fixture [cwd {}]
    (doseq [[key values] [[:effort [nil :high 1 true]]
                         [:fallback-model [nil "" " " 1 true ["haiku"] "bad\u0000model"]]]
            value values]
      (let [e (peer/cause #(duplex/open! {:binary peer/binary :cwd cwd key value}))]
        (is (= :invalid-input (:kind e)))
        (is (= [key] (:path e)))))
    (doseq [effort ["" "HIGH" "ultra" "custom" "--tools"]]
      (let [e (peer/cause #(duplex/open! {:binary peer/binary :cwd cwd :effort effort}))]
        (is (= :unsupported-configuration (:kind e)))
        (is (= [:effort] (:path e)))))
    (doseq [settings [{:fallback-models ["haiku"]} {:reasoning-effort "high"}
                     {:retry true} {:effort "high" :argv ["--effort" "low"]}]]
      (is (= :invalid-input (:kind (peer/cause #(duplex/open! (merge {:binary peer/binary :cwd cwd} settings)))))))
    (is (not (.exists (io/file cwd "pid"))))))

(deftest configured-effort-fallback-remains-launch-intent-across-turns
  (with-options [conn cwd {"managed" true "turn_cases" [{} {}]}
                {:model "primary-model" :effort "high" :fallback-model "haiku,custom-model"
                 :max-turns 3 :tools [] :permission-mode "dontAsk"}]
    (is (= (into base ["--model" "primary-model" "--tools" "" "--permission-mode" "dontAsk"
                      "--max-turns" "3" "--effort" "high" "--fallback-model" "haiku,custom-model"])
           (json/read-str (slurp (io/file cwd "argv.json")))))
    (doseq [prompt ["first" "second"]]
      (let [r (deref (:result (turn/start! conn prompt)) 2000 ::stuck)]
        (is (= :completed (:status r)))
        (is (not (contains? r :model)))
        (is (not (contains? r :effort)))
        (is (not (contains? r :fallback-model)))
        (is (nil? (:usage r)))
        (is (nil? (:cost-usd r)))))
    (is (= ["first" "second"] (mapv #(get-in % ["message" "content"]) (turns/seen cwd))))
    (is (= 2 (count (turns/seen cwd))))
    (is (= :ready (:phase (duplex/snapshot conn))))))

(deftest native-failure-does-not-trigger-local-model-fallback-or-retry
  (with-options [conn cwd {"managed" true "turn_cases" [{"subtype" "error_during_execution" "is_error" true} {}]}
                {:model "primary-model" :fallback-model "haiku" :effort "low"}]
    (let [r (deref (:result (turn/start! conn "one explicit prompt")) 2000 ::stuck)]
      (is (= :failed (:status r)))
      (is (= :provider (get-in r [:error :kind])))
      (is (= "error_during_execution" (get-in r [:native :terminal "subtype"])))
      (is (= 1 (count (turns/seen cwd))))
      (is (not (contains? r :fallback-model)))
      (is (= :ready (:phase (duplex/snapshot conn)))))
    (is (= :completed (:status (deref (:result (turn/start! conn "explicit next prompt")) 2000 ::stuck))))
    (is (= ["one explicit prompt" "explicit next prompt"]
           (mapv #(get-in % ["message" "content"]) (turns/seen cwd))))))

(deftest directory-and-mcp-launch-shapes-share-print-emission
  (is (= base (duplex/argv {:add-dir [] :mcp-config [] :strict-mcp-config false})))
  (is (= (conj base "--strict-mcp-config") (duplex/argv {:strict-mcp-config true})))
  (doseq [key [:add-dir :mcp-config]
          value ["relative file.json" "missing/λ $(literal)\npath" "{not parsed locally}"]]
    (is (= (into base [(str "--" (name key)) value]) (duplex/argv {key value}))))
  (is (= (into base ["--add-dir=--output-format=text" "--mcp-config=--input-format=text"])
         (duplex/argv {:add-dir "--output-format=text" :mcp-config "--input-format=text"})))
  (let [config {"mcpServers" {"fixture" {"command" "never-launched"
                                       "args" ["λ" "line one\nline two" "$(literal)"]
                                       "env" {"FIXTURE" "\"quoted\""}}}}
        settings {:add-dir ["relative dir" "relative dir" "--verbose=false"]
                  :mcp-config ["missing config.json" config "--output-format=text" "missing config.json"]
                  :strict-mcp-config true}]
    (is (= (into base ["--add-dir" "relative dir" "--add-dir" "relative dir" "--add-dir=--verbose=false"
                      "--mcp-config" "missing config.json" "--mcp-config" (json/write-str config)
                      "--mcp-config=--output-format=text" "--mcp-config" "missing config.json"
                      "--strict-mcp-config"])
           (duplex/argv settings)))
    (is (= (into base (concat (options/argv settings {}) ["--permission-prompt-tool" "stdio"]))
           (duplex/argv (assoc settings :permission-prompts? true))))
    (is (= config (json/read-str (nth (duplex/argv settings) 14)))))
  ;; An empty object is still an explicit JSON config, not an omitted vector.
  (is (= (into base ["--mcp-config" "{}"])
         (duplex/argv {:mcp-config [{}]}))))

(deftest invalid-directory-and-mcp-options-fail-before-launch
  (fixture/with-fixture [cwd {}]
    (doseq [[key values] [[:add-dir [nil "" " " "bad\u0000path" 1 true {} '("path")
                                    [nil] [1] [""] ["bad\u0000path"]]]
                         [:mcp-config [nil "" " " "bad\u0000config" 1 false {} '("config")
                                       [nil] [1] [""] ["bad\u0000config"] [{:keyword "key"}]
                                       [{"nested" {:keyword "key"}}] [{"args" '("list")}]
                                       [{"bad" Double/NaN}] [{"ratio" 1/2}] [{"callback" identity}]]]
                         [:strict-mcp-config [nil 0 "true" :true [] {}]]]
            value values]
      (let [e (peer/cause #(duplex/open! {:binary peer/binary :cwd cwd key value}))]
        (is (= :invalid-input (:kind e)))
        (is (= [key] (:path e)))))
    (doseq [settings [{:add-dirs ["dir"]} {:mcp-configs ["config"]} {:strict-mcp-config? true}
                     {:mcp-config [] :argv ["--input-format" "text"]}]]
      (is (= :invalid-input (:kind (peer/cause #(duplex/open! (merge {:binary peer/binary :cwd cwd} settings)))))))
    (is (not (.exists (io/file cwd "pid"))))))

(deftest actual-directory-mcp-omission-and-strict-selection-argv
  (doseq [[settings expected] [[{} base]
                               [{:add-dir [] :mcp-config [] :strict-mcp-config false} base]
                               [{:strict-mcp-config true} (conj base "--strict-mcp-config")]
                               [{:mcp-config [] :strict-mcp-config true} (conj base "--strict-mcp-config")]
                               [{:mcp-config [{}]} (into base ["--mcp-config" "{}"])]
                               [{:add-dir "missing dir" :mcp-config "{not parsed locally}"}
                                (into base ["--add-dir" "missing dir" "--mcp-config" "{not parsed locally}"])]]]
    (with-options [conn cwd {} settings]
      (is (= expected (json/read-str (slurp (io/file cwd "argv.json")))))
      (is (not (.exists (io/file cwd "seen.jsonl"))))
      (is (= :ready (:phase (duplex/snapshot conn)))))))

(deftest directory-mcp-settings-remain-spawn-intent-across-managed-turns
  (let [config {"mcpServers" {"fixture" {"command" "never-launched" "args" ["λ" "$(literal)"]}}}
        settings {:add-dir ["missing/relative dir" "--verbose=false"]
                  :mcp-config ["missing config.json" config "--output-format=text"]
                  :strict-mcp-config true :tools [] :permission-mode "dontAsk"}]
    (with-options [conn cwd {"managed" true "turn_cases" [{} {}]} settings]
      (is (= (into base ["--tools" "" "--permission-mode" "dontAsk"
                        "--add-dir" "missing/relative dir" "--add-dir=--verbose=false"
                        "--mcp-config" "missing config.json" "--mcp-config" (json/write-str config)
                        "--mcp-config=--output-format=text" "--strict-mcp-config"])
             (json/read-str (slurp (io/file cwd "argv.json")))))
      (doseq [prompt ["first" "second"]]
        (let [r (deref (:result (turn/start! conn prompt)) 2000 ::stuck)]
          (is (= :completed (:status r)))
          (is (= "synthetic-session" (get-in r [:session :id])))
          (is (= "Final managed answer" (:text r)))
          (is (not-any? #(contains? r %) [:add-dir :mcp-config :strict-mcp-config :mcp-servers]))
          (is (nil? (:usage r)))
          (is (nil? (:cost-usd r)))))
      (is (= ["first" "second"] (mapv #(get-in % ["message" "content"]) (turns/seen cwd))))
      (is (every? #(= #{"type" "message" "parent_tool_use_id"} (set (keys %))) (turns/seen cwd)))
      (is (not (.exists (io/file cwd "missing config.json"))))
      (is (not (.exists (io/file cwd "missing"))))
      (is (= :ready (:phase (duplex/snapshot conn)))))))

(deftest settings-and-source-selection-share-print-shapes
  (is (= base (duplex/argv {})))
  (doseq [sources ["" []]]
    (is (= (into base ["--setting-sources" ""]) (duplex/argv {:setting-sources sources}))))
  (doseq [[sources expected] [["user,project,local" "user,project,local"]
                              [["local" "user"] "local,user"]
                              [["project" "project"] "project,project"]
                              ["user,user" "user,user"]]]
    (is (= (into base ["--setting-sources" expected]) (duplex/argv {:setting-sources sources}))))
  (doseq [settings ["missing settings.json" "{not parsed locally}" "null" "λ\n$(literal)"]]
    (is (= (into base ["--settings" settings]) (duplex/argv {:settings settings}))))
  (is (= (conj base "--settings=--input-format=text")
         (duplex/argv {:settings "--input-format=text"})))
  (is (= (into base ["--settings" "{}"]) (duplex/argv {:settings {}})))
  (let [settings {"fixture" {"args" ["λ" "line one\nline two" "$(literal)" nil true 0.125M]
                             "quoted" "\"quoted\""}}
        launch {:settings settings :setting-sources [] :mcp-config [{}]
                :strict-mcp-config true :system-prompt "Configured once"}]
    (is (= (into base ["--system-prompt" "Configured once" "--mcp-config" "{}"
                      "--strict-mcp-config" "--settings" (json/write-str settings) "--setting-sources" ""])
           (duplex/argv launch)))
    (is (= (into base (concat (options/argv launch {}) ["--permission-prompt-tool" "stdio"]))
           (duplex/argv (assoc launch :permission-prompts? true))))
    (is (= settings (json/read-str (peek (duplex/argv {:settings settings})) :bigdec true)))))

(deftest invalid-settings-and-sources-reject-before-child-launch
  (fixture/with-fixture [cwd {}]
    (doseq [[key values] [[:settings [nil "" " " "bad\u0000settings" 1 true [] '("file")
                                     {:keyword "key"} {"nested" {:keyword "key"}}
                                     {"args" '("list")} {"bad" Double/NaN}
                                     {"ratio" 1/2} {"callback" identity}]]
                         [:setting-sources [nil true 1 {} '("user") [:user] [nil] [1]]]]
            value values]
      (let [e (peer/cause #(duplex/open! {:binary peer/binary :cwd cwd key value}))]
        (is (= :invalid-input (:kind e)))
        (is (= [key] (:path e)))))
    (doseq [sources ["USER" " user" "user, project" "user," ",user" "user,,local"
                     "unknown" "bad\u0000source" [""] ["unknown"] ["user,project"]]]
      (let [e (peer/cause #(duplex/open! {:binary peer/binary :cwd cwd :setting-sources sources}))]
        (is (= :unsupported-configuration (:kind e)))
        (is (= [:setting-sources] (:path e)))))
    (doseq [settings [{:settings-file "file"} {:settings-json "{}"} {:setting-source "user"}
                     {:hermetic-scope "full"} {:setting-sources [] :argv ["--setting-sources" "user"]}]]
      (is (= :invalid-input (:kind (peer/cause #(duplex/open! (merge {:binary peer/binary :cwd cwd} settings)))))))
    (is (not (.exists (io/file cwd "pid"))))))

(deftest actual-settings-argv-distinguishes-absence-empty-sources-and-json
  (doseq [[launch expected] [[{} base]
                             [{:setting-sources []} (into base ["--setting-sources" ""])]
                             [{:setting-sources ""} (into base ["--setting-sources" ""])]
                             [{:settings {}} (into base ["--settings" "{}"])]
                             [{:settings "missing settings.json" :setting-sources ["local" "user" "local"]}
                              (into base ["--settings" "missing settings.json" "--setting-sources" "local,user,local"])]
                             [{:settings "--output-format=text" :setting-sources [] :strict-mcp-config false}
                              (into base ["--settings=--output-format=text" "--setting-sources" ""])]]]
    (with-options [conn cwd {} launch]
      (is (= expected (json/read-str (slurp (io/file cwd "argv.json")))))
      (is (not (.exists (io/file cwd "seen.jsonl"))))
      (is (= :ready (:phase (duplex/snapshot conn)))))))

(deftest settings-and-sources-are-launch-intent-across-sequential-managed-inputs
  (let [settings {"fixture" {"args" ["λ" "$(literal)"] "enabled" true}}]
    (doseq [[sources expected] [[[] ""] [["user" "project" "local"] "user,project,local"]]]
      (with-options [conn cwd {"managed" true "turn_cases" [{} {}]}
                    {:settings settings :setting-sources sources :tools [] :permission-mode "dontAsk"}]
        (is (= (into base ["--tools" "" "--permission-mode" "dontAsk" "--settings" (json/write-str settings)
                          "--setting-sources" expected])
               (json/read-str (slurp (io/file cwd "argv.json")))))
        (doseq [prompt ["first" "second"]]
          (let [r (deref (:result (turn/start! conn prompt)) 2000 ::stuck)]
            (is (= :completed (:status r)))
            (is (= "synthetic-session" (get-in r [:session :id])))
            (is (= "Final managed answer" (:text r)))
            (is (not-any? #(contains? r %) [:settings :setting-sources :effective-settings :hermetic]))
            (is (nil? (:usage r)))
            (is (nil? (:cost-usd r)))))
        (is (= ["first" "second"] (mapv #(get-in % ["message" "content"]) (turns/seen cwd))))
        (is (every? #(= #{"type" "message" "parent_tool_use_id"} (set (keys %))) (turns/seen cwd)))
        (is (= :ready (:phase (duplex/snapshot conn))))))))

(deftest hermetic-preset-expansion-and-standalone-exclusion
  (doseq [scope [true "full"]]
    (is (= (into base ["--exclude-dynamic-system-prompt-sections" "--strict-mcp-config"
                      "--setting-sources" ""])
           (duplex/argv {:hermetic scope}))))
  (is (= (into base ["--exclude-dynamic-system-prompt-sections" "--strict-mcp-config"
                    "--setting-sources" "user"])
         (duplex/argv {:hermetic "project"})))
  (is (= base (duplex/argv {:hermetic false :exclude-dynamic-system-prompt-sections false})))
  (is (= (conj base "--exclude-dynamic-system-prompt-sections")
         (duplex/argv {:exclude-dynamic-system-prompt-sections true})))
  (is (= (into base ["--system-prompt" "custom" "--strict-mcp-config"])
         (duplex/argv {:hermetic false :exclude-dynamic-system-prompt-sections false
                       :system-prompt "custom" :strict-mcp-config true})))
  (doseq [[scope sources] [[true ""] ["full" []] ["project" "user"] ["project" ["user"]]]]
    (let [launch {:hermetic scope :setting-sources sources :strict-mcp-config true
                  :exclude-dynamic-system-prompt-sections true}]
      (is (= (duplex/argv {:hermetic scope}) (duplex/argv launch)))
      (is (= (into base (options/argv launch {})) (duplex/argv launch)))))
  (let [launch {:hermetic "project" :append-system-prompt "--bare" :settings "missing settings.json"
                :mcp-config [{"mcpServers" {}}] :tools []}]
    (is (= (into base ["--tools" "" "--append-system-prompt=--bare"
                      "--exclude-dynamic-system-prompt-sections" "--mcp-config" "{\"mcpServers\":{}}"
                      "--strict-mcp-config" "--settings" "missing settings.json" "--setting-sources" "user"
                      "--permission-prompt-tool" "stdio"])
           (duplex/argv (assoc launch :permission-prompts? true))))
    (is (not-any? #{"--bare" "--hermetic"} (duplex/argv launch)))))

(deftest hermetic-invalid-and-conflicting-options-reject-before-launch
  (fixture/with-fixture [cwd {}]
    (doseq [[key values] [[:hermetic [nil :full 0 [] {}]]
                         [:exclude-dynamic-system-prompt-sections [nil "true" 1 :true [] {}]]]
            value values]
      (let [e (peer/cause #(duplex/open! {:binary peer/binary :cwd cwd key value}))]
        (is (= :invalid-input (:kind e)))
        (is (= [key] (:path e)))))
    (doseq [scope ["" "FULL" "unknown" "--bare"]]
      (let [e (peer/cause #(duplex/open! {:binary peer/binary :cwd cwd :hermetic scope}))]
        (is (= :unsupported-configuration (:kind e)))
        (is (= [:hermetic] (:path e)))))
    (doseq [[launch keys] [[{:hermetic true :setting-sources ["user"]} [:hermetic :setting-sources]]
                           [{:hermetic "project" :setting-sources []} [:hermetic :setting-sources]]
                           [{:hermetic "project" :setting-sources ["user" "user"]} [:hermetic :setting-sources]]
                           [{:hermetic true :strict-mcp-config false} [:hermetic :strict-mcp-config]]
                           [{:hermetic true :exclude-dynamic-system-prompt-sections false}
                            [:hermetic :exclude-dynamic-system-prompt-sections]]
                           [{:exclude-dynamic-system-prompt-sections true :system-prompt "custom"}
                            [:exclude-dynamic-system-prompt-sections :system-prompt]]
                           [{:hermetic true :system-prompt ""}
                            [:exclude-dynamic-system-prompt-sections :system-prompt]]
                           [{:hermetic "project" :system-prompt "custom"}
                            [:exclude-dynamic-system-prompt-sections :system-prompt]]]]
      (let [e (peer/cause #(duplex/open! (merge {:binary peer/binary :cwd cwd} launch)))]
        (is (= :unsupported-configuration (:kind e)))
        (is (= :conflicting-option (:reason e)))
        (is (= [] (:path e)))
        (is (= keys (:keys e)))))
    (doseq [launch [{:hermetic-scope "full"} {:bare-mode true} {:exclude-dynamic-system-prompt true}
                    {:hermetic true :argv ["--bare"]}]]
      (is (= :invalid-input (:kind (peer/cause #(duplex/open! (merge {:binary peer/binary :cwd cwd} launch)))))))
    (is (not (.exists (io/file cwd "pid"))))))

(deftest actual-hermetic-and-exclusion-argv-preserves-local-intent
  (doseq [[launch expected] [[{:hermetic false} base]
                             [{:exclude-dynamic-system-prompt-sections false} base]
                             [{:exclude-dynamic-system-prompt-sections true}
                              (conj base "--exclude-dynamic-system-prompt-sections")]
                             [{:hermetic true}
                              (into base ["--exclude-dynamic-system-prompt-sections" "--strict-mcp-config"
                                          "--setting-sources" ""])]
                             [{:hermetic "project" :setting-sources "user" :strict-mcp-config true
                               :exclude-dynamic-system-prompt-sections true}
                              (into base ["--exclude-dynamic-system-prompt-sections" "--strict-mcp-config"
                                          "--setting-sources" "user"])]]]
    (with-options [conn cwd {} launch]
      (is (= expected (json/read-str (slurp (io/file cwd "argv.json")))))
      (is (not (.exists (io/file cwd "seen.jsonl"))))
      (is (= :ready (:phase (duplex/snapshot conn)))))))

(deftest hermetic-managed-turns-do-not-inject-prompt-sections-or-observed-seals
  (doseq [scope ["full" "project"]]
    (with-options [conn cwd {"managed" true "turn_cases" [{} {}]}
                  {:hermetic scope :append-system-prompt "--bare" :tools [] :permission-mode "dontAsk"}]
      (is (= (into base ["--tools" "" "--permission-mode" "dontAsk" "--append-system-prompt=--bare"
                        "--exclude-dynamic-system-prompt-sections" "--strict-mcp-config"
                        "--setting-sources" (if (= scope "full") "" "user")])
             (json/read-str (slurp (io/file cwd "argv.json")))))
      (doseq [prompt ["literal first prompt" "literal second prompt"]]
        (let [r (deref (:result (turn/start! conn prompt)) 2000 ::stuck)]
          (is (= :completed (:status r)))
          (is (= "synthetic-session" (get-in r [:session :id])))
          (is (= "Final managed answer" (:text r)))
          (is (not-any? #(contains? r %) [:hermetic :setting-sources :strict-mcp-config
                                        :exclude-dynamic-system-prompt-sections :effective-settings]))
          (is (nil? (:usage r)))
          (is (nil? (:cost-usd r)))))
      (is (= ["literal first prompt" "literal second prompt"]
             (mapv #(get-in % ["message" "content"]) (turns/seen cwd))))
      (is (every? #(= #{"type" "message" "parent_tool_use_id"} (set (keys %))) (turns/seen cwd)))
      (is (= :ready (:phase (duplex/snapshot conn)))))))

(deftest agent-definition-launch-shapes-and-alias-parity
  (is (= base (duplex/argv {})))
  (doseq [name ["reviewer" "unknown-native-agent" "λ name\n$(literal)"]]
    (is (= (into base ["--agent" name]) (duplex/argv {:agent name}))))
  (is (= (conj base "--agent=--input-format=text")
         (duplex/argv {:agent "--input-format=text"})))
  (doseq [value ["missing agents.json" "{not parsed locally}" "null" "λ\n$(literal)"]]
    (is (= (into base ["--agents" value]) (duplex/argv {:agents value})))
    (is (= (duplex/argv {:agents value}) (duplex/argv {:agents-json value}))))
  (is (= (conj base "--agents=--output-format=text")
         (duplex/argv {:agents "--output-format=text"})))
  (is (= (duplex/argv {:agents "--verbose=false"})
         (duplex/argv {:agents-json "--verbose=false"})))
  (is (= (into base ["--agents" "{}"]) (duplex/argv {:agents {}})))
  (let [definitions {"reviewer" {"description" "λ \"quoted\"" "prompt" "line one\n$(literal)"
                                  "tools" ["Read"] "fixture" {"enabled" true "limit" 0.125M}}}
        launch {:agent "reviewer" :agents definitions :hermetic "project" :mcp-config [{}]}]
    (is (= definitions (json/read-str (peek (duplex/argv {:agents definitions})) :bigdec true)))
    (is (= (into base ["--exclude-dynamic-system-prompt-sections" "--mcp-config" "{}"
                      "--strict-mcp-config" "--setting-sources" "user" "--agent" "reviewer"
                      "--agents" (json/write-str definitions) "--permission-prompt-tool" "stdio"])
           (duplex/argv (assoc launch :permission-prompts? true))))
    (is (= (into base (options/argv launch {})) (duplex/argv launch))))
  ;; Shape validation does not require a selected name to exist in inline definitions.
  (is (= (into base ["--agent" "unresolved" "--agents" "{}"])
         (duplex/argv {:agent "unresolved" :agents {}}))))

(deftest invalid-agent-definitions-and-alias-conflicts-reject-before-launch
  (fixture/with-fixture [cwd {}]
    (doseq [[key values] [[:agent [nil "" " " "bad\u0000name" 1 true :reviewer [] {}]]
                         [:agents [nil "" " " "bad\u0000json" 1 true [] '("file")
                                   {:keyword "key"} {"nested" {:keyword "key"}}
                                   {"args" '("list")} {"bad" Double/NaN}
                                   {"ratio" 1/2} {"callback" identity}]]
                         [:agents-json [nil "" " " "bad\u0000json" 1 true {} [] :json]]]
            value values]
      (let [e (peer/cause #(duplex/open! {:binary peer/binary :cwd cwd key value}))]
        (is (= :invalid-input (:kind e)))
        (is (= [key] (:path e)))))
    (doseq [launch [{:agents {} :agents-json "{}"}
                    {:agents "same literal" :agents-json "same literal"}
                    {:agent "reviewer" :agents {"reviewer" {}} :agents-json "missing file.json"}]]
      (let [e (peer/cause #(duplex/open! (merge {:binary peer/binary :cwd cwd} launch)))]
        (is (= :unsupported-configuration (:kind e)))
        (is (= :conflicting-option (:reason e)))
        (is (= [] (:path e)))
        (is (= [:agents :agents-json] (:keys e)))))
    (doseq [launch [{:agent-name "reviewer"} {:agent-definitions {}} {:subagents []}
                    {:agent "reviewer" :argv ["--agent" "other"]}]]
      (is (= :invalid-input (:kind (peer/cause #(duplex/open! (merge {:binary peer/binary :cwd cwd} launch)))))))
    (is (not (.exists (io/file cwd "pid"))))))

(deftest actual-agent-definition-argv-preserves-opaque-and-object-values
  (doseq [[launch expected] [[{} base]
                             [{:agent "unknown-native-agent"} (into base ["--agent" "unknown-native-agent"])]
                             [{:agents {}} (into base ["--agents" "{}"])]
                             [{:agents "missing agents.json"} (into base ["--agents" "missing agents.json"])]
                             [{:agents-json "{not parsed locally}"} (into base ["--agents" "{not parsed locally}"])]
                             [{:agent "--verbose=false" :agents-json "--input-format=text"}
                              (into base ["--agent=--verbose=false" "--agents=--input-format=text"])]]]
    (with-options [conn cwd {} launch]
      (is (= expected (json/read-str (slurp (io/file cwd "argv.json")))))
      (is (not (.exists (io/file cwd "seen.jsonl"))))
      (is (= :ready (:phase (duplex/snapshot conn)))))))

(deftest agent-selection-remains-intent-across-sequential-managed-inputs
  (let [definitions {"reviewer" {"description" "Fixture reviewer" "prompt" "λ\n$(literal)" "tools" ["Read"]}}]
    (doseq [field [:agents :agents-json]]
      (with-options [conn cwd {"managed" true "turn_cases" [{} {}]}
                    {:agent "unresolved-fixture-agent" field (if (= field :agents) definitions (json/write-str definitions))
                     :hermetic "full" :tools [] :permission-mode "dontAsk"}]
        (is (= (into base ["--tools" "" "--permission-mode" "dontAsk"
                          "--exclude-dynamic-system-prompt-sections" "--strict-mcp-config"
                          "--setting-sources" "" "--agent" "unresolved-fixture-agent"
                          "--agents" (json/write-str definitions)])
               (json/read-str (slurp (io/file cwd "argv.json")))))
        (doseq [prompt ["first" "second"]]
          (let [r (deref (:result (turn/start! conn prompt)) 2000 ::stuck)]
            (is (= :completed (:status r)))
            (is (= "synthetic-session" (get-in r [:session :id])))
            (is (= "Final managed answer" (:text r)))
            (is (not-any? #(contains? r %) [:agent :agents :agents-json :persona :subagents]))
            (is (nil? (:usage r)))
            (is (nil? (:cost-usd r)))))
        (is (= ["first" "second"] (mapv #(get-in % ["message" "content"]) (turns/seen cwd))))
        (is (every? #(= #{"type" "message" "parent_tool_use_id"} (set (keys %))) (turns/seen cwd)))
        (is (= :ready (:phase (duplex/snapshot conn))))))))

(deftest prompt-file-launch-shapes-share-print-emission
  (is (= base (duplex/argv {})))
  (doseq [key [:system-prompt-file :append-system-prompt-file]
          path ["missing relative prompt.txt" "λ path\n$(literal)" "/missing/absolute/prompt.txt"]]
    (is (= (into base [(str "--" (name key)) path]) (duplex/argv {key path}))))
  (is (= (into base ["--system-prompt-file=--output-format=text" "--append-system-prompt-file=--input-format=text"])
         (duplex/argv {:system-prompt-file "--output-format=text"
                       :append-system-prompt-file "--input-format=text"})))
  (let [launch {:system-prompt "inline replacement" :append-system-prompt "inline append"
                :system-prompt-file "replacement file.txt" :append-system-prompt-file "append file.txt"
                :hermetic false :exclude-dynamic-system-prompt-sections false}]
    (is (= (into base ["--system-prompt" "inline replacement" "--append-system-prompt" "inline append"
                      "--system-prompt-file" "replacement file.txt" "--append-system-prompt-file" "append file.txt"])
           (duplex/argv launch)))
    (is (= (into base (concat (options/argv launch {}) ["--permission-prompt-tool" "stdio"]))
           (duplex/argv (assoc launch :permission-prompts? true)))))
  (is (= (into base ["--append-system-prompt-file" "append file.txt" "--exclude-dynamic-system-prompt-sections"
                    "--strict-mcp-config" "--setting-sources" "user"])
         (duplex/argv {:append-system-prompt-file "append file.txt" :hermetic "project"}))))

(deftest invalid-prompt-file-paths-and-exclusion-conflicts-reject-before-launch
  (fixture/with-fixture [cwd {}]
    (doseq [key [:system-prompt-file :append-system-prompt-file]
            value [nil "" " " "bad\u0000path" 1 true :path [] {} '("path")]]
      (let [e (peer/cause #(duplex/open! {:binary peer/binary :cwd cwd key value}))]
        (is (= :invalid-input (:kind e)))
        (is (= [key] (:path e)))))
    (doseq [launch [{:system-prompt-file "missing replacement.txt" :exclude-dynamic-system-prompt-sections true}
                    {:system-prompt-file "missing replacement.txt" :hermetic true}
                    {:system-prompt-file "missing replacement.txt" :hermetic "project"}]]
      (let [e (peer/cause #(duplex/open! (merge {:binary peer/binary :cwd cwd} launch)))]
        (is (= :unsupported-configuration (:kind e)))
        (is (= :conflicting-option (:reason e)))
        (is (= [] (:path e)))
        (is (= [:exclude-dynamic-system-prompt-sections :system-prompt-file] (:keys e)))))
    (doseq [launch [{:system-prompt-files ["file"]} {:append-system-prompt-files ["file"]}
                    {:prompt-file "file"} {:system-prompt-file "file" :argv ["--input-format" "text"]}]]
      (is (= :invalid-input (:kind (peer/cause #(duplex/open! (merge {:binary peer/binary :cwd cwd} launch)))))))
    (is (not (.exists (io/file cwd "pid"))))))

(deftest actual-prompt-file-argv-preserves-literal-combinations
  (doseq [[launch expected] [[{} base]
                             [{:system-prompt-file "missing replacement.txt"}
                              (into base ["--system-prompt-file" "missing replacement.txt"])]
                             [{:append-system-prompt-file "missing append.txt"}
                              (into base ["--append-system-prompt-file" "missing append.txt"])]
                             [{:system-prompt "" :system-prompt-file "file.txt" :append-system-prompt " "
                               :append-system-prompt-file "--verbose=false"}
                              (into base ["--system-prompt" "" "--append-system-prompt" " "
                                          "--system-prompt-file" "file.txt" "--append-system-prompt-file=--verbose=false"])]
                             [{:system-prompt-file "--output-format=text"}
                              (conj base "--system-prompt-file=--output-format=text")]]]
    (with-options [conn cwd {} launch]
      (is (= expected (json/read-str (slurp (io/file cwd "argv.json")))))
      (is (not (.exists (io/file cwd "seen.jsonl"))))
      (is (= :ready (:phase (duplex/snapshot conn)))))))

(deftest prompt-files-remain-spawn-intent-without-local-injection-across-turns
  (doseq [[launch expected]
          [[{:system-prompt "inline replacement" :append-system-prompt "inline append"
             :system-prompt-file "missing replacement.txt" :append-system-prompt-file "missing append.txt"}
            ["--system-prompt" "inline replacement" "--append-system-prompt" "inline append"
             "--system-prompt-file" "missing replacement.txt" "--append-system-prompt-file" "missing append.txt"]]
           [{:hermetic "full" :append-system-prompt-file "missing append.txt"}
            ["--append-system-prompt-file" "missing append.txt" "--exclude-dynamic-system-prompt-sections"
             "--strict-mcp-config" "--setting-sources" ""]]]]
    (with-options [conn cwd {"managed" true "turn_cases" [{} {}]}
                  (merge {:tools [] :permission-mode "dontAsk"} launch)]
      (is (= (into base (concat ["--tools" "" "--permission-mode" "dontAsk"] expected))
             (json/read-str (slurp (io/file cwd "argv.json")))))
      (doseq [prompt ["literal first" "literal second"]]
        (let [r (deref (:result (turn/start! conn prompt)) 2000 ::stuck)]
          (is (= :completed (:status r)))
          (is (= "synthetic-session" (get-in r [:session :id])))
          (is (= "Final managed answer" (:text r)))
          (is (not-any? #(contains? r %) [:system-prompt-file :append-system-prompt-file
                                        :system-prompt :effective-system-prompt]))
          (is (nil? (:usage r)))
          (is (nil? (:cost-usd r)))))
      (is (= ["literal first" "literal second"] (mapv #(get-in % ["message" "content"]) (turns/seen cwd))))
      (is (every? #(= #{"type" "message" "parent_tool_use_id"} (set (keys %))) (turns/seen cwd)))
      (is (not (.exists (io/file cwd "missing replacement.txt"))))
      (is (not (.exists (io/file cwd "missing append.txt"))))
      (is (= :ready (:phase (duplex/snapshot conn)))))))

(deftest subagent-prompt-launch-types-and-shared-emission
  (is (= base (duplex/argv {})))
  (doseq [text ["" " " "line one\nλ $(literal)"]]
    (is (= (into base ["--append-subagent-system-prompt" text])
           (duplex/argv {:append-subagent-system-prompt text}))))
  (doseq [path ["missing subagent.txt" "/missing/λ path\n$(literal)"]]
    (is (= (into base ["--append-subagent-system-prompt-file" path])
           (duplex/argv {:append-subagent-system-prompt-file path}))))
  (doseq [key [:append-subagent-system-prompt :append-subagent-system-prompt-file]]
    (is (= (conj base (str "--" (name key) "=--input-format=text"))
           (duplex/argv {key "--input-format=text"}))))
  (let [launch {:system-prompt "root replacement" :append-system-prompt "root append"
                :system-prompt-file "missing root.txt" :append-system-prompt-file "missing append.txt"
                :append-subagent-system-prompt "subagent append" :agent "reviewer"}]
    (is (= (into base ["--system-prompt" "root replacement" "--append-system-prompt" "root append"
                      "--system-prompt-file" "missing root.txt" "--append-system-prompt-file" "missing append.txt"
                      "--append-subagent-system-prompt" "subagent append" "--agent" "reviewer"])
           (duplex/argv launch)))
    (is (= (into base (concat (options/argv launch {}) ["--permission-prompt-tool" "stdio"]))
           (duplex/argv (assoc launch :permission-prompts? true)))))
  (is (= (into base ["--append-subagent-system-prompt-file" "missing subagent.txt"
                    "--exclude-dynamic-system-prompt-sections" "--strict-mcp-config" "--setting-sources" ""])
         (duplex/argv {:append-subagent-system-prompt-file "missing subagent.txt" :hermetic true}))))

(deftest invalid-subagent-prompts-and-inline-file-conflicts-reject-before-launch
  (fixture/with-fixture [cwd {}]
    (doseq [[key values] [[:append-subagent-system-prompt [nil true 1 :text [] {} '("text") "bad\u0000text"]]
                         [:append-subagent-system-prompt-file [nil "" " " true 1 :path [] {} '("path") "bad\u0000path"]]]
            value values]
      (let [e (peer/cause #(duplex/open! {:binary peer/binary :cwd cwd key value}))]
        (is (= :invalid-input (:kind e)))
        (is (= [key] (:path e)))))
    (doseq [text ["" "inline text" "same value"]]
      (let [e (peer/cause #(duplex/open! {:binary peer/binary :cwd cwd
                                        :append-subagent-system-prompt text
                                        :append-subagent-system-prompt-file "same value"}))]
        (is (= :unsupported-configuration (:kind e)))
        (is (= :conflicting-option (:reason e)))
        (is (= [] (:path e)))
        (is (= [:append-subagent-system-prompt :append-subagent-system-prompt-file] (:keys e)))))
    (doseq [launch [{:subagent-system-prompt "text"} {:subagent-prompt-file "path"}
                    {:append-subagent-system-prompt-files ["path"]}
                    {:append-subagent-system-prompt "text" :argv ["--input-format" "text"]}]]
      (is (= :invalid-input (:kind (peer/cause #(duplex/open! (merge {:binary peer/binary :cwd cwd} launch)))))))
    (is (not (.exists (io/file cwd "pid"))))))

(deftest actual-subagent-prompt-argv-preserves-empty-inline-and-literal-file
  (doseq [[launch expected] [[{} base]
                             [{:append-subagent-system-prompt ""}
                              (into base ["--append-subagent-system-prompt" ""])]
                             [{:append-subagent-system-prompt " "}
                              (into base ["--append-subagent-system-prompt" " "])]
                             [{:append-subagent-system-prompt-file "missing subagent.txt"}
                              (into base ["--append-subagent-system-prompt-file" "missing subagent.txt"])]
                             [{:append-subagent-system-prompt "--output-format=text"}
                              (conj base "--append-subagent-system-prompt=--output-format=text")]
                             [{:append-subagent-system-prompt-file "--verbose=false"}
                              (conj base "--append-subagent-system-prompt-file=--verbose=false")]]]
    (with-options [conn cwd {} launch]
      (is (= expected (json/read-str (slurp (io/file cwd "argv.json")))))
      (is (not (.exists (io/file cwd "seen.jsonl"))))
      (is (= :ready (:phase (duplex/snapshot conn)))))))

(deftest subagent-prompt-options-do-not-change-local-root-inputs-or-observations
  (doseq [[launch expected]
          [[{:append-subagent-system-prompt "λ\n$(literal)" :system-prompt "root prompt" :agent "reviewer"}
            ["--system-prompt" "root prompt" "--append-subagent-system-prompt" "λ\n$(literal)" "--agent" "reviewer"]]
           [{:append-subagent-system-prompt-file "missing subagent.txt" :hermetic "full"}
            ["--append-subagent-system-prompt-file" "missing subagent.txt" "--exclude-dynamic-system-prompt-sections"
             "--strict-mcp-config" "--setting-sources" ""]]]]
    (with-options [conn cwd {"managed" true "turn_cases" [{} {}]}
                  (merge {:tools [] :permission-mode "dontAsk"} launch)]
      (is (= (into base (concat ["--tools" "" "--permission-mode" "dontAsk"] expected))
             (json/read-str (slurp (io/file cwd "argv.json")))))
      (doseq [prompt ["literal first" "literal second"]]
        (let [r (deref (:result (turn/start! conn prompt)) 2000 ::stuck)]
          (is (= :completed (:status r)))
          (is (= "synthetic-session" (get-in r [:session :id])))
          (is (= "Final managed answer" (:text r)))
          (is (not-any? #(contains? r %) [:append-subagent-system-prompt :append-subagent-system-prompt-file
                                        :subagents :effective-subagent-prompt]))
          (is (nil? (:usage r)))
          (is (nil? (:cost-usd r)))))
      (is (= ["literal first" "literal second"] (mapv #(get-in % ["message" "content"]) (turns/seen cwd))))
      (is (every? #(= #{"type" "message" "parent_tool_use_id"} (set (keys %))) (turns/seen cwd)))
      (is (not (.exists (io/file cwd "missing subagent.txt"))))
      (is (= :ready (:phase (duplex/snapshot conn)))))))

(deftest snapshot-and-persistence-launch-values-share-print-contract
  (is (= base (duplex/argv {})))
  (is (= base (duplex/argv {:no-session-persistence false})))
  (is (= (conj base "--no-session-persistence") (duplex/argv {:no-session-persistence true})))
  (doseq [value ["on" "off"]]
    (is (= (into base ["--system-prompt-snapshot" value])
           (duplex/argv {:system-prompt-snapshot value}))))
  (let [launch {:system-prompt "root replacement" :system-prompt-file "missing root.txt"
                :append-system-prompt "root append" :system-prompt-snapshot "off"
                :no-session-persistence true :tools []}]
    (is (= (into base ["--tools" "" "--system-prompt" "root replacement" "--append-system-prompt" "root append"
                      "--system-prompt-file" "missing root.txt" "--system-prompt-snapshot" "off"
                      "--no-session-persistence" "--permission-prompt-tool" "stdio"])
           (duplex/argv (assoc launch :permission-prompts? true))))
    (is (= (into base (options/argv launch {})) (duplex/argv launch))))
  ;; There is no guessed conflict between requested native recording and no history.
  (is (= (into base ["--system-prompt-snapshot" "on" "--no-session-persistence"])
         (duplex/argv {:system-prompt-snapshot "on" :no-session-persistence true}))))

(deftest invalid-snapshot-and-persistence-options-fail-before-launch
  (fixture/with-fixture [cwd {}]
    (doseq [[key values] [[:system-prompt-snapshot [nil true false 1 :on [] {}]]
                         [:no-session-persistence [nil "true" "false" 1 :true [] {}]]]
            value values]
      (let [e (peer/cause #(duplex/open! {:binary peer/binary :cwd cwd key value}))]
        (is (= :invalid-input (:kind e)))
        (is (= [key] (:path e)))))
    (doseq [value ["" "ON" "unknown" "--output-format=text" "bad\u0000value"]]
      (let [e (peer/cause #(duplex/open! {:binary peer/binary :cwd cwd :system-prompt-snapshot value}))]
        (is (= :unsupported-configuration (:kind e)))
        (is (= [:system-prompt-snapshot] (:path e)))))
    (doseq [launch [{:prompt-snapshot "off"} {:session-persistence false} {:ephemeral true}
                    {:no-session-persistence true :resume-selector "unsupported"}
                    {:no-session-persistence true :argv ["--system-prompt-snapshot" "off"]}]]
      (is (= :invalid-input (:kind (peer/cause #(duplex/open! (merge {:binary peer/binary :cwd cwd} launch)))))))
    (is (not (.exists (io/file cwd "pid"))))))

(deftest actual-snapshot-and-persistence-argv-preserves-omitted-defaults
  (doseq [[launch expected] [[{} base]
                             [{:no-session-persistence false} base]
                             [{:no-session-persistence true} (conj base "--no-session-persistence")]
                             [{:system-prompt-snapshot "on"} (into base ["--system-prompt-snapshot" "on"])]
                             [{:system-prompt-snapshot "off"} (into base ["--system-prompt-snapshot" "off"])]
                             [{:system-prompt-snapshot "off" :no-session-persistence true}
                              (into base ["--system-prompt-snapshot" "off" "--no-session-persistence"])]]]
    (with-options [conn cwd {} launch]
      (is (= expected (json/read-str (slurp (io/file cwd "argv.json")))))
      (is (not (.exists (io/file cwd "seen.jsonl"))))
      (is (= :ready (:phase (duplex/snapshot conn)))))))

(deftest no-history-and-snapshot-intent-preserves-observed-sequential-session
  (doseq [snapshot ["on" "off"]]
    (with-options [conn cwd {"managed" true "turn_cases" [{} {}]}
                  {:system-prompt-snapshot snapshot :no-session-persistence true
                   :append-system-prompt "configured once" :tools [] :permission-mode "dontAsk"}]
      (is (= (into base ["--tools" "" "--permission-mode" "dontAsk" "--append-system-prompt" "configured once"
                        "--system-prompt-snapshot" snapshot "--no-session-persistence"])
             (json/read-str (slurp (io/file cwd "argv.json")))))
      (doseq [[index prompt] [[0 "first"] [1 "second"]]]
        (let [r (deref (:result (turn/start! conn prompt)) 2000 ::stuck)]
          (is (= :completed (:status r)))
          (is (= index (:turn-index r)))
          (is (= "synthetic-session" (get-in r [:session :id])))
          (is (= "Final managed answer" (:text r)))
          (is (not-any? #(contains? r %) [:system-prompt-snapshot :no-session-persistence
                                        :persistent? :resumable? :recorded-system-prompt]))
          (is (nil? (:usage r)))
          (is (nil? (:cost-usd r)))))
      (is (= ["first" "second"] (mapv #(get-in % ["message" "content"]) (turns/seen cwd))))
      (is (every? #(= #{"type" "message" "parent_tool_use_id"} (set (keys %))) (turns/seen cwd)))
      (is (= :ready (:phase (duplex/snapshot conn)))))))

(deftest resource-plugin-and-beta-launch-shapes-share-print-order
  (is (= base (duplex/argv {:files [] :plugin-dirs [] :plugin-urls [] :betas []})))
  (doseq [[key flag] [[:files "--file"] [:plugin-dirs "--plugin-dir"] [:plugin-urls "--plugin-url"] [:betas "--betas"]]]
    (is (= (into base [flag "literal λ\n$(value)" flag "literal λ\n$(value)" (str flag "=--input-format=text")])
           (duplex/argv {key ["literal λ\n$(value)" "literal λ\n$(value)" "--input-format=text"]}))))
  (is (= (into base ["--betas" "beta-a,beta-b"]) (duplex/argv {:betas "beta-a,beta-b"})))
  (is (= (conj base "--betas=--verbose=false") (duplex/argv {:betas "--verbose=false"})))
  (let [launch {:files ["file_fixture:relative doc.txt" "file_fixture:relative doc.txt"]
                :plugin-dirs ["missing plugin.zip" "--verbose=false"]
                :plugin-urls ["https://fixture.invalid/plugin.zip" "not a URL"]
                :betas ["beta-a" "beta-b" "beta-a"] :tools []}]
    (is (= (into base ["--tools" "" "--betas" "beta-a" "--betas" "beta-b" "--betas" "beta-a"
                      "--file" "file_fixture:relative doc.txt" "--file" "file_fixture:relative doc.txt"
                      "--plugin-dir" "missing plugin.zip" "--plugin-dir=--verbose=false"
                      "--plugin-url" "https://fixture.invalid/plugin.zip" "--plugin-url" "not a URL"
                      "--permission-prompt-tool" "stdio"])
           (duplex/argv (assoc launch :permission-prompts? true))))
    (is (= (into base (options/argv launch {})) (duplex/argv launch))))
  ;; Native file/URL/header validity is distinct from the local string API shape.
  (is (= (into base ["--file" "not a file spec" "--plugin-dir" "not an existing path" "--plugin-url" "not a URL"])
         (duplex/argv {:files ["not a file spec"] :plugin-dirs ["not an existing path"] :plugin-urls ["not a URL"]}))))

(deftest invalid-resource-plugin-and-beta-values-reject-before-process
  (fixture/with-fixture [cwd {}]
    (doseq [key [:files :plugin-dirs :plugin-urls :betas]
            value (concat [nil true 1 :value {} '("value") [nil] [1] [""] [" "] ["bad\u0000value"]]
                          (if (= key :betas) ["" " " "bad\u0000value"] ["scalar string"]))]
      (let [e (peer/cause #(duplex/open! {:binary peer/binary :cwd cwd key value}))]
        (is (= :invalid-input (:kind e)))
        (is (= [key] (:path e)))))
    (doseq [launch [{:file "value"} {:plugin-dir "value"} {:plugin-url "value"} {:beta "value"}
                    {:plugin-dirs [] :argv ["--input-format" "text"]}]]
      (is (= :invalid-input (:kind (peer/cause #(duplex/open! (merge {:binary peer/binary :cwd cwd} launch)))))))
    (is (not (.exists (io/file cwd "pid"))))))

(deftest actual-resource-plugin-and-beta-argv-is-literal-and-omits-empty-vectors
  (doseq [[launch expected] [[{} base]
                             [{:files [] :plugin-dirs [] :plugin-urls [] :betas []} base]
                             [{:files ["file_fixture:doc.txt" "--output-format=text"]}
                              (into base ["--file" "file_fixture:doc.txt" "--file=--output-format=text"])]
                             [{:plugin-dirs ["missing plugin.zip"] :plugin-urls ["https://fixture.invalid/plugin.zip"]}
                              (into base ["--plugin-dir" "missing plugin.zip" "--plugin-url" "https://fixture.invalid/plugin.zip"])]
                             [{:betas "beta-a,beta-b"} (into base ["--betas" "beta-a,beta-b"])]
                             [{:betas ["beta-a" "beta-b"]} (into base ["--betas" "beta-a" "--betas" "beta-b"])]]]
    (with-options [conn cwd {} launch]
      (is (= expected (json/read-str (slurp (io/file cwd "argv.json")))))
      (is (not (.exists (io/file cwd "seen.jsonl"))))
      (is (= :ready (:phase (duplex/snapshot conn)))))))

(deftest resource-plugin-and-beta-settings-remain-spawn-intent-across-turns
  (with-options [conn cwd {"managed" true "turn_cases" [{} {}]}
                {:files ["file_fixture:doc.txt"] :plugin-dirs ["missing plugin.zip"]
                 :plugin-urls ["https://fixture.invalid/plugin.zip"] :betas ["beta-a" "beta-b"]
                 :hermetic "full" :tools [] :permission-mode "dontAsk"}]
    (is (= (into base ["--tools" "" "--permission-mode" "dontAsk" "--exclude-dynamic-system-prompt-sections"
                      "--strict-mcp-config" "--setting-sources" "" "--betas" "beta-a" "--betas" "beta-b"
                      "--file" "file_fixture:doc.txt" "--plugin-dir" "missing plugin.zip"
                      "--plugin-url" "https://fixture.invalid/plugin.zip"])
           (json/read-str (slurp (io/file cwd "argv.json")))))
    (doseq [prompt ["first" "second"]]
      (let [r (deref (:result (turn/start! conn prompt)) 2000 ::stuck)]
        (is (= :completed (:status r)))
        (is (= "synthetic-session" (get-in r [:session :id])))
        (is (= "Final managed answer" (:text r)))
        (is (not-any? #(contains? r %) [:files :plugin-dirs :plugin-urls :betas :loaded-plugins :downloaded-files]))
        (is (nil? (:usage r)))
        (is (nil? (:cost-usd r)))))
    (is (= ["first" "second"] (mapv #(get-in % ["message" "content"]) (turns/seen cwd))))
    (is (every? #(= #{"type" "message" "parent_tool_use_id"} (set (keys %))) (turns/seen cwd)))
    (is (not (.exists (io/file cwd "doc.txt"))))
    (is (not (.exists (io/file cwd "missing plugin.zip"))))
    (is (= :ready (:phase (duplex/snapshot conn))))))

(deftest debug-launch-shapes-and-enabling-intent-share-print-contract
  (is (= base (duplex/argv {})))
  (is (= base (duplex/argv {:debug false})))
  (is (= (conj base "--debug") (duplex/argv {:debug true})))
  (is (= (into base ["--debug" "api,hooks"]) (duplex/argv {:debug-filter "api,hooks"})))
  (is (= (duplex/argv {:debug-filter "api,hooks"})
         (duplex/argv {:debug true :debug-filter "api,hooks"})))
  (is (= (into base ["--debug-file" "missing debug.log"]) (duplex/argv {:debug-file "missing debug.log"})))
  (is (= (into base ["--debug=--output-format=text" "--debug-file=--input-format=text"])
         (duplex/argv {:debug-filter "--output-format=text" :debug-file "--input-format=text"})))
  (let [launch {:debug true :debug-filter "api,!file λ\n$(literal)" :debug-file "missing debug.log"
                :model "fixture-model" :permission-mode "dontAsk" :tools []}]
    (is (= (into base ["--model" "fixture-model" "--tools" "" "--permission-mode" "dontAsk"
                      "--debug" "api,!file λ\n$(literal)" "--debug-file" "missing debug.log"
                      "--permission-prompt-tool" "stdio"])
           (duplex/argv (assoc launch :permission-prompts? true))))
    (is (= (into (conj base "--model" "fixture-model")
                 (options/argv (dissoc launch :model) {})) (duplex/argv launch)))))

(deftest invalid-debug-options-and-explicit-disable-conflicts-reject-before-launch
  (fixture/with-fixture [cwd {}]
    (doseq [[key values] [[:debug [nil "true" 1 :true [] {}]]
                         [:debug-filter [nil "" " " "bad\u0000filter" 1 true :api [] {}]]
                         [:debug-file [nil "" " " "bad\u0000path" 1 true :path [] {}]]]
            value values]
      (let [e (peer/cause #(duplex/open! {:binary peer/binary :cwd cwd key value}))]
        (is (= :invalid-input (:kind e)))
        (is (= [key] (:path e)))))
    (doseq [[launch keys] [[{:debug false :debug-filter "api"} [:debug :debug-filter]]
                           [{:debug false :debug-file "file.log"} [:debug :debug-file]]
                           [{:debug false :debug-filter "api" :debug-file "file.log"} [:debug :debug-filter]]]]
      (let [e (peer/cause #(duplex/open! (merge {:binary peer/binary :cwd cwd} launch)))]
        (is (= :unsupported-configuration (:kind e)))
        (is (= :conflicting-option (:reason e)))
        (is (= [] (:path e)))
        (is (= keys (:keys e)))))
    (doseq [launch [{:debug-log "file.log"} {:debug-filters ["api"]} {:debug-file-path "file.log"}
                    {:debug true :argv ["--input-format" "text"]}]]
      (is (= :invalid-input (:kind (peer/cause #(duplex/open! (merge {:binary peer/binary :cwd cwd} launch)))))))
    (is (not (.exists (io/file cwd "pid"))))))

(deftest actual-debug-argv-keeps-filter-and-file-distinct
  (doseq [[launch expected] [[{} base]
                             [{:debug false} base]
                             [{:debug true} (conj base "--debug")]
                             [{:debug true :debug-filter "api,hooks"} (into base ["--debug" "api,hooks"])]
                             [{:debug-file "missing debug.log"} (into base ["--debug-file" "missing debug.log"])]
                             [{:debug true :debug-file "missing debug.log"}
                              (into base ["--debug" "--debug-file" "missing debug.log"])]]]
    (with-options [conn cwd {} launch]
      (is (= expected (json/read-str (slurp (io/file cwd "argv.json")))))
      (is (not (.exists (io/file cwd "seen.jsonl"))))
      (is (not (.exists (io/file cwd "missing debug.log"))))
      (is (= :ready (:phase (duplex/snapshot conn)))))))

(deftest debug-intent-keeps-owned-stderr-bounded-and-root-turns-reusable
  (let [burst (str (apply str (repeat 20000 "x")) "λ synthetic-debug-tail")]
    (with-options [conn cwd {"managed" true "turn_cases" [{} {}] "stderr_text" burst}
                  {:debug true :debug-filter "api,!file" :debug-file "missing debug.log"
                   :tools [] :permission-mode "dontAsk"}]
      (is (= (into base ["--tools" "" "--permission-mode" "dontAsk" "--debug" "api,!file"
                        "--debug-file" "missing debug.log"])
             (json/read-str (slurp (io/file cwd "argv.json")))))
      (let [preview (loop [n 0]
                      (let [s (:stderr-preview (duplex/snapshot conn))]
                        (if (or (str/ends-with? s "synthetic-debug-tail") (>= n 300)) s
                            (do (Thread/sleep 5) (recur (inc n))))))]
        (is (= (subs burst (- (count burst) 512)) preview)))
      (doseq [prompt ["first" "second"]]
        (let [r (deref (:result (turn/start! conn prompt)) 2000 ::stuck)]
          (is (= :completed (:status r)))
          (is (= "synthetic-session" (get-in r [:session :id])))
          (is (= "Final managed answer" (:text r)))
          (is (not-any? #(contains? r %) [:debug :debug-filter :debug-file :native-debug-enabled?]))
          (is (nil? (:usage r)))
          (is (nil? (:cost-usd r)))))
      (is (= ["first" "second"] (mapv #(get-in % ["message" "content"]) (turns/seen cwd))))
      (is (not (.exists (io/file cwd "missing debug.log"))))
      (is (= :ready (:phase (duplex/snapshot conn))))
      (duplex/close! conn)
      (let [closed (deref (:done conn) 5000 ::stuck)]
        (is (= (subs burst (- (count burst) 16384)) (:stderr closed)))
        (is (= :closed (:phase closed)))
        (is (false? (:alive? closed)))))))

(deftest event-launch-booleans-preserve-fixed-transport-and-shared-order
  (let [flags [:include-partial-messages :include-hook-events :forward-subagent-text]]
    (is (= base (duplex/argv {})))
    (is (= base (duplex/argv (zipmap flags (repeat false)))))
    (doseq [partial? [false true] hook? [false true] child? [false true]]
      (let [launch (zipmap flags [partial? hook? child?])
            expected (into base (for [key flags :when (get launch key)] (str "--" (name key))))]
        (is (= expected (duplex/argv launch)))))
    (let [launch (merge (zipmap flags (repeat true)) {:tools [] :debug true})]
      (is (= (into base ["--tools" "" "--include-partial-messages" "--include-hook-events"
                        "--forward-subagent-text" "--debug" "--permission-prompt-tool" "stdio"])
             (duplex/argv (assoc launch :permission-prompts? true))))
      (is (= (into base (options/argv launch {})) (duplex/argv launch))))))

(deftest invalid-event-launch-settings-reject-before-process-creation
  (fixture/with-fixture [cwd {}]
    (doseq [key [:include-partial-messages :include-hook-events :forward-subagent-text]
            value [nil "true" "false" 1 :true [] {}]]
      (let [e (peer/cause #(duplex/open! {:binary peer/binary :cwd cwd key value}))]
        (is (= :invalid-input (:kind e)))
        (is (= [key] (:path e)))))
    (doseq [launch [{:partial-messages true} {:hook-events true} {:subagent-text true}
                    {:include-partial-messages true :output-format "text"}
                    {:forward-subagent-text true :argv ["--input-format" "text"]}]]
      (is (= :invalid-input (:kind (peer/cause #(duplex/open! (merge {:binary peer/binary :cwd cwd} launch)))))))
    (is (not (.exists (io/file cwd "pid"))))))

(deftest actual-event-argv-omits-absent-and-false-flags
  (doseq [[launch expected] [[{} base]
                             [{:include-partial-messages false :include-hook-events false :forward-subagent-text false} base]
                             [{:include-partial-messages true} (conj base "--include-partial-messages")]
                             [{:include-hook-events true} (conj base "--include-hook-events")]
                             [{:forward-subagent-text true} (conj base "--forward-subagent-text")]
                             [{:include-partial-messages true :include-hook-events true :forward-subagent-text true}
                              (into base ["--include-partial-messages" "--include-hook-events" "--forward-subagent-text"])]]]
    (with-options [conn cwd {} launch]
      (let [args (json/read-str (slurp (io/file cwd "argv.json")))]
        (is (= expected args))
        (is (= 1 (get (frequencies args) "--input-format")))
        (is (= 1 (get (frequencies args) "--output-format"))))
      (is (not (.exists (io/file cwd "seen.jsonl"))))
      (is (= :ready (:phase (duplex/snapshot conn)))))))

(deftest event-intent-does-not-filter-observations-or-promote-child-completion
  (let [extra [{"type" "system" "subtype" "hook_started" "session_id" "synthetic-session"
                "hook_id" "fixture-hook" "fixture_tag" "hook-start" "native_extra" {"nullable" nil}}
               {"type" "system" "subtype" "hook_response" "session_id" "synthetic-session"
                "hook_id" "fixture-hook" "fixture_tag" "hook-end" "output" "synthetic hook output"}
               {"type" "user" "session_id" "synthetic-session" "parent_tool_use_id" "child-tool"
                "fixture_tag" "child-user" "message" {"role" "user" "content" "CHILD USER"}}
               {"type" "stream_event" "session_id" "synthetic-session" "parent_tool_use_id" "child-tool"
                "fixture_tag" "child-delta"
                "event" {"type" "content_block_delta" "delta" {"type" "text_delta" "text" "CHILD DELTA"}}}]]
    (doseq [enabled? [false true]]
      (with-options [conn cwd {"managed" true "turn_cases" [{"mode" "gated" "extra_events" extra} {}]}
                    {:include-partial-messages enabled? :include-hook-events enabled? :forward-subagent-text enabled?}]
        (is (= (cond-> base enabled? (into ["--include-partial-messages" "--include-hook-events" "--forward-subagent-text"]))
               (json/read-str (slurp (io/file cwd "argv.json")))))
        (let [op (turn/start! conn "first literal prompt")]
          (fixture/wait-file! cwd "turn-ready")
          (let [frames (loop [n 0 xs []]
                         (if (or (= 4 (count (filter #(get-in % [:native "fixture_tag"]) xs))) (>= n 100)) xs
                             (let [frame (turn/next-message! op 20)]
                               (recur (inc n) (cond-> xs frame (conj frame))))))]
            (is (= extra (mapv :native (filter #(get-in % [:native "fixture_tag"]) frames)))))
          (is (= "Root partial" (:text-preview (turn/snapshot op))))
          (is (= :running (:phase (turn/snapshot op))))
          (is (= ::waiting (deref (:result op) 30 ::waiting)))
          (spit (io/file cwd "turn-release") "")
          (let [r (deref (:result op) 2000 ::stuck)]
            (is (= :completed (:status r)))
            (is (= "Final managed answer" (:text r)))
            (is (= "Root partial" (get-in r [:native :partial-text])))
            (is (= 4 (get-in r [:native :event-count])))
            (is (nil? (:usage r)))
            (is (nil? (:cost-usd r)))))
        (let [op (turn/start! conn "second literal prompt") r (deref (:result op) 2000 ::stuck)
              frames (loop [xs []] (if-let [frame (turn/next-message! op 10)] (recur (conj xs frame)) xs))]
          (is (= :completed (:status r)))
          (is (= 1 (:turn-index r)))
          (is (= "synthetic-session" (get-in r [:session :id])))
          (is (= "Final managed answer" (:text r)))
          (is (not-any? #(get-in % [:native "fixture_tag"]) frames)))
        (is (= ["first literal prompt" "second literal prompt"] (mapv #(get-in % ["message" "content"]) (turns/seen cwd))))
        (is (= :ready (:phase (duplex/snapshot conn))))))))


(deftest safety-and-skill-flags-preserve-booleans-and-shared-order
  (let [flags [:dangerously-skip-permissions :allow-dangerously-skip-permissions
               :restricted :safe-mode :disable-slash-commands]]
    (is (= base (duplex/argv {})))
    (is (= base (duplex/argv (zipmap flags (repeat false)))))
    (doseq [key flags]
      (is (= (conj base (str "--" (name key))) (duplex/argv {key true})))
      (is (= base (duplex/argv {key false}))))
    ;; Allowing a future bypass choice is distinct from enabling bypass.
    (doseq [restricted? [false true] allow? [false true] safe? [false true] skills? [false true]]
      (let [launch {:restricted restricted? :allow-dangerously-skip-permissions allow?
                    :safe-mode safe? :disable-slash-commands skills?}]
        (is (= (into base (for [key (rest flags) :when (get launch key)] (str "--" (name key))))
               (duplex/argv launch)))))
    (let [launch {:restricted false :dangerously-skip-permissions true
                  :allow-dangerously-skip-permissions true :safe-mode true
                  :disable-slash-commands true :permission-mode "bypassPermissions"
                  :tools [] :include-hook-events true}]
      (is (= (into base ["--tools" "" "--permission-mode" "bypassPermissions"
                        "--dangerously-skip-permissions" "--allow-dangerously-skip-permissions"
                        "--safe-mode" "--disable-slash-commands" "--include-hook-events"
                        "--permission-prompt-tool" "stdio"])
             (duplex/argv (assoc launch :permission-prompts? true))))
      (is (= (into base (options/argv launch {})) (duplex/argv launch))))))

(deftest invalid-safety-values-and-restricted-bypass-conflicts-never-launch
  (fixture/with-fixture [cwd {}]
    (doseq [key [:restricted :safe-mode :disable-slash-commands
                 :dangerously-skip-permissions :allow-dangerously-skip-permissions]
            value [nil "true" "false" 1 :true [] {}]]
      (let [e (peer/cause #(duplex/open! {:binary peer/binary :cwd cwd key value}))]
        (is (= :invalid-input (:kind e)))
        (is (= [key] (:path e)))))
    (doseq [launch [{:restricted true :dangerously-skip-permissions true}
                    {:restricted true :permission-mode "bypassPermissions"}
                    {:restricted true :dangerously-skip-permissions true :allow-dangerously-skip-permissions true}]]
      (let [e (peer/cause #(duplex/open! (merge {:binary peer/binary :cwd cwd} launch)))]
        (is (= :unsupported-configuration (:kind e)))
        (is (= [] (:path e)))
        (is (= [:restricted :permission-mode :dangerously-skip-permissions] (:keys e)))))
    (doseq [launch [{:restricted true :bare-mode true} {:safe-mode true :argv ["--print"]}
                    {:disable-slash-commands true :disable-skills true}
                    {:allow-dangerously-skip-permissions true :permission-prompts "none"}]]
      (is (= :invalid-input (:kind (peer/cause #(duplex/open! (merge {:binary peer/binary :cwd cwd} launch)))))))
    (is (not (.exists (io/file cwd "pid"))))))

(deftest actual-safety-argv-preserves-omission-and-independent-intents
  (doseq [[launch expected] [[{} base]
                             [{:restricted false :safe-mode false :disable-slash-commands false
                               :dangerously-skip-permissions false :allow-dangerously-skip-permissions false} base]
                             [{:restricted true :safe-mode true :disable-slash-commands true}
                              (into base ["--restricted" "--safe-mode" "--disable-slash-commands"])]
                             [{:restricted true :allow-dangerously-skip-permissions true}
                              (into base ["--allow-dangerously-skip-permissions" "--restricted"])]
                             [{:dangerously-skip-permissions true :allow-dangerously-skip-permissions true}
                              (into base ["--dangerously-skip-permissions" "--allow-dangerously-skip-permissions"])]]]
    (with-options [conn cwd {} launch]
      (is (= expected (json/read-str (slurp (io/file cwd "argv.json")))))
      (is (not (.exists (io/file cwd "seen.jsonl"))))
      (is (= :ready (:phase (duplex/snapshot conn)))))))

(deftest safety-intent-does-not-auto-answer-observed-permissions-or-settle-root
  ;; The scripted peer emits permissions regardless of launch intent; these are
  ;; host observation/response checks, not native enforcement or bypass evidence.
  (doseq [launch [{:restricted true :allow-dangerously-skip-permissions true
                  :safe-mode true :disable-slash-commands true}
                 {:dangerously-skip-permissions true :allow-dangerously-skip-permissions true
                  :safe-mode true :disable-slash-commands true}]]
    (with-options [conn cwd {"managed" true "turn_cases" [{"mode" "controlled" "permissions" [{} {}]} {}]}
                  (assoc launch :permission-prompts? true)]
      (is (= (duplex/argv (assoc launch :permission-prompts? true))
             (json/read-str (slurp (io/file cwd "argv.json")))))
      (peer/wait-startup-frames! conn 4)
      (let [op (controls/start! conn cwd)]
        (permissions/wait-permissions! op 2)
        (is (= 2 (get-in (turn/snapshot op) [:permissions :pending-count])))
        (is (empty? (permissions/responses cwd)))
        (is (= ::waiting (deref (:result op) 30 ::waiting)))
        (let [allow (turn/respond-permission! conn op "permission-1-0" {:behavior "allow"})
              deny (turn/respond-permission! conn op "permission-1-1" {:behavior "deny" :message "Explicit fixture decision"})]
          (is (= :written (:status (deref (:result allow) 2000 ::stuck))))
          (is (= :written (:status (deref (:result deny) 2000 ::stuck))))
          (fixture/wait-file! cwd "permission-response-2")
          (is (= {"behavior" "allow" "updatedInput" {"literal" "λ\n$(literal)"}}
                 (get-in (first (permissions/responses cwd)) ["response" "response"])))
          (is (= "Explicit fixture decision"
                 (get-in (second (permissions/responses cwd)) ["response" "response" "message"])))
          (is (= :permission-not-pending
                 (:reason (peer/cause #(turn/respond-permission! conn op "permission-1-0" {:behavior "allow"})))))
          (is (= ::waiting (deref (:result op) 30 ::waiting))))
        (controls/finish! cwd)
        (let [r (deref (:result op) 2000 ::stuck)]
          (is (= :completed (:status r)))
          (is (= "Controlled final answer" (:text r)))
          (is (nil? (:usage r)))
          (is (nil? (:cost-usd r)))
          (is (not-any? #(contains? r %) [:restricted :safe-mode :disable-slash-commands :permissions-bypassed?]))))
      (let [r (deref (:result (turn/start! conn "second literal prompt")) 2000 ::stuck)]
        (is (= :completed (:status r)))
        (is (= 1 (:turn-index r)))
        (is (= "synthetic-session" (get-in r [:session :id]))))
      (is (= ["fixture turn" "second literal prompt"]
             (mapv #(get-in % ["message" "content"]) (filter #(= "user" (get % "type")) (turns/seen cwd)))))
      (is (= 2 (count (permissions/responses cwd))))
      (is (= :ready (:phase (duplex/snapshot conn))))
      (duplex/close! conn)
      (let [closed (deref (:done conn) 5000 ::stuck)]
        (is (= :closed (:phase closed)))
        (is (false? (:alive? closed)))))))


(deftest advisor-and-autocompact-preserve-native-values-and-shared-order
  (is (= base (duplex/argv {})))
  (doseq [model ["opus" "custom:model,λ" "--model=literal" " model with spaces "]]
    (is (= (into base (if (str/starts-with? model "-") [(str "--advisor=" model)] ["--advisor" model]))
           (duplex/argv {:advisor model}))))
  (doseq [window [100000 1000000 "auto" "100k" "1M" "0.5m" "100.5K" "0.100m"]]
    (is (= (into base ["--autocompact" (str window)]) (duplex/argv {:autocompact window}))))
  (let [launch {:advisor "--custom-advisor" :autocompact "0.5m" :effort "low"
                :max-turns 1 :max-thinking-tokens 0 :max-budget-usd 0.25
                :fallback-model "fallback" :system-prompt ""}]
    (is (= (into base ["--max-turns" "1" "--system-prompt" "" "--advisor=--custom-advisor"
                      "--effort" "low" "--max-budget-usd" "0.25" "--max-thinking-tokens" "0"
                      "--autocompact" "0.5m" "--fallback-model" "fallback"
                      "--permission-prompt-tool" "stdio"])
           (duplex/argv (assoc launch :permission-prompts? true))))
    (is (= (into base (options/argv launch {})) (duplex/argv launch)))))

(deftest invalid-advisor-and-autocompact-settings-fail-before-launch
  (fixture/with-fixture [cwd {}]
    (doseq [value [nil "" " " "bad\u0000model" true 1 :opus [] {}]]
      (let [e (peer/cause #(duplex/open! {:binary peer/binary :cwd cwd :advisor value}))]
        (is (= :invalid-input (:kind e)))
        (is (= [:advisor] (:path e)))))
    (doseq [value [nil true 99999 1000001 500000.5 ##Inf ##NaN :auto [] {}
                   "200" "200000" " auto" "auto " " 100k" "100k "
                   "99k" "1.01m" "0k" "-100k" "100kb" "NaNm" "Infinitym"]]
      (let [e (peer/cause #(duplex/open! {:binary peer/binary :cwd cwd :autocompact value}))]
        (is (= :invalid-input (:kind e)))
        (is (= [:autocompact] (:path e)))))
    (doseq [launch [{:advisor "opus" :advisor-model "other"} {:autocompact "auto" :compact-now true}
                    {:advisor "opus" :argv ["--input-format" "text"]}
                    {:autocompact 100000 :output-format "text"}]]
      (is (= :invalid-input (:kind (peer/cause #(duplex/open! (merge {:binary peer/binary :cwd cwd} launch)))))))
    (is (not (.exists (io/file cwd "pid"))))))

(deftest actual-advisor-and-autocompact-argv-preserves-omission-and-units
  (doseq [[launch expected] [[{} base]
                             [{:advisor "opus"} (into base ["--advisor" "opus"])]
                             [{:advisor "--literal-model"} (conj base "--advisor=--literal-model")]
                             [{:autocompact "auto"} (into base ["--autocompact" "auto"])]
                             [{:autocompact 100000} (into base ["--autocompact" "100000"])]
                             [{:autocompact "1M"} (into base ["--autocompact" "1M"])]
                             [{:advisor "custom-model" :autocompact "0.5m"}
                              (into base ["--advisor" "custom-model" "--autocompact" "0.5m"])]]]
    (with-options [conn cwd {} launch]
      (is (= expected (json/read-str (slurp (io/file cwd "argv.json")))))
      (is (not (.exists (io/file cwd "seen.jsonl"))))
      (is (= :ready (:phase (duplex/snapshot conn)))))))

(deftest requested-advisor-window-does-not-infer-effective-settings-or-accounting
  (doseq [launch [{:advisor "opus" :autocompact "auto"}
                 {:advisor "--literal-advisor" :autocompact 1000000 :max-turns 1 :max-budget-usd 0.01}]]
    ;; The peer emits a scripted compact-shaped system frame, independently of
    ;; requested settings; retain observations without fabricating effective config.
    (let [event {"type" "system" "subtype" "compact_boundary" "session_id" "synthetic-session"
                 "compact_metadata" {"trigger" "synthetic" "pre_tokens" 123} "opaque" nil}]
      (with-options [conn cwd {"managed" true "turn_cases" [{"extra_events" [event]} {}]} launch]
        (is (= (duplex/argv launch) (json/read-str (slurp (io/file cwd "argv.json")))))
        (doseq [[index prompt] (map-indexed vector ["first literal prompt" "second literal prompt"])]
          (let [op (turn/start! conn prompt) r (deref (:result op) 2000 ::stuck)
                frames (loop [xs []] (if-let [frame (turn/next-message! op 10)] (recur (conj xs frame)) xs))]
            (is (= :completed (:status r)))
            (is (= index (:turn-index r)))
            (is (= "synthetic-session" (get-in r [:session :id])))
            (is (= "Final managed answer" (:text r)))
            (is (= (if (zero? index) [event] [])
                   (mapv :native (filter #(= "compact_boundary" (get-in % [:native "subtype"])) frames))))
            (is (nil? (:usage r)))
            (is (nil? (:cost-usd r)))
            (is (not-any? #(contains? r %) [:advisor :autocompact :effective-advisor :compacted?]))))
        (is (= ["first literal prompt" "second literal prompt"]
               (mapv #(get-in % ["message" "content"]) (turns/seen cwd))))
        (is (= :ready (:phase (duplex/snapshot conn))))
        (duplex/close! conn)
        (let [closed (deref (:done conn) 5000 ::stuck)]
          (is (= :closed (:phase closed)))
          (is (false? (:alive? closed))))))))


(deftest session-name-and-worktree-preserve-shared-literal-forms
  (is (= base (duplex/argv {})))
  (is (= base (duplex/argv {:worktree false})))
  (is (= (conj base "--worktree") (duplex/argv {:worktree true})))
  (doseq [value ["review λ" " line one\n$(literal) " "--tmux=literal" "../workspace with spaces"]]
    (doseq [[key flag] [[:name "--name"] [:worktree "--worktree"]]]
      (is (= (into base (if (str/starts-with? value "-") [(str flag "=" value)] [flag value]))
             (duplex/argv {key value})))))
  (let [launch {:name "--session-id=literal" :worktree "--tmux=literal"
                :system-prompt "" :no-session-persistence true :safe-mode true}]
    (is (= (into base ["--system-prompt" "" "--no-session-persistence"
                      "--name=--session-id=literal" "--worktree=--tmux=literal"
                      "--safe-mode" "--permission-prompt-tool" "stdio"])
           (duplex/argv (assoc launch :permission-prompts? true))))
    (is (= (into base (options/argv launch {})) (duplex/argv launch)))))

(deftest invalid-session-name-and-worktree-values-fail-before-process-creation
  (fixture/with-fixture [cwd {}]
    (doseq [[key values] [[:name [nil true false "" " " "bad\u0000name" 1 :review [] {}]]
                          [:worktree [nil "" " " "bad\u0000tree" 1 :tree [] {}]]]
            value values]
      (let [e (peer/cause #(duplex/open! {:binary peer/binary :cwd cwd key value}))]
        (is (= :invalid-input (:kind e)))
        (is (= [key] (:path e)))))
    (doseq [launch [{:worktree true :tmux false} {:worktree true :tmux true}
                    {:name "review" :fresh-session-id "00000000-0000-0000-0000-000000000000"}
                    {:name "review" :resume-selector "session"} {:worktree true :argv ["--tmux"]}
                    {:worktree true :worktree-name "wrong-level"} {:session-name "wrong-key"}]]
      (is (= :invalid-input (:kind (peer/cause #(duplex/open! (merge {:binary peer/binary :cwd cwd} launch)))))))
    (is (not (.exists (io/file cwd "pid"))))
    (is (not (.exists (io/file cwd "cwd.txt"))))))

(deftest actual-session-label-and-worktree-argv-keeps-explicit-process-cwd
  (doseq [[launch expected] [[{} base]
                             [{:worktree false} base]
                             [{:worktree true} (conj base "--worktree")]
                             [{:worktree "named tree λ"} (into base ["--worktree" "named tree λ"])]
                             [{:name "review λ"} (into base ["--name" "review λ"])]
                             [{:name "--label" :worktree "--tree"}
                              (into base ["--name=--label" "--worktree=--tree"])]]]
    (with-options [conn cwd {} launch]
      (is (= expected (json/read-str (slurp (io/file cwd "argv.json")))))
      (is (= (.getCanonicalPath (io/file cwd)) (slurp (io/file cwd "cwd.txt"))))
      (is (not (.exists (io/file cwd "seen.jsonl"))))
      (is (= :ready (:phase (duplex/snapshot conn)))))))

(deftest requested-label-workspace-keeps-root-identity-observed-and-child-owned
  ;; Synthetic metadata is independent of argv and must stay opaque. No native
  ;; Git worktree or label mutation is exercised by this fixture.
  (let [event {"type" "system" "subtype" "fixture_workspace" "session_id" "synthetic-session"
               "cwd" "/synthetic/observed/path" "name" "Observed fixture label"
               "worktree" {"opaque" true}}]
    (doseq [launch [{:name "Requested fixture label" :worktree false}
                   {:name "--literal-label" :worktree true}
                   {:name "requested" :worktree "missing worktree λ"}]]
      (with-options [conn cwd {"managed" true "turn_cases" [{"extra_events" [event]} {}]} launch]
        (is (= (duplex/argv launch) (json/read-str (slurp (io/file cwd "argv.json")))))
        (is (= (.getCanonicalPath (io/file cwd)) (slurp (io/file cwd "cwd.txt"))))
        (is (not (.exists (io/file cwd ".git"))))
        (is (not (.exists (io/file cwd "missing worktree λ"))))
        (doseq [[index prompt] (map-indexed vector ["first literal prompt" "second literal prompt"])]
          (let [op (turn/start! conn prompt) r (deref (:result op) 2000 ::stuck)
                frames (loop [xs []] (if-let [frame (turn/next-message! op 10)] (recur (conj xs frame)) xs))]
            (is (= :completed (:status r)))
            (is (= index (:turn-index r)))
            (is (= "synthetic-session" (get-in r [:session :id])))
            (is (= "Final managed answer" (:text r)))
            (is (= (if (zero? index) [event] [])
                   (mapv :native (filter #(= "fixture_workspace" (get-in % [:native "subtype"])) frames))))
            (is (not-any? #(contains? r %) [:name :worktree :cwd :effective-cwd]))
            (is (nil? (:usage r)))
            (is (nil? (:cost-usd r)))))
        (is (= ["first literal prompt" "second literal prompt"]
               (mapv #(get-in % ["message" "content"]) (turns/seen cwd))))
        (is (= (.getCanonicalPath (io/file cwd)) (slurp (io/file cwd "cwd.txt"))))
        (is (= :ready (:phase (duplex/snapshot conn))))
        (duplex/close! conn)
        (let [closed (deref (:done conn) 5000 ::stuck)]
          (is (= :closed (:phase closed)))
          (is (false? (:alive? closed))))))))


(deftest bare-mode-is-explicit-and-never-implied-by-hermetic-or-safe-mode
  (is (= base (duplex/argv {})))
  (is (= base (duplex/argv {:bare false})))
  (is (= (conj base "--bare") (duplex/argv {:bare true})))
  (doseq [preset [{:hermetic true} {:safe-mode true} {:hermetic "project" :safe-mode true}]]
    (is (not (some #{"--bare"} (duplex/argv preset))))
    (is (= (duplex/argv preset) (duplex/argv (assoc preset :bare false)))))
  (is (= (into base ["--bare" "--safe-mode"])
         (duplex/argv {:bare true :safe-mode true})))
  (fixture/with-fixture [cwd {}]
    (doseq [value [nil "true" 1 :true [] {}]]
      (let [e (peer/cause #(duplex/open! {:binary peer/binary :cwd cwd :bare value}))]
        (is (= :invalid-input (:kind e)))
        (is (= [:bare] (:path e)))))
    (is (not (.exists (io/file cwd "pid"))))))

(deftest bare-spawn-intent-preserves-cwd-root-turns-and-owned-cleanup
  (doseq [launch [{:bare false :safe-mode true} {:bare true :hermetic "project"}]]
    (with-options [conn cwd {"managed" true "turn_cases" [{} {}]} launch]
      (is (= (duplex/argv launch) (json/read-str (slurp (io/file cwd "argv.json")))))
      (is (= (.getCanonicalPath (io/file cwd)) (slurp (io/file cwd "cwd.txt"))))
      (doseq [[index prompt] (map-indexed vector ["first" "second"])]
        (let [r (deref (:result (turn/start! conn prompt)) 2000 ::stuck)]
          (is (= :completed (:status r)))
          (is (= index (:turn-index r)))
          (is (= "synthetic-session" (get-in r [:session :id])))
          (is (= "Final managed answer" (:text r)))
          (is (not-any? #(contains? r %) [:bare :auth-source :effective-settings]))))
      (is (= ["first" "second"] (mapv #(get-in % ["message" "content"]) (turns/seen cwd))))
      (duplex/close! conn)
      (let [closed (deref (:done conn) 5000 ::stuck)]
        (is (= :closed (:phase closed)))
        (is (false? (:alive? closed)))))))


(def fresh-id "c5bcce9c-3562-4d6f-b665-447d9b410333")

(deftest fresh-session-id-argv-shares-uuid-validation-and-preserves-spelling
  (is (= base (duplex/argv {})))
  (doseq [id [fresh-id (str/upper-case fresh-id) "00000000-0000-0000-0000-000000000000"]]
    (is (= (into base ["--session-id" id]) (duplex/argv {:session-id id}))))
  (let [launch {:session-id fresh-id :no-session-persistence true :name "review"}]
    (is (= (into base ["--session-id" fresh-id "--no-session-persistence" "--name" "review"])
           (duplex/argv launch)))
    (is (= (into base (options/argv launch {})) (duplex/argv launch))))
  (fixture/with-fixture [cwd {}]
    (doseq [value [nil "" " " true 1 :session [] {} (java.util.UUID/fromString fresh-id)
                   (str " " fresh-id) (str fresh-id " ") (str "urn:uuid:" fresh-id)
                   (str "{" fresh-id "}") (str/replace fresh-id "-" "") "--session-id=x"]]
      (let [e (peer/cause #(duplex/open! {:binary peer/binary :cwd cwd :session-id value}))]
        (is (= :invalid-input (:kind e)))
        (is (= [:session-id] (:path e)))))
    (doseq [launch [{:session-id fresh-id :continue-session true}
                    {:session-id fresh-id :fork-session true} {:session-id fresh-id :argv ["--resume" fresh-id]}]]
      (is (= :invalid-input (:kind (peer/cause #(duplex/open! (merge {:binary peer/binary :cwd cwd} launch)))))))
    (is (not (.exists (io/file cwd "pid"))))))

(deftest requested-fresh-id-binds-only-native-observation-across-sequential-turns
  (doseq [[requested observed] [[fresh-id (str/upper-case fresh-id)] [(str/upper-case fresh-id) fresh-id]]]
    (with-options [conn cwd {"managed" true "session" observed
                            "turn_cases" [{"extra_events" [{"type" "system" "subtype" "init"
                                                           "session_id" "foreign-child" "parent_tool_use_id" "child-tool"}]} {}]}
                  {:session-id requested :no-session-persistence true :name "requested label"}]
      (is (= (into base ["--session-id" requested "--no-session-persistence" "--name" "requested label"])
             (json/read-str (slurp (io/file cwd "argv.json")))))
      (is (= requested (:requested-session-id conn)))
      (is (nil? (:id @(:session-state conn))))
      (doseq [[index prompt] (map-indexed vector ["first literal prompt" "second literal prompt"])]
        (let [op (turn/start! conn prompt) r (deref (:result op) 2000 ::stuck)]
          (is (= :completed (:status r)))
          (is (= index (:turn-index r)))
          (is (= observed (get-in r [:session :id])))
          (is (= observed (:id (deref (:session op) 2000 ::stuck))))
          (is (= "Final managed answer" (:text r)))
          (is (nil? (:usage r)))
          (is (nil? (:cost-usd r)))
          (let [frames (loop [xs []] (if-let [frame (turn/next-message! op 10)] (recur (conj xs frame)) xs))]
            (is (= (if (zero? index) ["foreign-child"] [])
                   (mapv #(get-in % [:native "session_id"])
                         (filter #(and (= "init" (get-in % [:native "subtype"]))
                                       (= "child-tool" (get-in % [:native "parent_tool_use_id"]))) frames)))))))
      (is (= ["first literal prompt" "second literal prompt"]
             (mapv #(get-in % ["message" "content"]) (turns/seen cwd))))
      (is (every? #(not (contains? % "session_id")) (turns/seen cwd)))
      (is (= :ready (:phase (duplex/snapshot conn))))
      (duplex/close! conn)
      (is (false? (:alive? (deref (:done conn) 5000 ::stuck)))))))

(deftest mismatch-missing-and-invalid-init-never-fabricate-requested-context
  (doseq [[settings reason] [[{"session" "00000000-0000-0000-0000-000000000000"} :session-mismatch]
                             [{"session" "synthetic-session"} :session-mismatch]
                             [{"session" fresh-id "omit_init" true} :missing-observed-session]
                             [{"session" fresh-id "omit_init" true
                               "turn_cases" [{"extra_events" [{"type" "system" "subtype" "init"
                                                               "session_id" fresh-id "parent_tool_use_id" "child-tool"}]}]}
                              :missing-observed-session]
                             [{"session" ""} :invalid-session-id]]]
    (with-options [conn cwd (merge {"managed" true} settings) {:session-id fresh-id}]
      (let [op (turn/start! conn "literal prompt") r (deref (:result op) 3000 ::stuck)
            closed (deref (:done conn) 5000 ::stuck)]
        (is (= :failed (:status r)))
        (is (= reason (get-in r [:error :reason])))
        (is (= reason (get-in closed [:close-error :reason])))
        (is (nil? (:session r)))
        (is (nil? (:id @(:session-state conn))))
        (is (= :failed (:status (deref (:session op) 2000 ::stuck))))
        (when (= :session-mismatch reason)
          (is (= fresh-id (get-in r [:error :expected-session-id])))
          (is (= (get settings "session") (get-in r [:error :observed-session-id]))))
        (is (= :invalid-input (:kind (peer/cause #(turn/start! conn "no retry")))))
        (is (false? (:alive? closed)))
        (is (false? (fixture/fixture-alive? cwd)))
        ;; Mismatch inspection follows admission: do not promise no delivery.
        ;; Rejection can kill the peer before its input log finishes a JSON record.
        ;; Count physical records; this assertion checks no second delivery attempt.
        (is (<= (if (.exists (io/file cwd "seen.jsonl"))
                  (with-open [reader (io/reader (io/file cwd "seen.jsonl"))]
                    (count (line-seq reader)))
                  0) 1))))))

(deftest fresh-target-retains-provider-failure-and-existing-changed-init-precedence
  (with-options [conn cwd {"managed" true "session" fresh-id
                          "turn_cases" [{"is_error" true "subtype" "error_during_execution" "text" "native failure"} {}]}
                {:session-id fresh-id}]
    (let [r (deref (:result (turn/start! conn "first")) 2000 ::stuck)]
      (is (= :failed (:status r)))
      (is (= :turn-failed (get-in r [:error :reason])))
      (is (= fresh-id (get-in r [:session :id])))
      (is (= ["synthetic provider failure"] (get-in r [:error :native-errors]))))
    (is (= :ready (:phase (duplex/snapshot conn))))
    (is (= :completed (:status (deref (:result (turn/start! conn "next")) 2000 ::stuck)))))
  (with-options [conn cwd {"managed" true "session" fresh-id "turn_cases" [{"mode" "changed-init"}]}
                {:session-id fresh-id}]
    (let [r (deref (:result (turn/start! conn "first")) 3000 ::stuck)]
      (is (= :session-changed (get-in r [:error :reason])))
      (is (= fresh-id (get-in r [:session :id])))
      (is (false? (:alive? (deref (:done conn) 5000 ::stuck)))))))


(deftest exact-resume-argv-uses-the-shared-uuid-shape-and-selector-conflict
  (doseq [id [fresh-id (str/upper-case fresh-id) "00000000-0000-0000-0000-000000000000"]]
    (is (= (into base ["--resume" id]) (duplex/argv {:resume id}))))
  (is (= (into base ["--model" "haiku" "--resume" fresh-id "--no-session-persistence" "--name" "label"])
         (duplex/argv {:resume fresh-id :model "haiku" :no-session-persistence true :name "label"})))
  (fixture/with-fixture [cwd {}]
    (doseq [value [nil "" " " true 1 :last [] {} (java.util.UUID/fromString fresh-id)
                   (str " " fresh-id) (str fresh-id " ") (str "urn:uuid:" fresh-id)
                   (str "{" fresh-id "}") (str/replace fresh-id "-" "") "latest" "session name" "--continue"]]
      (let [e (peer/cause #(duplex/open! {:binary peer/binary :cwd cwd :resume value}))]
        (is (= :invalid-input (:kind e)))
        (is (= [:resume] (:path e)))))
    (doseq [id [fresh-id "00000000-0000-0000-0000-000000000000"]]
      (let [e (peer/cause #(duplex/open! {:binary peer/binary :cwd cwd :resume fresh-id :session-id id}))]
        (is (= :unsupported-configuration (:kind e)))
        (is (= [] (:path e)))
        (is (= :conflicting-option (:reason e)))
        (is (= [:session-id :resume :fork-session] (:keys e)))))
    (doseq [launch [{:resume fresh-id :continue-session true} {:resume fresh-id :fork-session true}
                    {:resume fresh-id :from-pr "123"} {:resume fresh-id :argv ["--continue"]}]]
      (is (= :invalid-input (:kind (peer/cause #(duplex/open! (merge {:binary peer/binary :cwd cwd} launch)))))))
    (is (not (.exists (io/file cwd "pid"))))))

(deftest resumed-context-remains-observed-with-literal-sequential-input
  (doseq [persist? [false true]]
    (let [observed (str/upper-case fresh-id)]
      (with-options [conn cwd {"managed" true "session" observed "turn_cases" [{} {}]}
                    {:resume fresh-id :no-session-persistence persist?}]
        (is (= (cond-> (into base ["--resume" fresh-id]) persist? (conj "--no-session-persistence"))
               (json/read-str (slurp (io/file cwd "argv.json")))))
        (is (= fresh-id (:requested-session-id conn)))
        (is (nil? (:id @(:session-state conn))))
        (doseq [[index prompt] (map-indexed vector ["first resumed input" "second resumed input"])]
          (let [op (turn/start! conn prompt) r (deref (:result op) 2000 ::stuck)]
            (is (= :completed (:status r)))
            (is (= index (:turn-index r)))
            (is (= observed (get-in r [:session :id])))
            (is (= observed (:id (deref (:session op) 2000 ::stuck))))
            (is (= "Final managed answer" (:text r)))
            (is (not-any? #(contains? r %) [:resumed? :history-loaded? :durable? :forked?]))))
        (is (= ["first resumed input" "second resumed input"] (mapv #(get-in % ["message" "content"]) (turns/seen cwd))))
        (is (every? #(not (contains? % "session_id")) (turns/seen cwd)))
        (duplex/close! conn)
        (is (false? (:alive? (deref (:done conn) 5000 ::stuck))))))))

(deftest resume-never-adopts-a-different-or-missing-native-context
  (doseq [[settings reason] [[{"session" "00000000-0000-0000-0000-000000000000"} :session-mismatch]
                             [{"session" fresh-id "omit_init" true} :missing-observed-session]
                             [{"session" fresh-id "turn_cases" [{"mode" "changed-init"}]} :session-changed]]]
    (with-options [conn cwd (merge {"managed" true} settings) {:resume fresh-id}]
      (let [r (deref (:result (turn/start! conn "resumed input")) 3000 ::stuck)
            closed (deref (:done conn) 5000 ::stuck)]
        (is (= :failed (:status r)))
        (is (= reason (get-in r [:error :reason])))
        (is (= reason (get-in closed [:close-error :reason])))
        (is (false? (:alive? closed)))
        (when (= :session-mismatch reason)
          (is (= fresh-id (get-in r [:error :expected-session-id])))
          (is (= (get settings "session") (get-in r [:error :observed-session-id])))
          (is (nil? (:session r))))
        (is (= :invalid-input (:kind (peer/cause #(turn/start! conn "no fallback")))))
        ;; The stopped peer can leave an empty or incomplete JSON record here too.
        (is (<= (if (.exists (io/file cwd "seen.jsonl"))
                  (with-open [reader (io/reader (io/file cwd "seen.jsonl"))]
                    (count (line-seq reader)))
                  0) 1))))))
