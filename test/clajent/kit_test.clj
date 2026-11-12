(ns clajent.kit-test
  "The kit in kit/: its recipes and profiles agree, and every prompt renders."
  (:require [babashka.fs]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [clajent.mcp]
            [clajent.mcp.profiles :as profiles]
            [clajent.mcp.recipe :as recipe]))

(def tasks (:tasks (edn/read-string (slurp "kit/bb.edn"))))
(def recipes (into {} (for [[k v] tasks :when (and (map? v) (:agent/recipe v))] [k v])))
(def agents (profiles/parse (slurp "kit/agents.edn")))

(defn- calls
  "Each way recipe r can be called: [label args], one per target (with its
  :with arguments) and one with none, each with every required argument."
  [r]
  (let [required (into {} (for [[k {:keys [require]}] (:args r) :when require] [k "x"]))]
    (concat
     [["no target" required]]
     (when (contains? (:args r) :paths) [["paths" (assoc required :paths "src/x")]])
          (for [[t {:keys [with]}] (:targets r) :when (not= t :default)]
            [(name t) (into (assoc required t "x") (map (fn [w] [w "x"]) with))]))))

(deftest paths-add-a-starting-point
  (doseq [n '[design explain research implement]]
    (let [r (:agent/recipe (get recipes n))
          prompt #(str/lower-case (:prompt (second (recipe/resolve-call r (merge (select-keys {:goal "g" :question "q" :task "t"} (keys (:args r))) %) "/p"))))]
      (testing (str n)
        (is (str/includes? (prompt {:paths "src/x"}) "start from src/x"))
        (is (not (str/includes? (prompt {}) "start from")))))))

(deftest review-prefers-the-provider-that-is-not-the-host
  (let [form (:task (get tasks '-choose-provider))
        chooser (fn [host] (eval (list 'let ['-host host] form)))]
    (is (= :codex ((chooser :claude) :review [:claude :codex] {})))
    (is (= :claude ((chooser :codex) :review [:claude :codex] {})))
    (testing "nil leaves the pick to the engine"
      (is (nil? ((chooser :claude) :explain [:claude :codex] {})))
      (is (nil? ((chooser nil) :review [:claude :codex] {})) "no host, as in a terminal")
      (is (nil? ((chooser :claude) :review [:claude] {})) "only the host is left"))))

(deftest recipes-and-profiles
  (is (= '#{review design explain research implement} (set (keys recipes))))
  (doseq [[n {:keys [doc depends task] r :agent/recipe}] recipes]
    (testing (str n)
      (is (string? doc))
      (is (contains? agents (:profile r)) "its profile is in agents.edn")
      (is (= '[-run-recipe] depends))
      (is (= '(-run-recipe) task))
      (doseq [[label args] (calls r)]
        (testing label
          (let [[op {:keys [prompt profile]}] (recipe/resolve-call r args "/p")]
            (is (= :spawn op))
            (is (contains? agents (keyword profile)) "its profile is in agents.edn")
            (is (not (str/includes? prompt "{{")) "every placeholder is an argument")
            (is (str/includes? prompt (if (= 'implement n)
                                        "Do not commit, push or switch branches"
                                        "Do not change anything")))))))))

(deftest each-review-target-is-named-on-the-run
  (let [r (:agent/recipe (get recipes 'review))
        target #(second (#'recipe/resolve-call* r % "/p"))]
    (is (= :default (target {})))
    (doseq [t (remove #{:default} (keys (:targets r)))]
      (is (= t (target {t "x"})) (name t)))
    (testing "a follow-up names the target its arguments choose"
      (is (= :pr (target {:pr "7" :session "session-1"}))))))

(deftest review-targets
  (let [r (:agent/recipe (get recipes 'review))
        call #(second (recipe/resolve-call r % "/p"))]
    (is (= "review-pr" (:profile (call {:pr "7"}))))
    (is (str/includes? (:prompt (call {:pr "7" :repo "o/r"})) "gh pr view 7 -R o/r"))
    (is (= "review" (:profile (call {:commit "abc"}))))
    (is (str/includes? (:prompt (call {})) "git diff BASE...HEAD"))
    (is (str/includes? (:prompt (call {:subject "the plan"})) "the plan"))))

(deftest profiles-stay-read-only
  (doseq [[n p] (dissoc agents :implement)
          provider (profiles/candidates p)
          :let [native-options (:native-options (if (profiles/sectioned? p) (get p provider) p))]]
    (testing (str n " on " (name provider))
      (case provider
        :claude (do (is (= "dontAsk" (:permission-mode native-options)))
                    (is (= [] (:setting-sources native-options))))
        :codex (do (is (= "read-only" (:sandbox native-options)))
                   (is (true? (:ignore-user-config native-options))))))))

(deftest review-pr-cannot-write-through-gh-api
  (let [{:keys [allowed-tools]} (:native-options (:review-pr agents))
        prompt (get-in recipes ['review :agent/recipe :targets :pr :prompt])]
    (testing "the profile allows no gh api"
      (is (not-any? #(str/starts-with? % "Bash(gh api") allowed-tools))
      (is (= ["Bash(gh pr view *)" "Bash(gh pr diff *)"] (vec allowed-tools))))
    (testing "a browser gh opens (gh pr view --web, -w, -cw) runs `true`"
      (is (= {"GH_BROWSER" "true" "BROWSER" "true"}
             (get-in agents [:review-pr :native-options :settings "env"]))))
    (testing "the prompt does not send the reviewer to gh api"
      (is (string? prompt))
      (is (not (str/includes? prompt "gh api"))))))

(deftest every-recipe-resolves-on-each-of-its-providers
  (doseq [[n {r :agent/recipe}] recipes
          profile (distinct (cons (:profile r) (keep :profile (vals (:targets r)))))
          provider (profiles/candidates (get agents profile))]
    (testing (str n " " (name profile) " on " (name provider))
      (let [resolved (profiles/resolve-assignment agents profile {:prompt "x"} provider)]
        (is (= provider (:provider resolved)))
        (is (map? (:native-options resolved)))
        (is (not (contains? resolved :claude)))
        (is (not (contains? resolved :codex)))))))

(deftest implement-runs-in-a-worktree
  (let [r (:agent/recipe (get recipes 'implement))
        call #(second (recipe/resolve-call r (merge {:task "add a flag"} %) "/p"))]
    (is (true? (:worktree r)))
    (is (= {} (:worktree (call {}))) "a worktree with the default branch and base")
    (is (= {:branch "agent/flag" :base "main"} (:worktree (call {:branch "agent/flag" :base "main"}))))
    (is (str/includes? (:prompt (call {:check "bb test"})) "Check the change with `bb test`"))
    (is (str/includes? (:prompt (call {})) "Find how the project runs its tests"))))

(deftest implement-writes-only-in-its-worktree
  (let [p (get agents :implement)
        claude (:native-options (:claude p))
        codex (:native-options (:codex p))]
    (is (true? (:worktree p)))
    (is (= ["summary" "checks_passed" "commit_message"] (get-in p [:output-schema "required"])))
    (testing "Claude: no settings loaded, writes scoped to the worktree, commands sandboxed"
      (is (= "dontAsk" (:permission-mode claude)))
      (is (= [] (:setting-sources claude)))
      (is (empty? (filter #{"Edit" "Write"} (:allowed-tools claude))) "Edit and Write only with a path rule")
      (is (some #{"Bash(git commit *)"} (:disallowed-tools claude)))
      (is (= {"enabled" true "autoAllowBashIfSandboxed" true "allowUnsandboxedCommands" false}
             (get-in claude [:settings "sandbox"]))
          "no extra writable paths (the kit adds the JVM's temp directory when it starts), no local binding"))
    (testing "the kit layers the JVM's temp directory over the user's profile, under the project's"
      (let [form (:task (get tasks '-profiles))
            project (str (java.nio.file.Files/createTempDirectory "kit-project" (make-array java.nio.file.attribute.FileAttribute 0)))
            prior (System/getProperty "babashka.config")
            tmp (.getCanonicalPath (java.io.File. (System/getProperty "java.io.tmpdir")))
            layers (try (System/setProperty "babashka.config" (.getCanonicalPath (java.io.File. "kit/bb.edn")))
                        (binding [*ns* *ns*]
                          (eval '(ns clajent.kit-test.profiles (:require [babashka.fs :as fs] [clajent.codex :as codex])))
                          (eval (list 'let ['-project project] form)))
                        (finally (if prior (System/setProperty "babashka.config" prior) (System/clearProperty "babashka.config"))))
            merged (:implement (#'clajent.mcp/profile-map layers))]
        (is (= 2 (count layers)) "no project agents.edn, so the user's file and the temp layer")
        (is (= [tmp] (get-in merged [:claude :native-options :settings "sandbox" "filesystem" "allowWrite"])))
        (is (= (str tmp "/kit-clj-cache") (get-in merged [:claude :native-options :settings "env" "CLJ_CACHE"]))
            "the Clojure CLI's cache is under the temp directory")
        (is (false? (get-in merged [:claude :native-options :settings "sandbox" "allowUnsandboxedCommands"]))
            "the rest of the user's sandbox settings stay")
        (is (= [(str "shell_environment_policy.set={CLJ_CACHE=\"" tmp "/kit-clj-cache\"}")]
               (get-in merged [:codex :native-options :config-overrides]))
            "Codex's commands get the same cache variable")
        (is (nil? (get-in merged [:codex :native-options :settings])) "Codex's sandbox is its own")))
    (testing "Codex: workspace-write, never asking, no user config"
      (is (= "workspace-write" (:sandbox codex)))
      (is (= "never" (:approval-policy codex)))
      (is (true? (:ignore-user-config codex))))))

(deftest read-only-recipes-read-only-the-working-directory
  (doseq [[n options] [[:review (:native-options (:claude (:review agents)))]
                       [:design (:native-options (:claude (:design agents)))]
                       [:explain (:native-options (:claude (:explain agents)))]
                       [:research (:native-options (:research agents))]]
          :let [allowed (set (:allowed-tools options))]]
    (testing (name n)
      (is (empty? (filter allowed ["Read" "Grep" "Glob"])) "no tool reads anywhere")
      (is (every? allowed ["Read(./**)" "Grep(./**)" "Glob(./**)"]))
      (is (= {"enabled" true "autoAllowBashIfSandboxed" false "allowUnsandboxedCommands" false}
             (get-in options [:settings "sandbox"]))
          "commands run in a sandbox with no way out")
      (is (= {"blockReadsOutsideWorkingDirectories" true}
             (get-in options [:settings "permissions"]))
          "the sandbox cannot read outside the working directory")))
  (testing "git diff --no-index compares files outside the repository"
    (doseq [n [:review :design :explain]]
      (is (some #{"Bash(git * --no-index*)"} (:disallowed-tools (:native-options (:claude (get agents n))))) (name n))))
  (testing "research runs on Claude only"
    (is (= :claude (:provider (:research agents))))
    (is (not (contains? (:research agents) :providers)))))
