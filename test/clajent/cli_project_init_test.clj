(ns clajent.cli-project-init-test
  (:require [clajent.cli :as cli]
            [clajent.cli-support :refer [in-dir]]
            [clajent.cli.config :as config]
            [clajent.cli.init :as init]
            [clajent.cli.project :as project]
            [clajent.gh]
            [clajent.git :as git]
            [clajent.tools-test-support :refer [with-directory write! error-data]]
            [clajent.worktree :as worktree]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- g [cwd & args]
  (apply git/git cwd "-c" "user.email=t@example.invalid" "-c" "user.name=T"
         "-c" "commit.gpgSign=false" "-c" "core.hooksPath=/dev/null" args))

(defn- repo!
  "A Git repository at dir/name holding files ({path text}) in one commit."
  ([dir files] (repo! dir "repo" files))
  ([dir name files]
   (let [repo (str dir "/" name)]
     (doseq [[path text] files] (write! repo path text))
     (when (empty? files) (write! repo "a.txt" "a"))
     (g repo "init" "-q" "--initial-branch=main")
     (g repo "add" "-A")
     (g repo "commit" "-q" "-m" "init")
     repo)))

(defn- argvs [plan] (mapv :argv (:gates plan)))

(defn- file-entry [plan path] (first (filter #(= path (:path %)) (:files plan))))

(def workflow
  (str "name: CI\n"
       "on:\n  push:\n    branches: [main]\n  pull_request:\n"
       "jobs:\n"
       "  test:\n"
       "    runs-on: ubuntu-latest\n"
       "    steps:\n"
       "      - uses: actions/checkout@v4\n"
       "        with:\n          fetch-depth: 0\n"
       "      - name: Install\n        run: sudo apt-get install -y libfoo\n"
       "      - name: Readme # present\n        run: test -f README.md\n"
       "      - run: |\n          echo one\n          echo \"two\"\n"
       "      - name: Folded\n        working-directory: sub\n        run: >-\n          echo\n          folded\n"
       "      - if: matrix.os == 'linux'\n        run: echo linux\n"
       "      -   name: \"Quoted\"\n          run: 'echo ''hi'''\n"
       "  matrix:\n"
       "    steps:\n"
       "    - run: echo ${{ matrix.x }}\n"
       "    - run: test -f README.md # again\n"
       "    - shell: pwsh\n      run: Write-Output hi\n"))

(deftest reads-workflow-steps-and-triggers
  (is (= [{"uses" "actions/checkout@v4" "with" "fetch-depth: 0"}
          {"name" "Install" "run" "sudo apt-get install -y libfoo"}
          {"name" "Readme" "run" "test -f README.md"}
          {"run" "echo one\necho \"two\""}
          {"name" "Folded" "working-directory" "sub" "run" "echo folded"}
          {"if" "matrix.os == 'linux'" "run" "echo linux"}
          {"name" "Quoted" "run" "echo 'hi'"}
          {"run" "echo ${{ matrix.x }}"}
          {"run" "test -f README.md"}
          {"shell" "pwsh" "run" "Write-Output hi"}]
         (project/workflow-steps workflow)))
  (is (= [{"run" "make check"}] (project/workflow-steps "jobs:\n  a:\n    steps:\n    -\n      run: make check\n"))
      "an item whose keys start on the next line")
  (testing "a workflow runs on changes for pull_request, or push without a tags filter"
    (is (project/checks-changes? (project/workflow-triggers workflow)))
    (is (project/checks-changes? (project/workflow-triggers "on: [push, pull_request]\njobs: {}\n")))
    (is (project/checks-changes? (project/workflow-triggers "\"on\":\n  push:\n    tags-ignore: ['v*']\n")))
    (is (not (project/checks-changes? (project/workflow-triggers "on:\n  push:\n    tags: ['v*']\n"))))
    (is (not (project/checks-changes? (project/workflow-triggers "on:\n  pull_request_target:\n  release:\n"))))
    (is (not (project/checks-changes? (project/workflow-triggers "name: x\njobs: {}\n"))))))

(deftest gates-from-each-toolchain
  (with-directory
    (fn [dir]
      (let [plan-of (fn [name files] (project/plan (repo! dir name files)))]
        (testing "Cargo: fmt, clippy with -D warnings, build and test, and Rust files in the em dash step"
          (let [plan (plan-of "cargo" {"Cargo.toml" "[package]\nname = \"x\"\n" "src/lib.rs" "" "tests/main.rs" ""
                                       "README.md" "# x\n" "CHANGELOG.md" ""})
                text (:text (file-entry plan ".cj/recipes/check.clj"))]
            (is (= [["cargo" "fmt" "--all" "--" "--check"] ["cargo" "clippy" "--all-targets" "--" "-D" "warnings"]
                    ["cargo" "build"] ["cargo" "test"]]
                   (argvs plan)))
            (is (= [:cargo-fmt :cargo-clippy :cargo-build :cargo-test] (mapv :name (:gates plan))))
            (is (= {:toolchains [:cargo] :workflows [] :merge-friendly ["CHANGELOG.md" "README.md" "tests/main.rs"]
                    :base "origin/main"}
                   (:detected plan)))
            (is (str/includes? text "{:failures checks/cargo-failures}"))
            (is (str/includes? text "{:pathspecs [\"*.md\" \"*.clj\" \"*.edn\" \"*.json\" \"*.rs\" \"*.toml\"]}"))
            (is (str/includes? text "Written by cj project init from Cargo.toml."))))
        (testing "bb.edn's test task and deps.edn's :test alias"
          (let [plan (plan-of "clj" {"bb.edn" "{:tasks {test {:task (println #(inc %))}}}"
                                     "deps.edn" "{:aliases {:test {:exec-fn x/y}}}"
                                     "test/x/test_runner.clj" ""})]
            (is (= [["bb" "test"] ["clojure" "-X:test"]] (argvs plan)))
            (is (= ["test/x/test_runner.clj"] (get-in plan [:detected :merge-friendly])))
            (is (str/includes? (:text (file-entry plan ".cj/recipes/check.clj")) "checks/clojure-test-failures")))
          (is (= [["clojure" "-M:test"]] (argvs (plan-of "deps" {"deps.edn" "{:aliases {:test {:main-opts [\"-m\" \"r\"]}}}"})))))
        (testing "package.json's lint and test scripts with the lockfile's package manager"
          (is (= [["pnpm" "run" "lint"] ["pnpm" "run" "test"]]
                 (argvs (plan-of "pnpm" {"package.json" "{\"scripts\": {\"test\": \"vitest\", \"lint\": \"eslint .\"}}"
                                         "pnpm-lock.yaml" ""}))))
          (is (= [] (argvs (plan-of "npm" {"package.json" "{\"scripts\": {\"test\": \"echo \\\"Error: no test specified\\\" && exit 1\"}}"})))
              "npm's placeholder test script is not a gate"))
        (testing "pytest and ruff only when pyproject.toml configures them, through uv with uv.lock"
          (is (= [["uv" "run" "ruff" "check" "."] ["uv" "run" "pytest"]]
                 (argvs (plan-of "py" {"pyproject.toml" "[project]\nname = \"x\"\n\n[tool.ruff]\n\n[tool.pytest.ini_options]\n"
                                       "uv.lock" ""}))))
          (is (= [["pytest"]] (argvs (plan-of "py2" {"pyproject.toml" "[project.optional-dependencies]\ndev = [\"pytest>=8\"]\n"}))))
          (is (= [] (argvs (plan-of "py3" {"pyproject.toml" "[project]\nname = \"x\"\n"})))))
        (testing "go vet and go test"
          (is (= [["go" "vet" "./..."] ["go" "test" "./..."]] (argvs (plan-of "go" {"go.mod" "module x\n"})))))
        (testing "a Makefile check target, else test, only without another toolchain"
          (is (= [["make" "check"]] (argvs (plan-of "make" {"Makefile" "CHECK := 1\ntest:\n\ttrue\ncheck: test\n"}))))
          (is (= [["make" "test"]] (argvs (plan-of "make2" {"Makefile" "check := 1\ntest:\n\ttrue\n"}))))
          (is (= [["go" "vet" "./..."] ["go" "test" "./..."]]
                 (argvs (plan-of "go-make" {"go.mod" "module x\n" "Makefile" "check:\n\tgo test\n"})))))
        (testing "with nothing detected the check has only the em dash and commit steps, and a note says so"
          (let [plan (plan-of "none" {"notes.txt" "x"})]
            (is (= [] (:gates plan)))
            (is (= 1 (count (:notes plan))))
            (is (str/includes? (:text (file-entry plan ".cj/recipes/check.clj"))
                               "[[:em-dashes #(checks/em-dashes root"))))))))

(defn- load-check!
  "Load generated check recipe text under a fresh namespace, so it does not
  replace this repository's own cj.project.check; return its -main."
  [text]
  (let [ns-name (str "cj.project.check-fixture-" (random-uuid))]
    (load-string (str/replace-first text "(ns cj.project.check" (str "(ns " ns-name)))
    (ns-resolve (symbol ns-name) '-main)))

(deftest gates-from-a-ci-workflow-and-a-check-that-runs
  (with-directory
    (fn [dir]
      (let [repo (repo! dir {".github/workflows/ci.yml" workflow
                             ".github/workflows/release.yml" "on:\n  push:\n    tags: ['v*']\njobs:\n  r:\n    steps:\n      - run: cargo publish\n"
                             "Cargo.toml" "[package]\n" "README.md" "# x\n" "sub/keep.txt" ""})
            plan (project/plan repo)]
        (is (= [{:name :readme :argv ["test" "-f" "README.md"] :source ".github/workflows/ci.yml"}
                {:name :echo-one :argv ["bash" "-eo" "pipefail" "-c" "echo one\necho \"two\""] :source ".github/workflows/ci.yml"}
                {:name :folded :argv ["echo" "folded"] :dir "sub" :source ".github/workflows/ci.yml"}
                {:name :quoted :argv ["bash" "-eo" "pipefail" "-c" "echo 'hi'"] :source ".github/workflows/ci.yml"}]
               (:gates plan))
            "workflow steps win over the toolchain, repeats are dropped, and shell syntax runs in bash")
        (is (= [".github/workflows/ci.yml"] (get-in plan [:detected :workflows])))
        (is (= [{:file ".github/workflows/release.yml" :reason :not-run-on-changes}]
               (get-in plan [:detected :ignored-workflows])))
        (is (= [:setup :conditional :expression :shell] (mapv :reason (:skipped-steps plan))))
        (is (= [:cargo] (get-in plan [:detected :toolchains])))
        (testing "the check recipe reads as Clojure, documents its steps and runs them"
          (let [text (:text (file-entry plan ".cj/recipes/check.clj"))
                main (load-check! text)
                report (in-dir repo #(main))]
            (is (str/includes? text "  - :folded     echo folded (in sub)\n"))
            (is (str/includes? text "Written by cj project init from the run: steps of .github/workflows/ci.yml."))
            (is (str/includes? text "(checks/command (str root \"/\" \"sub\") [\"echo\" \"folded\"])"))
            (is (= repo (:root report)))
            (is (true? (:ok? report)) (pr-str report))
            (is (= [:readme :echo-one :folded :quoted :em-dashes :commits] (keys (:steps report))))
            (is (= "one\ntwo\n" (get-in report [:steps :echo-one :out])))
            (is (= [:commits] (:skipped report)) "origin/main does not exist here")))
        (testing "cj.edn turns on the Stop gate and lists merge-friendly files"
          (let [text (:text (file-entry plan ".cj/cj.edn"))]
            (is (= {:stop {:recipe 'check :when :dirty} :recipes {'plan-issues {:merge-friendly ["README.md"]}}}
                   (edn/read-string text)))
            (write! repo ".cj/cj.edn" text)
            (is (= ["README.md"] (get-in (config/read-file (io/file repo ".cj/cj.edn")) [:recipes 'plan-issues :merge-friendly])))
            (io/delete-file (io/file repo ".cj/cj.edn"))))
        (testing "AGENTS.md lists the layout, the steps and the conventions"
          (let [text (:text (file-entry plan "AGENTS.md"))]
            (is (str/starts-with? text "# Working on repo\n"))
            (is (str/includes? text "| `Cargo.toml` | Cargo manifest |\n| `.github/` | GitHub workflows and templates |\n| `sub/` |  |\n| `.cj/` |"))
            (is (str/includes? text "- `echo folded (in sub)`\n"))
            (is (str/includes? text "- `echo one ...`\n"))
            (is (str/includes? text "open a pull request against `main`"))
            (is (not (re-find #"[\u2014]" text)))))))))

(deftest init-writes-what-is-missing-on-a-branch-and-opens-a-draft
  (with-directory
    (fn [dir]
      (let [repo (repo! dir {"go.mod" "module x\n" "AGENTS.md" "# Ours\n" "README.md" "# x\n"})
            remote (str dir "/remote.git")
            wt (str dir "/repo.worktrees/cj-project-init")
            gh-calls (atom [])
            checks (atom [])
            emitted (atom [])
            run (fn [args]
                  (with-redefs [clajent.gh/run (fn [args _]
                                                 (swap! gh-calls conj args)
                                                 {:exit 0 :out "https://github.com/o/r/pull/5\n"})]
                    (project/command repo args #(swap! emitted conj %)
                                     {:run-check (fn [path] (swap! checks conj path) {:ok? true :exit 0 :failed [] :skipped []})})))]
        (git/git dir "init" "-q" "--bare" remote)
        (git/git repo "remote" "add" "origin" remote)
        (doseq [[k v] {"user.email" "t@example.invalid" "user.name" "T" "commit.gpgSign" "false" "core.hooksPath" "/dev/null"}]
          (git/git repo "config" k v))
        (testing "--dry-run prints the plan and writes nothing"
          (is (nil? (run ["init" "--dry-run"])))
          (let [plan (first @emitted)]
            (is (true? (:dry-run? plan)))
            (is (= [{:path ".cj/recipes/check.clj" :action :create} {:path ".cj/cj.edn" :action :create}
                    {:path "AGENTS.md" :action :exists}]
                   (mapv #(dissoc % :text) (:files plan)))))
          (is (not (.exists (io/file repo ".cj"))))
          (is (not (worktree/branch-exists? repo "cj-project-init")))
          (is (empty? @gh-calls)))
        (testing "init writes the missing files in a worktree, opens a draft and runs the check there"
          (reset! emitted [])
          (let [result (run ["init" "--dir" "."])]
            (is (false? (:dry-run? (first @emitted))) "the plan comes first")
            (is (= {:root repo :branch "cj-project-init" :worktree wt
                    :pr {:number 5 :url "https://github.com/o/r/pull/5"}
                    :written [".cj/recipes/check.clj" ".cj/cj.edn"]
                    :check {:ok? true :exit 0 :failed [] :skipped []}}
                   (dissoc result :commit)))
            (is (= (:commit result) (git/resolve-commit remote "refs/heads/cj-project-init")))
            (is (= [wt] @checks))
            (is (= "chore: set up the repository for cj" (:subject (first (git/log wt {:n 1})))))
            (is (= #{".cj/recipes/check.clj" ".cj/cj.edn"}
                   (set (str/split-lines (git/git wt "diff" "--name-only" "HEAD~1" "HEAD")))))
            (is (= "# Ours\n" (slurp (io/file wt "AGENTS.md"))) "an existing file is left alone")
            (is (str/includes? (slurp (io/file wt ".cj/recipes/check.clj")) "[\"go\" \"test\" \"./...\"]"))
            (let [[[_ _ _ _ _ _ t _ body]] @gh-calls]
              (is (= ["pr" "create" "--draft" "--head" "cj-project-init"] (subvec (first @gh-calls) 0 5)))
              (is (= "chore: set up the repository for cj" t))
              (is (str/includes? body "- `.cj/recipes/check.clj`: the steps `cj run check` runs\n"))
              (is (str/includes? body "- `go vet ./...`\n")))
            (is (not (.exists (io/file repo ".cj"))) "the checkout it ran from is unchanged")
            (is (= "main" (str/trim (git/git repo "branch" "--show-current"))))))
        (testing "a second run refuses the existing branch before writing anything"
          (reset! gh-calls [])
          (is (= :already-exists (:kind (error-data #(run ["init"])))))
          (is (empty? @gh-calls)))
        (testing "nothing to write makes no branch"
          (let [full (repo! dir "full" {".cj/recipes/check.clj" "(ns cj.project.check)" ".cj/cj.edn" "{}" "AGENTS.md" "x"})
                result (project/apply! (project/plan full) {:run-check (fn [_] (throw (ex-info "not run" {})))})]
            (is (= [] (:written result)))
            (is (not (worktree/branch-exists? full "cj-project-init")))))
        (testing "arguments"
          (doseq [args [[] ["nope"] ["init" "--nope"] ["init" "--dir"] ["init" "--dir" (str dir "/missing")]]]
            (is (= :invalid-input (:kind (error-data #(project/command repo args identity)))) (pr-str args)))
          (is (= :not-a-repo (:kind (error-data #(project/command dir ["init" "--dry-run"] identity)))))
          (is (str/includes? (with-out-str (in-dir repo #(cli/dispatch ["project" "--help"]))) "cj project init")))))))

(deftest doctor-suggests-project-init
  (with-directory
    (fn [dir]
      (let [repo (repo! dir {"a.txt" "a"})]
        (write! dir "plain/x.txt" "x")
        (is (nil? (project/doctor (str dir "/plain"))) "nothing outside a repository")
        (is (= repo (:root (project/doctor repo))))
        (is (false? (:check-recipe? (project/doctor repo))))
        (is (str/includes? (:hint (project/doctor repo)) "cj project init"))
        (write! repo ".cj/recipes/check.clj" "(ns cj.project.check)")
        (is (= {:root repo :check-recipe? true} (project/doctor repo)))
        (is (= {:root repo :check-recipe? true}
               (:project (with-redefs [clajent.cli.config/codex-config-file (constantly (io/file "/nonexistent/codex.toml"))
                                       init/sign-in-status (constantly {:signed-in? true})]
                           (init/doctor repo)))))))))
