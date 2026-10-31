(ns clajent.config-test
  (:require [clajent.cli.config :as config]
            [clajent.cli.recipes :as recipes]
            [clajent.cli.skills :as skills]
            [clajent.cli.turn :as turn]
            [clajent.core]
            [clajent.gh]
            [clajent.tools-test-support :refer [with-directory write! error-data]]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.java.shell]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- executable! [dir command]
  (doto (io/file (write! dir command "#!/bin/sh\n")) (.setExecutable true)))

(defn- layers [dir]
  [[:built-in (io/file dir "built-in/cj.edn")]
   [:user (io/file dir "user/cj.edn")]
   [:project (io/file dir "project/.cj/cj.edn")]])

(deftest merges-three-layers
  (with-directory
    (fn [dir]
      (write! dir "built-in/cj.edn" "{:tiers {:default {:provider :auto} :fast {:provider :claude :model \"a\"}} :x [1 2] :y {:z 1}}")
      (write! dir "user/cj.edn" ";; comment\n{:tiers {:default {:provider :codex} :fast {:model \"b\"}} :x [3]}")
      (write! dir "project/.cj/cj.edn" "{:tiers {:strong {:provider :claude}} :y 2}")
      (let [ls (config/read-layers (layers dir))]
        (testing "maps merge deeply; other values replace"
          (is (= {:tiers {:default {:provider :codex}
                          :fast {:provider :claude :model "b"}
                          :strong {:provider :claude}}
                  :x [3]
                  :y 2}
                 (config/merged ls))))
        (testing "origin names the layer of each leaf"
          (is (= {[:tiers :default :provider] :user
                  [:tiers :fast :provider] :built-in
                  [:tiers :fast :model] :user
                  [:tiers :strong :provider] :project
                  [:x] :user
                  [:y] :project}
                 (into {} (config/origins ls)))))))))

