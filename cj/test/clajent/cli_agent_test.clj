(ns clajent.cli-agent-test
  (:require [clajent.cli.agent :as agent]
            [clajent.cli.config :as config]
            [clajent.cli.skills :as skills]
            [clajent.cli-support :refer [cj! double-files]]
            [clajent.core]
            [clajent.git :as git]
            [clajent.python-fixtures :as python]
            [clajent.rest :as rest]
            [clajent.tools-test-support :refer [with-directory write! error-data issues-repo!]]
            [clajent.worktree :as worktree]
            [clojure.data.json :as json]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(def ^:private tiers
  "{:tiers {:default {:provider :claude :model \"m1\"} :other {:provider :codex :model \"m2\"}}}")

(defn- project!
  "dir with a .cj/cj.edn of config (default tiers); returns dir."
  ([dir] (project! dir tiers))
  ([dir config] (write! dir ".cj/cj.edn" config) dir))

(defn- agent!
  "Run cj agent with args in dir, with the user's config under
  dir/user-config and the provider double for each turn, given the fixture
  maps in order (the last one repeats) and stdin. Returns cj!'s {:out :err
  :status} with :requests, the requests the turns started with, and :error,
  the ex-data of an exception cj agent threw. on-start, when given, is
  called with each request as its turn starts."
  [dir args & {:keys [fixtures stdin on-start] :or {fixtures [{}]}}]
  (let [binary (python/fixture "provider.py")
        real clajent.core/start!
        requests (atom [])]
    (.setExecutable (io/file binary) true)
    (with-redefs [skills/config-dir (constantly (io/file dir "user-config"))
                  clajent.core/start! (fn [request & [options]]
                                        (spit (io/file (:cwd request) "fixture.json")
                                              (json/write-str (nth fixtures (min (count @requests) (dec (count fixtures))))))
                                        (swap! requests conj request)
                                        (when on-start (on-start request))
                                        (real request (assoc options :binary binary)))]
      (binding [*in* (java.io.BufferedReader. (java.io.StringReader. (or stdin "")))]
        (try
          (assoc (apply cj! dir "agent" args) :requests @requests)
          (catch clojure.lang.ExceptionInfo e
            {:error (ex-data e) :message (ex-message e) :requests @requests}))))))

(defn- seen
  "What the provider double last saw in dir: its argv, cwd and stdin."
  [dir]
  (json/read-str (slurp (io/file dir "seen.json"))))

(defn- options [run] (:provider-options (first (:requests run))))

(deftest parses-arguments
  (is (= {:opts {} :words ["what" "is" "x"] :stdin? false} (agent/parse-args ["what" "is" "x"])))
  (is (= {:opts {:tier :fast :provider :codex :model "m" :write true :timeout-s 30 :budget-usd 1.5}
          :words ["fix" "it"] :stdin? false}
         (agent/parse-args ["--tier" ":fast" "fix" "--provider=codex" "--model" "m" "--write" "it"
                            "--timeout-s" "30" "--budget-usd" "1.5"]))
      "options anywhere among the words, with = or a separate value")
  (is (= {:opts {:text true} :words [] :stdin? true} (agent/parse-args ["-" "--text"])))
  (is (= {:opts {} :words ["--write" "-" "x"] :stdin? false} (agent/parse-args ["--" "--write" "-" "x"]))
      "after -- every word is the prompt")
  (is (= {:tools ["Read" "Grep"] :hooks [:deny-writes :stop-gate]}
         (:opts (agent/parse-args ["--tools" "Read, Grep" "--hooks" "deny-writes,stop-gate" "x"]))))
  (is (= {:tools [] :hooks []} (:opts (agent/parse-args ["--tools" "none" "--hooks=" "x"]))))
  (is (= {:opts {:raw true} :words [] :stdin? false :edn "{:prompt \"x\"}"}
         (agent/parse-args ["{:prompt \"x\"}" "--raw"]))
      "a first argument that starts with { is a request map")
  (is (= {:help? true} (agent/parse-args ["x" "--help"])))
  (is (= {:help? true} (agent/parse-args ["-h"])))
  (is (= {:opts {:request "-"} :words ["x"] :stdin? false} (agent/parse-args ["--request" "-" "x"]))
      "- after --request is its value, not the prompt from stdin")
  (doseq [bad [["--bogus" "x"] ["x" "--model"] ["--timeout-s" "0" "x"] ["--budget-usd" "lots" "x"]
               ["--hooks" "nope" "x"] ["--write=yes" "x"] ["-" "x"] ["{:prompt \"x\"}" "--request" "r.edn"]
               ["--request" "-" "-"] ["-" "--request=-"]]]
    (is (= :invalid-input (:kind (error-data #(agent/parse-args bad)))) (pr-str bad))))

(deftest runs-one-turn-from-words-or-stdin
  (with-directory
    (fn [dir]
      (project! dir)
      (testing "the words are the prompt of one read-only turn on the :default tier"
        (let [{:keys [out err status requests]} (agent! dir ["what" "is" "this"]
                                                        :fixtures [{"text" "An answer" "cost" 0.25}])
              request (first requests)
              result (edn/read-string out)]
          (is (= 0 status))
          (is (= "" err))
          (is (= 1 (count requests)))
          (is (= {:provider :claude :model "m1" :prompt "what is this" :cwd dir :timeout-ms agent/read-timeout-ms}
                 (select-keys request [:provider :model :prompt :cwd :timeout-ms])))
          (is (= :hermetic (get-in request [:context :mode])) "recipe-turn isolation")
          (is (= "what is this" (get (seen dir) "stdin")) "the provider got the prompt")
          (is (= {:status :completed :text "An answer" :session {:provider :claude :id "synthetic-session"}}
                 (select-keys result [:status :text :session])))
          (is (== 0.25 (:cost-usd result)))
          (is (every? (set agent/result-keys) (keys result)) "only the trimmed keys")))
      (testing "- reads the prompt from stdin"
        (let [{:keys [status requests]} (agent! dir ["-"] :stdin "from stdin\n")]
          (is (= 0 status))
          (is (= "from stdin\n" (:prompt (first requests))))))
      (testing "the project's AGENTS.md is given to the turn"
        (write! dir "AGENTS.md" "# Rules\n")
        (let [{:keys [out requests]} (agent! dir ["--raw" "hi"])]
          (is (= [(str dir "/AGENTS.md")] (get-in (first requests) [:context :instructions])))
          (is (= [(str dir "/AGENTS.md")] (:instructions (edn/read-string out))))))
      (testing "without a prompt nothing starts"
        (doseq [args [[] ["-"] ["--text"]]]
          (let [{:keys [error requests]} (agent! dir args :stdin "  ")]
            (is (= :invalid-input (:kind error)) (pr-str args))
            (is (empty? requests)))))
      (testing "--cwd runs the turn in another directory"
        (.mkdirs (io/file dir "sub"))
        (let [{:keys [requests]} (agent! dir ["--cwd" "sub" "hi"])]
          (is (= (str dir "/sub") (:cwd (first requests))))))
      (testing "cj agent --help prints its usage"
        (is (str/includes? (:out (cj! dir "agent" "--help")) "cj agent [OPTIONS] PROMPT..."))))))

(deftest edn-request-maps-merge-under-flags
  (with-directory
    (fn [dir]
      (project! dir)
      (testing "a request map in the library's shape works as given"
        (let [run (agent! dir ["{:prompt \"Reply OK.\" :metadata {:k 1}
                                 :provider-options {:tools [] :permission-mode \"dontAsk\" :max-turns 2}}"])
              request (first (:requests run))]
          (is (= 0 (:status run)))
          (is (= "Reply OK." (:prompt request)))
          (is (= {:k 1} (:metadata request)))
          (is (= [] (:tools (options run))) "the map's :tools [] gives the turn no tools")
          (is (= 2 (:max-turns (options run))))
          (is (true? (:strict-mcp-config (options run))))
          (is (= #{} (get-in (edn/read-string (:out (agent! dir ["{:prompt \"x\" :provider-options {:tools []}}" "--raw"])))
                             [:context :capabilities])))))
      (testing "flags are merged over the map"
        (write! dir "req.edn" "{:prompt \"from the map\" :model \"map-model\" :timeout-ms 5000}")
        (let [request (first (:requests (agent! dir ["--request" "req.edn" "--model" "flag-model" "from" "words"])))]
          (is (= "from words" (:prompt request)))
          (is (= "flag-model" (:model request)))
          (is (= 5000 (:timeout-ms request)))
          (is (= 7000 (:timeout-ms (first (:requests (agent! dir ["--request" "req.edn" "--timeout-s" "7"])))))))
        (is (= "map-model" (:model (first (:requests (agent! dir ["--request" "req.edn"])))))))
      (testing "--request - reads the request map from stdin, not a file named -"
        (write! dir "-" "{:prompt \"from the file named -\"}")
        (let [{:keys [status requests]} (agent! dir ["--request" "-"]
                                                :stdin "{:prompt \"from a stdin map\" :metadata {:k 2} :timeout-ms 4000}")]
          (is (= 0 status))
          (is (= ["from a stdin map" {:k 2} 4000] ((juxt :prompt :metadata :timeout-ms) (first requests)))))
        (is (= "words win" (:prompt (first (:requests (agent! dir ["--request=-" "words" "win"] :stdin "{:prompt \"x\"}"))))))
        (doseq [stdin ["" "[1 2]" "{:prompt \"x\"} {:prompt \"y\"}"]]
          (let [{:keys [error requests]} (agent! dir ["--request" "-"] :stdin stdin)]
            (is (= [:invalid-input :request] ((juxt :kind :argument) error)) (pr-str stdin))
            (is (empty? requests) (pr-str stdin)))))
      (testing "a --provider other than the map's drops the map's model, options and session"
        (let [request (first (:requests (agent! dir ["{:prompt \"x\" :provider :claude :model \"c\"
                                                       :provider-options {:max-turns 2}
                                                       :session {:provider :claude :id \"s\"}}"
                                                      "--provider" "codex"])))]
          (is (= :codex (:provider request)))
          (is (not-any? #(contains? request %) [:model :session]))
          (is (= "read-only" (get-in request [:provider-options :sandbox])))))
      (testing "core/plan validates the merged request before any turn"
        (write! dir "vector.edn" "[1 2]")
        (doseq [[args kind] [[["{:prompt \"x\" :nope 1}"] :invalid-input]
                             [["{:prompt \"x\" :provider-options {:no-such-option true}}"] :invalid-input]
                             [["{:prompt \"x\" :cwd \"relative\"}"] :invalid-input]
                             [["{:prompt \"x\" :context {:mode :hermetic}}"] :invalid-input]
                             [["{:prompt \"x\" :context {:mode :ambient}}"] :invalid-input]
                             [["--request" "vector.edn" "x"] :invalid-input]
                             [["{:prompt \"x\"" ] :invalid-input]
                             [["--request" "missing.edn"] :invalid-input]
                             [["--provider" "codex" "--resume" "not-a-uuid" "x"] :invalid-input]
                             [["--provider" "gemini" "x"] :invalid-input]
                             [["--tier" "nope" "x"] :invalid-input]]]
          (let [{:keys [error requests]} (agent! dir args)]
            (is (= kind (:kind error)) (pr-str args))
            (is (empty? requests) (pr-str args)))))
      (testing "--resume continues the provider's session"
        (is (= {:provider :claude :id "abc"} (:session (first (:requests (agent! dir ["--resume" "abc" "go" "on"])))))))
      (testing "--tier picks another tier"
        (is (= [:codex "m2"] ((juxt :provider :model) (first (:requests (agent! dir ["--tier" "other" "x"]))))))))))

(deftest read-only-unless-asked-to-write
  (with-directory
    (fn [dir]
      (project! dir)
      (testing "Claude: read and search tools with dontAsk, no MCP servers, and the deny-writes hook"
        (let [run (agent! dir ["--raw" "look"])
              o (options run)
              result (edn/read-string (:out run))]
          (is (= ["Read" "Grep" "Glob"] (:tools o)))
          (is (= "dontAsk" (:permission-mode o)))
          (is (true? (:strict-mcp-config o)))
          (is (= agent/max-turns (:max-turns o)))
          (is (str/includes? (pr-str (:settings o)) "deny-writes"))
          (is (= :attached (:hooks result)))
          (is (= {:count 0 :last nil} (:denied result)))
          (is (= #{:read} (get-in result [:context :capabilities])))))
      (testing "Codex: the read-only sandbox"
        (let [o (options (agent! dir ["--provider" "codex" "look"]))]
          (is (= ["read-only" "never"] ((juxt :sandbox :approval-policy) o)))
          (is (not (contains? o :tools)))))
      (testing "--write: Claude gets acceptEdits with Bash, background tasks off, and no deny-writes"
        (let [run (agent! dir ["--write" "edit"])
              o (options run)]
          (is (= "acceptEdits" (:permission-mode o)))
          (is (= ["Bash"] (:allowed-tools o)))
          (is (not (contains? o :tools)))
          (is (= "1" (get-in o [:settings "env" "CLAUDE_CODE_DISABLE_BACKGROUND_TASKS"])))
          (is (not (str/includes? (pr-str (:settings o)) "deny-writes")))
          (is (= agent/write-timeout-ms (:timeout-ms (first (:requests run)))))))
      (testing "--write: Codex gets the workspace-write sandbox"
        (is (= ["workspace-write" "never"]
               ((juxt :sandbox :approval-policy) (options (agent! dir ["--provider" "codex" "--write" "edit"]))))))
      (testing "--tools picks the read-only capabilities, and Claude gets just those tools"
        (let [run (agent! dir ["--raw" "--tools" "Read,WebFetch" "look"])
              o (options run)]
          (is (= ["Read" "WebFetch"] (:tools o)))
          (is (= ["WebFetch"] (:allowed-tools o)) "the web tool runs without asking, as #{:read :web} has it")
          (is (= "dontAsk" (:permission-mode o)))
          (is (= #{:read :web} (get-in (edn/read-string (:out run)) [:context :capabilities]))))
        (let [run (agent! dir ["--raw" "--tools" "none" "x"])]
          (is (= [] (:tools (options run))))
          (is (= #{} (get-in (edn/read-string (:out run)) [:context :capabilities]))))
        (is (= ["Read" "Edit"] (:tools (options (agent! dir ["--write" "--tools" "Read,Edit" "x"])))))
        (is (some #{"shell_tool"} (:disabled-features (options (agent! dir ["--provider" "codex" "--tools" "none" "x"]))))
            "Codex takes --tools none, the #{} capabilities")
        (is (= :invalid-input (:kind (:error (agent! dir ["--provider" "codex" "--tools" "Read" "x"]))))
            "Codex has no tool list"))
      (testing "without --write, a tool outside the read-only ones is refused before any turn"
        (doseq [args [["--tools" "Bash" "x"] ["--tools" "Read,Write" "x"]
                      ["{:prompt \"x\" :provider-options {:tools [\"Read\" \"Bash\"]}}"]]]
          (let [{:keys [error requests]} (agent! dir args)]
            (is (= [:invalid-input "--write"] ((juxt :kind :hint) error)) (pr-str args))
            (is (empty? requests) (pr-str args))))
        (is (= ["Bash"] (:tools (options (agent! dir ["--write" "--tools" "Bash" "x"]))))))
      (testing "--hooks names the turn hooks; a read-only turn keeps deny-writes"
        (is (str/includes? (pr-str (:settings (options (agent! dir ["--hooks" "none" "x"])))) "deny-writes"))
        (is (str/includes? (pr-str (:settings (options (agent! dir ["--write" "--hooks" "deny-writes" "x"]))))
                           "deny-writes")))
      (testing "a turn that may write gets the project's Stop gate by default"
        (let [gated (str dir "/gated")]
          (project! gated "{:tiers {:default {:provider :claude}} :stop {:recipe \"check\" :timeout-s 77}}")
          (let [settings (pr-str (:settings (options (agent! gated ["--write" "x"]))))]
            (is (str/includes? settings "stop-gate"))
            (is (str/includes? settings "77")))
          (is (not (str/includes? (pr-str (:settings (options (agent! gated ["--write" "--hooks" "none" "x"])))) "stop-gate")))
          (is (not (str/includes? (pr-str (:settings (options (agent! gated ["x"])))) "stop-gate"))))))))

(deftest configured-max-turns-reach-the-turn
  (with-directory
    (fn [dir]
      (project! dir "{:tiers {:default {:provider :claude :model \"m1\"}} :recipes {agent {:max-turns 3}}}")
      (testing ":recipes agent :max-turns in the project's cj.edn limits Claude's turns"
        (let [run (agent! dir ["look"])]
          (is (= 0 (:status run)))
          (is (= 3 (:max-turns (options run))))
          (is (= ["--max-turns" "3"] (take 2 (drop-while #(not= "--max-turns" %) (get (seen dir) "argv"))))
              "the provider got the limit"))
        (is (= 3 (:max-turns (options (agent! dir ["--write" "edit"])))) "a turn that may write too")
        (let [argv (get-in (edn/read-string (:out (agent! dir ["--dry-run" "x"]))) [:plan :argv])]
          (is (= ["--max-turns" "3"] (take 2 (drop-while #(not= "--max-turns" %) argv))))))
      (testing "a request map's :max-turns is over the configured one"
        (is (= 5 (:max-turns (options (agent! dir ["{:prompt \"x\" :provider-options {:max-turns 5}}"]))))))
      (testing "the user's own cj.edn sets it too"
        (project! dir)
        (write! dir "user-config/cj.edn" "{:recipes {agent {:max-turns 7}}}")
        (is (= 7 (:max-turns (options (agent! dir ["look"])))))
        (write! dir "user-config/cj.edn" "{}")
        (is (= agent/max-turns (:max-turns (options (agent! dir ["look"])))) "and without it the default"))
      (testing "a configured limit outside 3 to 200 is :invalid-config before any turn"
        (project! dir "{:tiers {:default {:provider :claude}} :recipes {agent {:max-turns 500}}}")
        (let [{:keys [error requests]} (agent! dir ["x"])]
          (is (= :invalid-config (:kind error)))
          (is (empty? requests)))))))

(deftest request-map-options-stay-within-the-capabilities
  (with-directory
    (fn [dir]
      (project! dir)
      (testing "a map may tune the turn, narrow Claude's tools, and repeat what its capabilities set"
        (doseq [m ["{:prompt \"x\" :provider-options {:tools [] :permission-mode \"dontAsk\" :max-turns 3}}"
                   "{:prompt \"x\" :provider :codex :provider-options {:sandbox \"read-only\" :approval-policy \"never\"}}"]]
          (is (= 0 (:status (agent! dir [m]))) m))
        (is (= ["low" ["Glob"] ["Read" "Grep" "Glob"]]
               ((juxt :effort :disallowed-tools :tools)
                (options (agent! dir ["{:prompt \"x\" :provider-options {:effort \"low\" :disallowed-tools [\"Glob\"]}}"]))))))
      (testing "a map cannot give a turn without --write more than its capabilities"
        (doseq [[m k] [["{:prompt \"x\" :provider :codex :provider-options {:sandbox \"workspace-write\"}}" :sandbox]
                       ["{:prompt \"x\" :provider-options {:permission-mode \"bypassPermissions\"}}" :permission-mode]
                       ["{:prompt \"x\" :provider-options {:allowed-tools [\"Bash\"]}}" :allowed-tools]
                       ["{:prompt \"x\" :provider-options {:settings {\"permissions\" {\"allow\" [\"Bash\"]}}}}" :settings]
                       ["{:prompt \"x\" :provider-options {:mcp-config [\"mcp.json\"]}}" :mcp-config]]]
          (let [{:keys [error requests]} (agent! dir [m])]
            (is (= [:invalid-input :provider-options [k]] ((juxt :kind :argument :keys) error)) m)
            (is (empty? requests) m))))
      (testing "with --write, a map may repeat what #{:edit} sets, and no more"
        (is (= "workspace-write"
               (:sandbox (options (agent! dir ["{:prompt \"x\" :provider :codex :provider-options {:sandbox \"workspace-write\"}}"
                                               "--write"])))))
        (let [{:keys [error requests]} (agent! dir ["{:prompt \"x\" :provider :codex :provider-options {:sandbox \"danger-full-access\"}}"
                                                    "--write"])]
          (is (= [:invalid-input [:sandbox]] ((juxt :kind :keys) error)))
          (is (empty? requests)))))))

(deftest tool-free-turns-run-as-api-calls-on-an-api-tier
  (with-directory
    (fn [dir]
      (project! dir "{:tiers {:default {:provider :claude :model \"test-model\"}}}")
      (write! dir "user-config/cj.edn" "{:tiers {:default {:engine :api}} :api {:prices {\"test-model\" {:input 1 :output 2}}}}")
      (write! dir "AGENTS.md" "# Rules\n")
      (let [calls (atom [])]
        (with-redefs [config/api-key-env (fn [p] (when (= :claude p) "sk-test-not-a-real-key"))
                      rest/run! (fn [request]
                                  (swap! calls conj request)
                                  {:status :completed :provider :claude :model (:model request) :text "From the API"
                                   :session nil :context {:mode :api} :cost-usd 0.001M})]
          (testing "--tools none runs as one API call, and starts no provider CLI"
            (let [run (agent! dir ["--raw" "--tools" "none" "say" "hi"])
                  result (edn/read-string (:out run))]
              (is (= 0 (:status run)))
              (is (empty? (:requests run)))
              (is (= [["say hi" "test-model"]] (map (juxt :prompt :model) @calls)))
              (is (= [:completed "From the API" :off {:mode :api :capabilities #{}} []]
                     ((juxt :status :text :hooks :context :instructions) result))
                  "no instruction file reaches an API call")
              (is (not (str/includes? (:out run) "sk-test")))))
          (testing "so does a request map with :tools []"
            (reset! calls [])
            (is (= 0 (:status (agent! dir ["{:prompt \"x\" :provider-options {:tools []}}"]))))
            (is (= 1 (count @calls))))
          (testing "--dry-run says the turn runs on the API engine, and runs nothing"
            (reset! calls [])
            (let [{:keys [out requests]} (agent! dir ["--dry-run" "--tools" "none" "x"])]
              (is (= :api (:engine (edn/read-string out))))
              (is (empty? requests))
              (is (empty? @calls))))
          (testing "a turn that continues a session runs through the CLI, since an API call sends none"
            (reset! calls [])
            (let [run (agent! dir ["--tools" "none" "--resume" "abc" "go" "on"])]
              (is (= 0 (:status run)))
              (is (empty? @calls))
              (is (= [{:provider :claude :id "abc"}] (map :session (:requests run))))
              (is (not (contains? (edn/read-string (:out (agent! dir ["--dry-run" "--tools" "none" "--resume" "abc" "x"])))
                                  :engine)))))
          (testing "a turn with tools runs through the CLI"
            (reset! calls [])
            (is (= 1 (count (:requests (agent! dir ["look"])))))
            (is (empty? @calls))))))))

(deftest worktree-runs-the-turn-on-a-new-branch
  (with-directory
    (fn [dir]
      (let [repo (issues-repo! dir)
            g #(apply git/git repo "-c" "user.email=t@example.invalid" "-c" "user.name=T"
                      "-c" "commit.gpgSign=false" "-c" "core.hooksPath=/dev/null" %&)]
        (write! repo ".gitignore" double-files)
        (project! repo)
        (g "add" ".gitignore" ".cj/cj.edn")
        (g "commit" "-q" "-m" "config")
        (let [head (git/resolve-commit repo "HEAD")
              run (agent! repo ["--worktree" "agent-try" "add" "a" "file"]
                          :fixtures [{"write_file" "new.txt" "text" "Added it"}])
              result (edn/read-string (:out run))
              entry (worktree/find repo {:branch "agent-try"})]
          (is (= 0 (:status run)))
          (is (= (:path entry) (:worktree result) (:cwd (first (:requests run)))) "the turn ran in the new worktree")
          (is (= "acceptEdits" (:permission-mode (options run))) "with --write")
          (is (= [{:added 1 :deleted 0 :path "new.txt"}] (:diff-stat result)))
          (is (= "Added it" (:text result)))
          (is (= head (git/resolve-commit (:worktree result) "HEAD")) "nothing is committed")
          (is (= head (git/resolve-commit repo "HEAD")))
          (is (not (.exists (io/file repo "new.txt"))) "the checkout it ran from is untouched")
          (is (nil? (:owner entry)) "the claim is released"))
        (testing "an existing branch is refused before any turn"
          (let [{:keys [error requests]} (agent! repo ["--worktree" "agent-try" "x"])]
            (is (= :already-exists (:kind error)))
            (is (empty? requests))))
        (testing "--dry-run names the worktree it would create and creates nothing"
          (let [{:keys [out requests]} (agent! repo ["--worktree" "later" "--dry-run" "x"])
                plan (edn/read-string out)]
            (is (empty? requests))
            (is (= {:branch "later" :base (git/resolve-commit repo "HEAD")} (dissoc (:worktree plan) :path)))
            (is (str/ends-with? (get-in plan [:worktree :path]) "/later"))
            (is (= #{:edit} (:capabilities plan)))
            (is (not (worktree/branch-exists? repo "later")))))
        (testing "--write in place claims the checkout for the turn, and releases it"
          (let [owner (atom nil)
                run (agent! repo ["--write" "edit"]
                            :on-start (fn [_] (reset! owner (:owner (worktree/find repo {:path repo})))))]
            (is (= 0 (:status run)))
            (is (= [agent/claim-what true] ((juxt :what :live?) @owner)))
            (is (nil? (:owner (worktree/find repo {:path repo}))))))
        (testing "a checkout a live process claims stops a --write turn before it starts"
          (worktree/claim! repo repo {:what "other session"})
          (try
            (let [{:keys [error requests]} (agent! repo ["--write" "edit"])]
              (is (= :worktree-claimed (:kind error)))
              (is (= "other session" (get-in error [:owner :what])))
              (is (empty? requests)))
            (is (= 0 (:status (agent! repo ["look"]))) "a read-only turn does not claim it")
            (finally (worktree/release! repo repo))))
        (testing "--worktree needs a git checkout"
          (let [plain (str dir "/plain")]
            (project! plain)
            (is (= :invalid-input (:kind (:error (agent! plain ["--worktree" "w" "x"])))))))))))

(deftest schema-is-read-as-edn-or-json-and-made-strict
  (with-directory
    (fn [dir]
      (project! dir)
      (write! dir "s.edn" "{:type :object :required [:name] :properties {:name {:type :string} :age {:type :integer}}}")
      (let [run (agent! dir ["--schema" "s.edn" "--text" "who"] :fixtures [{"data" {"name" "Ada" "age" nil}}])]
        (is (= 0 (:status run)))
        (is (= {"type" "object" "additionalProperties" false "required" ["name" "age"]
                "properties" {"name" {"type" "string"} "age" {"type" ["integer" "null"]}}}
               (:output-schema (first (:requests run)))))
        (is (= {"name" "Ada" "age" nil} (json/read-str (:out run))) "--text prints the data as JSON"))
      (testing "JSON too, and the EDN result has :data"
        (write! dir "s.json" "{\"type\": \"object\", \"properties\": {\"n\": {\"type\": \"integer\"}}, \"required\": [\"n\"]}")
        (let [run (agent! dir ["--schema" "s.json" "count"] :fixtures [{"data" {"n" 3}}])]
          (is (= ["n"] (get-in (first (:requests run)) [:output-schema "required"])))
          (is (= {"n" 3} (:data (edn/read-string (:out run)))))))
      (testing "a map's :output-schema is passed as given"
        (is (= {:type :object} (:output-schema (first (:requests (agent! dir ["{:prompt \"x\" :output-schema {:type :object}}"]
                                                                         :fixtures [{"data" {}}])))))))
      (testing "a schema file that is not an object schema with properties is refused before any turn"
        (write! dir "bad.json" "{\"type\": \"string\"}")
        (write! dir "no-type.edn" "{:properties {:a {:type :string}}}")
        (doseq [path ["bad.json" "missing.edn" "no-type.edn"]]
          (let [{:keys [error requests]} (agent! dir ["--schema" path "x"])]
            (is (= {:kind :invalid-input :argument :schema :file path} error) path)
            (is (empty? requests)))))
      (testing "objects nested under properties, items and anyOf are made strict too"
        (write! dir "nested.edn" (str "{:type :object :required [:rows]"
                                      " :properties {:rows {:type :array :items {:type :object :properties {:n {:type :integer}}}}"
                                      " :either {:anyOf [{:type :object :properties {:s {:type :string}}} {:type :null}]}}}"))
        (let [s (:output-schema (first (:requests (agent! dir ["--schema" "nested.edn" "x"]
                                                          :fixtures [{"data" {"rows" [] "either" nil}}]))))]
          (is (= [false ["n"]] ((juxt #(get % "additionalProperties") #(get % "required"))
                                (get-in s ["properties" "rows" "items"]))))
          (is (= [false ["s"]] ((juxt #(get % "additionalProperties") #(get % "required"))
                                (get-in s ["properties" "either" "anyOf" 0]))))
          (is (= {"type" ["integer" "null"]} (get-in s ["properties" "rows" "items" "properties" "n"])))))
      (testing "objects strict cannot reach, by $ref or under oneOf, allOf and the like, are refused before any turn"
        (doseq [[file text path]
                [["ref.json" (str "{\"type\": \"object\", \"properties\": {\"a\": {\"$ref\": \"#/$defs/p\"}},"
                                  " \"$defs\": {\"p\": {\"type\": \"object\", \"properties\": {\"b\": {\"type\": \"string\"}}}}}")
                  []]
                 ["ref-only.json" "{\"type\": \"object\", \"properties\": {\"a\": {\"$ref\": \"#/properties/b\"}, \"b\": {\"type\": \"string\"}}}"
                  ["properties" "a"]]
                 ["all-of.edn" "{:type :object :properties {:a {:allOf [{:type :object :properties {:b {:type :string}}}]}}}"
                  ["properties" "a"]]
                 ["one-of.edn" "{:type :object :properties {:a {:type :array :items {:oneOf [{:type :object :properties {:b {:type :string}}}]}}}}"
                  ["properties" "a" "items"]]
                 ["any-of-not.edn" "{:type :object :properties {:a {:anyOf [{:not {:type :object :properties {:b {:type :string}}}}]}}}"
                  ["properties" "a" "anyOf" 0]]
                 ["free.edn" "{:type :object :properties {:a {:type :object}}}" ["properties" "a"]]
                 ["open.edn" "{:type :object :properties {:a {:type :string}} :additionalProperties {:type :string}}" []]]]
          (write! dir file text)
          (let [{:keys [error requests]} (agent! dir ["--schema" file "x"])]
            (is (= {:kind :invalid-input :argument :schema :file file :path path} error) file)
            (is (empty? requests) file)))
        (is (str/includes? (:message (agent! dir ["--schema" "all-of.edn" "x"]))
                           "--schema all-of.edn: at [\"properties\" \"a\"], uses allOf, which cj agent does not support"))))))

(deftest text-raw-and-exit-status
  (with-directory
    (fn [dir]
      (project! dir)
      (testing "--text prints only the final text"
        (let [{:keys [out status]} (agent! dir ["--text" "hi"] :fixtures [{"text" "Just this"}])]
          (is (= "Just this\n" out))
          (is (= 0 status))))
      (testing "a turn that did not complete exits 1, and --text prints its error message"
        (let [{:keys [out err status]} (agent! dir ["--text" "hi"] :fixtures [{"mode" "native-failure" "error" "it broke"}])]
          (is (= 1 status))
          (is (str/includes? out "it broke"))
          (is (= "cj: agent turn reported :status :failed\n" err))))
      (testing "the EDN result of a failed turn has :error"
        (let [{:keys [out status]} (agent! dir ["hi"] :fixtures [{"mode" "native-failure"}])
              result (edn/read-string out)]
          (is (= 1 status))
          (is (= :failed (:status result)))
          (is (map? (:error result)))))
      (testing "a turn stopped at a usage limit is :interrupted"
        (let [{:keys [out status]} (agent! dir ["hi"] :fixtures [{"mode" "usage-limit"}])]
          (is (= 1 status))
          (is (= :interrupted (:status (edn/read-string out))))))
      (testing "--raw prints the full result"
        (let [result (edn/read-string (:out (agent! dir ["--raw" "hi"])))]
          (is (= [:completed :claude :default "m1" :attached false]
                 ((juxt :status :provider :tier :model :hooks :user-settings) result))))))))

(deftest dry-run-prints-the-plan
  (with-directory
    (fn [dir]
      (project! dir)
      (let [{:keys [out status requests]} (agent! dir ["--dry-run" "plan" "this"])
            plan (edn/read-string out)]
        (is (= 0 status))
        (is (empty? requests) "nothing runs")
        (is (not (.exists (io/file dir "seen.json"))))
        (is (= ["--print" "--output-format" "stream-json" "--verbose" "--model" "m1"] (take 6 (get-in plan [:plan :argv]))))
        (is (some #{"--strict-mcp-config"} (get-in plan [:plan :argv])))
        (is (= "plan this" (get-in plan [:plan :stdin])))
        (is (= dir (get-in plan [:plan :cwd])))
        (is (= [true :default :claude #{:read} [:deny-writes] :attached]
               ((juxt :dry-run :tier :provider :capabilities :turn-hooks :hooks) plan))))
      (testing "for Codex, with --write"
        (let [plan (edn/read-string (:out (agent! dir ["--dry-run" "--provider" "codex" "--write" "x"])))]
          (is (= "exec" (first (get-in plan [:plan :argv]))))
          (is (some #{"sandbox_mode=\"workspace-write\""} (get-in plan [:plan :argv])))
          (is (= :unsupported (:hooks plan))))))))

(deftest budget-caps-the-turn
  (with-directory
    (fn [dir]
      (project! dir)
      (let [run (agent! dir ["--budget-usd" "2" "hi"] :fixtures [{"cost" 0.5}])
            budget (:budget (edn/read-string (:out run)))]
        (is (== 2 (:max-budget-usd (options run))))
        (is (== 2 (:limit budget)))
        (is (== 0.5 (:spent budget))))
      (testing "the user's own cj.edn sets a budget by tier or under :recipes agent"
        (write! dir "user-config/cj.edn" "{:tiers {:default {:budget-usd 1}}}")
        (is (== 1 (:max-budget-usd (options (agent! dir ["hi"])))))
        (write! dir "user-config/cj.edn" "{:recipes {agent {:budget-usd 0.25}}}")
        (is (== 0.25 (:max-budget-usd (options (agent! dir ["hi"]))))))
      (testing "a Codex turn is not capped, and the result says so"
        (let [result (edn/read-string (:out (agent! dir ["--provider" "codex" "--budget-usd" "2" "hi"])))]
          (is (some #(str/includes? % "did not limit the Codex turns") (:warnings result))))))))

(deftest falls-back-on-capacity
  (with-directory
    (fn [dir]
      (project! dir "{:tiers {:default {:provider :codex :model \"m2\" :fallback :claude-default}
                              :claude-default {:provider :claude}}}")
      (let [run (agent! dir ["--raw" "hi"] :fixtures [{"mode" "capacity"} {"text" "fixed"}])
            result (edn/read-string (:out run))]
        (is (= [:codex :claude] (map :provider (:requests run))))
        (is (= 0 (:status run)))
        (is (= [:completed "fixed" :claude-default] ((juxt :status :text :tier) result)))
        (is (= [:default :claude-default] (map :tier (:attempts result))))
        (is (some #(str/includes? % "fallback tier :claude-default") (:warnings result))))
      (testing "a turn that names its provider does not fall back"
        (let [run (agent! dir ["--provider" "codex" "hi"] :fixtures [{"mode" "capacity"}])]
          (is (= [:codex] (map :provider (:requests run))))
          (is (= 1 (:status run))))))))

(deftest cj-skills-say-when-to-use-cj-agent
  (doseq [path ["skills/cj/SKILL.md" "plugin/cj/skills/cj/SKILL.md" "../README.md"]]
    (is (str/includes? (slurp path) "cj agent") path)))
