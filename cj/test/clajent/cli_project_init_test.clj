(ns clajent.cli-project-init-test
  (:require [clajent.checks :as checks]
            [clajent.cli :as cli]
            [clajent.cli-support :refer [in-dir]]
            [clajent.cli.config :as config]
            [clajent.cli.hooks :as hooks]
            [clajent.cli.init :as init]
            [clajent.cli.project :as project]
            [clajent.cli.recipes :as recipes]
            [clajent.cli.skills :as skills]
            [clajent.gh]
            [clajent.git :as git]
            [clajent.tools-test-support :refer [with-directory write! error-data]]
            [clajent.worktree :as worktree]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- repo!
  "A Git repository at dir/name holding files ({path text}) in one commit on
  main, with a committer identity configured."
  ([dir files] (repo! dir "repo" files))
  ([dir name files]
   (let [repo (str dir "/" name)]
     (doseq [[path text] files] (write! repo path text))
     (when (empty? files) (write! repo "a.txt" "a"))
     (git/git dir "init" "-q" "--initial-branch=main" repo)
     (doseq [[k v] {"user.email" "t@example.invalid" "user.name" "T" "commit.gpgSign" "false" "core.hooksPath" "/dev/null"}]
       (git/git repo "config" k v))
     (git/git repo "add" "-A")
     (git/git repo "commit" "-q" "-m" "init")
     repo)))

(defn- remote!
  "A bare origin for repo at dir/remote.git with main pushed, so origin/main
  exists; returns its path."
  [dir repo]
  (let [remote (str dir "/remote.git")]
    (git/git dir "init" "-q" "--bare" remote)
    (git/git repo "remote" "add" "origin" remote)
    (git/git repo "push" "-q" "origin" "main")
    remote))

(defn- tree [files] {:paths (into (sorted-set) (keys files)) :read #(get files %)})

(defn- argvs [gates] (mapv :argv gates))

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
       "      - name: Readme # present\n        run: \"cargo test\" # ci\n"
       "      - run: |\n          cargo fmt --all -- --check\n          cargo clippy\n"
       "      - name: Folded\n        working-directory: sub\n        run: >-\n          cargo\n          build\n"
       "      -   name: \"Quoted\"\n          run: 'echo ''hi''' # greet\n"
       "  other:\n"
       "    steps:\n"
       "    - run: echo ${{ matrix.x }}\n"
       "    -\n      run: make check\n"))

(deftest reads-workflows
  (is (= {"name" "CI"
          "on" {"push" {"branches" "[main]"} "pull_request" nil}
          "jobs" {"test" {"runs-on" "ubuntu-latest"
                          "steps" [{"uses" "actions/checkout@v4" "with" {"fetch-depth" "0"}}
                                   {"name" "Readme" "run" "cargo test"}
                                   {"run" "cargo fmt --all -- --check\ncargo clippy"}
                                   {"name" "Folded" "working-directory" "sub" "run" "cargo build"}
                                   {"name" "Quoted" "run" "echo 'hi'"}]}
                  "other" {"steps" [{"run" "echo ${{ matrix.x }}"} {"run" "make check"}]}}}
         (project/read-workflow workflow))
      "a quoted scalar loses its quotes before its trailing comment, and an item's keys may start on the next line")
  (is (= ["test" "other"] (keys (get (project/read-workflow workflow) "jobs"))) "jobs keep file order")
  (testing "a workflow runs on changes for pull requests that open or update, or pushes not only of tags"
    (let [on #(get (project/read-workflow %) "on")]
      (is (project/checks-changes? (on workflow)))
      (is (project/checks-changes? (on "on: [push, pull_request]\njobs: {}\n")))
      (is (project/checks-changes? (on "\"on\":\n  push:\n    tags-ignore: ['v*']\n")))
      (is (project/checks-changes? (on "on:\n  push:\n    tags: ['v*']\n    branches: [main]\n")))
      (is (project/checks-changes? (on "on:\n  pull_request:\n    types: [opened, labeled]\n")))
      (is (not (project/checks-changes? (on "on:\n  push:\n    tags: ['v*']\n"))))
      (is (not (project/checks-changes? (on "on:\n  pull_request:\n    types: [closed]\n"))))
      (is (not (project/checks-changes? (on "on:\n  pull_request_target:\n  release:\n"))))
      (is (not (project/checks-changes? (on "name: x\njobs: {}\n")))))))

(deftest only-check-commands-are-gates
  (doseq [argv [["cargo" "fmt" "--all" "--" "--check"] ["cargo" "+nightly" "fmt" "--check"]
                ["cargo" "clippy" "--all-targets" "--" "-D" "warnings"] ["cargo" "test" "--workspace"]
                ["cargo" "nextest" "run"] ["npm" "test"] ["npm" "run" "lint"] ["pnpm" "typecheck"] ["bun" "test"]
                ["pytest" "-q"] ["python" "-m" "pytest"] ["uv" "run" "pytest"] ["poetry" "run" "mypy" "src"]
                ["ruff" "check" "."] ["ruff" "format" "--check"] ["go" "vet" "./..."] ["golangci-lint" "run"]
                ["make"] ["make" "-j4" "check"] ["make" "test" "CI=1"] ["make" "-k" "-s" "--jobs=2" "test"]
                ["mypy" "src"] ["bb" "test"] ["clojure" "-M:dev:test"] ["clojure" "-M:test" "--focus" "a.b-test"]
                ["clj" "-X:test"] ["clojure" "-X:test" ":dirs" "test"] ["lein" "test"] ["clj-kondo" "--lint" "src"]]]
    (is (project/check-command? argv) (pr-str argv)))
  (doseq [argv [["npx" "wrangler" "deploy"] ["npm" "run" "deploy"] ["make" "deploy"] ["./scripts/deploy.sh"]
                ["kubectl" "apply" "-f" "k8s"] ["terraform" "apply"] ["fly" "deploy"] ["firebase" "deploy"]
                ["cargo" "publish"] ["cargo" "install" "x"] ["cargo" "fmt" "--all"] ["cargo" "--version"]
                ["cargo" "clippy" "--fix"] ["ruff" "check" "--fix"] ["ruff" "format"] ["npm" "ci"] ["npm" "lint"]
                ["python" "--version"] ["python" "-m" "pip" "install" "."] ["make" "-C" "sub" "test"]
                ["clojure" "-T:build" "jar"] ["clojure" "-M:dev"] []]]
    (is (not (project/check-command? argv)) (pr-str argv)))
  (testing "a clojure alias chain runs its last alias's main, and -m, -e, a script or a function runs other code"
    (doseq [argv [["clojure" "-M:test:release"] ["clojure" "-M:test" "-m" "my.deploy"] ["clj" "-M:test" "-e" "(deploy)"]
                  ["clojure" "-M:test" "scripts/release.clj"] ["clojure" "-X:test" "my.release/publish"]]]
      (is (not (project/check-command? argv)) (pr-str argv))))
  (testing "test runners: -m cognitect.test-runner or kaocha.runner, a test alias chain ending in runner or kaocha, bin/kaocha"
    (doseq [argv [["clojure" "-M:test" "-m" "cognitect.test-runner"] ["clj" "-M:dev:test" "-m" "kaocha.runner" "--focus" "unit"]
                  ["clojure" "-M:test:runner"] ["clojure" "-M:test:kaocha" "--fail-fast"] ["clojure" "-X:test:runner"]
                  ["bin/kaocha"] ["./bin/kaocha" "--focus" "unit"]]]
      (is (project/check-command? argv) (pr-str argv)))
    (doseq [argv [["clojure" "-M:runner"] ["clojure" "-M:dev" "-m" "kaocha.runner"] ["clojure" "-M:test" "-m" "kaocha.runner.x"]
                  ["clojure" "-M:test:runner" "-m" "my.deploy"] ["clojure" "-M:test" "-i" "x.clj" "-m" "cognitect.test-runner"]
                  ["kaocha"] ["bin/deploy"]]]
      (is (not (project/check-command? argv)) (pr-str argv))))
  (testing "bb runs a task named test, lint or check or ending in -test, -lint or -check"
    (doseq [argv [["bb" "lint"] ["bb" "run" "check"] ["bb" "release-test"] ["bb" "run" "kondo-lint"]
                  ["bb" "fmt-check" "src"] ["uv" "run" "bb" "x-test"]]]
      (is (project/check-command? argv) (pr-str argv)))
    (doseq [argv [["bb" "ci"] ["bb" "deploy"] ["bb" "test:live"] ["bb" "testing"] ["bb" "--release-test"]
                  ["bb" "run"] ["bb" "run" "deploy"] ["bb" "-m" "my.test"] ["bb" "tasks"] ["bb"]]]
      (is (not (project/check-command? argv)) (pr-str argv))))
  (testing "make flags that name another makefile or directory, or touch targets"
    (doseq [argv [["make" "--file=release.mk"] ["make" "-frelease.mk"] ["make" "-Cdeploy"]
                  ["make" "--directory=infra" "build"] ["make" "-t" "test"]]]
      (is (not (project/check-command? argv)) (pr-str argv))))
  (testing "flags that write files or install packages"
    (doseq [argv [["mypy" "--install-types" "--non-interactive"] ["uv" "run" "python" "-m" "mypy" "--install-types"]
                  ["ruff" "check" "--fix-only"] ["ruff" "check" "--add-noqa"] ["clj-kondo" "--lint" "src" "--copy-configs"]
                  ["npm" "run" "lint" "--" "--fix"] ["npm" "run" "lint" "--" "--write=true"]]]
      (is (not (project/check-command? argv)) (pr-str argv)))))

(def ci
  (str "on: [push, pull_request]\n"
       "env:\n  CARGO_TERM_COLOR: always\n"
       "jobs:\n"
       "  test:\n"
       "    runs-on: ubuntu-latest\n"
       "    env:\n      RUSTFLAGS: -D warnings\n"
       "    defaults:\n      run:\n        working-directory: crates\n"
       "    steps:\n"
       "      - uses: actions/checkout@v4\n"
       "      - name: Clippy\n        run: |\n          rustup component add clippy\n          cargo clippy -- -D warnings\n"
       "      - run: python --version\n"
       "      - run: |\n          # tests\n          cd core\n          export RUST_LOG=debug\n"
       "          cargo test \\\n            --all-features\n          cargo test | tee out.txt\n"
       "          source env.sh\n          cargo doc\n"
       "      - name: Token\n        env:\n          TOKEN: ${{ secrets.TOKEN }}\n        run: cargo test\n"
       "      - if: runner.os == 'Linux'\n        run: cargo check\n"
       "      - shell: pwsh\n        run: cargo check\n"
       "  deploy:\n"
       "    needs: test\n"
       "    if: github.ref == 'refs/heads/main'\n"
       "    steps:\n      - run: npx wrangler deploy\n"
       "  site:\n"
       "    environment: production\n"
       "    steps:\n      - run: make build\n"
       "  matrix:\n"
       "    steps:\n"
       "      - working-directory: ${{ matrix.dir }}\n        run: npm test\n"
       "      - run: npm run deploy\n"
       "      - run: make deploy\n"
       "  windows:\n"
       "    runs-on: windows-latest\n"
       "    steps:\n      - run: cargo test\n"
       "  shells:\n"
       "    defaults:\n      run:\n        shell: pwsh\n"
       "    steps:\n      - run: cargo test\n"))

(deftest gates-from-workflow-run-lines
  (let [result (project/workflow-gates
                (tree {".github/workflows/ci.yml" ci
                       ".github/workflows/lint.yaml" (str "on:\n  pull_request:\n    types: [opened]\n"
                                                          "defaults:\n  run:\n    working-directory: ./web\n"
                                                          "jobs:\n  lint:\n    steps:\n      - run: npm run lint\n")
                       ".github/workflows/merged.yml" "on:\n  pull_request:\n    types: [closed]\njobs:\n  a:\n    steps:\n      - run: cargo test\n"
                       ".github/workflows/notes.txt" "on: push\n"}))
        env {"CARGO_TERM_COLOR" "always" "RUSTFLAGS" "-D warnings"}]
    (is (= [{:name :clippy :argv ["cargo" "clippy" "--" "-D" "warnings"] :dir "crates" :env env
             :failures :cargo :source ".github/workflows/ci.yml"}
            {:name :cargo-test :argv ["cargo" "test" "--all-features"] :dir "crates/core"
             :env (assoc env "RUST_LOG" "debug") :failures :cargo :source ".github/workflows/ci.yml"}
            {:name :npm-lint :argv ["npm" "run" "lint"] :dir "web" :source ".github/workflows/lint.yaml"}]
           (:gates result))
        "each allowlisted line is a gate with the workflow, job and step env, defaults.run and cd and export lines")
    (is (= [".github/workflows/ci.yml" ".github/workflows/lint.yaml"] (:used result)))
    (is (= [{:file ".github/workflows/merged.yml" :reason :not-run-on-changes}] (:ignored result)))
    (is (= [["test" "rustup component add clippy" :not-a-gate]
            ["test" "python --version" :not-a-gate]
            ["test" "cargo test | tee out.txt" :shell-syntax]
            ["test" "source env.sh" :shell-state]
            ["test" "cargo doc" :shell-state]
            ["test" "cargo test" :expression]
            ["test" "cargo check" :conditional]
            ["test" "cargo check" :shell]
            ["deploy" "npx wrangler deploy" :conditional]
            ["site" "make build" :environment]
            ["matrix" "npm test" :expression]
            ["matrix" "npm run deploy" :not-a-gate]
            ["matrix" "make deploy" :not-a-gate]
            ["windows" "cargo test" :shell]
            ["shells" "cargo test" :shell]]
           (mapv (juxt :job :run :reason) (:skipped result))))
    (is (= {:file ".github/workflows/ci.yml" :job "test" :step "Token" :run "cargo test" :reason :expression}
           (nth (:skipped result) 5)))))

(deftest tolerated-steps-blocks-and-writing-scripts-are-not-gates
  (let [result (project/workflow-gates
                (tree {".github/workflows/ci.yml"
                       (str "on: [push, pull_request]\n"
                            "jobs:\n"
                            "  a:\n"
                            "    steps:\n"
                            "      - continue-on-error: true\n        run: cargo clippy\n"
                            "      - continue-on-error: false\n        run: cargo test\n"
                            "      - run: |\n          if [ -f x ]; then\n            cargo build\n          fi\n"
                            "      - run: |\n          while true\n          do\n            cargo doc\n          done\n"
                            "      - run: |\n          ssh host <<EOF\n          make test\n          EOF\n"
                            "      - run: |\n          cargo fmt --all -- --check &&\n            cargo check\n"
                            "      - run: npm run lint\n"
                            "      - run: uv run npm run lint\n"
                            "      - run: npm run check\n"
                            "      - working-directory: web\n        run: npm test\n"
                            "  b:\n"
                            "    continue-on-error: true\n"
                            "    steps:\n      - run: go test ./...\n")
                       "package.json" (str "{\"scripts\": {\"lint\": \"eslint . --fix\", \"check\": \"tsc --noEmit\","
                                           " \"precheck\": \"npm run format\", \"format\": \"prettier --write .\"}}")
                       "web/package.json" "{\"scripts\": {\"test\": \"vitest run\"}}"}))]
    (is (= [[["cargo" "test"] nil] [["npm" "test"] "web"]] (mapv (juxt :argv :dir) (:gates result)))
        "the web package's test script writes nothing")
    (is (= [["cargo clippy" :continue-on-error]
            ["if [ -f x ]; then" :shell-state] ["cargo build" :shell-state] ["fi" :shell-state]
            ["while true" :shell-state] ["do" :shell-state] ["cargo doc" :shell-state] ["done" :shell-state]
            ["ssh host <<EOF" :shell-state] ["make test" :shell-state] ["EOF" :shell-state]
            ["cargo fmt --all -- --check &&" :shell-state] ["cargo check" :shell-state]
            ["npm run lint" :writes-files]
            ["uv run npm run lint" :writes-files]
            ["npm run check" :writes-files]
            ["go test ./..." :continue-on-error]]
           (mapv (juxt :run :reason) (:skipped result)))
        "a step or job CI lets fail, lines in and after a block or heredoc, and scripts that run --fix or --write")))

(deftest bb-tasks-bb-edn-defines-are-gates
  (let [result (project/workflow-gates
                (tree {".github/workflows/ci.yml"
                       (str "on: [push, pull_request]\n"
                            "jobs:\n"
                            "  check:\n"
                            "    steps:\n"
                            "      - name: release tooling tests\n        run: bb release-test\n"
                            "      - run: |\n          bb run lint\n          uv run bb x-test\n          bb check\n"
                            "          bb kondo-lint\n          bb deploy-check\n          bb publish-test\n"
                            "          bb fix-test\n          bb nested-test\n          bb computed-test\n"
                            "          bb applied-test\n          bb opts-test\n          bb exec-test\n"
                            "          bb alias-test\n          bb thread-test\n          bb exit-test\n"
                            "          BABASHKA_EDN=ci.edn bb run lint\n"
                            "          bb npm-lint\n          bb uv-lint\n          bb pnpm-check\n          bb bun-test\n"
                            "          bb runner-test\n          bb chain-test\n          bb kaocha-test\n          bin/kaocha\n"
                            "      - working-directory: web\n        run: bb test\n"
                            "      - working-directory: hooked\n        run: bb lint\n"
                            "      - working-directory: runner\n        run: |\n          bb test\n          bin/kaocha\n")
                       "package.json" (str "{\"scripts\": {\"lint\": \"eslint . --fix\", \"check\": \"npm run fmt\","
                                           " \"fmt\": \"prettier --write .\", \"test\": \"vitest run\"}}")
                       "tests.edn" "#kaocha/v1 {}\n"
                       "runner/bb.edn" "{:tasks {test (shell \"bin/kaocha\")}}\n"
                       "bb.edn" (str "{:paths [\"release\"]\n"
                                     " :tasks\n"
                                     " {:requires ([babashka.fs :as fs] [babashka.tasks :as bt])\n"
                                     "  :init (println \"bb in\" (System/getProperty \"user.dir\"))\n"
                                     "  release-test {:doc \"Run the release tooling tests, never with --fix\"\n"
                                     "                :extra-paths [\"release/test\"]\n"
                                     "                :requires ([clojure.test :as t] [release-test])\n"
                                     "                :task (let [{:keys [fail error]} (t/run-tests 'release-test)]\n"
                                     "                        (when (pos? (+ fail error))\n"
                                     "                          (throw (ex-info \"release tests failed\" {:babashka/exit 1}))))}\n"
                                     "  lint (shell \"clj-kondo --lint src test\")\n"
                                     "  x-test {:depends [lint] :task (clojure \"-M:test\")}\n"
                                     "  kondo-config (shell \"clj-kondo\" \"--lint\" \"src\" \"--copy-configs\")\n"
                                     "  kondo-lint {:depends [kondo-config] :task (shell \"clj-kondo --lint src\")}\n"
                                     "  deploy-check (shell \"cargo publish\")\n"
                                     "  publish-test (do (shell \"cargo test\") (fs/delete-tree \"target/package\"))\n"
                                     "  fix (shell \"cargo clippy --fix\")\n"
                                     "  fix-test (do (run 'fix) (shell \"cargo test\"))\n"
                                     "  nested-test (shell \"bb run deploy-check\")\n"
                                     "  computed-test (shell (str \"cargo \" \"test\"))\n"
                                     "  applied-test (apply shell [\"cargo\" \"test\"])\n"
                                     "  opts-test (shell {:dir \"web\"} \"cargo test\")\n"
                                     "  exec-test {:exec-fn release/test}\n"
                                     "  alias-test (do (shell \"cargo test\") (bt/run 'deploy-check))\n"
                                     "  thread-test (->> \"--fix\" (shell \"cargo clippy\"))\n"
                                     "  exit-test (-> (shell \"cargo test\") :exit zero? assert)\n"
                                     "  npm-lint (shell \"npm run lint\")\n"
                                     "  uv-lint (shell \"uv run yarn lint\")\n"
                                     "  pnpm-check (shell \"pnpm check\")\n"
                                     "  bun-test (shell \"bun run test\")\n"
                                     "  runner-test (clojure \"-M:test -m cognitect.test-runner\")\n"
                                     "  chain-test (clojure \"-M:test:runner\")\n"
                                     "  kaocha-test (shell \"bin/kaocha --fail-fast\")}}\n")
                       "hooked/bb.edn" (str "{:tasks {:enter (shell \"clj-kondo --lint src --copy-configs\")\n"
                                            "         lint (shell \"clj-kondo --lint src\")}}\n")}))]
    (is (= [[:release-tooling-tests ["bb" "release-test"]]
            [:bb-lint ["bb" "run" "lint"]]
            [:bb-x-test ["uv" "run" "bb" "x-test"]]
            [:bb-exit-test ["bb" "exit-test"]]
            [:bb-bun-test ["bb" "bun-test"]]
            [:bb-runner-test ["bb" "runner-test"]]
            [:bb-chain-test ["bb" "chain-test"]]
            [:bb-kaocha-test ["bb" "kaocha-test"]]
            [:kaocha ["bin/kaocha"]]]
           (mapv (juxt :name :argv) (:gates result)))
        (str "a task is a gate when every command it, its dependencies and the hooks run is a check, also under "
             "uv run, which keeps the task's name, and with a test runner or a package.json script that writes nothing"))
    (is (every? #(= {:failures :clojure-test :source ".github/workflows/ci.yml"} (dissoc % :name :argv)) (:gates result)))
    (is (= [["bb check" :not-a-gate]
            ["bb kondo-lint" :writes-files]
            ["bb deploy-check" :not-a-gate]
            ["bb publish-test" :writes-files]
            ["bb fix-test" :writes-files]
            ["bb nested-test" :not-a-gate]
            ["bb computed-test" :not-a-gate]
            ["bb applied-test" :not-a-gate]
            ["bb opts-test" :not-a-gate]
            ["bb exec-test" :not-a-gate]
            ["bb alias-test" :not-a-gate]
            ["bb thread-test" :not-a-gate]
            ["BABASHKA_EDN=ci.edn bb run lint" :not-a-gate]
            ["bb npm-lint" :writes-files]
            ["bb uv-lint" :writes-files]
            ["bb pnpm-check" :writes-files]
            ["bb test" :not-a-gate]
            ["bb lint" :writes-files]
            ["bb test" :not-a-gate]
            ["bin/kaocha" :not-a-gate]]
           (mapv (juxt :run :reason) (:skipped result)))
        (str "a task bb.edn does not define, here or in the step's directory; one that runs another command, "
             "through its name, a run call under any alias or a nested bb task; one that writes files or depends on "
             "or runs one that does; a computed command, one with options, one a threading macro adds to, an "
             ":exec-fn; a BABASHKA_EDN env; package.json scripts that write files; an :enter hook that writes; "
             "and kaocha with no tests.edn"))))

(deftest gates-from-each-toolchain
  (let [gates #(:gates (project/toolchain-gates (tree %)))]
    (testing "Cargo: fmt, clippy with -D warnings, build and test, with --workspace for a workspace"
      (is (= [["cargo" "fmt" "--all" "--" "--check"] ["cargo" "clippy" "--all-targets" "--" "-D" "warnings"]
              ["cargo" "build"] ["cargo" "test"]]
             (argvs (gates {"Cargo.toml" "[package]\nname = \"x\"\n"}))))
      (is (= [:cargo-fmt :cargo-clippy :cargo-build :cargo-test] (mapv :name (gates {"Cargo.toml" "[package]\n"}))))
      (is (= [["cargo" "fmt" "--all" "--" "--check"] ["cargo" "clippy" "--workspace" "--all-targets" "--" "-D" "warnings"]
              ["cargo" "build" "--workspace"] ["cargo" "test" "--workspace"]]
             (argvs (gates {"Cargo.toml" "[package]\nname = \"x\"\n\n[workspace]\nmembers = [\"crates/*\"]\n"})))))
    (testing "bb.edn's test task and deps.edn's :test alias when it has :main-opts or :exec-fn"
      (is (= [["bb" "test"] ["clojure" "-X:test"]]
             (argvs (gates {"bb.edn" "{:tasks {test {:task (println #(inc %))}}}"
                            "deps.edn" "{:aliases {:test {:exec-fn x/y}}}"}))))
      (is (= [["bb" "test"]] (argvs (gates {"bb.edn" "{:tasks {test {:depends [lint] :task (clojure \"-M:test\")} lint (shell \"clj-kondo --lint src\")}}"}))))
      (is (= [["bb" "test"]]
             (argvs (gates {"bb.edn" "{:tasks {test (clojure \"-M:test -m cognitect.test-runner\")}}"}))
             (argvs (gates {"bb.edn" "{:tasks {test (clojure \"-M:test:runner\")}}"}))
             (argvs (gates {"bb.edn" "{:tasks {test (shell \"bin/kaocha\")}}" "tests.edn" "{}"})))
          "a test task that runs a test runner, kaocha with its tests.edn")
      (is (= [] (argvs (gates {"bb.edn" "{:tasks {test (shell \"x --write\")}}"}))
             (argvs (gates {"bb.edn" "{:tasks {test (shell \"bin/kaocha\")}}"}))
             (argvs (gates {"bb.edn" "{:tasks {test (with-open [w (clojure.java.io/writer \"log\" :append true)] (println))}}"}))
             (argvs (gates {"bb.edn" "{:tasks {test (.delete (java.io.File. \"x\"))}}"}))
             (argvs (gates {"bb.edn" "{:tasks {test {:depends [fix] :task (shell \"cargo test\")} fix (shell \"x --fix\")}}"}))
             (argvs (gates {"bb.edn" "{:tasks {:leave (spit \"log\" \"x\") test (println)}}"}))
             (argvs (gates {"bb.edn" "{:tasks {test (babashka.tasks/run 'fix) fix (shell \"x --fix\")}}"}))
             (argvs (gates {"bb.edn" "{:tasks {test (shell \"cargo publish\")}}"})))
          "not a test task that writes files, depends on, runs or has a hook that does, or runs another command, or kaocha without tests.edn")
      (is (= [["clojure" "-M:test"]] (argvs (gates {"deps.edn" "{:aliases {:test {:main-opts [\"-m\" \"r\"]}}}"}))))
      (is (= [] (argvs (gates {"deps.edn" "{:aliases {:test {:extra-paths [\"test\"] :extra-deps {}}}}"})))
          "an alias with no main would start a REPL"))
    (testing "package.json's lint and test scripts with the lockfile's package manager"
      (is (= [["pnpm" "run" "lint"] ["pnpm" "run" "test"]]
             (argvs (gates {"package.json" "{\"scripts\": {\"test\": \"vitest\", \"lint\": \"eslint .\"}}"
                            "pnpm-lock.yaml" ""}))))
      (is (= [] (argvs (gates {"package.json" "{\"scripts\": {\"test\": \"echo \\\"Error: no test specified\\\" && exit 1\"}}"})))
          "npm's placeholder test script is not a gate")
      (is (= [["npm" "run" "test"]]
             (argvs (gates {"package.json" "{\"scripts\": {\"test\": \"jest\", \"lint\": \"eslint . --fix\"}}"})))
          "a script that writes files is not a gate")
      (is (= [] (argvs (gates {"package.json" (str "{\"scripts\": {\"test\": \"jest\", \"pretest\": \"npm run fmt\","
                                                   " \"fmt\": \"prettier --write .\"}}")})))
          "nor one whose pre script runs a script that does"))
    (testing "pytest and ruff only when pyproject.toml configures them, through uv or poetry with their lockfile"
      (let [pyproject "[project]\nname = \"x\"\n\n[tool.ruff]\n\n[tool.pytest.ini_options]\n"]
        (is (= [["uv" "run" "ruff" "check" "."] ["uv" "run" "pytest"]]
               (argvs (gates {"pyproject.toml" pyproject "uv.lock" ""}))))
        (is (= [["poetry" "run" "ruff" "check" "."] ["poetry" "run" "pytest"]]
               (argvs (gates {"pyproject.toml" pyproject "poetry.lock" ""})))))
      (is (= [["pytest"]] (argvs (gates {"pyproject.toml" "[project.optional-dependencies]\ndev = [\"pytest>=8\"]\n"}))))
      (is (= [] (argvs (gates {"pyproject.toml" "[project]\nname = \"x\"\n"})))))
    (testing "go vet and go test"
      (is (= [["go" "vet" "./..."] ["go" "test" "./..."]] (argvs (gates {"go.mod" "module x\n"})))))
    (testing "a Makefile check target, else test, only without another toolchain"
      (is (= [["make" "check"]] (argvs (gates {"Makefile" "CHECK := 1\ntest:\n\ttrue\ncheck: test\n"}))))
      (is (= [["make" "test"]] (argvs (gates {"Makefile" "check := 1\ntest:\n\ttrue\n"}))))
      (is (= [["go" "vet" "./..."] ["go" "test" "./..."]]
             (argvs (gates {"go.mod" "module x\n" "Makefile" "check:\n\tgo test\n"})))))))

(deftest plans-from-the-base-commit
  (with-directory
    (fn [dir]
      (testing "Cargo with Rust files in the em dash step, and merge-friendly files"
        (let [plan (project/plan (repo! dir "cargo" {"Cargo.toml" "[package]\nname = \"x\"\n" "src/lib.rs" ""
                                                     "tests/main.rs" "" "README.md" "# x\n" "CHANGELOG.md" ""}))
              text (:text (file-entry plan ".cj/recipes/check.clj"))]
          (is (= {:toolchains [:cargo] :workflows [] :merge-friendly ["CHANGELOG.md" "README.md" "tests/main.rs"]
                  :check-recipe? false}
                 (:detected plan)))
          (is (str/includes? text "{:failures checks/cargo-failures}"))
          (is (str/includes? text "{:pathspecs [\"*.md\" \"*.clj\" \"*.edn\" \"*.json\" \"*.rs\" \"*.toml\"]}"))
          (is (str/includes? text "Written by cj project init from Cargo.toml."))))
      (testing "workflow lines that are not check commands leave the toolchain's gates in place"
        (let [plan (project/plan (repo! dir "versions" {"Cargo.toml" "[package]\n"
                                                        ".github/workflows/ci.yml" "on: push\njobs:\n  a:\n    steps:\n      - run: |\n          cargo --version\n          python --version\n"}))]
          (is (= [:cargo-fmt :cargo-clippy :cargo-build :cargo-test] (mapv :name (:gates plan))))
          (is (= [:not-a-gate :not-a-gate] (mapv :reason (:skipped-steps plan))))
          (is (not (contains? plan :gates-unused)))))
      (testing "with a check recipe in the base commit, the plan says its gates are unused"
        (let [plan (project/plan (repo! dir "checked" {"Cargo.toml" "[package]\n" ".cj/recipes/check.clj" "(ns x)\n"}))]
          (is (= [:cargo-fmt :cargo-clippy :cargo-build :cargo-test] (mapv :name (:gates plan))))
          (is (= [".cj/recipes/check.clj" :exists] ((juxt :path :action) (file-entry plan ".cj/recipes/check.clj"))))
          (is (true? (get-in plan [:detected :check-recipe?])))
          (is (= :check-exists (:gates-unused plan)))
          (testing "and AGENTS.md and the pull request point to that recipe instead of listing them"
            (let [agents (:text (file-entry plan "AGENTS.md"))
                  body (project/pr-body plan [".cj/cj.edn" "AGENTS.md"])]
              (is (str/includes? agents "It runs the\nsteps in `.cj/recipes/check.clj`.\n"))
              (is (not (str/includes? agents "cargo fmt")))
              (is (not (str/includes? agents "## Conventions")))
              (is (str/includes? body "- `AGENTS.md`: the layout and the check command, for agents and contributors\n"))
              (is (str/includes? body "`cj run check` runs the existing `.cj/recipes/check.clj`"))
              (is (not (str/includes? body "cargo fmt")))))))
      (testing "a file at .cj is in the way of the recipe but is no recipe"
        (let [plan (project/plan (repo! dir "blocked" {"Cargo.toml" "[package]\n" ".cj" "x"}))
              agents (:text (file-entry plan "AGENTS.md"))
              body (project/pr-body plan ["AGENTS.md"])]
          (is (= [[".cj/recipes/check.clj" :exists] [".cj/cj.edn" :exists] ["AGENTS.md" :create]]
                 (mapv (juxt :path :action) (:files plan))))
          (is (false? (get-in plan [:detected :check-recipe?])))
          (is (not (contains? plan :gates-unused)))
          (is (not (str/includes? agents "It runs the\nsteps in")))
          (is (str/includes? agents "## Conventions"))
          (is (str/includes? body "- `AGENTS.md`: the layout, the check command and conventions,"))
          (is (str/includes? body "`.cj/recipes/check.clj` is not written: a file, symbolic link or submodule"))
          (is (not (str/includes? body "runs the existing")))))
      (testing "with nothing detected the check has only the em dash and commit steps, and a note says so"
        (let [plan (project/plan (repo! dir "none" {"notes.txt" "x"}))]
          (is (= [] (:gates plan)))
          (is (some #{"No CI workflow steps or toolchain found, so the check runs only the em dash and commit steps. Add the project's own commands to .cj/recipes/check.clj."}
                    (:notes plan)))
          (is (str/includes? (:text (file-entry plan ".cj/recipes/check.clj"))
                             "[[:em-dashes #(checks/em-dashes root"))))
      (testing "with nothing detected and a check recipe in the base commit, the note points to that recipe"
        (let [plan (project/plan (repo! dir "none-checked" {"notes.txt" "x" ".cj/recipes/check.clj" "(ns x)\n"}))
              agents (:text (file-entry plan "AGENTS.md"))]
          (is (= [] (:gates plan)))
          (is (true? (get-in plan [:detected :check-recipe?])))
          (is (= [".cj/recipes/check.clj" :exists] ((juxt :path :action) (file-entry plan ".cj/recipes/check.clj"))))
          (is (not (contains? plan :gates-unused)))
          (is (not-any? #(str/includes? % "em dash and commit steps") (:notes plan)))
          (is (some #{"No CI workflow steps or toolchain found. cj run check runs the existing .cj/recipes/check.clj in HEAD, which cj project init leaves as it is."}
                    (:notes plan)))
          (is (str/includes? agents "It runs the\nsteps in `.cj/recipes/check.clj`.\n"))
          (is (not (str/includes? agents "none yet")))))
      (testing "with nothing detected and the recipe's path blocked, no note describes a recipe"
        (let [plan (project/plan (repo! dir "none-blocked" {".cj" "x"}))]
          (is (= [] (:gates plan)))
          (is (false? (get-in plan [:detected :check-recipe?])))
          (is (not-any? #(str/includes? % "No CI workflow steps or toolchain found") (:notes plan)))))
      (testing "the base commit decides, not the checkout's uncommitted files"
        (let [repo (repo! dir "dirty" {"go.mod" "module x\n" "README.md" "# x\n" ".cj/cj.edn" "{}"})
              head (git/resolve-commit repo "HEAD")]
          (write! repo "Cargo.toml" "[package]\n")
          (write! repo "AGENTS.md" "# Uncommitted\n")
          (io/delete-file (io/file repo ".cj/cj.edn"))
          (let [plan (project/plan repo)]
            (is (= {:ref "HEAD" :commit head} (:base plan)) "no origin, so HEAD")
            (is (= [:go] (get-in plan [:detected :toolchains])) "the untracked Cargo.toml is not read")
            (is (= [[".cj/recipes/check.clj" :create] [".cj/cj.edn" :exists] ["AGENTS.md" :create]]
                   (mapv (juxt :path :action) (:files plan)))
                "a file deleted from the checkout but in the base commit exists")
            (is (some #(str/includes? % "AGENTS.md is in this checkout but not in HEAD") (:notes plan)))
            (is (some #(str/includes? % "no origin remote") (:notes plan))))))
      (testing "a symbolic link at a planned path, or at a directory above it, is left alone, not written through"
        (let [repo (repo! dir "links" {"CLAUDE.md" "# Claude\n" "shared/x.clj" ""})
              link! #(java.nio.file.Files/createSymbolicLink (.toPath (io/file repo %1)) (.toPath (io/file %2))
                                                             (make-array java.nio.file.attribute.FileAttribute 0))]
          (io/make-parents (io/file repo ".cj/recipes"))
          (link! "AGENTS.md" "CLAUDE.md")
          (link! ".cj/recipes" "../shared")
          (git/git repo "add" "-A")
          (git/git repo "commit" "-q" "-m" "links")
          (let [plan (project/plan repo)]
            (is (= [[".cj/recipes/check.clj" :exists] [".cj/cj.edn" :create] ["AGENTS.md" :exists]]
                   (mapv (juxt :path :action) (:files plan))))
            (is (some #{".cj/recipes is a symbolic link in HEAD, so .cj/recipes/check.clj is not written."} (:notes plan)))
            (is (some #{"AGENTS.md is a symbolic link in HEAD, so cj project init leaves it alone."} (:notes plan)))
            (is (false? (get-in plan [:detected :check-recipe?])) "the linked directory has no check.clj")
            (is (= [] (:gates plan)))
            (is (not-any? #(str/includes? % "No CI workflow steps or toolchain found") (:notes plan))
                "no recipe is written and none exists, so no note describes one"))
          (testing "and a recipe in the linked directory is the check recipe"
            (write! repo "shared/check.clj" "(ns cj.project.check)")
            (git/git repo "add" "-A")
            (git/git repo "commit" "-q" "-m" "recipe")
            (let [plan (project/plan repo)]
              (is (true? (get-in plan [:detected :check-recipe?])))
              (is (= [] (:gates plan)))
              (is (some #{"No CI workflow steps or toolchain found. cj run check runs the existing .cj/recipes/check.clj in HEAD, which cj project init leaves as it is."}
                        (:notes plan))))
            (write! repo "Cargo.toml" "[package]\n")
            (git/git repo "add" "-A")
            (git/git repo "commit" "-q" "-m" "cargo")
            (let [plan (project/plan repo)]
              (is (true? (get-in plan [:detected :check-recipe?])))
              (is (= :check-exists (:gates-unused plan)))))))
      (testing "the repository is named after the main checkout, also from a linked worktree"
        (let [repo (repo! dir "named" {"go.mod" "module x\n"})
              linked (str dir "/issue-1-elsewhere")]
          (git/git repo "worktree" "add" "-q" "-b" "side" linked)
          (let [plan (project/plan linked)]
            (is (str/starts-with? (:text (file-entry plan "AGENTS.md")) "# Working on named\n"))
            (is (str/includes? (:text (file-entry plan ".cj/recipes/check.clj")) "Run the checks for named and"))))))))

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
      (let [repo (repo! dir {".github/workflows/ci.yml"
                             (str "on: [push, pull_request]\n"
                                  "jobs:\n  test:\n    env:\n      GREETING: hi\n    steps:\n"
                                  "      - name: Tests\n        working-directory: sub\n        run: bb test\n"
                                  "      - run: npx wrangler deploy\n")
                             "Cargo.toml" "[package]\n" "README.md" "# x\n"
                             "sub/bb.edn" "{:tasks {test (println (System/getenv \"GREETING\") (.getName (java.io.File. (System/getProperty \"user.dir\"))))}}"})
            plan (project/plan repo)]
        (is (= [{:name :tests :argv ["bb" "test"] :dir "sub" :env {"GREETING" "hi"} :source ".github/workflows/ci.yml"}]
               (:gates plan))
            "workflow steps win over the toolchain")
        (is (= [".github/workflows/ci.yml"] (get-in plan [:detected :workflows])))
        (is (= [:not-a-gate] (mapv :reason (:skipped-steps plan))))
        (is (= [:cargo] (get-in plan [:detected :toolchains])))
        (testing "the check recipe reads as Clojure, documents its steps and runs them"
          (let [text (:text (file-entry plan ".cj/recipes/check.clj"))
                main (load-check! text)
                report (in-dir repo #(main {:verbose true}))
                summary (in-dir repo #(main {}))]
            (is (str/includes? text "  - :tests      GREETING=hi bb test (in sub)\n"))
            (is (str/includes? text "Written by cj project init from the run: steps of .github/workflows/ci.yml."))
            (is (str/includes? text "(checks/command (str root \"/\" \"sub\") [\"bb\" \"test\"] {:env {\"GREETING\" \"hi\"} :failures checks/clojure-test-failures})"))
            (is (= repo (:root report)))
            (is (true? (:ok? report)) (pr-str report))
            (is (= [:tests :em-dashes :commits] (keys (:steps report))))
            (is (= "hi sub\n" (get-in report [:steps :tests :out])) "--verbose keeps a passing step's output")
            (is (= [:commits] (:skipped report)) "origin/main does not exist here")
            (testing "without --verbose the report is summarized"
              (is (= (dissoc report :steps) (dissoc summary :steps)))
              (is (= {:ok? true} (get-in summary [:steps :tests])))
              (is (= {:ok? true :checked (get-in report [:steps :em-dashes :checked])} (get-in summary [:steps :em-dashes]))))
            (is (= {:verbose true}
                   (recipes/parse-args (:cj/args (skills/ns-attrs (read-string text))) ["--verbose"])))))
        (testing "cj.edn lists merge-friendly files and leaves the Stop gate commented out"
          (let [text (:text (file-entry plan ".cj/cj.edn"))]
            (is (= {:recipes {'plan-issues {:merge-friendly ["README.md"]}}} (edn/read-string text)))
            (is (str/includes? text "{;; :stop {:recipe check :when :dirty}\n"))
            (write! repo ".cj/cj.edn" text)
            (is (= ["README.md"] (get-in (config/read-file (io/file repo ".cj/cj.edn")) [:recipes 'plan-issues :merge-friendly])))
            (io/delete-file (io/file repo ".cj/cj.edn")))
          (is (= {} (edn/read-string (project/config-text [])))))
        (testing "AGENTS.md lists the layout, the steps and only the conventions the check enforces"
          (let [text (:text (file-entry plan "AGENTS.md"))]
            (is (str/starts-with? text "# Working on repo\n"))
            (is (str/includes? text "| `Cargo.toml` | Cargo manifest |\n| `.github/` | GitHub workflows and templates |\n| `sub/` |  |\n| `.cj/` |"))
            (is (str/includes? text "- `GREETING=hi bb test (in sub)`\n"))
            (is (str/includes? text "- Commit subjects in `origin/main..HEAD` use conventional-commit prefixes"))
            (is (not (str/includes? text "pull request")))
            (is (not (re-find #"[\u2014]" text)))))))))

(defn- script!
  "An executable shell script at dir/name with body; returns its path."
  [dir name body]
  (let [path (write! dir name (str "#!/bin/sh\n" body))]
    (.setExecutable (io/file path) true)
    path))

(deftest run-check-runs-cj-and-reads-its-report
  (with-directory
    (fn [dir]
      (let [cj (script! dir "cj" "echo \"progress $*\" >&2\necho '{:ok? false :failed [:x] :skipped [] :steps {:x {:ok? false}}}'\nexit 1\n")]
        (with-redefs [hooks/cj-command (constantly cj)]
          (is (= {:argv [cj "run" "check"] :exit 1 :ok? false :failed [:x] :skipped []} (project/run-check dir)))))))
  (with-directory
    (fn [dir]
      (let [cj (script! dir "cj" "echo 'not EDN {'\necho oops >&2\nexit 2\n")]
        (with-redefs [hooks/cj-command (constantly cj)]
          (is (= {:argv [cj "run" "check"] :exit 2 :ok? false :out "not EDN {\n" :err "oops\n"}
                 (project/run-check dir))))))))

(deftest init-writes-what-is-missing-on-a-branch-from-the-default-branch
  (with-directory
    (fn [dir]
      (let [repo (repo! dir {"go.mod" "module x\n" "AGENTS.md" "# Ours\n" "README.md" "# x\n"})
            remote (remote! dir repo)
            main (git/resolve-commit repo "main")
            wt (str dir "/repo.worktrees/cj-project-init")
            gh-calls (atom [])
            checks (atom [])
            emitted (atom [])
            run (fn [args]
                  (with-redefs [clajent.gh/run (fn [args _]
                                                 (swap! gh-calls conj args)
                                                 {:exit 0 :out "https://github.com/o/r/pull/5\n"})]
                    (project/command repo args #(swap! emitted conj %)
                                     {:run-check (fn [path] (swap! checks conj path) {:ok? false :exit 1 :failed [:commits] :skipped []})})))]
        (git/git repo "checkout" "-q" "-b" "feature")
        (write! repo "extra.txt" "x")
        (git/git repo "add" "extra.txt")
        (git/git repo "commit" "-q" "-m" "wip")
        (write! repo "Cargo.toml" "[package]\n")
        (testing "--dry-run prints the plan and writes nothing"
          (is (nil? (run ["init" "--dry-run"])))
          (let [plan (first @emitted)]
            (is (true? (:dry-run? plan)))
            (is (= {:ref "origin/main" :commit main} (:base plan)))
            (is (= [:go-vet :go-test] (mapv :name (:gates plan))) "the checkout's untracked Cargo.toml is not read")
            (is (= [{:path ".cj/recipes/check.clj" :action :create} {:path ".cj/cj.edn" :action :create}
                    {:path "AGENTS.md" :action :exists}]
                   (mapv #(dissoc % :text) (:files plan)))))
          (is (not (.exists (io/file repo ".cj"))))
          (is (not (worktree/branch-exists? repo "cj-project-init")))
          (is (empty? @gh-calls)))
        (testing "init writes the missing files on a branch from origin/main, opens a draft and with --check runs the check there"
          (reset! emitted [])
          (let [result (run ["init" "--check" "--dir" "."])]
            (is (false? (:dry-run? (first @emitted))) "the plan comes first")
            (is (= {:root repo :branch "cj-project-init" :worktree wt
                    :pr {:number 5 :url "https://github.com/o/r/pull/5"}
                    :written [".cj/recipes/check.clj" ".cj/cj.edn"]
                    :check {:ok? false :exit 1 :failed [:commits] :skipped [] :note project/check-note}}
                   (dissoc result :commit)))
            (is (= (:commit result) (git/resolve-commit remote "refs/heads/cj-project-init")))
            (is (= main (git/resolve-commit wt "HEAD~1")) "the feature branch's commit is not on it")
            (is (not (.exists (io/file wt "extra.txt"))))
            (is (= [wt] @checks))
            (is (= "chore: set up the repository for cj" (:subject (first (git/log wt {:n 1})))))
            (is (= #{".cj/recipes/check.clj" ".cj/cj.edn"}
                   (set (str/split-lines (git/git wt "diff" "--name-only" "HEAD~1" "HEAD")))))
            (is (= "# Ours\n" (slurp (io/file wt "AGENTS.md"))) "an existing file is left alone")
            (is (str/includes? (slurp (io/file wt ".cj/recipes/check.clj")) "[\"go\" \"test\" \"./...\"]"))
            (let [[[_ _ _ _ _ _ t _ body & more :as args]] @gh-calls]
              (is (= ["pr" "create" "--draft" "--head" "cj-project-init"] (subvec args 0 5)))
              (is (= "chore: set up the repository for cj" t))
              (is (= ["--base" "main"] more))
              (is (str/includes? body "- `.cj/recipes/check.clj`: the steps `cj run check` runs\n"))
              (is (str/includes? body "- `go vet ./...`\n")))
            (is (not (.exists (io/file repo ".cj"))) "the checkout it ran from is unchanged")
            (is (= "feature" (str/trim (git/git repo "branch" "--show-current"))))))
        (testing "a second run refuses the existing branch before writing anything"
          (reset! gh-calls [])
          (is (= :already-exists (:kind (error-data #(run ["init"])))))
          (is (empty? @gh-calls)))
        (testing "nothing to write makes no branch"
          (let [full (repo! dir "full" {".cj/recipes/check.clj" "(ns cj.project.check)" ".cj/cj.edn" "{}" "AGENTS.md" "x"})
                plan (project/plan full)
                result (project/apply! plan {:run-check (fn [_] (throw (ex-info "not run" {})))})]
            (is (not-any? #(str/includes? % "em dash and commit steps") (:notes plan))
                "the existing recipe is not described as the fallback")
            (is (some #{"No CI workflow steps or toolchain found. cj run check runs the existing .cj/recipes/check.clj in HEAD, which cj project init leaves as it is."}
                      (:notes plan)))
            (is (= [] (:written result)))
            (is (not (worktree/branch-exists? full "cj-project-init")))))
        (testing "arguments"
          (doseq [args [[] ["nope"] ["init" "--nope"] ["init" "--dir"] ["init" "--dir" (str dir "/missing")]]]
            (is (= :invalid-input (:kind (error-data #(project/command repo args identity)))) (pr-str args)))
          (is (= :not-a-repo (:kind (error-data #(project/command dir ["init" "--dry-run"] identity)))))
          (is (str/includes? (with-out-str (in-dir repo #(cli/dispatch ["project" "--help"]))) "cj project init")))))))

(deftest init-needs-origin-and-says-how-to-clean-up-a-failure
  (with-directory
    (fn [dir]
      (let [repo (repo! dir {"go.mod" "module x\n"})]
        (testing "without an origin remote nothing is made"
          (let [data (error-data #(project/command repo ["init"] identity {:run-check (fn [_] (throw (ex-info "not run" {})))}))]
            (is (= :missing-remote (:kind data)))
            (is (str/includes? (:hint data) "--dry-run")))
          (is (not (worktree/branch-exists? repo "cj-project-init")))
          (is (not (.exists (io/file dir "repo.worktrees")))))
        (testing "a failed gh pr create rethrows with the commands that remove the worktree and both branches"
          (let [remote (remote! dir repo)
                wt (str dir "/repo.worktrees/cj-project-init")
                data (with-redefs [clajent.gh/run (fn [_ _] (throw (ex-info "gh failed" {:kind :command-failed})))]
                       (error-data #(project/command repo ["init"] identity {:run-check (fn [_] (throw (ex-info "not run" {})))})))]
            (is (= :command-failed (:kind data)))
            (is (true? (get-in data [:created :pushed?])))
            (is (= [(str "git -C " repo " worktree remove --force " wt)
                    (str "git -C " repo " branch -D cj-project-init")
                    (str "git -C " repo " push origin --delete cj-project-init")]
                   (:cleanup data)))
            (doseq [c (:cleanup data)]
              (is (:ok? (checks/command dir ["sh" "-c" c])) c))
            (is (not (.exists (io/file wt))))
            (is (not (worktree/branch-exists? repo "cj-project-init")))
            (is (str/blank? (git/git remote "branch" "--list" "cj-project-init")))
            (let [calls (atom 0)
                  init! (fn [args run-check]
                          (with-redefs [clajent.gh/run (fn [_ _] {:exit 0 :out "https://github.com/o/r/pull/9\n"})]
                            (project/command repo args identity {:run-check run-check})))]
              (testing "without --check the check does not run, and :check says to review the gates first"
                (let [result (init! ["init"] (fn [_] (swap! calls inc) {:ok? true}))]
                  (is (= {:ran? false :hint "Review the gates in the draft PR, then run cj run check (or pass --check)."}
                         (:check result)))
                  (is (zero? @calls))
                  (is (= (:commit result) (git/resolve-commit remote "refs/heads/cj-project-init"))))
                (doseq [c (:cleanup data)]
                  (is (:ok? (checks/command dir ["sh" "-c" c])) c)))
              (testing "with --check, a check that throws is reported beside the commit and pull request already made"
                (let [result (init! ["init" "--check"] (fn [_] (swap! calls inc) (throw (ex-info "boom" {:kind :command-failed}))))]
                  (is (= 1 @calls))
                  (is (= {:ok? false :error "boom" :kind :command-failed} (:check result)))
                  (is (= {:number 9 :url "https://github.com/o/r/pull/9"} (:pr result)))
                  (is (= (:commit result) (git/resolve-commit remote "refs/heads/cj-project-init"))))))))))))

(deftest doctor-suggests-project-init
  (with-directory
    (fn [dir]
      (let [repo (repo! dir {"a.txt" "a" "sub/b.txt" "b"})]
        (write! dir "plain/x.txt" "x")
        (is (nil? (project/doctor (str dir "/plain"))) "nothing outside a repository")
        (is (= repo (:root (project/doctor repo))))
        (is (false? (:check-recipe? (project/doctor repo))))
        (is (str/includes? (:hint (project/doctor repo)) "cj project init"))
        (write! repo ".cj/recipes/check.clj" "(ns cj.project.check)")
        (is (= {:root repo :check-recipe? true} (project/doctor repo)))
        (testing "in a subdirectory, where turns do not find the root's recipe"
          (let [report (project/doctor (str repo "/sub"))]
            (is (false? (:check-recipe? report)))
            (is (str/includes? (:hint report) (str "Run cj from " repo)))))
        (is (= {:root repo :check-recipe? true}
               (:project (with-redefs [clajent.cli.config/codex-config-file (constantly (io/file "/nonexistent/codex.toml"))
                                       init/sign-in-status (constantly {:signed-in? true})]
                           (init/doctor repo)))))))))