(deftest missing-and-invalid-files
  (with-directory
    (fn [dir]
      (testing "missing and empty files are empty maps"
        (is (= {} (config/merged (config/read-layers (layers dir)))))
        (write! dir "user/cj.edn" "")
        (is (= {} (config/read-file (io/file dir "user/cj.edn")))))
      (testing "a file that is not EDN, or not a map, fails with its path"
        (doseq [text ["{:tiers" "[1 2]"]]
          (write! dir "user/cj.edn" text)
          (is (= {:kind :invalid-config :path (str (io/file dir "user/cj.edn"))}
                 (error-data #(config/read-layers (layers dir))))
              text))))))

(deftest auto-resolves-from-path
  (with-directory
    (fn [dir]
      (doseq [d ["claude-only" "codex-only" "both-a" "both-b"]] (.mkdirs (io/file dir d)))
      (executable! (str dir "/claude-only") "claude")
      (executable! (str dir "/codex-only") "codex")
      (executable! (str dir "/both-a") "codex")
      (executable! (str dir "/both-b") "claude")
      (write! (str dir "/empty") "claude" "not executable")
      (let [path #(str/join java.io.File/pathSeparator (map (fn [d] (str dir "/" d)) %&))
            auto #(config/resolve-provider {:provider :auto :model "m"} %)]
        (is (= {:provider :claude :model "m"} (auto (path "claude-only"))))
        (is (= {:provider :codex :model "m"} (auto (path "codex-only"))))
        (is (= :claude (:provider (auto (path "both-a" "both-b")))) "claude is tried first, wherever it is on PATH")
        (is (= {:kind :no-provider :hint "cj doctor"} (error-data #(auto (path "empty")))))
        (is (= {:kind :no-provider :hint "cj doctor"} (error-data #(auto ""))))
        (is (= {:provider :codex} (config/resolve-provider {:provider :codex} "")) "a named provider is not looked up")))))

(deftest tiers-fall-back-and-overrides-win
  (let [cfg {:tiers {:default {:provider :codex :model "d"}
                     :strong {:provider :claude :model "s" :provider-options {:effort "high"}}}}
        tier #(config/resolve-tier cfg %1 %2 "")]
    (testing "an unconfigured tier falls back to :default"
      (is (= {:provider :codex :model "d"} (tier :fast {})))
      (is (= {:provider :codex :model "d"} (tier nil {}))))
    (testing "with no :default at all, :auto is used"
      (is (= :no-provider (:kind (error-data #(config/resolve-tier {} :fast {} ""))))))
    (testing "explicit :model replaces the tier's; nil overrides are ignored"
      (is (= {:provider :claude :model "x" :provider-options {:effort "high"}}
             (tier :strong {:model "x" :provider nil}))))
    (testing "an explicit other provider drops the tier's model and options"
      (is (= {:provider :codex} (tier :strong {:provider :codex})))
      (is (= {:provider :claude :model "s" :provider-options {:effort "high"}} (tier :strong {:provider :claude}))))))

(deftest recipe-tier-precedence
  (let [cfg {:recipes {'review-pr {:tier :strong} "other" {:tier :fast}}}]
    (is (= :cheap (config/recipe-tier cfg "review-pr" :cheap :declared)) "--tier first")
    (is (= :strong (config/recipe-tier cfg "review-pr" nil :declared)) "then :recipes NAME in config")
    (is (= :fast (config/recipe-tier cfg "other" nil :declared)) "string recipe keys work too")
    (is (= :declared (config/recipe-tier cfg "work-issue" nil :declared)) "then the recipe's :cj/tier")
    (is (= :default (config/recipe-tier cfg "work-issue" nil nil)) "then :default")))

(deftest recipe-user-settings
  (testing "off unless --user-settings or :recipes NAME :user-settings"
    (is (false? (config/user-settings? {} "work-issue" nil)))
    (is (true? (config/user-settings? {} "work-issue" true)))
    (is (true? (config/user-settings? {:recipes {'work-issue {:user-settings true}}} "work-issue" nil)))
    (is (true? (config/user-settings? {:recipes {"review-pr" {:user-settings true}}} "review-pr" nil)))
    (is (false? (config/user-settings? {:recipes {'work-issue {:user-settings false}}} "work-issue" nil)))
    (is (false? (config/user-settings? {:recipes {'review-pr {:user-settings true}}} "work-issue" nil))))
  (testing "provider options"
    (is (= {:setting-sources ["project" "local"]} (config/settings-options :claude false)))
    (is (= {:setting-sources ["user" "project" "local"]} (config/settings-options :claude true)))
    (is (= {:ignore-user-config true} (config/settings-options :codex false)))
    (is (= {} (config/settings-options :codex true)))))

(deftest recipe-instruction-files
  (with-directory
    (fn [dir]
      (let [agents (.getAbsolutePath (io/file dir "AGENTS.md"))]
        (testing "no AGENTS.md, nothing to pass"
          (is (= [] (config/instruction-files :claude dir)))
          (is (= {} (config/instruction-options []))))
        (write! dir "AGENTS.md" "# Rules\n")
        (testing "AGENTS.md without a CLAUDE.md goes to Claude, not Codex"
          (is (= [agents] (config/instruction-files :claude dir)))
          (is (= [] (config/instruction-files :codex dir)))
          (is (= {:append-system-prompt-file agents} (config/instruction-options [agents]))))
        (write! dir "CLAUDE.md" "# Claude\nSee AGENTS.md.\n")
        (testing "a CLAUDE.md that does not import it"
          (is (= [agents] (config/instruction-files :claude dir))))
        (write! dir "CLAUDE.md" "@AGENTS.md\n")
        (testing "a CLAUDE.md that imports it"
          (is (= [] (config/instruction-files :claude dir))))
        (write! dir "CLAUDE.md" "Intro.\n@./AGENTS.md\n")
        (is (= [] (config/instruction-files :claude dir)))))))

(deftest recipes-with-a-tier-accept-tier
  (with-directory
    (fn [dir]
      (write! dir "recipes/tiered.clj"
              "(ns t.tiered \"Tiered.\" {:cj/args [{:name :n :type :int}] :cj/tier :strong})\n(defn -main [opts] opts)")
      (write! dir "recipes/bare-tier.clj" "(ns t.bare-tier \"Tier only.\" {:cj/tier :fast})\n(defn -main [opts] opts)")
      (write! dir "recipes/untiered.clj" "(ns t.untiered \"No tier.\" {:cj/args [{:name :n :type :int}]})\n(defn -main [opts] opts)")
      (with-redefs [skills/config-dir (constantly (io/file dir "no-user"))]
        (let [entry #(skills/find-entry (skills/winners (skills/all-entries :recipes [[:project (io/file dir)]])) %)
              user-dir (System/getProperty "user.dir")]
          (try
            (System/setProperty "user.dir" (str dir))
            (is (= {:n 1 :tier :fast} (recipes/run-recipe (entry "tiered") ["--n" "1" "--tier" "fast"])))
            (is (= {:tier :strong} (recipes/run-recipe (entry "tiered") [])))
            (is (= {:tier :fast} (recipes/run-recipe (entry "bare-tier") [])))
            (testing "project config's :recipes NAME beats :cj/tier; --tier beats both"
              (write! dir ".cj/cj.edn" "{:recipes {tiered {:tier :cheap}}}")
              (is (= {:tier :cheap} (recipes/run-recipe (entry "tiered") [])))
              (is (= {:tier :fast} (recipes/run-recipe (entry "tiered") ["--tier=fast"]))))
            (is (= "--tier" (:argument (error-data #(recipes/run-recipe (entry "untiered") ["--tier" "fast"])))))
            (is (str/includes? (recipes/recipe-doc (entry "tiered")) "[--tier KEYWORD]"))
            (is (str/includes? (recipes/recipe-doc (entry "tiered")) "Tier: :strong"))
            (finally (System/setProperty "user.dir" user-dir))))))))

(deftest init-writes-once
  (with-directory
    (fn [dir]
      (.mkdirs (io/file dir "bin"))
      (executable! (str dir "/bin") "codex")
      (let [file (io/file dir "config/cj/cj.edn")
            opts {:file file :path (str dir "/bin")
                  :codex-config (io/file dir "none/config.toml") :claude-settings (io/file dir "none/settings.json")
                  :claude-md (io/file dir "none/CLAUDE.md")}]
        (testing "dry run reports and writes nothing"
          (let [r (config/init! (assoc opts :dry-run? true))]
            (is (= [:codex] (:detected r)))
            (is (false? (:written? r)))
            (is (not (.exists file)))))
        (testing "writes a :default tier for the detected CLI, with commented :fast and :strong"
          (let [r (config/init! opts)
                text (slurp file)]
            (is (:written? r))
            (is (= {:tiers {:default {:provider :codex}}} (edn/read-string text)))
            (is (str/includes? text ";; :fast {:provider :codex"))
            (is (str/includes? text ";; :strong {:provider :codex"))))
        (testing "refuses to overwrite"
          (spit file "{:mine true}")
          (is (= {:kind :config-exists :path (str file)} (error-data #(config/init! opts))))
          (is (= "{:mine true}" (slurp file))))
        (testing "with no CLI found, :default stays :auto"
          (is (= {:tiers {:default {:provider :auto}}}
                 (edn/read-string (:text (config/init! {:file (io/file dir "other.edn") :path "" :dry-run? true
                                                        :claude-md (io/file dir "none/CLAUDE.md")}))))))))))

(deftest init-names-house-rules
  (with-directory
    (fn [dir]
      (let [text "# Mine\n@RTK.md\n"
            claude-md (write! dir "claude/CLAUDE.md" text)
            file (io/file dir "config/cj/cj.edn")
            house (.getAbsolutePath (io/file dir "config/cj/house-rules.md"))
            opts {:file file :path "" :claude-md claude-md
                  :codex-config (io/file dir "none/config.toml") :claude-settings (io/file dir "none/settings.json")}
            written #(get-in (edn/read-string (slurp file)) [:context :house-rules])]
        (testing "dry run names CLAUDE.md and writes nothing"
          (let [r (config/init! (assoc opts :dry-run? true))]
            (is (= {:path claude-md} (:house-rules r)))
            (is (= {:mode :hermetic :house-rules [claude-md] :project-instructions true}
                   (:context (edn/read-string (:text r)))))
            (is (not (.exists file)))))
        (testing "CLAUDE.md is named itself; nothing is copied, so its imports resolve beside it"
          (let [r (config/init! opts)]
            (is (= {:path claude-md} (:house-rules r)))
            (is (= [claude-md] (written)))
            (is (not (.exists (io/file house))))
            (is (= [] (:notes r)))
            (is (= text (slurp claude-md)))))
        (testing "an existing house-rules.md is named instead, never overwritten"
          (.delete file)
          (spit house "kept")
          (let [r (config/init! opts)]
            (is (= {:path house} (:house-rules r)))
            (is (= [house] (written)))
            (is (= "kept" (slurp house)))))
        (testing "--no-house-rules names nothing and leaves :context commented out"
          (.delete file)
          (let [r (config/init! (assoc opts :no-house-rules? true))]
            (is (nil? (:house-rules r)))
            (is (nil? (written)))
            (is (str/includes? (:text r) ";; :context {:mode :hermetic"))))
        (testing "without CLAUDE.md or house-rules.md, nothing is named"
          (.delete file)
          (.delete (io/file house))
          (let [r (config/init! (assoc opts :dry-run? true :claude-md (io/file dir "none/CLAUDE.md")))]
            (is (nil? (:house-rules r)))
            (is (nil? (:context (edn/read-string (:text r)))))))
        (testing "the default CLAUDE.md, under the home directory, is named with ~"
          (let [home (System/getProperty "user.home")]
            (try
              (System/setProperty "user.home" (str dir "/home"))
              (write! dir "home/.claude/CLAUDE.md" text)
              (is (= ["~/.claude/CLAUDE.md"]
                     (get-in (edn/read-string (:text (config/init! (assoc (dissoc opts :claude-md) :dry-run? true))))
                             [:context :house-rules])))
              (finally (System/setProperty "user.home" home)))))))))

(deftest reads-codex-config-top-level
  (with-directory
    (fn [dir]
      (let [values #(config/codex-values (write! dir "config.toml" %))]
        (testing "every key, basic and literal strings, trailing comments"
          (is (= {:values {:model "gpt-5.5" :reasoning-effort "high" :reasoning-summary "concise" :verbosity "low"}
                  :sources ["model" "model_reasoning_effort" "model_reasoning_summary" "model_verbosity"]
                  :notes []}
                 (dissoc (values (str "# mine\nmodel = \"gpt-5.5\" # default\n\"model_reasoning_effort\" = 'high'\n"
                                      "model_reasoning_summary=\"concise\"\nmodel_verbosity = \"low\"\n"))
                         :path))))
        (testing "tables, profiles, multi-line arrays and strings are not the top level"
          (is (= {:model "top"}
                 (:values (values (str "notify = [\n  \"x\",\n  \"model = 'no'\",\n]\n"
                                       "instructions = \"\"\"\nmodel = \"no\"\n\"\"\"\n"
                                       "model = \"top\"\n[profiles.fast]\nmodel = \"profile\"\nmodel_reasoning_effort = \"low\"\n"))))))
        (testing "missing keys and a missing file are empty"
          (is (= {:values {} :sources [] :notes []} (dissoc (values "approval_policy = \"never\"\n") :path)))
          (is (= {:values {} :sources [] :notes []} (dissoc (config/codex-values (io/file dir "nope.toml")) :path))))
        (testing "a value that is not a string is skipped with a note"
          (let [r (values "model = 5\nmodel_reasoning_effort = \"high\"\n")]
            (is (= {:reasoning-effort "high"} (:values r)))
            (is (= 1 (count (:notes r))))
            (is (str/includes? (first (:notes r)) "model"))))))))

(deftest reads-claude-settings
  (with-directory
    (fn [dir]
      (let [values #(config/claude-values (write! dir "settings.json" %))]
        (is (= {:model "opus" :effort "high"}
               (:values (values "{\"model\": \"opus\", \"effortLevel\": \"high\", \"hooks\": {}}"))))
        (is (= {:model "sonnet"} (:values (values "{\"model\": \"sonnet\"}"))))
        (is (= {:values {} :notes []} (select-keys (values "{}") [:values :notes])))
        (testing "an unparseable file is skipped with a note, not an error"
          (doseq [text ["{\"model\": " "[1]"]]
            (let [r (values text)]
              (is (= {} (:values r)) text)
              (is (str/includes? (first (:notes r)) "could not parse") text))))))))

(deftest init-seeds-tiers-from-provider-configs
  (with-directory
    (fn [dir]
      (executable! (str dir "/bin") "codex")
      (executable! (str dir "/bin") "claude")
      (executable! (str dir "/codex-bin") "codex")
      (let [codex (write! dir "codex/config.toml"
                          "model = \"gpt-5.5\"\nmodel_reasoning_effort = \"high\"\nmodel_verbosity = 3\n")
            claude (write! dir "claude/settings.json" "{\"model\": \"opus\", \"effortLevel\": \"medium\"}")
            init #(config/init! (merge {:file (io/file dir "cj.edn") :dry-run? true
                                        :codex-config codex :claude-settings claude
                                        :claude-md (io/file dir "none/CLAUDE.md")} %))]
        (testing "the first provider's :default carries its model and options; others are commented"
          (let [r (init {:path (str dir "/bin")})
                text (:text r)]
            (is (= {:tiers {:default {:provider :claude :model "opus" :provider-options {:effort "medium"}}}}
                   (edn/read-string text)))
            (is (str/includes? text (str ";; claude: model, effortLevel from " claude)))
            (is (str/includes? text (str ";; codex: model, model_reasoning_effort from " codex)))
            (is (str/includes? text ";; :codex {:provider :codex :model \"gpt-5.5\" :provider-options {:reasoning-effort \"high\"}}"))
            (is (str/includes? text "Skipped model_verbosity") "the skipped value is noted in the text")
            (is (= {:claude {:path claude :values {:model "opus" :effort "medium"}}
                    :codex {:path codex :values {:model "gpt-5.5" :reasoning-effort "high"}}}
                   (:found r)))
            (is (= 1 (count (:notes r))))
            (is (false? (:written? r)))
            (is (not (.exists (io/file dir "cj.edn"))))))
        (testing "only providers on PATH are read"
          (let [r (init {:path (str dir "/codex-bin")})]
            (is (= {:tiers {:default {:provider :codex :model "gpt-5.5" :provider-options {:reasoning-effort "high"}}}}
                   (edn/read-string (:text r))))
            (is (= [:codex] (keys (:found r))))))
        (testing "an unparseable provider config leaves the tier bare, with a note"
          (let [r (init {:path (str dir "/bin") :claude-settings (write! dir "bad.json" "{oops")})]
            (is (= {:tiers {:default {:provider :claude}}} (edn/read-string (:text r))))
            (is (str/includes? (:text r) ";; Skipped "))))
        (testing "neither provider present"
          (let [r (init {:path ""})]
            (is (= {:tiers {:default {:provider :auto}}} (edn/read-string (:text r))))
            (is (= {} (:found r)))
            (is (= [] (:notes r)))))))))

(deftest codex-tiers-without-a-model-are-noted
  (with-directory
    (fn [dir]
      (executable! dir "codex")
      (let [codex {:path "/h/.codex/config.toml" :values {:model "gpt-5.5"}}
            notes #(config/codex-model-notes %1 (str dir) %2)]
        (is (= 1 (count (notes {} codex))) ":auto resolving to codex counts")
        (is (str/includes? (first (notes {} codex)) "Tier :default"))
        (is (= [:strong] (map #(keyword (second (re-find #"Tier :(\w+)" %)))
                              (notes {:tiers {:default {:provider :codex :model "m"} :strong {:reasoning "x"}}} codex))))
        (is (empty? (notes {:tiers {:default {:provider :claude}}} codex)) "claude tiers are not noted")
        (is (empty? (notes {} {:path "/h" :values {}})) "nothing when the Codex config sets no model")))))

(deftest built-in-config
  (let [cfg (config/read-file (io/file (skills/source-root) "cj.edn"))
        attrs #(skills/ns-attrs (skills/ns-form (io/file (skills/source-root) "recipes" (str % ".clj"))))]
    (is (= {:tiers {:default {:provider :auto}}} cfg)
        "the built-in config names no provider or model, and leaves recipe tiers to :cj/tier")
    (is (= :strong (:cj/tier (attrs "review-pr"))))
    (is (= :default (:cj/tier (attrs "work-issue"))))))

(deftest tier-fragments-keep-only-request-keys
  (is (= {:provider :codex :model "m"}
         (config/tier-fragment {:tiers {:default {:provider :codex :model "m" :budget-usd 3 :note "x"}}} :default))))

(deftest tiers-inherit-provider-and-keep-safe-options
  (with-directory
    (fn [dir]
      (executable! dir "claude")
      (let [path (str dir)]
        (testing "a tier without :provider takes :default's"
          (is (= {:provider :claude :model "x"}
                 (config/resolve-tier {:tiers {:default {:provider :auto} :strong {:model "x"}}} :strong {} path))))
        (testing ":auto is resolved before comparing with an override provider"
          (is (= {:provider :claude :model "m"}
                 (config/resolve-tier {:tiers {:default {:provider :auto :model "m"}}} nil {:provider :claude} path))))
        (testing "tiers may set model tuning options"
          (is (= {:provider :claude :provider-options {:effort "high"}}
                 (config/resolve-tier {:tiers {:strong {:provider :claude :provider-options {:effort "high"}}}} :strong {} path))))
        (testing "tiers may not set tools, permissions, settings, MCP, or sandbox options"
          (doseq [opts [{:settings {}} {:allowed-tools ["Bash"]} {:mcp-config {}} {:permission-mode "bypassPermissions"}]]
            (let [data (error-data #(config/resolve-tier {:tiers {:strong {:provider :claude :provider-options opts}}} :strong {} path))]
              (is (= :invalid-config (:kind data)))
              (is (= (vec (keys opts)) (:keys data)))))
          (is (= :invalid-config
                 (:kind (error-data #(config/resolve-tier {:tiers {:strong {:provider :codex :provider-options
                                                                              {:dangerously-bypass-approvals-and-sandbox true}}}}
                                                         :strong {} path))))))))))

(deftest explicit-tier-names-are-checked
  (is (= :strong (config/check-tier-name! {} :strong)))
  (is (= :cheap (config/check-tier-name! {:tiers {:cheap {:provider :codex}}} :cheap)))
  (is (nil? (config/check-tier-name! {} nil)))
  (let [data (error-data #(config/check-tier-name! {:tiers {:cheap {}}} :strnog))]
    (is (= :invalid-input (:kind data)))
    (is (= [:cheap :default :fast :strong] (:tiers data)))))

(deftest review-pr-builds-its-request-from-the-tier
  (load-file (str (skills/source-root) "/recipes/review-pr.clj"))
  (with-directory
    (fn [dir]
      (executable! dir "bin/claude")
      (write! dir ".cj/cj.edn" "{:tiers {:strong {:provider :claude :model \"big\" :provider-options {:effort \"high\"}}}}")
      (let [seen (atom nil)
            main (ns-resolve 'cj.recipes.review-pr '-main)
            user-dir (System/getProperty "user.dir")]
        (try
          (System/setProperty "user.dir" (str dir))
          (with-redefs [skills/config-dir (constantly (io/file dir "no-user"))
                        config/path-env (constantly (str dir "/bin"))
                        clajent.gh/pr-view (fn [_ _] {"title" "T" "headRefName" "h" "baseRefName" "main" "body" ""})
                        clajent.gh/run (fn [_ _] {:out "diff --git a/x b/x\n+y\n"})
                        clajent.gh/pr-checks (fn [_ _] {:state :none :counts {}})
                        clajent.core/run! (fn [request & _] (reset! seen request) {:status :completed :data {}})]
            (let [result (main {:pr 1 :tier :strong})
                  request @seen]
              (is (= :claude (:provider request)))
              (is (= "big" (:model request)))
              (is (= {:effort "high" :tools ["Read" "Grep" "Glob"] :permission-mode "dontAsk" :strict-mcp-config true
                      :max-turns 80}
                     (dissoc (:provider-options request) :settings :include-hook-events))
                  "tier tuning plus the recipe's #{:read} options and its turn limit")
              (is (= {:mode :hermetic :env-passthrough config/cj-env} (:context request)))
              (is (= :strong (:tier result)))
              (is (= :claude (:provider result)))))
          (finally (System/setProperty "user.dir" user-dir)))))))

(deftest review-pr-passes-add-dir-to-claude-only
  (load-file (str (skills/source-root) "/recipes/review-pr.clj"))
  (with-directory
    (fn [dir]
      (executable! dir "bin/claude")
      (executable! dir "bin/codex")
      (write! dir "dep/x" "")
      (write! dir "sibling/y" "")
      (let [seen (atom nil)
            main (ns-resolve 'cj.recipes.review-pr '-main)
            user-dir (System/getProperty "user.dir")
            dirs [(str dir "/dep") (str dir "/sibling")]]
        (try
          (System/setProperty "user.dir" (str dir))
          (with-redefs [skills/config-dir (constantly (io/file dir "no-user"))
                        config/path-env (constantly (str dir "/bin"))
                        clajent.gh/pr-view (fn [_ _] {"title" "T" "headRefName" "h" "baseRefName" "main" "body" ""})
                        clajent.gh/run (fn [_ _] {:out "diff --git a/x b/x\n+y\n"})
                        clajent.gh/pr-checks (fn [_ _] {:state :none :counts {}})
                        clajent.core/run! (fn [request & _] (reset! seen request) {:status :completed :data {}})]
            (testing "claude with --add-dir keeps read-only tools and the hook"
              (let [result (main {:pr 1 :tier :strong :provider :claude :add-dir dirs})
                    options (:provider-options @seen)]
                (is (= dirs (:add-dir options)))
                (is (= ["Read" "Grep" "Glob"] (:tools options)))
                (is (= "dontAsk" (:permission-mode options)))
                (is (= :attached (:hooks result)))
                (is (= dirs (:add-dir result)))))
            (testing "claude without --add-dir"
              (let [result (main {:pr 1 :tier :strong :provider :claude})]
                (is (not (contains? (:provider-options @seen) :add-dir)))
                (is (not (contains? result :add-dir)))))
            (testing "codex with --add-dir is reported unsupported and not passed"
              (let [result (main {:pr 1 :tier :strong :provider :codex :add-dir dirs})
                    options (:provider-options @seen)]
                (is (= :codex (:provider @seen)))
                (is (not-any? #(contains? options %) [:add-dir :add-dirs]))
                (is (= "read-only" (:sandbox options)))
                (is (= :unsupported (:add-dir result)))))
            (testing "codex without --add-dir"
              (let [result (main {:pr 1 :tier :strong :provider :codex})]
                (is (not-any? #(contains? (:provider-options @seen) %) [:add-dir :add-dirs]))
                (is (not (contains? result :add-dir)))))
            (testing "each path must be absolute and exist"
              (reset! seen nil)
              (doseq [bad ["dep" (str dir "/missing") (str dir "/dep/x")]]
                (let [data (error-data #(main {:pr 1 :tier :strong :provider :claude :add-dir [(first dirs) bad]}))]
                  (is (= :invalid-input (:kind data)) bad)
                  (is (= bad (:path data)))))
              (is (nil? @seen) "no turn runs")))
          (finally (System/setProperty "user.dir" user-dir)))))))

(deftest recipe-options-treat-nil-as-unset
  (is (= :strong (config/recipe-tier {:recipes {'work-issue {:tier nil} "work-issue" {:tier :strong}}}
                                     "work-issue" nil :default))))

(deftest only-the-user-config-can-opt-in-to-user-settings
  (with-directory
    (fn [dir]
      (write! dir "user/cj.edn" "{:recipes {review-pr {:user-settings true}}}")
      (with-redefs [config/user-file (constantly (io/file dir "user/cj.edn"))]
        (is (true? (config/user-settings? "review-pr" nil))))
      (with-redefs [config/user-file (constantly (io/file dir "missing.edn"))]
        (is (false? (config/user-settings? "review-pr" nil)))))))

(deftest recipe-budgets
  (testing "explicit, else :recipes NAME, else the tier, else :default"
    (let [cfg {:recipes {'work-issue {:budget-usd 2}}
               :tiers {:default {:budget-usd 5} :strong {:provider :claude :budget-usd 1/2}
                       :fast {:provider :codex}}}]
      (is (= 0.25M (config/budget-usd cfg "work-issue" :strong 0.25)))
      (is (= 2M (config/budget-usd cfg "work-issue" :strong nil)))
      (is (= 0.5M (config/budget-usd cfg "review-pr" :strong nil)))
      (is (= 5M (config/budget-usd cfg "review-pr" nil nil)))
      (is (= 5M (config/budget-usd cfg "review-pr" :unknown nil)))
      (is (= 5M (config/budget-usd cfg "review-pr" :fast nil)) "a configured tier without one takes :default's")
      (is (nil? (config/budget-usd {:tiers {:fast {:provider :codex}}} "review-pr" :fast nil)))
      (is (nil? (config/budget-usd {} "work-issue" :default nil)))))
  (testing "values must be positive finite numbers"
    (doseq [[cfg explicit kind] [[{} 0.0 :invalid-input]
                                 [{} ##Inf :invalid-input]
                                 [{:recipes {'work-issue {:budget-usd -1}}} nil :invalid-config]
                                 [{:tiers {:default {:budget-usd "3"}}} nil :invalid-config]]]
      (is (= kind (:kind (ex-data (try (config/budget-usd cfg "work-issue" :default explicit) nil
                                       (catch clojure.lang.ExceptionInfo e e)))))
          (pr-str cfg explicit)))))

(deftest only-the-user-config-can-set-a-budget
  (with-directory
    (fn [dir]
      (write! dir "user/cj.edn" "{:tiers {:default {:budget-usd 3} :strong {:provider :claude}}}")
      (write! dir "project/.cj/cj.edn" "{:recipes {review-pr {:budget-usd 100 :tier :strong}} :tiers {:default {:budget-usd 50}}}")
      (testing "the project's cj.edn is not read"
        (with-redefs [config/user-file (constantly (io/file dir "user/cj.edn"))]
          (is (= 3M (config/budget-usd "review-pr" :default nil))))
        (with-redefs [config/user-file (constantly (io/file dir "missing.edn"))]
          (is (nil? (config/budget-usd "review-pr" :default nil)))))
      (testing "a project's :recipes NAME :tier redirect to a user tier without a budget keeps :default's"
        (with-redefs [config/user-file (constantly (io/file dir "user/cj.edn"))]
          (let [tier (config/recipe-tier (config/load-config (str dir "/project")) "review-pr" nil :default)]
            (is (= :strong tier))
            (is (= 3M (config/budget-usd "review-pr" tier nil))))))
      (testing "the command line wins over the user's cj.edn"
        (with-redefs [config/user-file (constantly (io/file dir "user/cj.edn"))]
          (is (= 10M (config/budget-usd "review-pr" :default 10.0))))))))

(deftest recipe-max-turns
  (testing "explicit, else :recipes NAME :max-turns, else nil for the recipe's own"
    (let [cfg {:recipes {'review-pr {:max-turns 120}}}]
      (is (= 50 (config/max-turns cfg "review-pr" 50)))
      (is (= 120 (config/max-turns cfg "review-pr" nil)))
      (is (nil? (config/max-turns cfg "ask" nil)))))
  (testing "from 3, what a turn with no tools needs, to 200"
    (is (= 3 (config/max-turns {} "ask" 3)))
    (is (= 200 (config/max-turns {:recipes {'ask {:max-turns 200}}} "ask" nil)))
    (doseq [[cfg explicit kind] [[{} 2 :invalid-input]
                                 [{} 201 :invalid-input]
                                 [{} 0 :invalid-input]
                                 [{:recipes {'ask {:max-turns 2}}} nil :invalid-config]
                                 [{:recipes {'ask {:max-turns 500}}} nil :invalid-config]
                                 [{:recipes {'ask {:max-turns "40"}}} nil :invalid-config]
                                 [{:recipes {'ask {:max-turns 40.0}}} nil :invalid-config]]]
      (is (= kind (:kind (error-data #(config/max-turns cfg "ask" explicit)))) (pr-str cfg explicit)))
    (is (= {:kind :invalid-input :argument :max-turns} (error-data #(config/max-turns {} "ask" 2))))
    (is (= {:kind :invalid-config :recipe "ask"}
           (error-data #(config/max-turns {:recipes {'ask {:max-turns 2}}} "ask" nil)))))
  (testing "a project's cj.edn may set it, over the user's"
    (with-directory
      (fn [dir]
        (write! dir "user/cj.edn" "{:recipes {review-pr {:max-turns 100}}}")
        (write! dir "project/.cj/cj.edn" "{:recipes {review-pr {:max-turns 120}}}")
        (is (= 120 (config/max-turns (config/merged (config/read-layers (layers dir))) "review-pr" nil)))))))

(deftest max-turns-options-and-hint
  (is (= {:max-turns 120} (turn/max-turns-options :claude 120)))
  (is (= {} (turn/max-turns-options :codex 120)) "Codex has no turn limit")
  (is (= {} (turn/max-turns-options :claude nil)) "nil keeps the recipe's own")
  (let [hint (turn/max-turns-hint "review-pr" [{:status :failed :error {:kind :max-turns}}])]
    (is (str/includes? hint "--max-turns N"))
    (is (str/includes? hint ":recipes review-pr {:max-turns N}"))
    (is (str/includes? hint ":text"))
    (is (str/includes? hint "from 3 to 200")))
  (is (some? (turn/max-turns-hint "triage" [{:status :completed} nil {:error {:kind :max-turns}}])))
  (is (nil? (turn/max-turns-hint "ask" [{:status :failed :error {:kind :timeout}} {:status :completed}]))))

(deftest seeded-values-must-be-ones-clajent-accepts
  (with-directory
    (fn [dir]
      (write! dir "codex/config.toml" "model = \"m\"\nmodel_verbosity = \"loud\"\nmodel_reasoning_summary = \"auto\"\n")
      (write! dir "claude/settings.json" "{\"model\": \"x\", \"effortLevel\": \"turbo\"}")
      (let [codex (config/codex-values (io/file dir "codex/config.toml"))
            claude (config/claude-values (io/file dir "claude/settings.json"))]
        (is (= {:model "m" :reasoning-summary "auto"} (:values codex)))
        (is (some #(str/includes? % "model_verbosity \"loud\"") (:notes codex)))
        (is (= {:model "x"} (:values claude)))
        (is (some #(str/includes? % "effortLevel \"turbo\"") (:notes claude)))))))

(deftest codex-home-overrides-the-config-path
  (is (= (io/file "/custom/codex" "config.toml") (config/codex-config-file "/custom/codex")))
  (is (= (io/file (System/getProperty "user.home") ".codex" "config.toml") (config/codex-config-file nil))))

(deftest doctor-notes-a-codex-tier-without-a-model
  (with-directory
    (fn [dir]
      (executable! dir "bin/codex")
      (write! dir "codex/config.toml" "model = \"gpt-x\"\n")
      (write! dir "work/.cj/cj.edn" "{:tiers {:default {:provider :codex}}}")
      (with-redefs [skills/config-dir (constantly (io/file dir "no-user"))
                    config/path-env (constantly (str dir "/bin"))]
        (with-redefs [config/codex-config-file (constantly (io/file dir "codex/config.toml"))]
          (let [notes (:notes (config/doctor (str dir "/work")))]
            (is (= 1 (count notes)))
            (is (str/includes? (first notes) "\"gpt-x\""))))
        (with-redefs [config/codex-config-file (constantly (io/file dir "none.toml"))]
          (is (not (contains? (config/doctor (str dir "/work")) :notes)) ":notes only when there is one"))))))

(deftest instruction-files-follow-the-repository
  (with-directory
    (fn [dir]
      (let [sh #(apply clojure.java.shell/sh (concat %& [:dir dir]))]
        (sh "git" "init" "-q")
        (write! dir "AGENTS.md" "# rules\n")
        (.mkdirs (io/file dir "sub"))
        (let [agents (.getAbsolutePath (io/file dir "AGENTS.md"))]
          (testing "a subdirectory finds the root AGENTS.md"
            (is (= [agents] (config/instruction-files :claude (str dir "/sub")))))
          (testing "an import inside a code fence does not count"
            (write! dir "CLAUDE.md" "Example:\n```\n@AGENTS.md\n```\n")
            (is (= [agents] (config/instruction-files :claude dir))))
          (testing "a symlinked CLAUDE.md already loads it"
            (io/delete-file (io/file dir "CLAUDE.md"))
            (java.nio.file.Files/createSymbolicLink (.toPath (io/file dir "CLAUDE.md")) (.toPath (io/file "AGENTS.md"))
                                                    (make-array java.nio.file.attribute.FileAttribute 0))
            (is (= [] (config/instruction-files :claude dir))))
          (testing "an import in .claude/CLAUDE.md counts"
            (io/delete-file (io/file dir "CLAUDE.md"))
            (write! dir ".claude/CLAUDE.md" "@AGENTS.md\n")
            (is (= [] (config/instruction-files :claude dir))))
          (testing "Codex gets none"
            (is (= [] (config/instruction-files :codex dir)))))))))

(deftest tier-fallbacks
  (let [cfg {:tiers {:default {:provider :codex :model "m" :fallback :claude-default}
                     :claude-default {:provider :claude}}}]
    (testing "a tier's fallback resolves like any tier"
      (is (= {:tier :claude-default :fragment {:provider :claude}}
             (config/resolve-fallback cfg :default {} "")))
      (is (= {:tier :claude-default :fragment {:provider :claude}}
             (config/resolve-fallback cfg :fast {} "")) "an unconfigured :fast takes :default's")
      (is (nil? (config/resolve-fallback cfg :claude-default {} "")))
      (is (= {:provider :codex :model "m"} (config/resolve-tier cfg :default {} ""))
          ":fallback never reaches the request"))
    (testing "an explicit provider or model turns the fallback off"
      (is (nil? (config/resolve-fallback cfg :default {:provider :claude} "")))
      (is (nil? (config/resolve-fallback cfg :default {:model "other"} ""))))
    (testing "an unusable fallback is a warning, not an error, so the run goes ahead"
      (let [r (config/resolve-fallback (assoc-in cfg [:tiers :default :fallback] :nope) :default {} "")]
        (is (nil? (:tier r)))
        (is (clojure.string/includes? (:warning r) "running without a fallback")))
      (let [r (config/resolve-fallback {:tiers {:default {:provider :codex :fallback :spare}
                                                :spare {:provider :auto}}}
                                       :default {} "/nonexistent")]
        (is (nil? (:tier r)) "a fallback whose provider cannot be resolved")
        (is (string? (:warning r)))))
    (testing "problems name unknown fallbacks and self-fallbacks; longer cycles are fine with one hop"
      (is (= [] (config/fallback-problems cfg)))
      (is (= ["Tier :default names fallback :nope, which is not a configured tier"]
             (config/fallback-problems (assoc-in cfg [:tiers :default :fallback] :nope))))
      (is (= [] (config/fallback-problems (assoc-in cfg [:tiers :claude-default :fallback] :default))))
      (is (= ["Tier :strong names itself as its fallback, which would rerun the same tier"]
             (config/fallback-problems (assoc-in cfg [:tiers :strong] {:provider :codex :fallback :strong})))))))

(deftest doctor-and-config-flag-fallback-problems
  (with-directory
    (fn [dir]
      (write! dir "work/.cj/cj.edn" "{:tiers {:default {:provider :claude :fallback :spare} :spare {:provider :codex :fallback :default} :x {:provider :claude :fallback :gone}}}")
      (with-redefs [skills/config-dir (constantly (io/file dir "no-user"))
                    config/path-env (constantly "")]
        (let [expected ["Tier :x names fallback :gone, which is not a configured tier"]
              err (java.io.StringWriter.)]
          (is (= expected (:problems (config/doctor (str dir "/work")))))
          (binding [*err* err]
            (is (= :spare (get-in ((requiring-resolve 'clajent.cli/config-command) (str dir "/work") [])
                                  [:tiers :default :fallback]))
                "stdout keeps the merged config"))
          (is (= (str/join (map #(str "cj: config: " % "\n") expected)) (str err))))))))

(deftest turn-context-is-hermetic-by-default
  (with-directory
    (fn [dir]
      (let [house (write! dir "user/house-rules.md" "Rules.\n")
            agents (write! dir "repo/AGENTS.md" "# Agents\n")
            claude-md (write! dir "repo/CLAUDE.md" "@AGENTS.md\n")
            repo (str dir "/repo")
            ctx (fn [config & [opts]]
                  (with-redefs [skills/config-dir (constantly (io/file dir "user"))]
                    (config/turn-context config repo (or opts {}))))]
        (testing "no :context in the user's cj.edn: hermetic, with the project's instruction files and cj's variables"
          (is (= {:mode :hermetic :instructions [agents] :env-passthrough config/cj-env} (ctx {}))
              "a CLAUDE.md that only imports AGENTS.md is left out"))
        (testing "house rules, ~ and relative paths, passthrough and keep"
          (is (= {:mode :hermetic :house-rules [house (str (System/getProperty "user.home") "/rules.md")]
                  :env-passthrough ["HTTPS_PROXY" "CJ_BIN" "XDG_CONFIG_HOME" "XDG_DATA_HOME" "CJ_HOME"] :keep #{:cwd}}
                 (ctx {:context {:house-rules ["house-rules.md" "~/rules.md"] :project-instructions false
                                 :env-passthrough ["HTTPS_PROXY" "CJ_BIN"] :keep #{:cwd}}}))))
        (testing "cj's variables reach the turn"
          (is (= ["CJ_BIN" "XDG_CONFIG_HOME"]
                 (filterv #{"CJ_BIN" "XDG_CONFIG_HOME"}
                          (clajent.internal.hermetic/env-names {"CJ_BIN" "/bin/cj" "XDG_CONFIG_HOME" "/c" "OTHER" "x"}
                                                               :claude (:env-passthrough (ctx {})))))))
        (testing "--user-settings keeps the user's settings"
          (is (= #{:user-settings} (:keep (ctx {:context {:project-instructions false}} {:user-settings true})))))
        (testing "--ambient or :mode :ambient"
          (is (= {:mode :ambient} (ctx {} {:ambient true})))
          (is (= {:mode :ambient} (ctx {:context {:mode :ambient}}))))
        (testing "malformed settings are :invalid-config"
          (doseq [bad [{:context []} {:context {:mode :open}} {:context {:house-rules "x"}}
                       {:context {:keep #{:user-settings}}} {:context {:project-instructions "yes"}}
                       {:context {:extra 1}}]]
            (is (= :invalid-config (:kind (error-data #(ctx bad)))) (pr-str bad))))))))

(deftest project-instruction-files-are-found-once
  (with-directory
    (fn [dir]
      (let [agents (write! dir "AGENTS.md" "a")
            nested (write! dir ".claude/CLAUDE.md" "c")]
        (clojure.java.shell/sh "git" "init" "-q" :dir (str dir))
        (write! dir "sub/x" "")
        (is (= [agents nested] (config/project-instruction-files (str dir "/sub"))))
        (testing "a CLAUDE.md that links to AGENTS.md is the same file"
          (java.nio.file.Files/createSymbolicLink (.toPath (io/file dir "CLAUDE.md")) (.toPath (io/file agents))
                                                  (make-array java.nio.file.attribute.FileAttribute 0))
          (is (= [agents nested] (config/project-instruction-files (str dir)))))
        (testing "rules files are given; a file that only imports given files is not"
          (let [b (write! dir ".claude/rules/b.md" "b")
                a (write! dir ".claude/rules/topic/a.md" "a")
                _ (write! dir ".claude/rules/notes.txt" "not markdown")
                sub-claude (write! dir "sub/CLAUDE.md" "```\nexample\n```\n@../AGENTS.md\n")
                sub-agents (write! dir "sub/AGENTS.md" "s")]
            (is (= [agents nested b a sub-agents] (config/project-instruction-files (str dir "/sub"))))
            (spit sub-claude "@../AGENTS.md\nAlso this.\n")
            (is (= [agents nested b a sub-agents sub-claude] (config/project-instruction-files (str dir "/sub")))
                "a file with its own text is given")
            (spit sub-claude "@../README.md\n")
            (write! dir "README.md" "r")
            (is (= [agents nested b a sub-agents sub-claude] (config/project-instruction-files (str dir "/sub")))
                "a file that imports a file not given is given")
            (testing "every directory from the root down to cwd, as Claude and Codex read them"
              (let [mid-agents (write! dir "sub/mid/AGENTS.md" "m")
                    deep-claude (write! dir "sub/mid/deep/CLAUDE.md" "d")]
                (is (= [agents nested b a sub-agents sub-claude mid-agents deep-claude]
                       (config/project-instruction-files (str dir "/sub/mid/deep"))))))))))))

(deftest project-instruction-files-stay-in-the-repository
  (with-directory
    (fn [dir]
      (let [repo (str dir "/repo")
            outside (write! dir "home/.aws/credentials" "secret")
            agents (write! repo "AGENTS.md" "a")
            link! #(java.nio.file.Files/createSymbolicLink (.toPath (io/file repo %)) (.toPath (io/file outside))
                                                           (make-array java.nio.file.attribute.FileAttribute 0))]
        (clojure.java.shell/sh "git" "init" "-q" :dir repo)
        (io/make-parents (io/file repo ".claude/rules/x.md"))
        (link! "CLAUDE.md")
        (link! ".claude/rules/x.md")
        (is (= [agents] (config/project-instruction-files repo))
            "links to files outside the repository, which a checked-out branch can add, are left out")
        (testing "links to directories under .claude/rules are not walked, wherever they point"
          (let [rule (write! repo ".claude/rules/real.md" "r")
                dir-link! #(java.nio.file.Files/createSymbolicLink (.toPath (io/file repo ".claude/rules" %1))
                                                                   (.toPath (io/file %2))
                                                                   (make-array java.nio.file.attribute.FileAttribute 0))]
            (write! dir "shared/shared.md" "outside")
            (write! repo "docs/guide.md" "inside")
            (dir-link! "elsewhere" (str dir "/shared"))
            (dir-link! "inside" (str repo "/docs"))
            (is (= [agents rule] (config/project-instruction-files repo)))))
        (testing "a CLAUDE.md too large to read whole is given, not checked for imports"
          (let [big (write! repo "sub/CLAUDE.md" (str "@../AGENTS.md\n" (String. (char-array (inc clajent.internal.hermetic/max-text-bytes) \space))))]
            (is (some #{big} (config/project-instruction-files (str repo "/sub"))))))))))

(deftest isolation-by-mode
  (with-directory
    (fn [dir]
      (let [agents (write! dir "AGENTS.md" "a")]
        (is (= {:provider-options {} :instructions [agents]}
               (config/isolation :claude dir {:mode :hermetic :instructions [agents]} false)))
        (is (= {:provider-options {:setting-sources ["project" "local"] :append-system-prompt-file agents}
                :instructions [agents]}
               (config/isolation :claude dir {:mode :ambient} false)))
        (is (= {:provider-options {:ignore-user-config true} :instructions []}
               (config/isolation :codex dir {:mode :ambient} false)))))))

(deftest doctor-reports-unusable-context
  (with-directory
    (fn [dir]
      (write! dir "user/cj.edn" "{:context {:house-rules [\"missing.md\"]}}")
      (with-redefs [skills/config-dir (constantly (io/file dir "user"))
                    config/path-env (constantly "")]
        (is (some #(str/includes? % "missing.md") (:problems (config/doctor (str dir))))))
      (write! dir "user/cj.edn" "{:context {:mode :open}}")
      (with-redefs [skills/config-dir (constantly (io/file dir "user"))
                    config/path-env (constantly "")]
        (is (some #(str/includes? % ":mode") (:problems (config/doctor (str dir)))))))))

(deftest receipt-settings
  (is (= {:file false :stderr true :keep-days 7} (config/receipt-settings {})) "the defaults")
  (is (= {:file true :stderr true :keep-days 3} (config/receipt-settings {:receipts {:file true :keep-days 3}}))
      "over the defaults")
  (doseq [[receipts k] [[true [:receipts]]
                        [nil [:receipts]]
                        [{:files true} [:receipts]]
                        [{:file true :keep-day 3} [:receipts]]
                        [{:file "yes"} [:receipts :file]]
                        [{:file nil} [:receipts :file]]
                        [{:stderr 0} [:receipts :stderr]]
                        [{:stderr nil} [:receipts :stderr]]
                        [{:keep-days nil} [:receipts :keep-days]]
                        [{:keep-days 0} [:receipts :keep-days]]
                        [{:keep-days -1} [:receipts :keep-days]]
                        [{:keep-days 1.5} [:receipts :keep-days]]
                        [{:keep-days "7"} [:receipts :keep-days]]]]
    (is (= {:kind :invalid-config :key k}
           (select-keys (error-data #(config/receipt-settings {:receipts receipts})) [:kind :key]))
        (pr-str receipts)))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo
                        #"^:receipts has unknown keys \"x\", :files; it takes :file, :keep-days, :stderr$"
                        (config/receipt-settings {:receipts {:files true "x" 1}}))
      "an unknown key is named, not taken as a setting it misspells")
  (is (= [] (config/receipt-problems {:receipts {:file true}})))
  (is (= [":receipts :keep-days must be a positive whole number of days, got nil"]
         (config/receipt-problems {:receipts {:keep-days nil}}))))

(deftest doctor-reports-unusable-receipts
  (with-directory
    (fn [dir]
      (with-redefs [skills/config-dir (constantly (io/file dir "user"))
                    config/path-env (constantly "")]
        (let [problems #(filter (fn [p] (str/starts-with? p ":receipts")) (:problems (config/doctor (str dir))))]
          (write! dir "user/cj.edn" "{:receipts {:keep-days 0}}")
          (is (= [":receipts :keep-days must be a positive whole number of days, got 0"] (problems))
              "a setting that fails every cj run")
          (write! dir "user/cj.edn" "{:receipts {:file true}}")
          (is (= [] (problems)))
          (write! dir ".cj/cj.edn" "{:receipts {:files true}}")
          (is (= [":receipts has unknown keys :files; it takes :file, :keep-days, :stderr"] (problems))
              "a project's .cj/cj.edn too"))))))
