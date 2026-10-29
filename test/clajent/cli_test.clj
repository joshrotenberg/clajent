(ns clajent.cli-test
  (:require [clajent.cli :as cli]
            [clajent.cli.config :as config]
            [clajent.cli.init :as init]
            [clajent.cli.promote :as promote]
            [clajent.cli.recipes :as recipes]
            [clajent.cli.skills :as skills]
            [clajent.cli.src :as src]
            [clajent.cli.turn :as turn]
            [clajent.core]
            [clajent.gh]
            [clajent.git]
            [clajent.tools-test-support :refer [with-directory write! error-data]]
            [clojure.data.json :as json]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.java.shell :as sh]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- skill! [root skill-name description]
  (write! root (str "skills/" skill-name "/SKILL.md")
          (str "---\nname: " skill-name "\ndescription: " description "\n---\n\n# " skill-name "\n")))

(defn- recipe! [root recipe-name source]
  (write! root (str "recipes/" recipe-name ".clj") source))

(defn- recipe-entry [dir recipe-name]
  (skills/find-entry (skills/winners (skills/all-entries :recipes [[:project (io/file dir)]])) recipe-name))

(deftest parses-frontmatter
  (is (= {:name "x" :description "Does a thing: well"}
         (skills/parse-frontmatter "---\nname: x\ndescription: \"Does a thing: well\"\n---\nbody")))
  (is (= {} (skills/parse-frontmatter "# no frontmatter"))))

