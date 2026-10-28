(ns clajent.cli-test
  (:require [clajent.cli :as cli]
            [clajent.cli.init :as init]
            [clajent.cli.skills :as skills]
            [clajent.tools-test-support :refer [with-directory write! error-data]]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- entry! [root entry-name description main]
  (when description
    (write! root (str entry-name "/SKILL.md")
            (str "---\nname: " entry-name "\ndescription: " description "\n---\n\n# " entry-name "\n")))
  (when main (write! root (str entry-name "/main.clj") main)))

(deftest parses-frontmatter
  (is (= {:name "x" :description "Does a thing: well"}
         (skills/parse-frontmatter "---\nname: x\ndescription: \"Does a thing: well\"\n---\nbody")))
  (is (= {} (skills/parse-frontmatter "# no frontmatter"))))

(deftest later-layers-override-earlier-ones
  (with-directory
    (fn [dir]
      (entry! (str dir "/a") "shared" "from a" nil)
      (entry! (str dir "/a") "only-a" "a only" nil)
      (entry! (str dir "/b") "shared" "from b" "(ns t.shared)\n(defn -main [& _] :b)")
      (entry! (str dir "/b") "eval" "an ordinary name now" nil)
      (entry! (str dir "/b") "script" nil "(ns t.script \"Prints a thing.\\nMore detail.\")\n(defn -main [& _] 1)")
      (.mkdirs (io/file dir "b" "empty"))
      (let [found (skills/discover-layers [[:built-in (io/file dir "a")]
                                           [:project (io/file dir "b")]
                                           [:user (io/file dir "missing")]])
            shared (skills/find-entry (skills/recipes found) "shared")]
        (is (= ["eval" "only-a" "shared"] (mapv :name (skills/skills found))))
        (is (= ["script" "shared"] (mapv :name (skills/recipes found))))
        (is (= {:description "from b" :layer :project :doc-layer :project} (select-keys shared [:description :layer :doc-layer :mismatch?])))
        (testing "a recipe without SKILL.md takes the first line of its ns docstring"
          (is (= "Prints a thing." (:description (skills/find-entry (skills/recipes found) "script")))))))))

(deftest runs-a-recipe
  (with-directory
    (fn [dir]
      (entry! dir "echo" "echo" "(ns t.echo-skill)\n(defn -main [& args] {:args (vec args)})")
      (entry! dir "bad" "bad" "(def x 1)")
      (let [found (skills/recipes (skills/discover-layers [[:project (io/file dir)]]))
            by-name (into {} (map (juxt :name identity)) found)]
        (is (= {:args ["1" "two"]} (skills/run-recipe (by-name "echo") ["1" "two"])))
        (is (= :invalid-recipe (:kind (error-data #(skills/run-recipe (by-name "bad") [])))))
        (is (str/includes? (skills/recipe-help (by-name "echo")) "cj run echo"))))))

(deftest built-ins-are-present
  (let [found (skills/discover-layers [[:built-in (io/file (skills/source-root) "skills")]])]
    (is (= ["cj" "review-pr" "work-issue"] (mapv :name (skills/skills found))))
    (is (= ["review-pr" "work-issue"] (mapv :name (skills/recipes found))))
    (is (every? :description (concat (skills/skills found) (skills/recipes found))))))

(deftest evaluates-forms-with-aliases
  (is (= 3 (cli/eval-forms "(def x 1) (+ x 2)")))
  (is (= "a-b" (cli/eval-forms "(str/join \"-\" [\"a\" \"b\"])")))
  (is (fn? (cli/eval-forms "git/status"))))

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
      "a skill without main.clj is not a recipe")
  (is (str/includes? (with-out-str (cli/dispatch ["skills" "cj"])) "# cj"))
  (is (str/includes? (with-out-str (cli/dispatch ["skill" "cj"])) "# cj"))
  (is (str/includes? (with-out-str (cli/dispatch ["run" "review-pr" "--help"])) "cj run review-pr"))
  (is (str/includes? (with-out-str (cli/dispatch ["run"])) "work-issue"))
  (is (str/includes? (with-out-str (cli/dispatch ["help"])) "Usage:"))
  (is (str/includes? (with-out-str (cli/dispatch ["run" "--help"])) "Usage:"))
  (is (str/includes? (with-out-str (cli/dispatch ["skills" "-h"])) "Usage:")))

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
  (let [report (init/doctor (System/getProperty "user.dir"))]
    (is (= #{:bb-version :source-root :tools :plugin :skills :recipes :mismatched} (set (keys report))))
    (is (some #{"review-pr"} (:recipes report)))
    (is (some #{"review-pr"} (:skills report)))))

(deftest built-in-recipe-helpers
  (load-file (str (skills/source-root) "/skills/review-pr/main.clj"))
  (load-file (str (skills/source-root) "/skills/work-issue/main.clj"))
  (let [review-args (ns-resolve 'cj.recipes.review-pr 'parse-args)
        work-args (ns-resolve 'cj.recipes.work-issue 'parse-args)
        slug (ns-resolve 'cj.recipes.work-issue 'slug)]
    (is (= {:provider :codex :pr 42 :focus "tests"} (review-args ["42" "--provider" "codex" "--focus" "tests"])))
    (is (= :invalid-input (:kind (error-data #(review-args ["42" "--provider"])))))
    (is (= {:provider :claude :issue 7 :branch "b"} (work-args ["7" "--branch" "b"])))
    (is (= "fix-the-thing" (slug "Fix: the thing!")))
    (is (= "work" (slug "???")))
    (is (= "feat-add-a-cj-project-skill-that-lists" (slug "feat: add a cj project skill that lists bb tasks as EDN")))
    (is (= (apply str (repeat 40 "a")) (slug (apply str (repeat 50 "a")))))
    (is (not (str/ends-with? (slug (apply str (repeat 10 "abcd "))) "-")))))

(deftest all-entries-show-shadowing
  (with-directory
    (fn [dir]
      (entry! (str dir "/built-in") "review-pr" "built-in" "(ns t.a)\n(defn -main [& _] :built-in)")
      (entry! (str dir "/user") "review-pr" "user" "(ns t.b)\n(defn -main [& _] :user)")
      (entry! (str dir "/project") "review-pr" "project" "(ns t.c)\n(defn -main [& _] :project)")
      (entry! (str dir "/user") "mine" "user only" nil)
      (let [layer-dirs [[:built-in (io/file dir "built-in")] [:user (io/file dir "user")]
                        [:project (io/file dir "project")]]
            active (skills/discover-layers layer-dirs)
            all (skills/with-shadowing (filterv :skill? (skills/all-entries layer-dirs)))]
        (is (= :project (:layer (skills/find-entry (skills/recipes active) "review-pr"))))
        (is (= :project (skills/run-recipe (skills/find-entry (skills/recipes active) "review-pr") [])))
        (is (= [["mine" :user true nil]
                ["review-pr" :built-in false :project]
                ["review-pr" :user false :project]
                ["review-pr" :project true nil]]
               (mapv (juxt :name :layer :active? :shadowed-by) all)))))))

(deftest skills-and-recipes-shadow-separately
  (with-directory
    (fn [dir]
      (entry! (str dir "/built-in") "review-pr" "built-in doc" "(ns t.d)\n(defn -main [& _] :built-in)")
      (entry! (str dir "/built-in") "work-issue" "built-in doc" "(ns t.e)\n(defn -main [& _] :built-in)")
      (testing "example 1: a user recipe with no doc keeps the built-in doc, flagged"
        (entry! (str dir "/user") "review-pr" nil "(ns t.f \"My review.\")\n(defn -main [& _] :user)"))
      (testing "example 2: a project doc with no recipe keeps the built-in recipe, flagged"
        (entry! (str dir "/project") "work-issue" "project doc" nil))
      (let [found (skills/discover-layers [[:built-in (io/file dir "built-in")] [:user (io/file dir "user")]
                                           [:project (io/file dir "project")]])
            recipe #(skills/find-entry (skills/recipes found) %)
            skill #(skills/find-entry (skills/skills found) %)]
        (is (= {:layer :user :doc-layer :built-in :mismatch? true :description "My review."}
               (select-keys (recipe "review-pr") [:layer :doc-layer :mismatch? :description])))
        (is (= :user (skills/run-recipe (recipe "review-pr") [])))
        (is (= {:layer :built-in :recipe-layer :user :mismatch? true}
               (select-keys (skill "review-pr") [:layer :recipe-layer :mismatch?])))
        (is (= {:layer :built-in :doc-layer :project :mismatch? true}
               (select-keys (recipe "work-issue") [:layer :doc-layer :mismatch?])))
        (is (= {:layer :project :description "project doc"}
               (select-keys (skill "work-issue") [:layer :description])))
        (let [help (skills/recipe-help (recipe "review-pr"))]
          (is (str/includes? help "My review."))
          (is (str/includes? help "from the built-in layer"))
          (is (str/includes? help "built-in doc")))))))
