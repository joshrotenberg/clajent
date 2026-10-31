(ns clajent.capabilities-test
  "clajent.cli.turn/capability-table: what each capability set a recipe
  declares grants each provider, and the built-in recipes that take their
  turns' options from it."
  (:require [clajent.cli.init :as init]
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

(deftest capability-options-override-the-recipes-own
  (let [options (turn/capability-options #{} {:claude {:max-turns 3 :tools ["Bash"] :strict-mcp-config false}
                                              :codex {:ephemeral true :sandbox "danger-full-access"}})]
    (is (= {:tools [] :permission-mode "dontAsk" :strict-mcp-config true :max-turns 3} (:claude options)))
    (is (= "read-only" (get-in options [:codex :sandbox])))
    (is (true? (get-in options [:codex :ephemeral])))
    (is (= turn/providers (set (keys options))))))

(deftest the-edit-turn-takes-its-options-from-the-table
  (is (= (assoc (get-in turn/capability-table [#{:edit} :claude]) :max-turns 200) (turn/provider-options :claude)))
  (is (= (get-in turn/capability-table [#{:edit} :codex]) (turn/provider-options :codex)))
  (is (= :invalid-input (:kind (error-data #(turn/check-provider! :maki))))))

(def ^:private built-ins
  "Each built-in recipe and the capabilities it declares."
  {"ask" #{:read} "triage" #{:read} "summarize" #{:read} "plan-issue" #{:read} "review-pr" #{:read}
   "plan-issues" #{:read} "extract" #{} "recall" #{} "research" #{:web}
   "work-issue" #{:edit} "work-issues" #{:edit} "address-review" #{:edit} "prepare-issue" #{:edit}})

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
      (is (= granted (select-keys ((v 'provider-options) p) (keys granted))) (str n " " p)))
    (when-not (= "research" n)
      (is (= [:deny-writes] (v 'turn-handlers)) n)))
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
      (testing "cj doc names the set"
        (is (str/includes? (recipes/recipe-doc (entry dir "greet")) "Capabilities: #{:read}"))
        (is (not (str/includes? (recipes/recipe-doc (entry dir "plain")) "Capabilities"))))
      (testing "cj doctor maps each recipe that declares a set to it, without loading it"
        (let [found (with-redefs [skills/config-dir (constantly (io/file dir "no-user"))]
                      (init/recipe-capabilities (skills/discover dir :recipes)))]
          (is (= #{:read} (found "greet")))
          (is (not (contains? found "plain")))
          (is (nil? (find-ns 'cj.project.greet)))
          (doseq [[n caps] built-ins]
            (is (= caps (found n)) n)))))))
