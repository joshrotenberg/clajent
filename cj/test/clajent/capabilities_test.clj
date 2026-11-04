(ns clajent.capabilities-test
  "clajent.cli.turn/capability-table: what each capability set a recipe
  declares grants each provider, the grant cj run makes of a recipe's
  :cj/capabilities, and the built-in recipes that take their turns' options
  from the table."
  (:require [clajent.cli-support :refer [recipe! recipe-entry]]
            [clajent.cli.config :as config]
            [clajent.cli.init :as init]
            [clajent.cli.recipes :as recipes]
            [clajent.cli.skills :as skills]
            [clajent.cli.turn :as turn]
            [clajent.tools-test-support :refer [with-directory write! error-data]]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(def ^:private no-shell ["shell_tool" "apps" "multi_agent" "view_image"])

(deftest every-set-grants-every-provider
  (is (= #{#{} #{:read} #{:web} #{:read :web} #{:edit}} (set (keys turn/capability-table))))
  (doseq [[caps grant] turn/capability-table]
    (is (= (conj turn/providers :handlers) (set (keys grant))) (pr-str caps))))

(deftest claude-options-per-capability
  (let [claude #(get-in turn/capability-table [% :claude])]
    (testing "no tools"
      (is (= {:tools [] :permission-mode "dontAsk" :strict-mcp-config true} (claude #{}))))
    (testing "read: the read-only tools, which dontAsk allows without listing them"
      (is (= {:tools ["Read" "Grep" "Glob"] :permission-mode "dontAsk" :strict-mcp-config true} (claude #{:read}))))
    (testing "web: the web tools, allowed as well as listed, since they ask for permission"
      (is (= {:tools ["WebSearch" "WebFetch"] :allowed-tools ["WebSearch" "WebFetch"]
              :permission-mode "dontAsk" :strict-mcp-config true}
             (claude #{:web}))))
    (testing "read and web"
      (is (= {:tools ["Read" "Grep" "Glob" "WebSearch" "WebFetch"] :allowed-tools ["WebSearch" "WebFetch"]
              :permission-mode "dontAsk" :strict-mcp-config true}
             (claude #{:read :web}))))
    (testing "edit: every tool, edits accepted and Bash allowed"
      (is (= {:permission-mode "acceptEdits" :allowed-tools ["Bash"]} (claude #{:edit}))))))

(deftest codex-options-per-capability
  (let [codex #(get-in turn/capability-table [% :codex])
        read-only {:sandbox "read-only" :approval-policy "never" :skip-git-repo-check true}]
    (testing "no tools: the shell, connectors, sub-agents, image viewing and web search off"
      (is (= (assoc read-only :web-search "disabled" :disabled-features no-shell) (codex #{}))))
    (testing "read: the shell and image viewing stay on to read files"
      (is (= (assoc read-only :web-search "disabled" :disabled-features ["apps" "multi_agent"]) (codex #{:read}))))
    (testing "web: live web search, no shell"
      (is (= (assoc read-only :web-search "live" :disabled-features no-shell) (codex #{:web}))))
    (testing "read and web"
      (is (= (assoc read-only :web-search "live" :disabled-features ["apps" "multi_agent"]) (codex #{:read :web}))))
    (testing "edit: the workspace-write sandbox"
      (is (= {:sandbox "workspace-write" :approval-policy "never"} (codex #{:edit}))))))

(deftest handlers-per-capability
  (doseq [caps [#{} #{:read} #{:web} #{:read :web}]]
    (is (= [:deny-writes] (turn/capability-handlers caps)) (pr-str caps)))
  (is (= [] (turn/capability-handlers #{:edit}))))

(deftest unknown-sets-are-invalid-recipes
  (doseq [caps [nil [:read] #{:write} #{:edit :read} :read]]
    (let [e (error-data #(turn/check-capabilities! caps))]
      (is (= :invalid-recipe (:kind e)) (pr-str caps))
      (is (= caps (:capabilities e)))))
  (is (= :invalid-recipe (:kind (error-data #(turn/capability-options #{:shell} {})))))
  (is (= :invalid-recipe (:kind (error-data #(turn/capability-handlers #{:shell})))))
  (testing "a recipe namespace that declares none fails as it loads"
    (is (= :invalid-recipe (:kind (error-data #(turn/declared-capabilities (create-ns 'clajent.capabilities-test.none)))))))
  (is (= #{:web} (turn/declared-capabilities (doto (create-ns 'clajent.capabilities-test.web)
                                               (alter-meta! assoc :cj/capabilities #{:web}))))))

(deftest capability-options-take-only-tuning-from-the-recipe
  (let [options (turn/capability-options #{} {:claude {:max-turns 3 :no-session-persistence true}
                                              :codex {:ephemeral true :reasoning-effort "low"}})]
    (is (= {:tools [] :permission-mode "dontAsk" :strict-mcp-config true :max-turns 3 :no-session-persistence true}
           (:claude options)))
    (is (= (assoc (get-in turn/capability-table [#{} :codex]) :ephemeral true :reasoning-effort "low") (:codex options)))
    (is (= turn/providers (set (keys options)))))
  (testing "options that would change what the set grants are refused, not merged or overridden"
    (doseq [[more provider ks] [[{:claude {:tools ["Bash"] :strict-mcp-config false}} :claude [:strict-mcp-config :tools]]
                                [{:claude {:mcp-config ["extra.json"] :allowed-tools ["mcp__extra__*"]}}
                                 :claude [:allowed-tools :mcp-config]]
                                [{:claude {:max-turns 3 :settings {"permissions" {"allow" ["Bash"]}}}} :claude [:settings]]
                                [{:codex {:sandbox "danger-full-access"}} :codex [:sandbox]]
                                [{:codex {:web-search "live" :config-overrides ["x=1"]}} :codex [:config-overrides :web-search]]]]
      (is (= {:kind :invalid-recipe :provider provider :keys ks}
             (select-keys (error-data #(turn/capability-options #{} more)) [:kind :provider :keys]))
          (pr-str more)))))

(deftest codex-features-a-recipe-disables-stay-disabled
  (is (= ["apps" "multi_agent" "view_image"]
         (get-in (turn/capability-options #{:read} {:codex {:disabled-features ["view_image"]}}) [:codex :disabled-features])))
  (is (= no-shell (get-in (turn/capability-options #{} {:codex {:disabled-features ["apps" "shell_tool"]}})
                          [:codex :disabled-features]))
      "once each")
  (is (= ["plugins"] (get-in (turn/capability-options #{:edit} {:codex {:disabled-features ["plugins"]}})
                             [:codex :disabled-features]))
      "a set that disables none keeps the recipe's"))

(deftest merge-options-keeps-every-disabled-feature
  (let [granted (:codex (turn/capability-options #{:read} {}))]
    (testing "the fragment's features, which merge alone would replace with the set's"
      (is (= ["apps" "multi_agent"] (:disabled-features (merge {:disabled-features ["shell_tool" "view_image"]} granted))))
      (is (= (assoc granted :disabled-features ["shell_tool" "view_image" "apps" "multi_agent"] :reasoning-effort "low")
             (turn/merge-options {:disabled-features ["shell_tool" "view_image"] :reasoning-effort "low"} granted nil {}))))
    (testing "once each, in the order first named"
      (is (= ["apps" "memories" "multi_agent"]
             (:disabled-features (turn/merge-options {:disabled-features ["apps" "memories"]} granted)))))
    (testing "later maps win for every other key, as with merge"
      (is (= "workspace-write" (:sandbox (turn/merge-options granted {:sandbox "workspace-write"})))))
    (testing "options that disable nothing get no :disabled-features"
      (is (= {:max-turns 3} (turn/merge-options {:max-turns 2} nil {:max-turns 3}))))))

(deftest declarations-are-literal-sets-of-known-capabilities
  (doseq [caps [#{} #{:read} #{:web :edit} #{:read :web :edit}]]
    (is (= caps (recipes/declared {:cj/capabilities caps} "r.clj")) (pr-str caps)))
  (is (nil? (recipes/declared {} "r.clj")) "a recipe may declare none")
  (doseq [caps [nil [:read] #{:unknown} '(set [:read]) :read]]
    (is (= {:kind :invalid-recipe :path "r.clj"} (select-keys (error-data #(recipes/declared {:cj/capabilities caps} "r.clj"))
                                                              [:kind :path]))
        (pr-str caps))))

(deftest grants-cover-subsets
  (testing "without a grant every set is allowed"
    (doseq [caps (keys turn/capability-table)]
      (is (= caps (recipes/check-granted! caps)))))
  (binding [recipes/*granted* #{:read}]
    (is (= [:deny-writes] (turn/capability-handlers #{})))
    (is (= [:deny-writes] (turn/capability-handlers #{:read})))
    (doseq [caps [#{:web} #{:edit} #{:read :web}]]
      (is (= {:kind :capability-denied :requested caps :granted #{:read}}
             (error-data #(turn/capability-options caps {})))
          (pr-str caps))))
  (binding [recipes/*granted* #{:read :edit}]
    (is (= [:deny-writes] (turn/capability-handlers #{:read})))
    (is (= [] (turn/capability-handlers #{:edit})))))

(defn- capability-recipe
  "The source of recipe cj.project.cap-NAME, which declares decl (source
  text, or none when nil), runs top at load and returns body from -main."
  [n decl top body]
  (str "(ns cj.project.cap-" n " \"Fixture.\"" (when decl (str " {:cj/capabilities " decl "}")) "\n"
       "  (:require [clajent.cli.turn :as turn] [clajent.run :as run] [clajent.task :as task]))\n"
       top "\n"
       "(defn -main [& _] " body ")\n"))

(deftest cj-run-grants-the-declared-capabilities
  (with-directory
    (fn [dir]
      (let [run (fn [n decl body & [top]]
                  (recipe! dir n (capability-recipe n decl top body))
                  (try (recipes/run-recipe (recipe-entry dir n) [])
                       ;; The JVM's load-file wraps what loading throws in a CompilerException.
                       (catch Exception e
                         (select-keys (some #(when (:kind (ex-data %)) (ex-data %)) (take-while some? (iterate ex-cause e)))
                                      [:kind :requested :granted]))))]
        (testing "a turn within the declaration gets its options"
          (is (= turn/providers (set (keys (run "reads" "#{:read}" "(turn/capability-options #{:read} {})"))))))
        (testing "a turn outside it is denied"
          (is (= {:kind :capability-denied :requested #{:edit} :granted #{:read}}
                 (run "escalates" "#{:read}" "(turn/capability-options #{:edit} {})")))
          (is (= {:kind :capability-denied :requested #{:web} :granted #{:read}}
                 (run "searches" "#{:read}" "(turn/capability-handlers #{:web})"))))
        (testing "run-turn! is denied before it runs anything"
          (is (= {:kind :capability-denied :requested #{:edit} :granted #{:read}}
                 (run "edits" "#{:read}" "(turn/run-turn! \"/nonexistent\" {:prompt \"x\"} {})"))))
        (testing "options built as the recipe loads are checked too"
          (is (= {:kind :capability-denied :requested #{:read} :granted #{}}
                 (run "loads" "#{}" ":ok" "(def options (turn/capability-options #{:read} {}))"))))
        (testing "task/map! workers run under the grant"
          (is (= [:granted :capability-denied :granted]
                 (run "workers" "#{:read}"
                      (str "(:value (run/run! {:name \"caps\"}"
                           " (fn [ctx] (task/map! ctx {:concurrency 2}"
                           " (fn [_ caps] (try (turn/capability-handlers caps) :granted"
                           " (catch clojure.lang.ExceptionInfo e (:kind (ex-data e)))))"
                           " [#{:read} #{:edit} #{}]))))")))))
        (testing "a recipe that declares none is not checked, and the grant ends with the run"
          (is (= [] (run "undeclared" nil "(turn/capability-handlers #{:edit})")))
          (is (nil? recipes/*granted*)))))))

(deftest built-ins-load-outside-the-grant
  (with-directory
    (fn [dir]
      (let [root (io/file dir "install")
            suffix (str (System/nanoTime))
            lib (symbol (str "cj.recipes.cj-test-reader-" suffix))]
        (write! (.getPath root) (str "recipes/cj-test-reader-" suffix ".clj")
                (str "(ns " lib " {:cj/capabilities #{:read}} (:require [clajent.cli.turn :as turn]))\n"
                     "(def options (turn/capability-options #{:read} {}))\n"
                     "(defn turn! [] (turn/capability-handlers #{:read}))\n"))
        (recipe! dir "uses-reader" (str "(ns cj.project.uses-reader \"U.\" {:cj/capabilities #{:edit}}"
                                        " (:require [" lib " :as reader]))\n"
                                        "(defn -main [& _] (reader/turn!))\n"))
        (with-redefs [skills/source-root (constantly root)]
          (is (= {:kind :capability-denied :requested #{:read} :granted #{:edit}}
                 (select-keys (error-data #(recipes/run-recipe (recipe-entry dir "uses-reader") [])) [:kind :requested :granted]))
              "the built-in loads, and its turn is checked when it runs")
          (is (some? (find-ns lib))))))))

(deftest cj-run-refuses-an-invalid-declaration-before-loading
  (with-directory
    (fn [dir]
      (let [marker (io/file dir "loaded")]
        (doseq [[n decl] [["vector" "[:read]"] ["unknown" "#{:unknown}"] ["computed" "(set [:read])"] ["none" "nil"]]]
          (recipe! dir n (str "(ns cj.project.bad-" n " \"Bad.\" {:cj/capabilities " decl "})\n"
                              "(spit " (pr-str (.getPath marker)) " \"loaded\")\n"
                              "(defn -main [& _] (spit " (pr-str (.getPath marker)) " \"ran\"))\n"))
          (is (= :invalid-recipe (:kind (error-data #(recipes/recipe-main (recipe-entry dir n) [])))) n)
          (is (= :invalid-recipe (:kind (error-data #(recipes/run-recipe (recipe-entry dir n) [])))) n)
          (is (not (.exists marker)) n))))))

(deftest the-edit-turn-takes-its-options-from-the-table
  (is (= (assoc (get-in turn/capability-table [#{:edit} :claude]) :max-turns 200) (turn/provider-options :claude)))
  (is (= (get-in turn/capability-table [#{:edit} :codex]) (turn/provider-options :codex)))
  (is (= :invalid-input (:kind (error-data #(turn/check-provider! :maki))))))

(def ^:private built-ins
  "Each built-in recipe and the capabilities it declares."
  {"ask" #{:read} "triage" #{:read} "summarize" #{:read} "plan-issue" #{:read} "review-pr" #{:read}
   "plan-issues" #{:read} "extract" #{} "recall" #{} "research" #{:web}
   "prepare-issue" #{:read} "work-issue" #{:edit} "work-issues" #{:edit} "address-review" #{:edit}
   "ship" #{:read :edit}})

(defn- recipe-file [n] (io/file (skills/source-root) "recipes" (str n ".clj")))

(deftest built-in-recipes-declare-capabilities
  (doseq [[n caps] built-ins]
    (is (= caps (:cj/capabilities (skills/ns-attrs (skills/ns-form (recipe-file n))))) n)))

(deftest read-only-recipes-take-their-options-from-the-table
  (doseq [n ["ask" "triage" "summarize" "plan-issue" "review-pr" "extract" "recall" "research"]
          :let [_ (recipes/load-recipe! (.getPath (recipe-file n)))
                ns-sym (symbol (str "cj.recipes." n))
                v #(deref (ns-resolve ns-sym %))
                caps (v 'capabilities)]]
    (is (= (built-ins n) caps) n)
    (doseq [p turn/providers
            :let [granted (get-in turn/capability-table [caps p])]]
      (is (= granted (select-keys ((v 'provider-options) p) (keys granted))) (str n " " p))))
  (is (= [:deny-writes] @(ns-resolve 'cj.recipes.review-pr 'turn-handlers)) "kept for recipes that wrap review-pr")
  (testing "the planning turn prepare-issue and plan-issues run is checked as it runs"
    (with-redefs [config/user-file (constantly (io/file "/nonexistent/cj.edn"))
                  clajent.core/run! (fn [& _] (throw (ex-info "started" {:kind :started})))]
      (binding [recipes/*granted* #{:edit}]
        (is (= :capability-denied
               (:kind (error-data #((ns-resolve 'cj.recipes.plan-issue 'read-only-turn!)
                                    (System/getProperty "user.dir") "Plan." nil {:fragment {:provider :claude}}))))))))
  (testing "research's planning and synthesis turns have no tools"
    (let [v #(deref (ns-resolve 'cj.recipes.research %))]
      (is (= #{} (v 'no-tool-capabilities)))
      (doseq [p turn/providers
              :let [granted (get-in turn/capability-table [#{} p])]]
        (is (= granted (select-keys ((v 'no-tool-options) p) (keys granted))) (str p))))))

(defn- entry [dir n]
  (with-redefs [skills/config-dir (constantly (io/file dir "no-user"))]
    (skills/find-entry (skills/discover dir :recipes) n)))

(def ^:private greet
  (str "(ns cj.project.greet \"Greet.\" {:cj/capabilities #{:read} :cj/examples [\"cj run greet\"]})\n"
       "(defn -main [& _] :hi)\n"))

(deftest doc-and-doctor-show-capabilities
  (with-directory
    (fn [dir]
      (write! dir ".cj/recipes/greet.clj" greet)
      (write! dir ".cj/recipes/plain.clj" "(ns cj.project.plain \"Plain.\")\n(defn -main [& _] :ok)\n")
      (doseq [[n decl] [["vector" "[:read]"] ["unknown" "#{:unknown}"] ["computed" "(set [:read])"]]]
        (write! dir (str ".cj/recipes/" n ".clj") (str "(ns cj.project." n " \"Bad.\" {:cj/capabilities " decl "})\n")))
      (testing "cj doc names the set, and refuses one cj run would refuse"
        (is (str/includes? (recipes/recipe-doc (entry dir "greet")) "Capabilities: #{:read}"))
        (is (not (str/includes? (recipes/recipe-doc (entry dir "plain")) "Capabilities")))
        (is (= :invalid-recipe (:kind (error-data #(recipes/recipe-doc (entry dir "vector")))))))
      (testing "cj doctor maps each recipe that declares a set to it, without loading it"
        (let [{found :capabilities :keys [warnings]}
              (with-redefs [skills/config-dir (constantly (io/file dir "no-user"))]
                (init/recipe-capabilities (skills/discover dir :recipes)))]
          (is (= #{:read} (found "greet")))
          (is (not (contains? found "plain")))
          (is (nil? (find-ns 'cj.project.greet)))
          (doseq [[n caps] built-ins]
            (is (= caps (found n)) n))
          (testing "and warns about each invalid declaration instead of listing it"
            (is (not-any? #(contains? found %) ["vector" "unknown" "computed"]))
            (is (= #{"vector" "unknown" "computed"} (set (map :recipe warnings))))
            (doseq [w warnings]
              (is (= :invalid-capabilities (:kind w)))
              (is (str/ends-with? (:path w) (str (:recipe w) ".clj")))
              (is (str/includes? (:message w) ":cj/capabilities must be a set of :edit :read :web")))))))))