(deftest layers-resolve-per-kind
  (with-directory
    (fn [dir]
      (let [roots [[:built-in (io/file dir "built-in")] [:user (io/file dir "user")]
                   [:project (io/file dir "project")] [:missing (io/file dir "missing")]]
            active #(skills/winners (skills/all-entries % roots))]
        (skill! (str dir "/built-in") "shared" "built-in doc")
        (skill! (str dir "/built-in") "only-built-in" "kept")
        (skill! (str dir "/user") "shared" "user doc")
        (recipe! (str dir "/built-in") "shared" "(ns t.shared-a \"Built-in.\")\n(defn -main [& _] :built-in)")
        (recipe! (str dir "/project") "shared" "(ns t.shared-c \"Project.\\nMore detail.\")\n(defn -main [& _] :project)")
        (recipe! (str dir "/project") "no-doc" "(ns t.no-doc)\n(defn -main [& _] 1)")
        (write! (str dir "/project") "recipes/notes.txt" "not a recipe")
        (.mkdirs (io/file dir "project" "skills" "empty"))
        (testing "skills: user beats built-in; a directory without SKILL.md is ignored"
          (is (= [["only-built-in" :built-in "kept"] ["shared" :user "user doc"]]
                 (mapv (juxt :name :layer :description) (active :skills)))))
        (testing "recipes: project beats built-in, independent of skills; description is the first docstring line"
          (is (= [["no-doc" :project nil] ["shared" :project "Project."]]
                 (mapv (juxt :name :layer :description) (active :recipes))))
          (is (= :project (recipes/run-recipe (skills/find-entry (active :recipes) "shared") []))))
        (testing "--all shows shadowed entries"
          (is (= [["shared" :built-in false :project] ["shared" :project true nil]]
                 (->> (skills/with-shadowing (skills/all-entries :recipes roots))
                      (filter #(= "shared" (:name %)))
                      (mapv (juxt :name :layer :active? :shadowed-by))))))
        (is (not-any? #(contains? % :mismatch?) (concat (active :skills) (active :recipes))))))))

(def specs
  [{:name :pr :type :int :positional true :required true :doc "PR number"}
   {:name :provider :type :keyword :default :claude}
   {:name :repo :type :string}
   {:name :dry-run :type :boolean}
   {:name :tag :type :string :positional true}])

(deftest parses-recipe-args
  (testing "types, defaults, positionals and flags"
    (is (= {:pr 42 :provider :claude} (recipes/parse-args specs ["42"])))
    (is (= {:pr 42 :provider :codex :repo "o/r" :dry-run true :tag "x"}
           (recipes/parse-args specs ["42" "--provider" "codex" "x" "--repo=o/r" "--dry-run"])))
    (is (= {:pr 7 :provider :codex} (recipes/parse-args specs ["--pr" "7" "--provider" ":codex"])))
    (is (= {:pr 7 :provider :claude :dry-run false} (recipes/parse-args specs ["7" "--dry-run=false"]))))
  (testing "errors name the argument"
    (doseq [[args argument] [[[] :pr]
                             [["x"] :pr]
                             [["1" "--repo"] :repo]
                             [["1" "--nope"] "--nope"]
                             [["1" "a" "b"] "b"]
                             [["1" "--dry-run=maybe"] :dry-run]
                             [["1" "--provider="] :provider]]]
      (let [data (error-data #(recipes/parse-args specs args))]
        (is (= {:kind :invalid-input :argument argument} (select-keys data [:kind :argument])) (pr-str args)))))
  (testing "an argument given twice is an error"
    (let [specs [{:name :pr :type :int :positional true :required true}
                 {:name :repo :type :string}]]
      (is (= :pr (:argument (error-data #(recipes/parse-args specs ["42" "--pr" "43"])))))
      (is (= :repo (:argument (error-data #(recipes/parse-args specs ["42" "--repo" "a" "--repo=b"])))))
      (is (= :invalid-input (:kind (error-data #(recipes/parse-args specs ["--pr" "43" "42"])))))))
  (testing ":number arguments parse as doubles"
    (let [specs [{:name :budget-usd :type :number}]]
      (is (= {:budget-usd 2.0} (recipes/parse-args specs ["--budget-usd" "2"])))
      (is (= {:budget-usd 0.5} (recipes/parse-args specs ["--budget-usd=.5"])))
      (doseq [bad ["x" "NaN" "Infinity" "1e400" "-1e400" "0x10" ""]]
        (is (= :budget-usd (:argument (error-data #(recipes/parse-args specs ["--budget-usd" bad])))) bad))))
  (testing "a :rest positional collects the remaining positionals"
    (let [specs [{:name :issue :type :int :positional true :required true :rest true}
                 {:name :concurrency :type :int :default 2}]]
      (is (= {:issue [1 2 3] :concurrency 2} (recipes/parse-args specs ["1" "2" "--issue" "3"])))
      (is (= {:issue [4] :concurrency 3} (recipes/parse-args specs ["4" "--concurrency" "3"])))
      (is (= :issue (:argument (error-data #(recipes/parse-args specs ["--concurrency" "3"])))))
      (is (= :issue (:argument (error-data #(recipes/parse-args specs ["1" "x"])))))
      (is (str/includes? (with-out-str (cli/dispatch ["doc" "work-issues"])) "Usage: cj run work-issues ISSUE...")))))

(deftest runs-recipes-by-arity
  (with-directory
    (fn [dir]
      (recipe! dir "raw" "(ns t.raw \"Raw strings.\")\n(defn -main [& args] {:args (vec args)})")
      (recipe! dir "typed" (str "(ns t.typed \"Typed.\" {:cj/args [{:name :n :type :int :positional true :required true}"
                                " {:name :loud :type :boolean}]})\n(defn -main [opts] {:opts opts})"))
      (recipe! dir "unloadable" (str "(ns t.unloadable \"Never loaded on bad args.\" {:cj/args [{:name :n :type :int :required true}]})\n"
                                     "(throw (ex-info \"loaded\" {:kind :loaded}))"))
      (recipe! dir "bad" "(def x 1)")
      (recipe! dir "bad-spec" "(ns t.bad-spec {:cj/args [{:name \"n\"}]})")
      (recipe! dir "no-main" "(ns t.no-main \"Nothing.\")")
      (is (= {:args ["1" "two"]} (recipes/run-recipe (recipe-entry dir "raw") ["1" "two"])))
      (is (= {:opts {:n 3 :loud true}} (recipes/run-recipe (recipe-entry dir "typed") ["3" "--loud"])))
      (is (= {:kind :invalid-input :argument :n :hint "cj doc unloadable"}
             (select-keys (error-data #(recipes/run-recipe (recipe-entry dir "unloadable") [])) [:kind :argument :hint]))
          "arguments are checked before the file is loaded")
      (is (= :invalid-recipe (:kind (error-data #(recipes/run-recipe (recipe-entry dir "bad") [])))))
      (is (= :invalid-recipe (:kind (error-data #(recipes/run-recipe (recipe-entry dir "bad-spec") [])))))
      (is (= :invalid-recipe (:kind (error-data #(recipes/run-recipe (recipe-entry dir "no-main") []))))))))

(deftest documents-a-recipe
  (with-directory
    (fn [dir]
      (recipe! dir "greet" (str "(ns t.greet\n  \"Greet someone.\n\n  Prints nothing else.\"\n"
                                "  {:cj/args [{:name :who :type :string :positional true :required true :doc \"Name\"}\n"
                                "             {:name :times :type :int :default 1 :doc \"Repeats\"}\n"
                                "             {:name :shout :type :boolean}]\n"
                                "   :cj/examples [\"cj run greet ana\"]})\n(defn -main [o] o)"))
      (let [text (recipes/recipe-doc (recipe-entry dir "greet"))]
        (is (str/starts-with? text "greet (project: "))
        (is (str/includes? text "Usage: cj run greet WHO [--times INT] [--shout]"))
        (is (str/includes? text "Greet someone.\n\nPrints nothing else."))
        (is (str/includes? text "  WHO          string   required   Name"))
        (is (str/includes? text "  --times INT  int      default 1  Repeats"))
        (is (str/includes? text "Examples:\n  cj run greet ana"))))))

(deftest documents-library-vars
  (let [ns-text (cli/doc-text (System/getProperty "user.dir") "clajent.git")
        var-text (cli/doc-text (System/getProperty "user.dir") "clajent.git/log")]
    (is (str/starts-with? ns-text "clajent.git\n\nGit as plain data"))
    (is (re-find #"(?m)^  status +Return branch" ns-text))
    (is (str/starts-with? var-text "clajent.git/log\n\n  (log cwd)\n  (log cwd options)\n\nReturn the last :n commits"))
    (is (= :not-found (:kind (error-data #(cli/doc-text "/" "no.such.namespace")))))
    (is (= :not-found (:kind (error-data #(cli/doc-text "/" "clajent.git/no-such-var")))))
    (testing "a namespace that exists but fails to load reports the load error"
      (let [data (error-data #(cli/doc-text "/" "clajent.cli-broken-fixture"))]
        (is (= :load-error (:kind data)))
        (is (= 'clajent.cli-broken-fixture (:namespace data)))))
    (testing "a referred clojure.core var is not documented as the namespace's own"
      (is (= :not-found (:kind (error-data #(cli/doc-text "/" "clajent.git/map"))))))
    (testing "ns.var finds ns/var when no namespace has the dotted name"
      (is (str/starts-with? (cli/doc-text "/" "clajent.claude.query!") "clajent.claude/query!"))
      (is (= :not-found (:kind (error-data #(cli/doc-text "/" "clajent.claude.no-such-var")))))
      (is (str/includes? (try (cli/doc-text "/" "no.such.thing") (catch Exception e (ex-message e)))
                         "no.such.thing")
          "when the fallback also fails, the error names what was asked for"))))

(deftest built-ins-are-present
  (let [root [[:built-in (skills/source-root)]]
        found-skills (skills/winners (skills/all-entries :skills root))
        found-recipes (skills/winners (skills/all-entries :recipes root))]
    (is (= ["cj" "examples" "run"] (mapv :name found-skills)))
    (is (= ["address-review" "plan-issue" "review-pr" "work-issue" "work-issues"] (mapv :name found-recipes)))
    (is (every? :description (concat found-skills found-recipes)))))

(deftest cj-skills-document-the-sandbox-workaround
  (doseq [path ["skills/cj/SKILL.md" "plugin/cj/skills/cj/SKILL.md" "README.md"]]
    (let [text (slurp path)]
      (is (str/includes? text "bb -Djava.io.tmpdir=\"$TMPDIR\" ~/.local/bin/cj doctor") path)
      (is (str/includes? text "ln -s \"$PWD/bin/cj\" ~/.local/bin/cj") path)))
  (doseq [path ["skills/cj/SKILL.md" "plugin/cj/skills/cj/SKILL.md"]]
    (is (str/includes? (slurp path) "## Sandboxed shells") path)))

(deftest checkout-launcher-writes-no-temp-file
  ;; bin/cj works in sandboxes because bb reads bb.edn directly and has no
  ;; :deps to resolve into a temp file.
  (is (str/includes? (slurp "bin/cj") "exec bb --config \"$root/bb.edn\" -m clajent.cli"))
  (is (not (str/includes? (slurp "bin/cj") "$(readlink -f")))
  (is (not (contains? (edn/read-string (slurp "bb.edn")) :deps))))

(deftest evaluates-forms-with-aliases
  (is (= 3 (cli/eval-forms "/tmp" "(def x 1) (+ x 2)")))
  (is (= "a-b" (cli/eval-forms "/tmp" "(str/join \"-\" [\"a\" \"b\"])")))
  (is (fn? (cli/eval-forms "/tmp" "git/status")))
  (testing "cwd is bound to the absolute directory"
    (is (= "/tmp/work" (cli/eval-forms "/tmp/work" "cwd")))
    (is (= (.getAbsolutePath (io/file "rel")) (cli/eval-forms "rel" "cwd")))))

(deftest eval-arity-errors-name-the-function
  (let [e (try (cli/eval-forms "/tmp" "(gh/pr-view 1301)") (catch Exception e e))]
    (is (= "clajent.gh/pr-view takes [pr options], got 1 argument" (ex-message e)))
    (is (= {:kind :invalid-input :hint "cj doc clajent.gh/pr-view"}
           (dissoc (ex-data e) :cause-message)))
    (is (re-find #"^Wrong number of args \(1\)" (:cause-message (ex-data e)))))
  (testing "nested calls and user-defined functions are named"
    (is (= "cj.user/f takes [a b], got 3 arguments"
           (ex-message (try (cli/eval-forms "/tmp" "(defn f [a b] a) (vector (f 1 2 3))")
                            (catch Exception e e))))))
  (testing "macro calls in the form are not named"
    (is (= "cj.user/f takes [a b], got 3 arguments"
           (ex-message (try (cli/eval-forms "/tmp" "(do (defn f [a b] a) (f 1 2 3))")
                            (catch Exception e e))))))
  (testing "the innermost call is named first, as it is evaluated first"
    (is (= "cj.user/g takes [a], got 2 arguments"
           (ex-message (try (cli/eval-forms "/tmp" "(defn f [a] a) (defn g [a] a) (f (g 1 2) 3)")
                            (catch Exception e e))))))
  (testing "of side-by-side calls, the first is named"
    (is (= "cj.user/f takes [a], got 2 arguments"
           (ex-message (try (cli/eval-forms "/tmp" "(defn f [a] a) (defn g [a] a) (do (f 1 2) (g 1 2))")
                            (catch Exception e e))))))
  (testing "arity errors from anonymous functions are unchanged"
    (is (re-find #"^Wrong number of args \(1\)"
                 (ex-message (try (cli/eval-forms "/tmp" "((fn [a b] a) 1)")
                                  (catch Exception e e))))))
  (testing "quoted lists are not calls"
    (is (re-find #"^Wrong number of args \(1\)"
                 (ex-message (try (cli/eval-forms "/tmp" "(do '(gh/pr-view 1) ((fn [a b] a) 1))")
                                  (catch Exception e e))))))
  (testing "arity errors from code called by the form pass through"
    (is (re-find #"^Wrong number of args \(1\)"
                 (ex-message (try (cli/eval-forms "/tmp" "(defn h [] ((fn [a b] a) 1)) (h)")
                                  (catch Exception e e))))))
  (testing "a misfit call in the form that did not run is still named"
    (let [e (try (cli/eval-forms "/tmp" "(do (when false (gh/pr-view 1)) ((fn [a b] a) 1))")
                 (catch Exception e e))]
      (is (= "clajent.gh/pr-view takes [pr options], got 1 argument" (ex-message e)))
      (is (re-find #"^Wrong number of args \(1\)" (:cause-message (ex-data e)))))))

(deftest parses-init-args
  (is (= {:dry-run? true :hosts #{:codex} :dir "/x"}
         (cli/parse-init-args ["--dry-run" "--host" "codex" "--dir" "/x"])))
  (is (= :invalid-input (:kind (error-data #(cli/parse-init-args ["--nope"]))))))

(defn- fake-host!
  "A host CLI that logs its argv and answers the two listing commands from files."
  [dir host-name marketplaces plugins]
  (let [log (str dir "/" host-name ".log")]
    (write! dir (str host-name "-marketplaces.json") marketplaces)
    (write! dir (str host-name "-plugins.json") plugins)
    (doto (io/file (write! dir host-name
                           (str "#!/bin/sh\necho \"$*\" >> '" log "'\n"
                                "case \"$*\" in\n"
                                "  'plugin marketplace list --json') cat '" dir "/" host-name "-marketplaces.json';;\n"
                                "  'plugin list --json') cat '" dir "/" host-name "-plugins.json';;\n"
                                "esac\n")))
      (.setExecutable true))
    {:binary (str dir "/" host-name) :log #(str/split-lines (slurp log))}))

(deftest init-installs-then-updates
  (with-directory
    (fn [dir]
      (let [data (str dir "/data")
            claude (fake-host! dir "claude" "[]" "[]")
            codex (fake-host! dir "codex" "{\"marketplaces\":[]}" "{}")
            opts {:dir data :hosts #{:claude :codex}
                  :binaries {:claude (:binary claude) :codex (:binary codex)}}]
        (testing "dry run writes and runs nothing"
          (is (:dry-run? (init/init! (assoc opts :dry-run? true))))
          (is (not (.exists (io/file data)))))
        (testing "first install adds the marketplace and installs"
          (let [report (init/init! opts)]
            (is (= {:claude :ok :codex :ok} (update-vals (:results report) :status)))
            (is (.isFile (io/file data "cj/skills/cj/SKILL.md")))
            (is (.isFile (io/file data ".cj-install.edn")))
            (is (= ["plugin marketplace list --json"
                    (str "plugin marketplace add " data " --scope user")
                    "plugin list --json"
                    "plugin install cj@cj-local --scope user"]
                   ((:log claude))))
            (is (= ["plugin marketplace list --json"
                    (str "plugin marketplace add " data)
                    "plugin add cj@cj-local"]
                   ((:log codex))))))
        (testing "second install refreshes and updates"
          (spit (str dir "/claude-marketplaces.json") (str "[{\"name\":\"cj-local\",\"path\":\"" data "\"}]"))
          (spit (str dir "/claude-plugins.json") "[{\"id\":\"cj@cj-local\"}]")
          (spit (str dir "/claude.log") "")
          (init/init! (assoc opts :hosts #{:claude}))
          (is (= ["plugin marketplace list --json"
                  "plugin marketplace update cj-local"
                  "plugin list --json"
                  "plugin update cj@cj-local --scope user"]
                 (remove str/blank? ((:log claude))))))
        (testing "a marketplace registered elsewhere is reported, not replaced"
          (spit (str dir "/codex-marketplaces.json") "{\"marketplaces\":[{\"name\":\"cj-local\",\"root\":\"/elsewhere\"}]}")
          (let [result (get-in (init/init! (assoc opts :hosts #{:codex})) [:results :codex])]
            (is (= :failed (:status result)))
            (is (= :host-conflict (get-in result [:data :kind])))))))))

(defn- bbin-launcher [root]
  (str "#!/usr/bin/env bb\n\n; :bbin/start\n;\n; {:coords {:bbin/url \"file://" root "\"}}\n;\n; :bbin/end\n\n"
       "(def script-root " (pr-str root) ")\n"
       "(def tmp-edn (doto (fs/file (fs/temp-dir) (str (gensym \"bbin\")))))\n"))

(defn- bbin-git-launcher [root]
  (str "#!/usr/bin/env bb\n\n; :bbin/start\n;\n"
       "; {:coords {:git/url \"https://github.com/joshrotenberg/clajent.git\", :git/sha \"d0ebda6\"},\n"
       ";  :lib io.github.joshrotenberg/clajent}\n;\n; :bbin/end\n\n"
       "(require '[babashka.process :as process]\n         '[babashka.fs :as fs]\n         '[clojure.string :as str])\n\n"
       "(def script-root " (pr-str root) ")\n"
       "(def script-lib 'io.github.joshrotenberg/clajent)\n"
       "(def script-coords {:git/url \"https://github.com/joshrotenberg/clajent.git\", :git/sha \"d0ebda6\"})\n"
       "(def script-main-opts [\"-m\" \"clajent.cli\"])\n"))

(deftest classifies-bbin-launchers
  (with-directory
    (fn [dir]
      (doseq [root [(str dir "/gitlibs/libs/clajent/d0ebda6")
                    (str dir "/with space")
                    (str dir "/it's")
                    (str dir "/say \"cj\"")]
              [label launcher] [["local" bbin-launcher] ["git" bbin-git-launcher]]]
        (testing (str label " install from " root)
          (.mkdirs (io/file root))
          (write! dir "bin/cj" (launcher root))
          (is (= :bbin (init/launcher-kind (str dir "/bin/cj") root)))
          (is (= :bbin-other-root (init/launcher-kind (str dir "/bin/cj") (str dir "/elsewhere")))))
        (testing (str "launcher-script passes " root "/bb.edn to bb as one argument")
          (let [script (str/replace (init/launcher-script root) "exec bb" "printf '%s\\n'")
                {:keys [out exit]} (sh/sh "bash" "-c" script "cj" "a b")]
            (is (= 0 exit))
            (is (= ["--config" (str root "/bb.edn") "-m" "clajent.cli" "a b"] (str/split-lines out))))
          (write! dir "bin/cj" (init/launcher-script root))
          (is (= :cj (init/launcher-kind (str dir "/bin/cj") root))))))))

(deftest unreadable-launcher-is-reported
  (with-directory
    (fn [dir]
      (let [launcher (io/file dir "bin/cj")]
        (write! dir "bin/cj" "#!/bin/sh\n")
        (.setReadable launcher false false)
        (when-not (.canRead launcher)
          (is (= :failed (:action (:launcher (init/init! {:dir (str dir "/data") :hosts #{} :dry-run? true
                                                          :launcher (str launcher)}))))))
        (.setReadable launcher true false)))))

(deftest init-replaces-bbin-launcher
  (with-directory
    (fn [dir]
      (let [root (str (skills/source-root))
            launcher (str dir "/bin/cj")
            opts {:dir (str dir "/data") :hosts #{} :launcher launcher}]
        (write! dir "bin/cj" (bbin-launcher root))
        (testing "dry run reports the replacement without writing"
          (is (= {:path launcher :source-root root :previous :bbin :action :would-replace}
                 (:launcher (init/init! (assoc opts :dry-run? true)))))
          (is (= (bbin-launcher root) (slurp launcher))))
        (testing "bbin's launcher for this source root is replaced"
          (is (= :replaced (:action (:launcher (init/init! opts)))))
          (is (= (init/launcher-script root) (slurp launcher)))
          (is (str/includes? (slurp launcher) (str "exec bb --config '" root "/bb.edn' -m clajent.cli \"$@\"")))
          (is (.canExecute (io/file launcher)))
          (is (= ["cj"] (vec (.list (io/file dir "bin"))))))
        (testing "an already replaced launcher is kept"
          (is (= {:path launcher :source-root root :kind :cj :action :kept}
                 (:launcher (init/init! opts)))))
        (testing "other launchers are left alone"
          (write! dir "bin/cj" (bbin-launcher "/elsewhere"))
          (is (= :bbin-other-root (:kind (:launcher (init/init! opts)))))
          (is (= (bbin-launcher "/elsewhere") (slurp launcher)))
          (write! dir "bin/cj" "#!/bin/sh\necho mine\n")
          (is (= :other (:kind (:launcher (init/init! opts)))))
          (io/delete-file launcher)
          (write! dir "checkout/bin/cj" (bbin-launcher root))
          (java.nio.file.Files/createSymbolicLink (.toPath (io/file launcher))
                                                  (.toPath (io/file dir "checkout/bin/cj"))
                                                  (make-array java.nio.file.attribute.FileAttribute 0))
          (is (= :symlink (:kind (:launcher (init/init! opts)))))
          (is (= (bbin-launcher root) (slurp launcher))))))))

(deftest init-refuses-unmanaged-directories
  (with-directory
    (fn [dir]
      (write! dir "data/keep.txt" "mine")
      (is (= :unmanaged-dir (:kind (error-data #(init/init! {:dir (str dir "/data") :hosts #{}})))))
      (is (.isFile (io/file dir "data/keep.txt"))))))

(deftest dispatch
  (is (= :unknown-command (:kind (error-data #(cli/dispatch ["no-such-command"])))))
  (is (= "cj run review-pr" (:hint (error-data #(cli/dispatch ["review-pr" "1"])))))
  (is (= :not-found (:kind (error-data #(cli/dispatch ["skills" "no-such-skill"])))))
  (is (= :not-found (:kind (error-data #(cli/dispatch ["run" "cj"]))))
      "a skill is not a recipe")
  (is (= :not-found (:kind (error-data #(cli/dispatch ["skills" "review-pr"]))))
      "a recipe is not a skill")
  (is (= (with-out-str (cli/dispatch ["doc" "review-pr"]))
         (with-out-str (cli/dispatch ["run" "review-pr" "--help"]))))
  (is (str/includes? (with-out-str (cli/dispatch ["doc" "review-pr"])) "Usage: cj run review-pr PR"))
  (is (str/includes? (with-out-str (cli/dispatch ["doc" "clajent.gh/pr-view"])) "(pr-view pr options)"))
  (is (= :invalid-input (:kind (error-data #(cli/dispatch ["doc"])))))
  (is (= :invalid-input (:kind (error-data #(cli/dispatch ["run" "review-pr" "x"])))))
  (is (str/includes? (with-out-str (cli/dispatch ["skills" "cj"])) "# cj"))
  (is (str/includes? (with-out-str (cli/dispatch ["skill" "cj"])) "# cj"))
  (is (str/includes? (with-out-str (cli/dispatch ["run"])) "work-issue"))
  (is (str/includes? (with-out-str (cli/dispatch ["help"])) "Usage:"))
  (is (str/includes? (with-out-str (cli/dispatch ["run" "--help"])) "Usage:"))
  (is (str/includes? (with-out-str (cli/dispatch ["skills" "-h"])) "Usage:"))
  (is (str/includes? (with-out-str (cli/dispatch ["config" "--help"])) "Usage:"))
  (is (= :invalid-input (:kind (error-data #(cli/dispatch ["config" "nope"]))))))

(deftest run-exit-status-follows-the-result
  (with-directory
    (fn [dir]
      (doseq [[recipe-name value] {"failed" {:status :failed} "cancelled" {:status :cancelled}
                                   "timed-out" {:status :timed-out} "not-ok" {:ok? false}
                                   "done" {:status :completed :ok? true} "empty" nil "vector" [:failed]}]
        (recipe! dir recipe-name (str "(ns t.exit-" recipe-name " \"Exit.\")\n(defn -main [& _] " (pr-str value) ")")))
      (recipe! dir "throws" "(ns t.exit-throws \"Exit.\")\n(defn -main [& _] (throw (ex-info \"boom\" {:kind :boom})))")
      (let [main (fn [recipe-name]
                   (let [status (atom nil)
                         err (java.io.StringWriter.)
                         out (with-redefs [skills/discover (fn [_ kind] (skills/winners (skills/all-entries kind [[:project (io/file dir)]])))
                                           cli/exit! (fn [s] (reset! status s))]
                               (binding [*err* err]
                                 (with-out-str (cli/-main "run" recipe-name))))]
                     {:status @status :out out :err (str err)}))]
        (doseq [[recipe-name reported] {"failed" ":status :failed" "cancelled" ":status :cancelled"
                                        "timed-out" ":status :timed-out" "not-ok" ":ok? false"}]
          (let [{:keys [status out err]} (main recipe-name)]
            (is (= 1 status) recipe-name)
            (is (str/includes? out reported) "the result still prints before the failure exit")
            (is (= (str "cj: recipe reported " reported "\n") err) recipe-name)))
        (doseq [recipe-name ["done" "empty" "vector"]]
          (is (= {:status 0 :err ""} (select-keys (main recipe-name) [:status :err])) recipe-name))
        (let [{:keys [status err]} (main "throws")]
          (is (= 1 status))
          (is (str/starts-with? err "cj: boom\n") "an exception reports its message, not a result"))))))

(deftest config-command
  (with-directory
    (fn [dir]
      (write! dir "user/cj/cj.edn" "{:tiers {:fast {:provider :codex}}}")
      (write! dir "work/.cj/cj.edn" "{:recipes {review-pr {:tier :fast}}}")
      (with-redefs [skills/config-dir (constantly (io/file dir "user/cj"))
                    clajent.cli.config/codex-config-file (constantly (io/file dir "no-codex.toml"))
                    init/sign-in-status (constantly {:signed-in? true})]
        (let [work (str dir "/work")]
          (is (= {:tiers {:default {:provider :auto} :fast {:provider :codex}}
                  :recipes {'review-pr {:tier :fast}}}
                 (cli/config-command work [])))
          (is (= {[:tiers :default :provider] :built-in
                  [:tiers :fast :provider] :user
                  [:recipes 'review-pr :tier] :project}
                 (into {} (:origin (cli/config-command work ["--origin"])))))
          (is (= {:path (str dir "/user/cj/cj.edn") :exists? true}
                 (get-in (init/doctor work) [:config :layers :user])))
          (is (not (contains? (:config (init/doctor work)) :hint)))
          (is (= :config-exists (:kind (error-data #(cli/config-command work ["init"])))))))
      (with-redefs [skills/config-dir (constantly (io/file dir "no-user"))
                    init/sign-in-status (constantly {:signed-in? true})]
        (is (str/includes? (get-in (init/doctor (str dir "/work")) [:config :hint]) "cj config init")
            "doctor hints at cj config init without a user config")))))

(deftest init-args-are-checked
  (is (= :invalid-input (:kind (error-data #(cli/parse-init-args ["--host" "vim"])))))
  (is (= :invalid-input (:kind (error-data #(cli/parse-init-args ["--host"])))))
  (is (= :invalid-input (:kind (error-data #(cli/parse-init-args ["--dir"]))))))

(deftest init-checks-before-writing
  (with-directory
    (fn [dir]
      (let [data (str dir "/data")]
        (is (= :missing-host (:kind (error-data #(init/init! {:dir data :hosts #{:claude}
                                                               :binaries {:claude (str dir "/absent")}})))))
        (is (not (.exists (io/file data))))
        (write! dir "plain-file" "keep")
        (is (= :unmanaged-dir (:kind (error-data #(init/init! {:dir (str dir "/plain-file") :hosts #{}})))))
        (is (= "keep" (slurp (io/file dir "plain-file"))))))))

(deftest doctor-reports-state
  (let [report (with-redefs [clajent.cli.config/codex-config-file (constantly (io/file "/nonexistent/codex.toml"))
                             init/sign-in-status (constantly {:signed-in? true})]
                 (init/doctor (System/getProperty "user.dir")))]
    (is (= #{:bb-version :source-root :tools :plugin :skills :recipes :config :src :warnings :auth} (set (keys report))))
    (is (= #{:built-in :user :project} (set (keys (get-in report [:config :layers])))))
    (is (get-in report [:config :layers :built-in :exists?]))
    (is (contains? (:config report) :default-provider))
    (is (= #{:user :project} (set (keys (:src report)))))
    (is (every? #(contains? % :exists?) (vals (:src report))))
    (is (some #{"review-pr"} (:recipes report)))
    (is (some #{"run"} (:skills report)))))

(deftest doctor-reports-provider-sign-in
  (with-directory
    (fn [dir]
      (let [calls (atom [])
            doctor (fn [tools statuses]
                     (with-redefs [clajent.cli.config/codex-config-file (constantly (io/file "/nonexistent/codex.toml"))
                                   init/which (fn [t] (get tools t))
                                   init/sign-in-status (fn [binary args _ _]
                                                         (swap! calls conj (into [binary] args))
                                                         (get statuses binary))]
                       (init/doctor dir)))
            report (doctor {"claude" "/bin/claude" "codex" "/bin/codex"}
                           {"/bin/claude" {:signed-in? false :exit 1} "/bin/codex" {:signed-in? true}})]
        (is (= #{["/bin/claude" "auth" "status"] ["/bin/codex" "login" "status"]} (set @calls))
            "each CLI's own login status command runs from the binary on PATH")
        (is (= {"claude" {:signed-in? false :exit 1 :command "claude auth status" :login "claude auth login"}
                "codex" {:signed-in? true :command "codex login status" :login "codex login"}}
               (:auth report)))
        (is (= [{:kind :provider-not-signed-in :provider "claude" :hint "claude auth login"}]
               (filterv #(= :provider-not-signed-in (:kind %)) (:warnings report))))
        (reset! calls [])
        (let [report (doctor {"codex" "/bin/codex"} {"/bin/codex" {:signed-in? true}})]
          (is (= ["codex"] (keys (:auth report))) "a provider not on PATH is not checked")
          (is (= [["/bin/codex" "login" "status"]] @calls))
          (is (not-any? #(= :provider-not-signed-in (:kind %)) (:warnings report))))
        (let [report (doctor {"codex" "/bin/codex"} {"/bin/codex" {:signed-in? :unknown :error "no exit"}})]
          (is (= :unknown (get-in report [:auth "codex" :signed-in?])))
          (is (= [{:kind :provider-sign-in-unknown :provider "codex" :hint "Run codex login status to check."}]
                 (filterv #(#{:provider-not-signed-in :provider-sign-in-unknown} (:kind %)) (:warnings report)))
              "an undetermined sign-in does not ask the user to log in"))))))

(deftest sign-in-status-follows-the-status-exit
  (with-directory
    (fn [dir]
      (write! dir "status" "#!/bin/sh\nif [ \"$1\" = hang ]; then exec sleep 30; fi\nexit \"$1\"\n")
      (.setExecutable (io/file dir "status") true)
      (let [bin (str dir "/status")]
        (is (= {:signed-in? true} (init/sign-in-status bin ["0"] dir 5000)))
        (is (= {:signed-in? false :exit 1} (init/sign-in-status bin ["1"] dir 5000)))
        (is (= :unknown (:signed-in? (init/sign-in-status (str dir "/absent") ["0"] dir 5000)))
            "a binary that cannot start is unknown, not signed out")
        (let [start (System/nanoTime)
              result (init/sign-in-status bin ["hang"] dir 200)]
          (is (= :unknown (:signed-in? result)) "a status command that does not exit is unknown")
          (is (< (- (System/nanoTime) start) 5000000000) "the wait is bounded"))
        (is (= :invalid-input (:kind (error-data #(init/sign-in-status bin ["0"] (str dir "/absent") 5000))))
            "an invalid cwd is an error, not a sign-in result")))))

(deftest built-in-recipe-helpers
  (load-file (str (skills/source-root) "/recipes/review-pr.clj"))
  (load-file (str (skills/source-root) "/recipes/work-issue.clj"))
  (let [args-of #(:cj/args (skills/ns-attrs (skills/ns-form (io/file (skills/source-root) "recipes" (str % ".clj")))))
        review-args #(recipes/parse-args (args-of "review-pr") %)
        work-args #(recipes/parse-args (args-of "work-issue") %)
        slug (ns-resolve 'cj.recipes.work-issue 'slug)]
    (is (= {:provider :codex :pr 42 :focus "tests"} (review-args ["42" "--provider" "codex" "--focus" "tests"])))
    (is (= {:pr 42} (review-args ["42"])) "the provider comes from the tier unless given")
    (is (= {:pr 42 :add-dir ["/a" "/b"]} (review-args ["42" "--add-dir" "/a" "--add-dir=/b"])) "--add-dir repeats")
    (is (= :invalid-input (:kind (error-data #(review-args ["42" "--provider"])))))
    (is (= {:issue 7 :branch "b"} (work-args ["7" "--branch" "b"])))
    (is (= "fix-the-thing" (slug "Fix: the thing!")))
    (is (= "work" (slug "???")))
    (is (= "feat-add-a-cj-project-skill-that-lists" (slug "feat: add a cj project skill that lists bb tasks as EDN")))
    (is (= (apply str (repeat 40 "a")) (slug (apply str (repeat 50 "a")))))
    (is (not (str/ends-with? (slug (apply str (repeat 10 "abcd "))) "-")))))

(deftest work-issue-prompt-comments
  (load-file (str (skills/source-root) "/recipes/work-issue.clj"))
  (let [prompt (ns-resolve 'cj.recipes.work-issue 'prompt)
        section (ns-resolve 'cj.recipes.work-issue 'comments-section)
        issue {"number" 7 "title" "Fix it" "body" "Do the thing."}
        comment (fn [login at body] {"author" {"login" login} "createdAt" at "body" body})]
    (testing "no comments leaves the body last"
      (doseq [cs [nil []]]
        (let [p (prompt (assoc issue "comments" cs))]
          (is (str/ends-with? p "Issue #7: Fix it\n\nDo the thing."))
          (is (not (str/includes? p "Comments")))
          (is (= {:count 0 :truncated? false :text nil} (section cs))))))
    (testing "several comments appear oldest first with author and date"
      (let [cs [(comment "bob" "2026-02-02T00:00:00Z" "Also update docs.")
                (comment "ann" "2026-01-01T00:00:00Z" "Only the CLI part.")]
            p (prompt (assoc issue "comments" cs))
            ann (str/index-of p "--- ann at 2026-01-01T00:00:00Z\nOnly the CLI part.")
            bob (str/index-of p "--- bob at 2026-02-02T00:00:00Z\nAlso update docs.")]
        (is (str/includes? p "Do the thing.\n\nComments ("))
        (is (str/includes? p "later comments can change or narrow the issue body"))
        (is (and ann bob (< ann bob)))
        (is (= {:count 2 :truncated? false} (select-keys (section cs) [:count :truncated?])))))
    (testing "the cap keeps the newest comments"
      (let [cs (mapv #(comment "u" (format "2026-01-%02dT00:00:00Z" %) (str "body-" % (apply str (repeat 40 "x"))))
                     (range 1 11))
            {:keys [text count truncated?]} (section cs 250)]
        (is (= 10 count))
        (is truncated?)
        (is (= ["8" "9" "10"] (mapv second (re-seq #"body-(\d+)" text))))
        (is (str/includes? text "[7 older comments omitted]"))
        (is (= 50000 @(ns-resolve 'cj.recipes.work-issue 'max-comments)))))
    (testing "a single comment over the cap keeps its end and says so"
      (let [{:keys [text count truncated?]}
            (section [(comment "u" "2026-01-01T00:00:00Z" (str "START" (apply str (repeat 500 "y")) "END"))] 100)]
        (is (= 1 count))
        (is truncated?)
        (is (str/includes? text "--- u at"))
        (is (str/includes? text "[beginning of this comment omitted]"))
        (is (str/ends-with? text "END"))
        (is (not (str/includes? text "START")))
        (is (< (clojure.core/count text) 300))))))

(deftest turn-prompts-name-the-check-recipe-only-when-the-project-has-one
  (load-file (str (skills/source-root) "/recipes/address-review.clj"))
  (load-file (str (skills/source-root) "/recipes/work-issue.clj"))
  (let [check-recipe? turn/check-recipe?
        issue-prompt (ns-resolve 'cj.recipes.work-issue 'prompt)
        review-prompt (ns-resolve 'cj.recipes.address-review 'prompt)
        issue {"number" 7 "title" "Fix it" "body" "Do the thing."}
        view {"title" "Fix it" "headRefName" "issue-1" "baseRefName" "main" "body" "Body."}
        finding [{"severity" "high" "file" "src/a.clj" "line" 1 "summary" "Bug"}]
        diff {:text "" :truncated? false}
        check-src "(ns cj.project.check \"Run the checks.\")\n(defn -main [_] {:ok? true})\n"
        run-checks-once? #(= 1 (clojure.core/count (re-seq #"(?i)run the project's checks" %)))]
    (with-directory
      (fn [dir]
        (with-redefs [skills/config-dir (constantly (io/file dir "user"))]
          (testing "no project check recipe"
            (is (false? (check-recipe? dir)))
            (doseq [p [(issue-prompt issue (check-recipe? dir)) (review-prompt view finding diff (check-recipe? dir))]]
              (is (run-checks-once? p))
              (is (not (str/includes? p "cj run check")))
              (is (str/includes? p "test commands the project documents"))))
          (testing "a user check recipe is not the project's"
            (write! dir "user/recipes/check.clj" check-src)
            (is (false? (check-recipe? dir))))
          (testing "a project check recipe"
            (write! dir ".cj/recipes/check.clj" check-src)
            (is (true? (check-recipe? dir)))
            (doseq [p [(issue-prompt issue (check-recipe? dir)) (review-prompt view finding diff (check-recipe? dir))]]
              (is (run-checks-once? p))
              (is (str/includes? p "`cj run check`"))
              (is (str/includes? p ":ok? true"))
              (is (not (str/includes? p "test commands the project documents"))))))))))

(deftest work-issue-disables-claude-background-tasks
  (load-file (str (skills/source-root) "/recipes/work-issue.clj"))
  (let [turn-options turn/turn-options
        env {"CLAUDE_CODE_DISABLE_BACKGROUND_TASKS" "1"}]
    (is (= {"env" env} (:settings (turn-options :claude {:effort "high"} false))))
    (is (= "high" (:effort (turn-options :claude {:effort "high"} false))))
    (is (not (contains? (turn-options :codex {} false) :settings)))))

(deftest work-issue-main-reads-comments
  (load-file (str (skills/source-root) "/recipes/work-issue.clj"))
  (with-directory
    (fn [dir]
      (let [g #(apply clajent.git/git dir "-c" "user.email=t@example.invalid" "-c" "user.name=T"
                      "-c" "commit.gpgSign=false" "-c" "core.hooksPath=/dev/null" %&)
            seen (atom {})
            main (ns-resolve 'cj.recipes.work-issue '-main)
            user-dir (System/getProperty "user.dir")]
        (g "init" "-q" "--initial-branch=main")
        (write! dir "a.txt" "a")
        (write! dir "AGENTS.md" "# Rules\n")
        (g "add" "a.txt" "AGENTS.md")
        (g "commit" "-q" "-m" "init")
        (try
          (System/setProperty "user.dir" dir)
          (let [result (with-redefs [clajent.gh/issue-view
                                     (fn [n opts]
                                       (swap! seen assoc :fields (:fields opts))
                                       {"number" n "title" "Fix it" "body" "Body."
                                        "comments" [{"author" {"login" "ann"} "createdAt" "2026-01-01T00:00:00Z"
                                                     "body" "Only the CLI part."}]})
                                     clajent.core/run!
                                     (fn [request & _] (swap! seen assoc :prompt (:prompt request)
                                                          :provider-options (:provider-options request))
                                       {:status :completed :text "done"})]
                         (main {:issue 7 :provider :claude}))]
            (is (some #{"comments"} (:fields @seen)))
            (is (str/includes? (:prompt @seen) "Run the checks in the foreground"))
            (is (= "1" (get-in @seen [:provider-options :settings "env" "CLAUDE_CODE_DISABLE_BACKGROUND_TASKS"])))
            (is (str/includes? (:prompt @seen) "--- ann at 2026-01-01T00:00:00Z\nOnly the CLI part."))
            (is (= {:count 1 :truncated? false} (:comments result)))
            (testing "an AGENTS.md that no CLAUDE.md imports is appended for Claude"
              (let [agents (.getAbsolutePath (io/file dir "AGENTS.md"))]
                (is (= agents (get-in @seen [:provider-options :append-system-prompt-file])))
                (is (= [agents] (:instructions result)))))
            (is (= "issue-7-fix-it" (:branch result))))
          (finally (System/setProperty "user.dir" user-dir)))))))

(defn- issues-repo!
  "A git repository at dir/repo with one commit; returns its path."
  [dir]
  (let [repo (str dir "/repo")
        g #(apply clajent.git/git repo "-c" "user.email=t@example.invalid" "-c" "user.name=T"
                  "-c" "commit.gpgSign=false" "-c" "core.hooksPath=/dev/null" %&)]
    (write! repo "a.txt" "a")
    (g "init" "-q" "--initial-branch=main")
    (g "add" "a.txt")
    (g "commit" "-q" "-m" "init")
    repo))

(defn- issue-of [prompt]
  (parse-long (second (re-find #"Issue #(\d+):" prompt))))

(defn- in-dir [dir f]
  (let [user-dir (System/getProperty "user.dir")]
    (try (System/setProperty "user.dir" dir) (f)
         (finally (System/setProperty "user.dir" user-dir)))))

(deftest eval-command-binds-the-run-directory
  (with-directory
    (fn [dir]
      (is (= (.getAbsolutePath (io/file dir))
             (edn/read-string (in-dir dir #(with-out-str (cli/dispatch ["eval" "cwd"])))))))))

(def ^:private fake-issue-view
  (fn [n _] {"number" n "title" (str "Fix " n) "body" "Body." "comments" []}))

(deftest work-issues-runs-concurrently-in-worktrees
  (recipes/load-recipe! (str (skills/source-root) "/recipes/work-issues.clj"))
  (with-directory
    (fn [dir]
      (let [repo (issues-repo! dir)
            main (ns-resolve 'cj.recipes.work-issues '-main)
            active (atom 0) peak (atom 0) cwds (atom {})
            both (java.util.concurrent.CountDownLatch. 2)
            overlapped (atom [])
            result (with-redefs [clajent.gh/issue-view fake-issue-view
                                 clajent.core/run!
                                 (fn [request & _]
                                   (let [n (issue-of (:prompt request))]
                                     (swap! cwds assoc n (:cwd request))
                                     (when (= 2 n) (throw (ex-info "provider broke" {:kind :provider})))
                                     (swap! peak max (swap! active inc))
                                     (try
                                       (.countDown both)
                                       (swap! overlapped conj (.await both 10 java.util.concurrent.TimeUnit/SECONDS))
                                       (spit (str (:cwd request) "/a.txt") (str "changed by " n))
                                       (spit (str (:cwd request) "/new-" n ".txt") "new")
                                       {:status :completed :text (str "done " n) :cost-usd 0.25}
                                       (finally (swap! active dec)))))]
                     (in-dir repo #(main {:issue [1 2 3] :provider :claude :concurrency 2})))
            worktrees (str dir "/repo.worktrees")]
        (testing "turns overlap and results keep input order"
          (is (= [true true] @overlapped))
          (is (= 2 @peak))
          (is (= [1 2 3] (mapv :issue (:issues result)))))
        (testing "each issue runs in its own worktree on a new branch"
          (is (= worktrees (:dir result)))
          (doseq [n [1 2 3]]
            (let [branch (str "issue-" n "-fix-" n)
                  path (str worktrees "/" branch)
                  r (nth (:issues result) (dec n))]
              (is (= path (:worktree r) (get @cwds n)))
              (is (= branch (:branch r)))
              (is (= branch (str/trim (clajent.git/git path "branch" "--show-current"))))))
          (is (= "main" (str/trim (clajent.git/git repo "branch" "--show-current"))))
          (is (= "a" (slurp (str repo "/a.txt"))) "the main checkout is untouched"))
        (testing "a failure is reported without stopping the others"
          (is (= [:completed :failed :completed] (mapv :status (:issues result))))
          (is (= "provider broke" (get-in result [:issues 1 :error :message])))
          (is (= #{"a.txt" "new-1.txt"} (set (map :path (get-in result [:issues 0 :diff-stat]))))))
        (is (= 0.5 (:cost-usd result)))
        (is (= {"a.txt" [1 3]} (:overlap result)))
        (is (some #{(str "git worktree remove '" worktrees "/issue-1-fix-1'")} (:cleanup result)))
        (is (some #{"git branch -D 'issue-3-fix-3'"} (:cleanup result)))))))

;; The provider double writes these into its working directory on every run.
(def ^:private double-files "fixture.json\npid\nseen.json\nready\nartifact-info.json\n")

(defn- work-with-double
  "Run work-issue's work! in a fresh repository under dir/name with the provider
  double, one fixture map per provider invocation. Returns [result providers]."
  [dir name fixtures opts]
  (let [repo (issues-repo! (str dir "/" name))
        binary (.getCanonicalPath (io/file "test/fixtures/provider.py"))
        work! (ns-resolve 'cj.recipes.work-issue 'work!)
        real clajent.core/run!
        calls (atom [])]
    (.setExecutable (io/file binary) true)
    (write! repo ".gitignore" double-files)
    (let [result (with-redefs [clajent.core/run!
                               (fn [request & [execution-options]]
                                 (spit (str repo "/fixture.json") (json/write-str (nth fixtures (count @calls))))
                                 (swap! calls conj (:provider request))
                                 (real request (assoc execution-options :binary binary)))]
                   (work! repo (fake-issue-view 9 nil)
                          (merge {:issue 9 :branch "main" :base (str/trim (clajent.git/git repo "rev-parse" "HEAD"))
                                  :fragment {:provider :codex :model "m"} :tier :default
                                  :fallback {:tier :claude-default :fragment {:provider :claude}}
                                  :no-gate true :user-settings false}
                                 opts)))]
      [result @calls])))

(deftest work-issue-falls-back-on-capacity
  (load-file (str (skills/source-root) "/recipes/work-issue.clj"))
  (with-directory
    (fn [dir]
      (testing "a capacity failure that changed nothing runs once more on the fallback tier"
        (let [[result calls] (work-with-double dir "fallback" [{"mode" "capacity"} {"text" "fixed"}] {})]
          (is (= [:codex :claude] calls))
          (is (= :completed (:status result)))
          (is (= "fixed" (:summary result)))
          (is (= [:claude :claude-default] [(:provider result) (:tier result)]))
          (is (= [{:tier :default :provider :codex :status :failed}
                  {:tier :claude-default :provider :claude :status :completed}]
                 (mapv #(dissoc % :error) (:attempts result))))
          (is (= :capacity (get-in result [:attempts 0 :error :kind])))
          (is (not (contains? result :error)))))
      (testing "a turn that changed the checkout is not retried"
        (let [[result calls] (work-with-double dir "changed" [{"mode" "capacity" "write_file" "half.txt"}] {})]
          (is (= [:codex] calls))
          (is (= :failed (:status result)))
          (is (= :capacity (get-in result [:error :kind])))
          (is (= [:codex :default] [(:provider result) (:tier result)]))
          (is (= [:default] (mapv :tier (:attempts result))))
          (is (str/includes? (pr-str (:changes result)) "half.txt"))))
      (testing "other failures and tiers without a fallback are not retried"
        (doseq [[name fixture opts] [["other" {"mode" "native-failure"} {}]
                                     ["none" {"mode" "capacity"} {:fallback nil}]]]
          (let [[result calls] (work-with-double dir name [fixture] opts)]
            (is (= [:codex] calls) name)
            (is (= :failed (:status result)) name)
            (is (= 1 (count (:attempts result))) name)))))))

(defn- work-with-stub
  "Run work-issue's work! in a fresh repository under dir/name with
  clajent.core/run! returning results in order. Returns [result requests]."
  [dir name results opts]
  (let [repo (issues-repo! (str dir "/" name))
        work! (ns-resolve 'cj.recipes.work-issue 'work!)
        requests (atom [])
        result (with-redefs [clajent.core/run!
                             (fn [request & _]
                               (swap! requests conj request)
                               (nth results (dec (count @requests))))]
                 (work! repo (fake-issue-view 9 nil)
                        (merge {:issue 9 :branch "main" :base (str/trim (clajent.git/git repo "rev-parse" "HEAD"))
                                :fragment {:provider :claude} :tier :default
                                :fallback {:tier :fast :fragment {:provider :claude}}
                                :no-gate true :user-settings false}
                               opts)))]
    [result @requests]))

(deftest work-issue-budgets
  (load-file (str (skills/source-root) "/recipes/work-issue.clj"))
  (let [budget turn/budget
        budget-options turn/budget-options
        with-budget turn/with-budget
        spend! turn/spend!
        exhausted? turn/exhausted?
        capacity {:status :failed :error {:kind :capacity} :cost-usd 0.75M}]
    (testing "Claude gets what is left as :max-budget-usd; Codex gets no native option"
      (is (= {:max-budget-usd 2M} (budget-options :claude (budget 2M))))
      (is (= {} (budget-options :codex (budget 2M))))
      (is (= {} (budget-options :claude nil))))
    (testing "results report the budget, and warn when Codex ran under one"
      (let [b (budget 2M)]
        (spend! b {:cost-usd 0.5M})
        (is (= {:status :completed :budget {:limit 2M :spent 0.5M}}
               (with-budget {:status :completed} b [:claude])))
        (is (= 1 (count (:warnings (with-budget {:status :completed} b [:codex])))))
        (is (= {:status :completed} (with-budget {:status :completed} nil [:codex])))))
    (testing "costs add up exactly, so a spent budget leaves nothing to start a turn with"
      (let [b (budget 1M)]
        (doseq [cost [0.7M 0.2M 0.1M]] (spend! b {:cost-usd cost}))
        (is (exhausted? b))
        (is (= {:limit 1M :spent 1M} (:budget (with-budget {} b [:claude])))))
      (let [b (budget 1M)]
        (doseq [cost [0.7 0.2 0.1]] (spend! b {:cost-usd cost}))
        (is (exhausted? b) "double costs are summed as BigDecimal too")
        (is (decimal? @(:spent b)))))
    (with-directory
      (fn [dir]
        (testing "each Claude turn is capped at what is left and its cost is counted"
          (let [b (budget 2M)
                [result requests] (work-with-stub dir "left" [capacity {:status :completed :text "ok" :cost-usd 0.5M}]
                                                  {:budget b})]
            (is (= [2M 1.25M] (mapv #(get-in % [:provider-options :max-budget-usd]) requests)))
            (is (= :completed (:status result)))
            (is (= 1.25M @(:spent b) (:cost-usd result)))))
        (testing "a fallback turn the spent budget cannot cover is not started"
          (let [b (budget 0.5M)
                [result requests] (work-with-stub dir "spent" [capacity] {:budget b})]
            (is (= 1 (count requests)))
            (is (= :failed (:status result)))
            (is (= {:kind :budget :limit 0.5M :spent 0.75M} (dissoc (:error result) :message)))
            (is (= [:capacity] (mapv (comp :kind :error) (:attempts result))))))
        (testing "a Codex turn gets no :max-budget-usd"
          (let [[_ requests] (work-with-stub dir "codex" [{:status :completed :text "ok"}]
                                             {:budget (budget 1M) :fragment {:provider :codex}})]
            (is (not (contains? (:provider-options (first requests)) :max-budget-usd)))))))))

(deftest work-issues-stops-when-the-budget-is-spent
  (recipes/load-recipe! (str (skills/source-root) "/recipes/work-issues.clj"))
  (with-directory
    (fn [dir]
      (let [repo (issues-repo! dir)
            main (ns-resolve 'cj.recipes.work-issues '-main)
            ran (atom [])
            result (with-redefs [clajent.gh/issue-view fake-issue-view
                                 config/user-file (constantly (io/file dir "missing.edn"))
                                 clajent.core/run!
                                 (fn [request & _]
                                   (swap! ran conj [(issue-of (:prompt request))
                                                    (get-in request [:provider-options :max-budget-usd])])
                                   {:status :completed :text "done" :cost-usd 0.6M})]
                     (in-dir repo #(main {:issue [1 2 3] :provider :claude :concurrency 1 :budget-usd 1.0})))]
        (is (= [[1 1M] [2 0.4M]] @ran) "the third issue's turn is not started")
        (is (= [:completed :completed :failed] (mapv :status (:issues result))))
        (is (= :budget (get-in result [:issues 2 :error :kind])))
        (is (= {:limit 1M :spent 1.2M} (:budget result)))
        (is (= 1.2M (:cost-usd result)))))))

(deftest work-issues-concurrent-turns-share-the-budget
  (recipes/load-recipe! (str (skills/source-root) "/recipes/work-issues.clj"))
  (with-directory
    (fn [dir]
      (let [repo (issues-repo! dir)
            main (ns-resolve 'cj.recipes.work-issues '-main)
            ran (atom [])
            both (java.util.concurrent.CountDownLatch. 2)
            result (with-redefs [clajent.gh/issue-view fake-issue-view
                                 config/user-file (constantly (io/file dir "missing.edn"))
                                 clajent.core/run!
                                 (fn [request & _]
                                   (swap! ran conj [(issue-of (:prompt request))
                                                    (get-in request [:provider-options :max-budget-usd])])
                                   (.countDown both)
                                   (.await both 10 java.util.concurrent.TimeUnit/SECONDS)
                                   {:status :completed :text "done" :cost-usd 0.75M})]
                     (in-dir repo #(main {:issue [1 2 3] :provider :claude :concurrency 2 :budget-usd 1.0})))]
        (is (= #{[1 1M] [2 1M]} (set @ran)) "turns that start together each get the whole remainder")
        (is (= [:completed :completed :failed] (mapv :status (:issues result))))
        (is (= :budget (get-in result [:issues 2 :error :kind])))
        (is (= {:limit 1M :spent 1.5M} (:budget result)) "running turns can overshoot the cap")))))

(deftest review-pr-budget-options
  (load-file (str (skills/source-root) "/recipes/review-pr.clj"))
  (let [budget-options (ns-resolve 'cj.recipes.review-pr 'budget-options)
        budget-report (ns-resolve 'cj.recipes.review-pr 'budget-report)]
    (is (= {:max-budget-usd 1.5M} (budget-options :claude 1.5M)))
    (is (= {} (budget-options :codex 1.5M)))
    (is (= {} (budget-options :claude nil)))
    (is (= {:budget {:limit 1.5M :spent 0.25M}} (budget-report :claude 1.5M {:cost-usd 0.25M})))
    (is (= {:limit 1.5M :spent 0M} (:budget (budget-report :codex 1.5M {}))))
    (is (decimal? (get-in (budget-report :codex 1.5M {}) [:budget :spent])))
    (is (seq (:warnings (budget-report :codex 1.5M {}))))
    (is (nil? (budget-report :claude nil {})))))

(deftest review-pr-main-applies-the-budget
  (load-file (str (skills/source-root) "/recipes/review-pr.clj"))
  (with-directory
    (fn [dir]
      (let [repo (issues-repo! dir)
            main (ns-resolve 'cj.recipes.review-pr '-main)
            requests (atom [])
            run (fn [opts]
                  (reset! requests [])
                  (with-redefs [config/user-file (constantly (io/file dir "missing.edn"))
                                clajent.gh/pr-view (fn [n _] {"number" n "title" "Fix it" "body" "Body."})
                                clajent.gh/run (fn [_ _] {:out "diff --git a/a.txt b/a.txt\n"})
                                clajent.gh/pr-checks (fn [_ _] {:state :pass :counts {}})
                                clajent.core/run! (fn [request & _]
                                                    (swap! requests conj request)
                                                    {:status :completed :data {"summary" "ok" "findings" []}
                                                     :cost-usd 0.3M})]
                    (in-dir repo #(main (merge {:pr 42 :tier :strong} opts)))))]
        (testing "Claude gets --max-budget-usd and the result reports the spend"
          (let [result (run {:provider :claude :budget-usd 1.0})]
            (is (= 1M (get-in (first @requests) [:provider-options :max-budget-usd])))
            (is (= {:limit 1M :spent 0.3M} (:budget result)))
            (is (not (contains? result :warnings)))))
        (testing "Codex gets no budget option and the result warns"
          (let [result (run {:provider :codex :budget-usd 1.0})]
            (is (not (contains? (:provider-options (first @requests)) :max-budget-usd)))
            (is (= 1M (get-in result [:budget :limit])))
            (is (= 1 (count (:warnings result))))))
        (testing "without a budget nothing is set or reported"
          (let [result (run {:provider :claude})]
            (is (not (contains? (:provider-options (first @requests)) :max-budget-usd)))
            (is (not (contains? result :budget)))))))))

(deftest work-issues-refuses-before-creating-anything
  (recipes/load-recipe! (str (skills/source-root) "/recipes/work-issues.clj"))
  (with-directory
    (fn [dir]
      (let [repo (issues-repo! dir)
            main (ns-resolve 'cj.recipes.work-issues '-main)
            ran (atom 0)
            attempt #(with-redefs [clajent.gh/issue-view fake-issue-view
                                   clajent.core/run! (fn [& _] (swap! ran inc) {:status :completed})]
                       (in-dir repo (fn [] (error-data (fn [] (main (merge {:provider :claude :concurrency 2} %)))))))
            worktrees (io/file dir "repo.worktrees")]
        (testing "an existing branch"
          (clajent.git/git repo "branch" "issue-2-fix-2")
          (let [data (attempt {:issue [1 2]})]
            (is (= :already-exists (:kind data)))
            (is (= [{:branch "issue-2-fix-2"}] (:existing data))))
          (clajent.git/git repo "branch" "-D" "issue-2-fix-2"))
        (testing "an existing worktree path"
          (.mkdirs (io/file worktrees "issue-1-fix-1"))
          (is (= [{:worktree (str worktrees "/issue-1-fix-1")}] (:existing (attempt {:issue [1 2]}))))
          (.delete (io/file worktrees "issue-1-fix-1")))
        (testing "a repeated issue"
          (is (= :invalid-input (:kind (attempt {:issue [1 1]})))))
        (testing "a concurrency outside 1 to 256"
          (doseq [c [0 -1 257]]
            (is (= :invalid-input (:kind (with-redefs [clajent.gh/issue-view fake-issue-view]
                                           (in-dir repo (fn [] (error-data (fn [] (main {:provider :claude :concurrency c :issue [1]})))))))) c)))
        (testing "a dirty checkout"
          (write! repo "a.txt" "dirty")
          (is (= :dirty-worktree (:kind (attempt {:issue [1]}))))
          (clajent.git/git repo "checkout" "--" "a.txt"))
        (is (zero? @ran))
        (is (str/blank? (clajent.git/git repo "branch" "--list" "issue-*")))
        (is (not (.exists (io/file worktrees "issue-2-fix-2"))))))))

(deftest review-pr-diff-preparation
  (load-file (str (skills/source-root) "/recipes/review-pr.clj"))
  (let [check-diff! (ns-resolve 'cj.recipes.review-pr 'check-diff!)
        prepare-diff (ns-resolve 'cj.recipes.review-pr 'prepare-diff)
        prompt (ns-resolve 'cj.recipes.review-pr 'prompt)
        max-diff @(ns-resolve 'cj.recipes.review-pr 'max-diff)
        modified (str "diff --git a/src/a.clj b/src/a.clj\n"
                      "index 1111111..2222222 100644\n"
                      "--- a/src/a.clj\n"
                      "+++ b/src/a.clj\n"
                      "@@ -1,2 +1,2 @@\n"
                      " (ns a)\n"
                      "-(def x 1)\n"
                      "+(def x 2)\n")
        deleted (str "diff --git a/old/b.md b/old/b.md\n"
                     "deleted file mode 100644\n"
                     "index 3333333..0000000\n"
                     "--- a/old/b.md\n"
                     "+++ /dev/null\n"
                     "@@ -1,3 +0,0 @@\n"
                     "-# B\n"
                     "---- not a header\n"
                     "-last\n")]
    (testing "a blank diff stops before a provider turn"
      (doseq [diff ["" "  \n"]]
        (is (= {:kind :empty-diff :pr 33} (error-data #(check-diff! 33 diff)))))
      (is (nil? (check-diff! 33 modified))))
    (testing "deleted files become one line; other hunks are unchanged"
      (let [result (prepare-diff (str modified deleted modified))]
        (is (= (str modified "deleted: old/b.md (3 lines)\n" modified) (:text result)))
        (is (= {:chars (count (:text result)) :deleted-files 1 :truncated? false}
               (dissoc result :text)))))
    (testing "truncation applies after summarizing"
      (let [big (str deleted modified (apply str (repeat max-diff "+")))
            result (prepare-diff big)]
        (is (:truncated? result))
        (is (= 1 (:deleted-files result)))
        (is (= max-diff (count (:text result))))
        (is (str/starts-with? (:text result) "deleted: old/b.md (3 lines)\n"))
        (is (str/includes? (prompt {} result nil) "Diff (truncated):\n"))
        (is (str/includes? (prompt {} (prepare-diff modified) nil) "Diff:\n"))))
    (testing "binary, empty, spaced, and quoted deletions"
      (let [summary #(:text (prepare-diff %))]
        (is (= "deleted: img/logo.png (binary)\n"
               (summary (str "diff --git a/img/logo.png b/img/logo.png\n"
                             "deleted file mode 100644\n"
                             "index 1234567..0000000\n"
                             "Binary files a/img/logo.png and /dev/null differ\n"))))
        (is (= "deleted: empty.txt (0 lines)\n"
               (summary (str "diff --git a/empty.txt b/empty.txt\n"
                             "deleted file mode 100644\n"
                             "index e69de29..0000000\n"))))
        (is (= "deleted: docs/foo bar.md (1 lines)\n"
               (summary (str "diff --git a/docs/foo bar.md b/docs/foo bar.md\n"
                             "deleted file mode 100644\n"
                             "index 1234567..0000000\n"
                             "--- a/docs/foo bar.md\t\n"
                             "+++ /dev/null\n"
                             "@@ -1 +0,0 @@\n"
                             "-x\n"))))
        (is (= "deleted: caf\\303\\251.md (1 lines)\n"
               (summary (str "diff --git \"a/caf\\303\\251.md\" \"b/caf\\303\\251.md\"\n"
                             "deleted file mode 100644\n"
                             "index 1234567..0000000\n"
                             "--- \"a/caf\\303\\251.md\"\n"
                             "+++ /dev/null\n"
                             "@@ -1 +0,0 @@\n"
                             "-x\n"))))
        (is (= "deleted: caf\\303\\251.md (binary)\n"
               (summary (str "diff --git \"a/caf\\303\\251.md\" \"b/caf\\303\\251.md\"\n"
                             "deleted file mode 100644\n"
                             "Binary files \"a/caf\\303\\251.md\" and /dev/null differ\n")))
            "the quoted diff --git fallback")))))

(defn- strict-schema-problems
  "Where a JSON Schema breaks OpenAI's strict structured-output rules: each
  object must set additionalProperties false and list every property in required."
  [schema path]
  (cond
    (map? schema)
    (concat
     (when (= "object" (get schema "type"))
       (concat
        (when-not (false? (get schema "additionalProperties"))
          [{:path path :problem :additional-properties}])
        (when-let [missing (seq (remove (set (get schema "required")) (keys (get schema "properties"))))]
          [{:path path :problem :not-required :properties (vec (sort missing))}])))
     (mapcat (fn [[k v]] (strict-schema-problems v (conj path k))) schema))
    (sequential? schema)
    (mapcat (fn [i v] (strict-schema-problems v (conj path i))) (range) schema)))

(deftest recipe-output-schemas-are-strict
  (let [found (skills/winners (skills/all-entries :recipes [[:built-in (skills/source-root)]]))
        schemas (for [entry found
                      :let [ns-sym (second (skills/ns-form (io/file (:path entry))))
                            _ (recipes/load-recipe! (:path entry))
                            schema (some-> (ns-resolve ns-sym 'schema) deref)]
                      :when schema]
                  [(:name entry) schema])]
    (is (some #(= "review-pr" (first %)) schemas))
    (doseq [[recipe-name schema] schemas]
      (is (= [] (vec (strict-schema-problems schema []))) recipe-name))
    (testing "the checker reports what Codex rejects"
      (is (= [{:path [] :problem :additional-properties}
              {:path [] :problem :not-required :properties ["b"]}]
             (vec (strict-schema-problems {"type" "object" "required" ["a"]
                                           "properties" {"a" {"type" "string"} "b" {"type" "string"}}}
                                          [])))))))

(deftest review-pr-drops-null-lines
  (load-file (str (skills/source-root) "/recipes/review-pr.clj"))
  (let [normalize (ns-resolve 'cj.recipes.review-pr 'normalize-review)]
    (is (= {"verdict" "comment" "summary" "s"
            "findings" [{"severity" "low" "file" "a.clj" "summary" "x"}
                        {"severity" "high" "file" "b.clj" "line" 3 "summary" "y"}]}
           (normalize {"verdict" "comment" "summary" "s"
                       "findings" [{"severity" "low" "file" "a.clj" "line" nil "summary" "x"}
                                   {"severity" "high" "file" "b.clj" "line" 3 "summary" "y"}]})))
    (is (= {} (normalize {})))
    (is (nil? (normalize nil)))))

(deftest source-roots-load-user-and-project-code
  (with-directory
    (fn [dir]
      (let [user-root (io/file dir "config/cj/src")
            project-root (io/file dir "work/.cj/src")
            roots [[:user user-root] [:project project-root]]]
        (write! user-root "user/cj_test_prompts.clj"
                "(ns user.cj-test-prompts \"Prompts.\")\n(defn review \"A review prompt.\" [x] (str \"review \" x))")
        (write! project-root "project/cj_test_helpers.clj"
                "(ns project.cj-test-helpers \"Helpers.\")\n(defn twice \"Double n.\" [n] (* 2 n))")
        (recipe! (str dir "/work/.cj") "uses-roots"
                 (str "(ns t.uses-roots \"Uses both roots.\"\n"
                      "  (:require [project.cj-test-helpers :as h] [user.cj-test-prompts :as p]))\n"
                      "(defn -main [& _] [(h/twice 21) (p/review \"pr\")])"))
        (testing "absent roots are skipped"
          (is (= [] (src/add-to-classpath! [[:user (io/file dir "absent")] [:project (io/file dir "also-absent")]]))))
        (is (= (mapv #(.getCanonicalPath ^java.io.File (second %)) roots) (src/add-to-classpath! roots)))
        (is (= [42 "review pr"] (recipes/run-recipe (recipe-entry (str dir "/work/.cj") "uses-roots") [])))
        (is (= [42 "review x"]
               (cli/eval-forms dir (str "(require (quote project.cj-test-helpers) (quote user.cj-test-prompts))"
                                    "[(project.cj-test-helpers/twice 21) (user.cj-test-prompts/review \"x\")]"))))
        (is (str/includes? (cli/doc-text dir "project.cj-test-helpers") "twice  Double n."))
        (is (str/starts-with? (cli/doc-text dir "user.cj-test-prompts/review")
                              "user.cj-test-prompts/review\n\n  (review x)\n\nA review prompt."))))))

(deftest reads-ns-requires
  (is (= '#{a.b c d.e d.f.g h}
         (src/ns-requires '(ns x "Doc." {:k 1} (:require [a.b :as b] c [d e [f.g :as g]]) (:use h) (:import (java.io File)))))))

(deftest source-root-warnings
  (with-directory
    (fn [dir]
      (let [user-root (io/file dir "user-src")
            project-root (io/file dir "project-src")
            recipes-dir (io/file dir "recipes")
            check #(src/warnings [[:user user-root] [:project project-root]] recipes-dir)
            path #(.getCanonicalPath (io/file dir %))]
        (testing "no roots, no warnings"
          (is (= [] (check))))
        (write! user-root "user/ok.clj" "(ns user.ok)")
        (write! user-root ".DS_Store" "")
        (write! project-root "project/ok.clj" "(ns project.ok (:require [project.other]))")
        (write! recipes-dir "fine.clj" "(ns fine (:require [clajent.gh :as gh]))")
        (testing "files under their prefix and project-only requires are fine"
          (is (= [] (check))))
        (write! user-root "helpers.clj" "(ns helpers)")
        (write! project-root "user/x.clj" "(ns user.x)")
        (write! project-root "project/bad.clj" "(ns project.bad (:require [user.prompts :as p] [user util]))")
        (write! recipes-dir "bad.clj" "(ns bad \"Doc.\" (:require [user.helpers :as h]))\n(defn -main [] (h/x))")
        (is (= [{:kind :wrong-prefix :layer :user :path (path "user-src/helpers.clj") :expected "user/"}
                {:kind :wrong-prefix :layer :project :path (path "project-src/user/x.clj") :expected "project/"}
                {:kind :project-requires-user :path (path "recipes/bad.clj") :requires '[user.helpers]}
                {:kind :project-requires-user :path (path "project-src/project/bad.clj") :requires '[user.prompts user.util]}]
               (check)))))))

(deftest project-layer-recipes
  (let [root (skills/source-root)]
    (src/add-to-classpath! [[:project (io/file root ".cj" "src")]])
    (load-file (str root "/.cj/recipes/live.clj"))
    (let [groups ((ns-resolve 'cj.project.live 'groups) (slurp (io/file root "docs" "LIVE-TESTS.md")))
          by-name (into {} (map (juxt :group identity)) groups)]
      (is (= {:group "common" :task "test:live:common" :alias ":live-common"
              :provider "Both, or one named" :turns "1 per provider"}
             (by-name "common")))
      (is (= "test:live" (:task (by-name "smoke"))))
      (is (every? #(str/starts-with? (:task %) "test:live") groups)))
    (is (= {:skip-jvm true}
           (recipes/parse-args (:cj/args (skills/ns-attrs (skills/ns-form (io/file root ".cj" "recipes" "check.clj"))))
                               ["--skip-jvm"])))))

(deftest project-checks-against-a-fixture-repository
  (src/add-to-classpath! [[:project (io/file (skills/source-root) ".cj" "src")]])
  (require 'project.checks)
  (let [stale (ns-resolve 'project.checks 'stale-references)
        links (ns-resolve 'project.checks 'broken-links)
        command (ns-resolve 'project.checks 'command)]
    (with-directory
      (fn [dir]
        (command dir ["git" "init" "-q"])
        ;; Split so this file does not match the retired-name check itself.
        (write! dir "a.md" (str "Uses guid" "ance/old and clajent.sk" "ills here.\n"
                                "Not myguid" "ance/ or clajent.sk" "illsx.\n"))
        (write! dir "docs/café notes.md" "x")
        (write! dir "b.md" (str "[ok](a.md) [encoded](docs/caf%C3%A9%20notes.md) [web](https://x.y) [anchor](#top)\n"
                                "[missing](nope.md)\n"
                                "`[in code](nope1.md)` ``[double](nope2.md)``\n"
                                "~~~\n[fenced](nope3.md)\n~~~\n"
                                "```\n[fenced](nope4.md)\n```\n"))
        (command dir ["git" "add" "-A"])
        (testing "retired-name patterns match on this platform's git grep"
          (let [r (stale dir)]
            (is (false? (:ok? r)))
            (is (= 1 (count (:matches r))))
            (is (str/starts-with? (first (:matches r)) "a.md:1:"))))
        (testing "links: encoded paths resolve; code, fences, URLs and anchors are skipped"
          (is (= {:ok? false :checked 3 :broken [{:file "b.md" :link "nope.md"}]} (links dir))))
        (testing "command reports truncation"
          (is (false? (:truncated? (command dir ["git" "status"])))))
        (testing "command names failing tests from the whole output, not just the tail"
          (let [script (write! dir "suite.sh" (str "#!/bin/sh\n"
                                                    "echo 'FAIL in (a-test) (a_test.clj:3)'\n"
                                                    "echo 'ERROR in (b-test) (b_test.clj:9)' >&2\n"
                                                    "echo 'not FAIL in (x)'\n"
                                                    "exit 1\n"))]
            (.setExecutable (io/file script) true)
            (is (= ["FAIL in (a-test) (a_test.clj:3)" "ERROR in (b-test) (b_test.clj:9)"]
                   (:failures (command dir [script] {:tail 10}))))
            (is (not (contains? (command dir ["git" "status"]) :failures)))))
        (testing "plugin validate passes, fails, or is skipped without claude"
          (let [validate (ns-resolve 'project.checks 'plugin-validate)
                fake (fn [file-name exit]
                       (let [f (write! dir file-name (str "#!/bin/sh\necho \"$*\"\nexit " exit "\n"))]
                         (.setExecutable (io/file f) true)
                         f))
                passed (validate dir (fake "claude-ok" 0))
                failed (validate dir (fake "claude-bad" 1))]
            (is (true? (:ok? passed)))
            (is (= "plugin validate plugin/cj --strict\n" (:out passed)))
            (is (false? (:ok? failed)))
            (is (= 1 (:exit failed)))
            (is (= {:ok? true :skipped? true :reason "claude is not on PATH"} (validate dir nil)))))))))

(deftest project-writing-checks-against-a-fixture-repository
  (src/add-to-classpath! [[:project (io/file (skills/source-root) ".cj" "src")]])
  (require 'project.checks)
  (let [em-dashes (ns-resolve 'project.checks 'em-dashes)
        commit-messages (ns-resolve 'project.checks 'commit-messages)
        dash (str (char 0x2014))]
    (with-directory
      (fn [dir]
        (let [g #(apply clajent.git/git dir "-c" "user.email=t@example.invalid" "-c" "user.name=T"
                        "-c" "commit.gpgSign=false" "-c" "core.hooksPath=/dev/null" %&)
              commit! (fn [file message] (write! dir file message) (g "add" file) (g "commit" "-q" "-m" message))]
          (g "init" "-q" "--initial-branch=main")
          (write! dir "a.md" (str "fine\nnot " dash " fine\n"))
          (write! dir "src/x.clj" (str ";; " dash "\n"))
          (write! dir "c.edn" "{}\n")
          (write! dir "d.json" (str "{\"a\": \"" dash "\"}\n"))
          (write! dir "e.txt" (str dash "\n"))
          (write! dir "untracked.md" (str dash "\n"))
          (g "add" "a.md" "src/x.clj" "c.edn" "d.json" "e.txt")
          (g "commit" "-q" "-m" "chore: init")
          (testing "em dashes in tracked Markdown, Clojure, EDN and JSON, by file and line"
            (let [r (em-dashes dir)]
              (is (false? (:ok? r)))
              (is (= 4 (:checked r)))
              (is (= #{{:file "a.md" :line 2} {:file "src/x.clj" :line 1} {:file "d.json" :line 1}}
                     (set (:matches r))))))
          (testing "a missing base is skipped"
            (is (true? (:skipped? (commit-messages dir "origin/main")))))
          (g "branch" "base")
          (testing "no commits after base"
            (is (= {:ok? true :base "base" :checked 0 :problems []} (commit-messages dir "base"))))
          (commit! "f1" "feat(cli): add a thing")
          (commit! "f2" "fix!: break a thing")
          (testing "conventional subjects pass"
            (is (= {:ok? true :base "base" :checked 2 :problems []} (commit-messages dir "base"))))
          (commit! "f3" "Add a thing")
          (commit! "f4" "docs: explain\n\nBody.\n\nCo-Authored-By: Someone <a@b.c>")
          (commit! "f5" "test: cover\n\nGenerated with a tool")
          (let [sha #(str/trim (g "rev-parse" %))
                r (commit-messages dir "base")]
            (testing "bad subjects and attribution lines name the commit"
              (is (false? (:ok? r)))
              (is (= 5 (:checked r)))
              (is (= [{:commit (sha "HEAD~2") :subject "Add a thing" :problem :subject}
                      {:commit (sha "HEAD~1") :subject "docs: explain" :problem :attribution
                       :line "Co-Authored-By: Someone <a@b.c>"}
                      {:commit (sha "HEAD") :subject "test: cover" :problem :attribution
                       :line "Generated with a tool"}]
                     (:problems r)))))
          (g "branch" "-f" "base2")
          (commit! "f6" "docs: note files generated with bb\n\nThe fixtures are generated with protoc.")
          (commit! "f7" "Revert \"feat(cli): add a thing\"\n\nThis reverts commit abc.")
          (commit! "f8" (str "chore: release\n\n" (String. (Character/toChars 0x1F916)) " Generated with [Claude Code](https://example.invalid)"))
          (testing "prose saying generated with passes; git's default revert subject passes; a footer still fails"
            (let [r (commit-messages dir "base2")]
              (is (= 3 (:checked r)))
              (is (= [:attribution] (mapv :problem (:problems r))))
              (is (str/starts-with? (:subject (first (:problems r))) "chore: release")))))))))

(deftest work-issues-reports-cleanup-when-creation-fails
  (recipes/load-recipe! (str (skills/source-root) "/recipes/work-issues.clj"))
  (let [add! (ns-resolve 'cj.recipes.work-issues 'add-worktrees!)
        cleanup (ns-resolve 'cj.recipes.work-issues 'cleanup-commands)]
    (with-directory
      (fn [dir]
        (let [repo (issues-repo! dir)
              base (str/trim (clajent.git/git repo "rev-parse" "HEAD"))
              wt #(str dir "/wt dir/" %)
              items [{:issue 1 :branch "issue-1-a" :worktree (wt "issue-1-a")}
                     {:issue 2 :branch "issue-1-a" :worktree (wt "issue-2-b")}]
              data (error-data #(add! repo base items))]
          (is (= :worktree-failed (:kind data)))
          (is (= [1] (:created data)))
          (is (= [(str "git worktree remove '" (wt "issue-1-a") "'") "git branch -D 'issue-1-a'"] (:cleanup data))
              "quoted, and only for what was created")
          (is (= (:cleanup data) (cleanup [(first items)]))))))))

(deftest rest-only-on-the-last-positional
  (is (= :invalid-recipe
         (:kind (error-data #(recipes/check-spec! [{:name :a :positional true :rest true} {:name :b :positional true}] "x")))))
  (is (vector? (recipes/check-spec! [{:name :a :positional true} {:name :b :positional true :rest true}] "x"))))

(deftest work-issues-falls-back-on-capacity-through-main
  (recipes/load-recipe! (str (skills/source-root) "/recipes/work-issues.clj"))
  (with-directory
    (fn [dir]
      (let [repo (issues-repo! dir)
            g #(apply clajent.git/git repo "-c" "user.email=t@example.invalid" "-c" "user.name=T"
                      "-c" "commit.gpgSign=false" "-c" "core.hooksPath=/dev/null" %&)
            _ (doseq [b ["claude" "codex"]] (doto (io/file (write! dir (str "bin/" b) "#!/bin/sh\n")) (.setExecutable true)))
            _ (write! repo ".cj/cj.edn" "{:tiers {:default {:provider :codex :fallback :claude-default} :claude-default {:provider :claude}}}")
            _ (g "add" ".cj")
            _ (g "commit" "-q" "-m" "cfg")
            main (ns-resolve 'cj.recipes.work-issues '-main)
            calls (atom [])
            result (with-redefs [skills/config-dir (constantly (io/file dir "no-user"))
                                 clajent.cli.config/path-env (constantly (str dir "/bin"))
                                 clajent.gh/issue-view fake-issue-view
                                 clajent.core/run! (fn [request & _]
                                                     (swap! calls conj (:provider request))
                                                     (if (= :codex (:provider request))
                                                       {:status :failed :error {:kind :capacity :message "overloaded" :native {:big "x"}} :cost-usd 0.01}
                                                       {:status :completed :text "done" :cost-usd 0.5}))]
                     (in-dir repo #(main {:issue [1] :concurrency 1 :no-gate true})))
            issue (first (:issues result))]
        (is (= [:codex :claude] @calls))
        (is (= :completed (:status issue)))
        (is (= :claude-default (:tier issue)))
        (is (= [{:tier nil :provider :codex :status :failed :error {:kind :capacity :message "overloaded"} :cost-usd 0.01}
                {:tier :claude-default :provider :claude :status :completed :cost-usd 0.5}]
               (:attempts issue))
            "attempts keep only the error's kind and message")
        (is (== 0.51 (:cost-usd issue)))
        (is (= [] (:warnings result)))
        (doseq [c (:cleanup result)]
          (apply clajent.git/git repo (drop 1 (re-seq #"'[^']*'|\S+" (clojure.string/replace c "'" "")))))))))

(deftest promote-project-recipe-to-user
  (with-directory
    (fn [dir]
      (let [work (str dir "/work")
            user (io/file dir "config/cj")
            user-path #(.getPath (io/file user %))]
        (recipe! (str work "/.cj") "tidy"
                 (str "(ns cj.project.tidy \"Tidy up.\"\n"
                      "  (:require [project.tidy-helpers :as h]))\n"
                      "(defn -main [& _] (project.tidy-helpers/clean (h/twice 2)))\n"
                      "(defn later [] ((requiring-resolve (symbol (str \"project\" \".other\") \"f\"))))\n"))
        (write! work ".cj/src/project/tidy_helpers.clj"
                "(ns project.tidy-helpers \"Helpers.\" (:require [project.text :as t]))\n(defn twice [n] (* 2 n))\n(defn clean [x] (t/s x))\n")
        (write! work ".cj/src/project/text.clj" "(ns project.text)\n(defn s [x] (str x))\n")
        (write! work ".cj/src/project/unused.clj" "(ns project.unused)\n")
        (with-redefs [skills/config-dir (constantly user)]
          (testing "dry run plans files and rewrites without writing"
            (let [p (promote/promote! work "tidy" {:dry-run? true})]
              (is (= {:recipe "tidy" :from :project :to :user :dry-run? true
                      :renames {'project.text 'user.text 'project.tidy-helpers 'user.tidy-helpers}
                      :remove (str "rm " work "/.cj/recipes/tidy.clj")}
                     (select-keys p [:recipe :from :to :dry-run? :renames :remove])))
              (is (= [(user-path "recipes/tidy.clj") (user-path "src/user/text.clj") (user-path "src/user/tidy_helpers.clj")]
                     (mapv :to (:files p))))
              (is (= [{:path (user-path "recipes/tidy.clj") :line 4 :reason :dynamic-load
                       :text "(defn later [] ((requiring-resolve (symbol (str \"project\" \".other\") \"f\"))))"}]
                     (:unrewritten p)))
              (is (not (.exists user)))))
          (testing "promotion copies and renames, leaving the source"
            (let [p (promote/promote! work "tidy" {})]
              (is (= 3 (count (:written p))))
              (is (= (str "(ns cj.project.tidy \"Tidy up.\"\n"
                          "  (:require [user.tidy-helpers :as h]))\n"
                          "(defn -main [& _] (user.tidy-helpers/clean (h/twice 2)))\n")
                     (first (str/split (slurp (user-path "recipes/tidy.clj")) #"\(defn later"))))
              (is (str/starts-with? (slurp (user-path "src/user/tidy_helpers.clj"))
                                    "(ns user.tidy-helpers \"Helpers.\" (:require [user.text :as t]))"))
              (is (= "(ns user.text)\n(defn s [x] (str x))\n" (slurp (user-path "src/user/text.clj"))))
              (is (not (.exists (io/file user "src/user/unused.clj"))))
              (is (.exists (io/file work ".cj/recipes/tidy.clj")))))
          (testing "a target with other content is refused; identical shared code is reused"
            (spit (user-path "recipes/tidy.clj") "changed")
            (is (= {:kind :target-exists :paths [(user-path "recipes/tidy.clj")]}
                   (error-data #(promote/promote! work "tidy" {:to :user}))))
            (.delete (io/file (user-path "recipes/tidy.clj")))
            (is (= [:new :same :same] (mapv :status (:files (promote/promote! work "tidy" {:to :user}))))))
          (testing "the default from the user layer is built-in, which needs a checkout"
            (is (= :not-a-checkout (:kind (error-data #(promote/promote! dir "tidy" {}))))))
          (testing "a missing project source is refused"
            (recipe! (str work "/.cj") "broken" "(ns broken \"B.\" (:require [project.absent]))")
            (is (= :missing-source (:kind (error-data #(promote/promote! work "broken" {}))))))
          (testing "--to built-in needs a user recipe"
            (is (= {:kind :not-found :layer :user :hint "cj run --all"}
                   (error-data #(promote/promote! work "broken" {:to :built-in})))))
          (testing "a target that is a directory is refused"
            (recipe! (str work "/.cj") "dir-target" "(ns dir-target \"D.\")\n")
            (.mkdirs (io/file user "recipes/dir-target.clj"))
            (is (= {:kind :target-exists :paths [(user-path "recipes/dir-target.clj")]}
                   (error-data #(promote/promote! work "dir-target" {})))))
          (testing "cj promote dispatches and prints the plan; --help prints usage"
            (recipe! (str work "/.cj") "via-cli" "(ns via-cli \"V.\")\n")
            (in-dir work
                    #(let [p (read-string (with-out-str (cli/dispatch ["promote" "via-cli" "--dry-run"])))]
                       (is (= {:recipe "via-cli" :from :project :to :user :dry-run? true}
                              (select-keys p [:recipe :from :to :dry-run?])))))
            (is (str/includes? (with-out-str (cli/dispatch ["promote" "--help"])) "cj promote NAME")))
          (testing "unknown recipes and arguments"
            (is (= :not-found (:kind (error-data #(promote/promote! work "nope" {})))))
            (is (= :invalid-input (:kind (error-data #(promote/parse-args ["x" "--to" "project"])))))
            (is (= :invalid-input (:kind (error-data #(promote/parse-args [])))))
            (is (= ["x" {:to :built-in :dry-run? true}] (promote/parse-args ["x" "--dry-run" "--to" "built-in"])))))))))

(deftest promote-user-recipe-to-built-in
  (with-directory
    (fn [dir]
      (let [user (io/file dir "config/cj")
            checkout (str dir "/checkout")]
        (write! checkout ".git/HEAD" "ref: refs/heads/main\n")
        (write! checkout "src/clajent/cli.clj" "(ns clajent.cli)")
        (.mkdirs (io/file checkout "recipes"))
        (recipe! (.getPath user) "plain" "(ns cj.user.plain \"Plain.\" (:require [clajent.gh :as gh]))\n")
        (recipe! (.getPath user) "needs-user" "(ns needs-user \"N.\" (:require [user.prompts :as p]))\n")
        (with-redefs [skills/config-dir (constantly user)]
          (is (= (.getCanonicalFile (io/file checkout)) (promote/checkout-root (str checkout "/src/clajent"))))
          (is (= :requires-layer-code (:kind (error-data #(promote/promote! checkout "needs-user" {})))))
          (let [p (promote/promote! (str checkout "/src") "plain" {})]
            (is (= :built-in (:to p)))
            (is (= [(str checkout "/recipes/plain.clj")] (:written p)))
            (is (= ["Add a test for plain in test/clajent/cli_test.clj"] (:next p)))
            (is (= [] (:unrewritten p)))
            (is (= (slurp (io/file user "recipes/plain.clj")) (slurp (io/file checkout "recipes/plain.clj"))))))))))

(deftest promote-reports-run-time-user-code-for-built-in
  (with-directory
    (fn [dir]
      (let [user (io/file dir "config/cj")
            checkout (str dir "/checkout")]
        (write! checkout ".git/HEAD" "ref: refs/heads/main\n")
        (write! checkout "src/clajent/cli.clj" "(ns clajent.cli)")
        (.mkdirs (io/file checkout "recipes"))
        (recipe! (.getPath user) "late" (str "(ns late \"L.\")\n"
                                             "(defn -main [& _] ((requiring-resolve 'user.prompts/x)))\n"))
        (with-redefs [skills/config-dir (constantly user)]
          (is (= [{:path (str checkout "/recipes/late.clj") :line 2 :reason :names-user
                   :text "(defn -main [& _] ((requiring-resolve 'user.prompts/x)))"}]
                 (:unrewritten (promote/promote! checkout "late" {:dry-run? true})))))))))

(deftest promote-rewrites-quoted-symbols
  (is (= "(require 'user.text) #'user.text/s {'user.text/s 1} \"user.text\" project.textual"
         (promote/rewrite "(require 'project.text) #'project.text/s {'project.text/s 1} \"project.text\" project.textual"
                          {'project.text 'user.text}))))

(deftest promote-unrewritten-lines
  (let [text (str "(ns r (:require [project a b] [clojure.string :as str]))\n"
                  ";; see project.clj\n"
                  "(require 'clojure.set)\n"
                  "(alter-var-root #'project.text/s identity)\n"
                  "(require (symbol n))\n"
                  "(require\n"
                  "  'clojure.walk)\n")]
    (is (= [{:path "r.clj" :reason :ns-requires :requires '[project.a project.b]}
            {:path "r.clj" :line 4 :reason :names-project :text "(alter-var-root #'project.text/s identity)"}
            {:path "r.clj" :line 5 :reason :dynamic-load :text "(require (symbol n))"}
            {:path "r.clj" :line 6 :reason :dynamic-load :text "(require"}]
           (promote/unrewritten "r.clj" text)))))

(deftest promote-reports-partial-writes
  (with-directory
    (fn [dir]
      (let [work (str dir "/work")
            user (io/file dir "config/cj")]
        (recipe! (str work "/.cj") "w" "(ns w \"W.\" (:require [project.w]))\n")
        (write! work ".cj/src/project/w.clj" "(ns project.w)\n")
        (write! (.getPath user) "src" "a file where a directory belongs")
        (with-redefs [skills/config-dir (constantly user)]
          (is (= {:kind :write-failed :path (.getPath (io/file user "src/user/w.clj"))
                  :written [(.getPath (io/file user "recipes/w.clj"))]}
                 (error-data #(promote/promote! work "w" {})))))))))

(deftest copy-built-in-recipe
  (with-directory
    (fn [dir]
      (let [work (str dir "/work")
            user (io/file dir "config/cj")
            built-in (.getCanonicalPath (io/file (skills/source-root) "recipes" "review-pr.clj"))
            project-path (str work "/.cj/recipes/review-pr.clj")]
        (with-redefs [skills/config-dir (constantly user)]
          (testing "--dry-run plans the copy into the project and writes nothing"
            (let [p (promote/copy! work "review-pr" {:dry-run? true})]
              (is (= {:recipe "review-pr" :as "review-pr" :from :built-in :to :project :dry-run? true
                      :renames {'cj.recipes.review-pr 'cj.project.review-pr}
                      :files [{:from built-in :to project-path :status :new}]
                      :unrewritten []
                      :shadows [{:layer :built-in :path built-in}]}
                     (dissoc p :note)))
              (is (str/includes? (:note p) "shadows the built-in"))
              (is (not (.exists (io/file project-path))))))
          (testing "the copy renames the ns, keeps the rest, and shadows the built-in"
            (is (= [project-path] (:written (promote/copy! work "review-pr" {}))))
            (let [text (slurp project-path)]
              (is (str/starts-with? text "(ns cj.project.review-pr\n"))
              (is (= (str/replace (slurp built-in) "cj.recipes.review-pr" "cj.project.review-pr") text))
              (is (= (skills/ns-attrs (skills/ns-form (io/file built-in)))
                     (skills/ns-attrs (skills/ns-form (io/file project-path))))
                  ":cj/args, :cj/tier and :cj/examples are kept"))
            (is (= [["review-pr" :built-in false :project] ["review-pr" :project true nil]]
                   (->> (skills/discover-all work :recipes)
                        (filter #(= "review-pr" (:name %)))
                        (mapv (juxt :name :layer :active? :shadowed-by))))))
          (testing "an existing file with other content is not overwritten"
            (spit project-path "edited")
            (is (= {:kind :target-exists :paths [project-path]}
                   (error-data #(promote/copy! work "review-pr" {}))))
            (is (= "edited" (slurp project-path))))
          (testing "--as copies under a new name that shadows nothing"
            (let [p (promote/copy! work "review-pr" {:as "house-review"})]
              (is (= {'cj.recipes.review-pr 'cj.project.house-review} (:renames p)))
              (is (not (contains? p :shadows)))
              (is (str/starts-with? (slurp (str work "/.cj/recipes/house-review.clj")) "(ns cj.project.house-review\n"))))
          (testing "--to user copies into the user recipes directory"
            (let [p (promote/copy! work "work-issues" {:to :user})
                  text (slurp (io/file user "recipes/work-issues.clj"))]
              (is (= [(.getPath (io/file user "recipes/work-issues.clj"))] (:written p)))
              (is (str/starts-with? text "(ns cj.user.work-issues\n"))
              (is (str/includes? text "[cj.recipes.work-issue :as work-issue]") "requires of other built-ins stay")))
          (testing "into the project, a user recipe is the source; a one-word ns is renamed only in the ns form"
            (recipe! (.getPath user) "tidy" "(ns tidy \"Tidy: run cj run tidy.\" (:require [user.helpers :as h]))\n(defn -main [& _] (h/x))\n")
            (let [p (promote/copy! work "tidy" {})]
              (is (= [:user {'tidy 'cj.project.tidy}] [(:from p) (:renames p)]))
              (is (= :ns-requires (:reason (first (:unrewritten p)))) "project code requiring user.* is reported")
              (is (= "(ns cj.project.tidy \"Tidy: run cj run tidy.\" (:require [user.helpers :as h]))\n(defn -main [& _] (h/x))\n"
                     (slurp (str work "/.cj/recipes/tidy.clj"))))))
          (testing "a one-word ns after metadata is renamed; a rename that does not take is an error"
            (recipe! (.getPath user) "meta" "(ns ^:x meta \"M.\")\n(defn -main [& _] 1)\n")
            (promote/copy! work "meta" {})
            (is (= "(ns ^:x cj.project.meta \"M.\")\n(defn -main [& _] 1)\n" (slurp (str work "/.cj/recipes/meta.clj"))))
            (recipe! (.getPath user) "odd" "(ns #_ignored odd \"O.\")\n(defn -main [& _] 1)\n")
            (is (= :rename-failed (:kind (error-data #(promote/copy! work "odd" {})))))
            (is (not (.exists (io/file work ".cj/recipes/odd.clj")))))
          (testing "the note names built-ins that keep requiring the original"
            (is (str/includes? (:note (promote/copy! work "work-issue" {:dry-run? true}))
                               "work-issues require cj.recipes.work-issue and keep using the built-in")))
          (testing "--to user reports a project recipe that shadows the copy"
            (let [p (promote/copy! work "review-pr" {:to :user :dry-run? true})]
              (is (= [{:layer :project :path project-path}] (:shadowed-by p)))
              (is (str/includes? (:note p) "The project recipe review-pr shadows the copy"))))
          (testing "cj copy dispatches and prints the plan"
            (in-dir work
                    #(let [p (read-string (with-out-str (cli/dispatch ["copy" "work-issue" "--as" "fix" "--dry-run"])))]
                       (is (= {:recipe "work-issue" :as "fix" :to :project :dry-run? true}
                              (select-keys p [:recipe :as :to :dry-run?])))))
            (is (str/includes? (with-out-str (cli/dispatch ["copy" "--help"])) "cj copy NAME")))
          (testing "unknown recipes and arguments"
            (is (= :not-found (:kind (error-data #(promote/copy! work "nope" {})))))
            (is (= :not-found (:kind (error-data #(promote/copy! work "tidy" {:to :user}))))
                "a user recipe has no lower layer to copy from into user")
            (is (= :invalid-input (:kind (error-data #(promote/copy! work "review-pr" {:as "../x"})))))
            (is (= :invalid-input (:kind (error-data #(promote/parse-copy-args ["x" "--to" "built-in"])))))
            (is (= :invalid-input (:kind (error-data #(promote/parse-copy-args ["x" "--as"])))))
            (is (= :invalid-input (:kind (error-data #(promote/parse-copy-args [])))))
            (is (= ["x" {:to :user :as "y" :dry-run? true}]
                   (promote/parse-copy-args ["x" "--dry-run" "--as" "y" "--to" "user"])))))))))

(def load-order "The order recipes-require-built-in-recipes' built-ins load in." (atom []))

(deftest recipes-require-built-in-recipes
  (with-directory
    (fn [dir]
      (testing "a project recipe that requires a built-in recipe namespace runs"
        (recipe! (str dir "/.cj") "house-review"
                 (str "(ns cj.project.house-review \"Review with house rules.\"\n"
                      "  (:require [cj.recipes.review-pr :as review-pr] [clojure.string :as str]))\n"
                      "(defn -main [& _]\n"
                      "  [(review-pr/normalize-review {\"findings\" [{\"line\" nil}]})\n"
                      "   (str/includes? (review-pr/prompt {\"title\" \"T\"} {:text \"d\"} \"house rules\") \"Focus: house rules\")])\n"))
        (is (= [{"findings" [{}]} true]
               (recipes/run-recipe (recipe-entry (str dir "/.cj") "house-review") []))))
      (testing "built-ins load before the recipe, after the built-ins they require"
        (let [root (io/file dir "install")
              suffix (str (System/nanoTime))
              base (symbol (str "cj.recipes.cj-test-base-" suffix))
              deeper (symbol (str "cj.recipes.cj-test-deeper-" suffix))]
          (reset! load-order [])
          (write! (.getPath root) (str "recipes/cj-test-deeper-" suffix ".clj")
                  (str "(ns " deeper ")\n(swap! clajent.cli-test/load-order conj :deeper)\n(defn n [] 20)\n"))
          (write! (.getPath root) (str "recipes/cj-test-base-" suffix ".clj")
                  (str "(ns " base " (:require [" deeper " :as d]))\n"
                       "(swap! clajent.cli-test/load-order conj :base)\n(defn n [] (inc (d/n)))\n"))
          (recipe! (str dir "/.cj") "uses-base"
                   (str "(ns cj.project.uses-base \"U.\" (:require [" base " :as b] [cj.recipes.cj-test-absent-" suffix "]))\n"
                        "(defn -main [& _] (* 2 (b/n)))\n"))
          (with-redefs [skills/source-root (constantly root)]
            (is (= :error (try (recipes/run-recipe (recipe-entry (str dir "/.cj") "uses-base") [])
                               (catch Exception _ :error)))
                "a cj.recipes.* name with no built-in file is left for require to report")
            (is (= [:deeper :base] @load-order))
            (is (some? (find-ns base)))
            (recipe! (str dir "/.cj") "uses-base"
                     (str "(ns cj.project.uses-base \"U.\" (:require [" base " :as b]))\n"
                          "(defn -main [& _] (* 2 (b/n)))\n"))
            (is (= 42 (recipes/run-recipe (recipe-entry (str dir "/.cj") "uses-base") [])))
            (is (= [:deeper :base] @load-order) "loaded built-ins are not loaded again")))))))

(def ^:private saved-review
  {:pr 42 :status :completed
   :review {"verdict" "request-changes" "summary" "Two bugs."
            "findings" [{"severity" "high" "file" "src/a.clj" "line" 10 "summary" "Off by one in the loop"}
                        {"severity" "low" "file" "src/b.clj" "summary" "Rename x"}
                        {"severity" "medium" "file" "src/c.clj" "line" 3 "summary" "Missing nil check"}
                        {"severity" "medium" "file" "docs/naming.md" "summary" "Naming is unclear"}]}})

(deftest address-review-selects-findings-and-builds-the-prompt
  (load-file (str (skills/source-root) "/recipes/address-review.clj"))
  (let [parse (ns-resolve 'cj.recipes.address-review 'parse-severities)
        select (ns-resolve 'cj.recipes.address-review 'select-findings)
        read-review (ns-resolve 'cj.recipes.address-review 'read-review)
        prompt (ns-resolve 'cj.recipes.address-review 'prompt)
        args #(recipes/parse-args (:cj/args (skills/ns-attrs (skills/ns-form (io/file (skills/source-root) "recipes" "address-review.clj")))) %)
        findings (get-in saved-review [:review "findings"])]
    (testing "severities"
      (is (= "high,medium" (:findings (args ["42" "--review" "r.edn"]))))
      (is (= ["high" "medium"] (parse "medium, high")))
      (is (= ["high" "medium" "low"] (parse "low,high,medium")))
      (is (= :invalid-input (:kind (error-data #(parse "high,critical")))))
      (is (= :invalid-input (:kind (error-data #(parse ",")))))
      (is (= :invalid-input (:kind (error-data #(args ["42"])))) "--review is required"))
    (testing "filtering keeps review order and drops skipped text"
      (is (= ["src/a.clj" "src/c.clj" "docs/naming.md"] (mapv #(get % "file") (select findings ["high" "medium"] nil))))
      (is (= 4 (count (select findings ["high" "medium" "low"] nil))))
      (is (= ["src/a.clj" "src/c.clj"] (mapv #(get % "file") (select findings ["high" "medium"] ["naming"]))))
      (let [skip (:skip (args ["42" "--review" "r" "--skip" "nil" "--skip" "naming"]))]
        (is (= ["nil" "naming"] skip))
        (is (= ["src/a.clj"] (mapv #(get % "file") (select findings ["high" "medium"] skip))))))
    (with-directory
      (fn [dir]
        (let [path (write! dir "review.edn" (pr-str saved-review))]
          (testing "a saved review is read and checked against the PR"
            (is (= saved-review (read-review (str path) 42)))
            (is (= :invalid-input (:kind (error-data #(read-review (str path) 7)))))
            (is (= :invalid-input (:kind (error-data #(read-review (str dir "/missing.edn") 42)))))
            (write! dir "bad.edn" "{:pr 42 :text \"no structured output\"}")
            (is (= :invalid-input (:kind (error-data #(read-review (str dir "/bad.edn") 42))))))
          (testing "the prompt numbers the selected findings with file and line"
            (let [p (prompt {"title" "Fix it" "headRefName" "issue-1" "baseRefName" "main" "body" "Closes #1."}
                            (select (get-in (read-review (str path) 42) [:review "findings"]) ["high" "medium"] ["naming"])
                            {:text "diff --git a/x b/x\n" :truncated? false} false)]
              (is (str/includes? p "1. [high] src/a.clj:10: Off by one in the loop\n2. [medium] src/c.clj:3: Missing nil check\n\n"))
              (is (not (str/includes? p "Rename x")))
              (is (not (str/includes? p "Naming is unclear")))
              (is (str/includes? p "Run the project's checks"))
              (is (str/includes? p "Do not commit, push"))
              (is (str/includes? p "Branch: issue-1 -> main"))
              (is (str/includes? p "Description:\nCloses #1."))
              (is (str/ends-with? p "Diff:\ndiff --git a/x b/x\n")))))))))

(deftest address-review-returns-structured-results-through-the-double
  (load-file (str (skills/source-root) "/recipes/address-review.clj"))
  (with-directory
    (fn [dir]
      (let [repo (issues-repo! dir)
            g #(apply clajent.git/git repo "-c" "user.email=t@example.invalid" "-c" "user.name=T"
                      "-c" "commit.gpgSign=false" "-c" "core.hooksPath=/dev/null" %&)
            binary (.getCanonicalPath (io/file "test/fixtures/provider.py"))
            review (str (write! dir "review.edn" (pr-str saved-review)))
            main (ns-resolve 'cj.recipes.address-review '-main)
            real clajent.core/run!
            seen (atom [])
            fixture (atom nil)
            head-oid (atom nil)
            diff-out (atom "diff --git a/a.txt b/a.txt\n")
            view {"number" 42 "title" "Fix it" "headRefName" "issue-1-fix" "baseRefName" "main" "body" "Body."}
            run (fn [opts]
                  (with-redefs [skills/config-dir (constantly (io/file dir "no-user"))
                                clajent.gh/pr-view (fn [n {:keys [fields]}]
                                                     (swap! seen conj [:view fields])
                                                     (assoc view "number" n
                                                            "headRefOid" (or @head-oid (clojure.string/trim (g "rev-parse" "HEAD")))))
                                clajent.gh/run (fn [args _] (swap! seen conj [:gh args]) {:out @diff-out})
                                clajent.core/run! (fn [request & [execution-options]]
                                                    (swap! seen conj [:request (select-keys request [:provider :output-schema :prompt :provider-options])])
                                                    (spit (str repo "/fixture.json") (json/write-str @fixture))
                                                    (real request (assoc execution-options :binary binary)))]
                    (in-dir repo #(main (merge {:pr 42 :review review :findings "high,medium" :provider :codex :no-gate true} opts)))))]
        (.setExecutable (io/file binary) true)
        (write! repo ".gitignore" double-files)
        (g "add" ".gitignore")
        (g "commit" "-q" "-m" "ignore")
        (testing "the wrong branch is refused before any turn"
          (is (= :wrong-branch (:kind (error-data #(run {})))))
          (is (not-any? #(= :request (first %)) @seen)))
        (g "switch" "-q" "-c" "issue-1-fix")
        (testing "a HEAD that is not the PR's head commit is refused before any turn"
          (reset! seen [])
          (reset! head-oid "0000000000000000000000000000000000000000")
          (is (= :stale-branch (:kind (error-data #(run {})))))
          (is (some #(= :view (first %)) @seen))
          (is (some #(= "headRefOid" %) (some #(when (= :view (first %)) (second %)) @seen)))
          (is (not-any? #(= :request (first %)) @seen))
          (reset! head-oid nil))
        (testing "an empty PR diff is refused before any turn"
          (reset! seen [])
          (reset! diff-out "  \n")
          (is (= :empty-diff (:kind (error-data #(run {})))))
          (is (not-any? #(= :request (first %)) @seen))
          (reset! diff-out "diff --git a/a.txt b/a.txt\n"))
        (testing "a dirty worktree is refused before reading the PR"
          (reset! seen [])
          (write! repo "dirty.txt" "x")
          (is (= :dirty-worktree (:kind (error-data #(run {})))))
          (is (empty? @seen))
          (io/delete-file (io/file repo "dirty.txt")))
        (testing "a blank --skip is refused rather than skipping every finding"
          (is (= :invalid-input (:kind (error-data #(run {:skip [""]})))))
          (is (= :invalid-input (:kind (error-data #(run {:skip ["naming" " "]}))))))
        (testing "nothing selected runs no turn"
          (reset! seen [])
          (let [result (run {:findings "low" :skip ["Rename"]})]
            (is (= {:pr 42 :status :nothing-to-do :findings {:selected 0 :total 4 :severities ["low"]} :addressed []} result))
            (is (empty? @seen))))
        (testing "the structured output maps back to the selected findings"
          (reset! seen [])
          (reset! fixture {"write_file" "a.txt"
                           "data" {"summary" "Fixed one; checks pass."
                                   "addressed" [{"finding" 2 "status" "declined" "note" "Already checked by the caller."}
                                                {"finding" 1 "status" "fixed" "note" "Loop bound corrected."}
                                                {"finding" 9 "status" "fixed" "note" "Not a finding."}]}})
          (let [result (run {:skip ["naming"]})]
            (is (= :completed (:status result)))
            (is (= [:codex] (keep #(when (= :request (first %)) (:provider (second %))) @seen)))
            (is (= @(ns-resolve 'cj.recipes.address-review 'schema)
                   (some #(when (= :request (first %)) (:output-schema (second %))) @seen)))
            (is (some #(= [:gh ["pr" "diff" "42"]] %) @seen))
            (is (= {:selected 2 :total 4 :severities ["high" "medium"]} (:findings result)))
            (is (= [{:finding (get-in saved-review [:review "findings" 0]) :status :fixed :note "Loop bound corrected."}
                    {:finding (get-in saved-review [:review "findings" 2]) :status :declined :note "Already checked by the caller."}]
                   (:addressed result)))
            (is (= "issue-1-fix" (:branch result)))
            (is (= #{"a.txt"} (set (map :path (:diff-stat result)))))
            (is (not (contains? result :data)))
            (is (not (contains? result :warnings)))))
        (testing "findings the turn does not report are unclear"
          (g "checkout" "--" "a.txt")
          (reset! fixture {"data" {"summary" "Ran out of time."
                                   "addressed" [{"finding" 1 "status" "maybe" "note" "?"}]}})
          (is (= [:unclear :unclear :unclear] (mapv :status (:addressed (run {}))))))
        (testing "no structured output warns, alongside a fallback warning, and --repo reaches gh pr diff"
          (reset! seen [])
          ;; A Claude turn without structured_output fails; a null one completes with nil :data.
          (reset! fixture {"text" "Done." "data" nil})
          (let [result (with-redefs [clajent.cli.config/fallback (constantly {:warning "Fallback tier unusable."})]
                         (run {:provider :claude :repo "o/r"}))]
            (is (= :completed (:status result)))
            (is (= [:unclear :unclear :unclear] (mapv :status (:addressed result))))
            (is (= ["The turn returned no structured output; every finding is :unclear."
                    "Fallback tier unusable."]
                   (:warnings result)))
            (is (some #(= [:gh ["pr" "diff" "42" "--repo" "o/r"]] %) @seen))))
        (testing "--budget-usd caps the Claude turn and the result reports its cost"
          (reset! seen [])
          (reset! fixture {"data" {"summary" "Nothing to change." "addressed" []} "cost" 0.4})
          (let [result (run {:provider :claude :budget-usd 1.0})]
            (is (= [1M] (keep #(when (= :request (first %)) (get-in (second %) [:provider-options :max-budget-usd])) @seen)))
            (is (= {:limit 1M :spent 0.4M} (:budget result)))
            (is (= 0.4M (:cost-usd result)))
            (is (decimal? (:cost-usd result)))))
        (testing "a Codex turn under a budget warns"
          (reset! fixture {"data" {"summary" "Nothing to change." "addressed" []}})
          (let [result (run {:budget-usd 1.0})]
            (is (= {:limit 1M :spent 0M} (:budget result)))
            (is (some #(clojure.string/includes? % "Codex reports no cost") (:warnings result)))))))))
