(ns clajent.cli.project
  "cj project init: set up a repository for cj in one step.

  It reads the base commit, the remote default branch (origin/HEAD, else
  origin/main or origin/master) or HEAD when there is none, so the checkout's
  uncommitted changes do not shape the plan. It plans three files, each only
  when that commit does not have it:

  - .cj/recipes/check.clj, a check recipe over clajent.checks. Its commands
    come from the run: steps of the GitHub Actions workflows that run on pull
    requests or branch pushes. Each line of a run: step that is a command on
    the check allowlist (check-command?) becomes a step of its own, with the
    workflow, job and step env and the working directory. Steps in a job with
    an environment:, steps or jobs with an if:, steps that use a ${{ }}
    expression or a shell other than bash or sh, and every other line are
    left out and listed under :skipped-steps. Without allowlisted lines the
    commands come from the toolchain: Cargo (fmt, clippy -D warnings, build,
    test, with --workspace for a workspace), bb.edn's test task and deps.edn's
    :test alias when it has :main-opts or :exec-fn, package.json's lint and
    test scripts, pytest and ruff when pyproject.toml configures them (through
    uv run or poetry run when there is a lockfile), go vet and go test, and
    when none of those is found a Makefile check or test target. Em dash and
    commit message steps follow.
  - .cj/cj.edn: plan-issues treats the README, CHANGELOG and test lists it
    finds as merge-friendly, and a commented :stop line turns on the Stop
    gate.
  - AGENTS.md: the layout, the check command and the conventions the check
    enforces. Personal rules belong in the user's house rules.

  plan reads only. apply! writes the planned files on a new branch from the
  base commit in a worktree (clajent.worktree/prepare!), pushes it, opens a
  draft pull request and runs the new check there once."
  (:require [clajent.checks :as checks]
            [clajent.cli.hooks :as hooks]
            [clajent.cli.turn :as turn]
            [clajent.git :as git]
            [clajent.worktree :as worktree]
            [clojure.data.json :as json]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]))

(def usage "cj project init [--dry-run] [--dir DIR]")

(def check-path ".cj/recipes/check.clj")
(def config-path ".cj/cj.edn")
(def agents-path "AGENTS.md")
(def branch "cj-project-init")
(def title "chore: set up the repository for cj")

(defn- invalid! [message]
  (throw (ex-info message {:kind :invalid-input :hint usage})))

;; GitHub Actions workflows, read with a small reader for the block YAML they
;; use: block mappings and sequences, and plain, quoted, | and > scalars. Flow
;; collections such as [main] stay strings.

(defn- indent [line] (count (re-find #"^ *" line)))

(defn- blank-or-comment? [line] (boolean (re-matches #"\s*(#.*)?" line)))

(defn- item? [line] (boolean (re-matches #" *-(?:\s.*)?" line)))

(defn- unquote-scalar
  "A one-line scalar's value: a double- or single-quoted string unquoted, or
  plain text, either without a trailing # comment."
  [s]
  (let [s (str/trim s)
        double-quoted (re-matches #"\"((?:[^\"\\]|\\.)*)\"\s*(?:#.*)?" s)
        single-quoted (re-matches #"'((?:[^']|'')*)'\s*(?:#.*)?" s)]
    (cond
      double-quoted (str/replace (second double-quoted) #"\\(.)" (fn [[_ c]] (case c "n" "\n" "t" "\t" c)))
      single-quoted (str/replace (second single-quoted) "''" "'")
      :else (str/trim (str/replace s #"(^|\s)#.*$" "")))))

(defn- scalar
  "A YAML scalar from the text after its key's colon (head) and the lines
  nested under the key (more): a | or > block, or a quoted or plain scalar
  folded over its lines."
  [head more]
  (let [head (str/trim head)
        n (some->> (remove str/blank? more) seq (map indent) (apply min))
        body (when n (map #(if (str/blank? %) "" (subs % n)) more))]
    (cond
      (re-matches #"\|[-+0-9]*(\s+#.*)?" head) (str/trim (str/join "\n" body))
      (re-matches #">[-+0-9]*(\s+#.*)?" head) (-> (str/join "\n" body)
                                                  (str/replace #"(?<=\S)\n(?=\S)" " ")
                                                  (str/replace #"\n\n" "\n")
                                                  str/trim)
      :else (unquote-scalar (str/join " " (cons head (map str/trim (remove str/blank? more))))))))

(def ^:private key-line #" *([A-Za-z0-9_.-]+|\"[^\"]*\"|'[^']*')\s*:(?:\s+(.*)|\s*)")

(declare block)

(defn- mapping
  "The block mapping whose keys start at column k in lines, in key order."
  [lines k]
  (let [starts (keep-indexed (fn [i l] (when (and (= k (indent l)) (not (item? l)) (re-matches key-line l)) i)) lines)]
    (apply array-map
           (mapcat (fn [[a b]]
                     (let [[_ key head] (re-matches key-line (lines a))
                           more (subvec lines (inc a) b)]
                       [(unquote-scalar key) (if (blank-or-comment? (or head "")) (block more) (scalar head more))]))
                   (partition 2 1 (concat starts [(count lines)]))))))

(defn- items
  "The block sequence whose items start at column d in lines."
  [lines d]
  (let [starts (keep-indexed #(when (and (= d (indent %2)) (item? %2)) %1) lines)]
    (vec (for [[a b] (partition 2 1 (concat starts [(count lines)]))
               :let [[_ pre gap text] (re-matches #"( *)-( *)(.*)" (lines a))
                     nested (subvec lines (inc a) b)]]
           (block (if (blank-or-comment? text)
                    nested
                    (into [(str (apply str (repeat (+ (count pre) 1 (count gap)) \space)) text)] nested)))))))

(defn- block
  "The node lines hold: a mapping, a sequence or a scalar, or nil when there
  is nothing but blank and comment lines."
  [lines]
  (let [lines (vec lines)
        head (first (remove blank-or-comment? lines))]
    (cond
      (nil? head) nil
      (item? head) (items lines (indent head))
      (re-matches key-line head) (mapping lines (indent head))
      :else (unquote-scalar (str/join " " (map str/trim (remove blank-or-comment? lines)))))))

(defn read-workflow
  "A GitHub Actions workflow's text as nested maps (string keys, in file
  order), vectors and strings."
  [text]
  (block (remove #(re-matches #"(?:---|\.\.\.)\s*" %) (str/split-lines text))))

(defn checks-changes?
  "Whether a workflow's on: value runs it when a pull request opens or
  updates, or on a push that is not only of tags."
  [on]
  (let [events (if (map? on) on (zipmap (re-seq #"[A-Za-z_]+" (str on)) (repeat nil)))
        pr (find events "pull_request")
        push (find events "push")]
    (boolean
     (or (and pr (let [types (when (map? (val pr)) (get (val pr) "types"))]
                   (or (nil? types) (re-find #"\b(?:opened|synchronize|reopened)\b" (pr-str types)))))
         (and push (let [p (val push)]
                     (or (not (map? p)) (not (contains? p "tags"))
                         (contains? p "branches") (contains? p "branches-ignore"))))))))

(def ^:private word #"[A-Za-z0-9_./:@%+,=-]+")

(def ^:private assignment #"([A-Za-z_][A-Za-z0-9_]*)=(.*)")

(def ^:private script-names #{"test" "lint" "check" "typecheck" "build"})

(def ^:private make-targets #{"check" "test" "lint" "build" "ci" "verify"})

(defn check-command?
  "Whether argv is a command a check recipe may copy from a workflow: cargo
  fmt with --check, clippy, build, test, check, doc or nextest run; npm, pnpm,
  yarn or bun test, run with a test, lint, check, typecheck or build script,
  or for pnpm and yarn that script name alone; pytest, python -m pytest, mypy
  and ruff check or ruff format --check, each also under uv run or poetry
  run; go vet, test or build, and golangci-lint run; make with no target or
  check, test, lint, build, ci or verify; bb test, lint, check or ci, clojure
  or clj with a -M or -X alias named test, lint or check, lein test and
  clj-kondo --lint. Never one with --fix or --write."
  [argv]
  (let [argv (vec (if (and (#{"uv" "poetry"} (first argv)) (= "run" (second argv))) (drop 2 argv) argv))
        [cmd sub arg] argv]
    (boolean
     (and (seq argv)
          (not-any? #(re-matches #"--(?:fix|write)(?:=.*)?" %) argv)
          (case cmd
            "cargo" (let [[sub & more] (cond->> (rest argv) (some-> sub (str/starts-with? "+")) rest)]
                      (case sub
                        "fmt" (some #{"--check"} more)
                        ("clippy" "build" "test" "check" "doc") true
                        "nextest" (= "run" (first more))
                        false))
            ("npm" "pnpm" "yarn" "bun") (or (= "test" sub)
                                            (and (= "run" sub) (script-names arg))
                                            (and (#{"pnpm" "yarn"} cmd) (script-names sub)))
            ("pytest" "mypy") true
            ("python" "python3") (and (= "-m" sub) (#{"pytest" "mypy"} arg))
            "ruff" (or (= "check" sub) (and (= "format" sub) (some #{"--check"} argv)))
            "go" (#{"vet" "test" "build"} sub)
            "golangci-lint" (= "run" sub)
            "make" (every? #(or (str/starts-with? % "-") (re-matches assignment %) (make-targets %)) (rest argv))
            "bb" (#{"test" "lint" "check" "ci"} sub)
            ("clojure" "clj") (let [[_ aliases] (re-matches #"-[MX]((?::[A-Za-z0-9_.-]+)+)" (str sub))]
                                (and aliases (some #{"test" "lint" "check"} (str/split aliases #":"))))
            "lein" (= "test" sub)
            "clj-kondo" (some #{"--lint"} argv)
            false)))))

(defn- run-defaults [m] (let [d (get-in m ["defaults" "run"])] (when (map? d) d)))

(defn- shell-name
  "The shell a step's run text runs under: its shell:, else defaults.run.shell
  of its job, then of its workflow, else pwsh on a Windows runner."
  [wf job step]
  (let [shell (some #(let [s (get % "shell")] (when (string? s) s)) [step (run-defaults job) (run-defaults wf)])]
    (cond
      (not (str/blank? shell)) (first (str/split (str/trim shell) #"\s+"))
      (re-find #"(?i)windows" (str (get job "runs-on"))) "pwsh")))

(defn- join-dir
  "The directory, relative to the repository root, that the relative path to
  names from dir (\"\" for the root), or nil when to is absolute or leaves the
  repository."
  [dir to]
  (when-not (re-find #"^[/~]" to)
    (let [p (str (.normalize (java.nio.file.Paths/get dir (into-array String [to]))))]
      (when-not (or (= ".." p) (str/starts-with? p "../")) p))))

(defn- working-directory [wf job step]
  (some #(get % "working-directory") [step (run-defaults job) (run-defaults wf)]))

(defn- step-skip
  "Why a workflow step is left out whole, or nil."
  [wf job step]
  (let [envs (map #(get % "env") [wf job step])
        wd (working-directory wf job step)]
    (cond
      (contains? job "environment") :environment
      (or (contains? job "if") (contains? step "if")) :conditional
      (some #(str/includes? (pr-str %) "${{") (concat [(get step "run") wd (get step "shell")] envs)) :expression
      (some #(and (some? %) (not (map? %))) envs) :env
      (not (contains? #{nil "bash" "sh"} (shell-name wf job step))) :shell
      (and wd (nil? (join-dir "" (str wd)))) :directory)))

(defn- run-lines
  "A run: script's commands: lines with \\ continuations joined, blank and
  comment lines dropped."
  [run]
  (->> (str/split (str/replace run #"\\\r?\n\s*" " ") #"\r?\n")
       (map str/trim)
       (remove #(or (str/blank? %) (str/starts-with? % "#")))))

(defn- assignments [tokens] (into {} (map #(vec (rest (re-matches assignment %)))) tokens))

(defn- line-results
  "[{:run line :gate {:argv :dir :env}} or {:run line :reason}] for each line
  of a step's run text, starting in dir with env. cd DIR and export NAME=VALUE
  lines carry into the lines after them; a line that changes the directory or
  environment any other way leaves the rest of the step :shell-state. A line
  with shell syntax is :shell-syntax, and a command not on the allowlist
  :not-a-gate."
  [run dir env]
  (loop [[line & more :as lines] (run-lines run) dir dir env env out []]
    (if-not line
      out
      (let [tokens (let [ts (str/split line #"\s+")] (when (every? #(re-matches word %) ts) ts))
            [assigns argv] (split-with #(re-matches assignment %) tokens)
            cd (when (and (= "cd" (first tokens)) (= 2 (count tokens))) (join-dir dir (second tokens)))]
        (cond
          cd (recur more cd env out)
          (and (= "export" (first tokens)) (next tokens) (every? #(re-matches assignment %) (rest tokens)))
          (recur more dir (merge env (assignments (rest tokens))) out)
          (re-find #"^(?:cd|pushd|popd|export|source|unset|\.)(?:\s|$)" line)
          (into out (for [l lines] {:run l :reason :shell-state}))
          (nil? tokens) (recur more dir env (conj out {:run line :reason :shell-syntax}))
          (and (seq argv) (check-command? argv))
          (recur more dir env (conj out {:run line :gate {:argv (vec argv) :dir dir :env (merge env (assignments assigns))}}))
          :else (recur more dir env (conj out {:run line :reason :not-a-gate})))))))

(defn- failures-for [text]
  (cond (re-find #"\bcargo\b" text) :cargo
        (re-find #"\b(?:clojure|clj|bb|lein)\b" text) :clojure-test))

(defn- slug [s]
  (let [s (-> (str/lower-case s) (str/replace #"[^a-z0-9]+" "-") (str/replace #"^-+|-+$" ""))]
    (subs s 0 (min 40 (count s)))))

(defn- command-name [argv]
  (or (->> argv
           (remove #(or (str/starts-with? % "-") (= "run" %) (re-matches assignment %)))
           (take 2)
           (map #(last (str/split % #"/")))
           (str/join " ")
           slug
           not-empty)
      "step"))

(defn- step-results
  "The gates and skipped lines of one workflow step with run: text."
  [wf job step]
  (let [run (get step "run")]
    (if-let [reason (step-skip wf job step)]
      [{:run (str/trim run) :reason reason}]
      (let [env (into (sorted-map) (for [m [wf job step] [k v] (get m "env")] [k (str (or v ""))]))
            results (line-results run (join-dir "" (str (or (working-directory wf job step) ""))) env)
            named (when (= 1 (count (filter :gate results))) (some-> (get step "name") slug not-empty))]
        (for [{:keys [gate] :as r} results]
          (if gate
            (let [{:keys [argv dir env]} gate]
              (assoc r :gate (cond-> {:name (keyword (or named (command-name argv))) :argv argv}
                               (not (str/blank? dir)) (assoc :dir dir)
                               (seq env) (assoc :env env)
                               (failures-for (str/join " " argv)) (assoc :failures (failures-for (str/join " " argv))))))
            r))))))

(defn workflow-gates
  "Gates from tree's workflows under .github/workflows (.yml and .yaml), in
  file, job, step and line order, without repeats: {:gates :used :ignored
  :skipped}. :used names the workflows read, :ignored [{:file :reason}] the
  ones that do not run on pull requests or branch pushes or cannot be read,
  and :skipped [{:file :job :step :run :reason}] the run: lines left out."
  [tree]
  (let [parsed (for [file (filter #(re-matches #"\.github/workflows/[^/]+\.ya?ml" %) (:paths tree))
                     :let [wf (try (read-workflow ((:read tree) file)) (catch Exception _ ::unreadable))]]
                 (cond
                   (not (map? wf)) {:file file :ignored :unreadable}
                   (checks-changes? (get wf "on")) {:file file :workflow wf}
                   :else {:file file :ignored :not-run-on-changes}))
        considered (for [{:keys [file workflow]} parsed
                         :when workflow
                         :let [jobs (get workflow "jobs")]
                         [job-name job] (when (map? jobs) jobs)
                         :when (map? job)
                         :let [steps (get job "steps")]
                         step (when (sequential? steps) steps)
                         :when (and (map? step) (string? (get step "run")) (not (str/blank? (get step "run"))))
                         r (step-results workflow job step)]
                     (merge {:file file :job job-name} (when (get step "name") {:step (get step "name")}) r))]
    {:gates (->> (keep #(some-> (:gate %) (assoc :source (:file %))) considered)
                 (reduce (fn [[acc seen] g]
                           (let [k [(:argv g) (:dir g) (:env g)]]
                             (if (seen k) [acc seen] [(conj acc g) (conj seen k)])))
                         [[] #{}])
                 first)
     :used (vec (for [r parsed :when (:workflow r)] (:file r)))
     :ignored (vec (for [r parsed :when (:ignored r)] {:file (:file r) :reason (:ignored r)}))
     :skipped (vec (for [r considered :when (:reason r)] (select-keys r [:file :job :step :run :reason])))}))

;; Toolchains

(defn- read-clojure [text]
  (when text
    (try (binding [*read-eval* false] (read-string text)) (catch Exception _ nil))))

(defn- read-json [text]
  (when text
    (try (json/read-str text) (catch Exception _ nil))))

(defn- make-target [tree]
  (some (fn [name]
          (when-let [text ((:read tree) name)]
            (some #(when (re-find (re-pattern (str "(?m)^" % "\\s*::?(?!=)")) text) %) ["check" "test"])))
        ["GNUmakefile" "makefile" "Makefile"]))

(defn toolchain-gates
  "Gates from the toolchain files at tree's root: {:toolchains [kw...] :gates
  [...]}. A Makefile target is used only when no other toolchain gives a gate."
  [tree]
  (let [has? #(contains? (:paths tree) %)
        text #((:read tree) %)
        gate (fn [n argv source & [failures]]
               (cond-> {:name n :argv argv :source source} failures (assoc :failures failures)))
        cargo-toml (text "Cargo.toml")
        workspace (when (and cargo-toml (re-find #"(?m)^\s*\[workspace\]" cargo-toml)) ["--workspace"])
        cargo (when cargo-toml
                [(gate :cargo-fmt ["cargo" "fmt" "--all" "--" "--check"] "Cargo.toml" :cargo)
                 (gate :cargo-clippy (into ["cargo" "clippy"] (concat workspace ["--all-targets" "--" "-D" "warnings"]))
                       "Cargo.toml" :cargo)
                 (gate :cargo-build (into ["cargo" "build"] workspace) "Cargo.toml" :cargo)
                 (gate :cargo-test (into ["cargo" "test"] workspace) "Cargo.toml" :cargo)])
        bb (when (some-> (read-clojure (text "bb.edn")) :tasks (get 'test))
             [(gate :bb-test ["bb" "test"] "bb.edn" :clojure-test)])
        deps (let [alias (some-> (read-clojure (text "deps.edn")) :aliases :test)
                   flag (when (map? alias) (cond (:main-opts alias) "-M:test" (:exec-fn alias) "-X:test"))]
               (when flag [(gate :clojure-test ["clojure" flag] "deps.edn" :clojure-test)]))
        scripts (get (read-json (text "package.json")) "scripts")
        pm (cond (has? "pnpm-lock.yaml") "pnpm" (has? "yarn.lock") "yarn"
                 (or (has? "bun.lockb") (has? "bun.lock")) "bun" :else "npm")
        node (vec (for [s ["lint" "test"]
                        :let [v (get scripts s)]
                        :when (and (string? v) (not (str/includes? v "no test specified")))]
                    (gate (keyword (str pm "-" s)) [pm "run" s] "package.json")))
        pyproject (text "pyproject.toml")
        runner (cond (has? "uv.lock") ["uv" "run"] (has? "poetry.lock") ["poetry" "run"])
        python (when pyproject
                 (vec (concat
                       (when (or (re-find #"(?m)^\s*\[tool\.ruff" pyproject) (has? "ruff.toml") (has? ".ruff.toml")
                                 (re-find #"[\"']ruff\b" pyproject))
                         [(gate :ruff (into (vec runner) ["ruff" "check" "."]) "pyproject.toml")])
                       (when (or (re-find #"(?m)^\s*\[tool\.pytest" pyproject) (has? "pytest.ini")
                                 (re-find #"[\"']pytest\b" pyproject))
                         [(gate :pytest (into (vec runner) ["pytest"]) "pyproject.toml")]))))
        go (when (has? "go.mod")
             [(gate :go-vet ["go" "vet" "./..."] "go.mod") (gate :go-test ["go" "test" "./..."] "go.mod")])
        found (filter (comp seq second) [[:cargo cargo] [:clojure (concat bb deps)] [:node node] [:python python] [:go go]])
        target (make-target tree)
        make (when (and target (empty? found)) [(gate (keyword (str "make-" target)) ["make" target] "Makefile")])]
    {:toolchains (vec (concat (map first found) (when make [:make])))
     :gates (vec (concat (mapcat second found) make))}))

(def manifests
  "Toolchain files the layout lists, with what each holds."
  (array-map "Cargo.toml" "Cargo manifest" "deps.edn" "Clojure dependencies and aliases" "bb.edn" "Babashka tasks"
             "package.json" "npm package and scripts" "pyproject.toml" "Python project" "go.mod" "Go module"
             "Makefile" "Make targets"))

(def directories
  "What common top-level directories hold, for the layout."
  {"src" "Source" "lib" "Library source" "test" "Tests" "tests" "Tests" "spec" "Tests"
   "docs" "Documentation" "doc" "Documentation" "examples" "Examples" "scripts" "Scripts"
   "bin" "Executables" "cmd" "Commands" "pkg" "Packages" "internal" "Internal packages"
   "benches" "Benchmarks" ".github" "GitHub workflows and templates"})

(def text-pathspecs
  "Pathspecs the em dash step reads beyond clajent.checks/text-files, by toolchain."
  {:cargo ["*.rs" "*.toml"] :go ["*.go"] :node ["*.js" "*.jsx" "*.ts" "*.tsx"] :python ["*.py" "*.toml"]})

(defn base-tree
  "The files of commit in the repository at root, as the tree plan reads:
  {:paths (sorted set of file paths) :read (fn [path] text or nil)}. Symlinks
  and submodules are left out; :read reads each file once, when asked."
  [root commit]
  (let [paths (into (sorted-set)
                    (keep #(let [[_ mode type path] (re-matches #"(?s)(\d+) (\w+) \S+\t(.*)" %)]
                             (when (and (= "blob" type) (not= "120000" mode)) path)))
                    (str/split (git/git root "ls-tree" "-r" "-z" commit) #"\u0000"))]
    {:paths paths
     :read (memoize #(when (contains? paths %) (git/git root "cat-file" "blob" (str commit ":" %))))}))

(defn merge-friendly
  "The files plan-issues may let concurrent changes share: root README,
  CHANGELOG, CHANGES and HISTORY files, Clojure test runners and Rust test
  lists, from the tracked paths files."
  [files]
  (vec (sort (filter #(or (re-matches #"(?i)(?:README|CHANGELOG|CHANGES|HISTORY)(?:\.\w+)?" %)
                          (re-find #"(?:^|/)test[_-]runner\.clj$" %)
                          (re-matches #"tests/(?:main|mod)\.rs" %))
                     files))))

(defn- default-branch
  "The remote default branch as a ref such as origin/main: origin/HEAD's
  target, else origin/main or origin/master, the first that names a commit,
  or nil."
  [root]
  (let [r (checks/command root ["git" "symbolic-ref" "--quiet" "--short" "refs/remotes/origin/HEAD"])
        exists? #(:ok? (checks/command root ["git" "rev-parse" "--verify" "--quiet" (str % "^{commit}")]))]
    (first (filter exists? (concat (when (:ok? r) [(str/trim (:out r))]) ["origin/main" "origin/master"])))))

(defn- origin? [root] (:ok? (checks/command root ["git" "remote" "get-url" "origin"])))

;; Rendering

(defn- doc-escape [s] (-> s (str/replace "\\" "\\\\") (str/replace "\"" "\\\"")))

(defn- sh-quote [s] (if (re-matches word s) s (str "'" (str/replace s "'" "'\\''") "'")))

(defn command-text
  "A gate's command as one line of shell text: its env as NAME=value, the
  argv, and (in DIR) for a working directory."
  [{:keys [argv dir env]}]
  (cond-> (str/join " " (concat (for [[k v] env] (str k "=" (sh-quote v))) (map sh-quote argv)))
    dir (str " (in " dir ")")))

(defn- em-dash-pathspecs [toolchains]
  (vec (distinct (concat checks/text-files (mapcat text-pathspecs toolchains)))))

(defn- gate-form [{gate-name :name :keys [argv dir env failures]}]
  (let [opts (cond-> []
               (seq env) (conj (str ":env " (pr-str env)))
               failures (conj (str ":failures " (case failures
                                                  :cargo "checks/cargo-failures"
                                                  :clojure-test "checks/clojure-test-failures"))))]
    (str "[" gate-name " #(checks/command " (if dir (str "(str root \"/\" " (pr-str dir) ")") "root") " " (pr-str argv)
         (when (seq opts) (str " {" (str/join " " opts) "}"))
         ")]")))

(defn check-text
  "The text of .cj/recipes/check.clj for gates, from source (a description
  of where they came from), with the em dash step over pathspecs and the
  commit step against base."
  [{:keys [repo gates source pathspecs base]}]
  (let [rows (concat (for [g gates] [(str (:name g)) (command-text g)])
                     [[":em-dashes" (str "no em dashes in tracked " (str/join " " pathspecs) " files")]
                      [":commits" (str "commits in " base "..HEAD have conventional-commit subjects "
                                       "and no attribution lines (skipped when " base " does not exist)")]])
        width (+ 2 (apply max (map (comp count first) rows)))
        pad #(str % (apply str (repeat (- width (count %)) \space)))]
    (str "(ns cj.project.check\n"
         "  \"Run the checks for " (doc-escape repo) " and return a pass/fail report. Changes nothing.\n\n"
         "  Written by cj project init " (doc-escape source) ". Edit the steps to match\n"
         "  how the project is checked.\n\n"
         "  Steps, in order, from the repository root:\n\n"
         (str/join (for [[n text] rows] (str "  - " (pad n) (doc-escape text) "\n")))
         "\n"
         "  Every step runs even when an earlier one fails. Returns\n"
         "  clajent.checks/run-steps' report with :root added.\"\n"
         "  {:cj/examples [\"cj run check\"]}\n"
         "  (:require [clajent.checks :as checks]))\n\n"
         "(defn steps\n"
         "  \"The steps for the repository at root as [name f] pairs in run order.\"\n"
         "  [root]\n"
         "  ["
         (str/join "\n   " (concat (map gate-form gates)
                                   [(str "[:em-dashes #(checks/em-dashes root {:pathspecs " (pr-str pathspecs) "})]")
                                    (str "[:commits #(checks/commit-messages root {:base " (pr-str base) "})]")]))
         "])\n\n"
         "(defn -main [& _]\n"
         "  (let [root (checks/repo-root (System/getProperty \"user.dir\"))]\n"
         "    (assoc (checks/run-steps (steps root)) :root root)))\n")))

(defn config-text
  "The text of .cj/cj.edn: merge-friendly files for plan-issues when there are
  any, and the Stop gate on the check recipe, commented out."
  [merge-friendly]
  (str ";; cj project config, written by cj project init. It merges over the built-in\n"
       ";; and user cj.edn.\n"
       ";;\n"
       ";; Uncomment :stop to run the check recipe at the end of every agent turn that\n"
       ";; left changes. A failing check blocks the stop until it passes, so turn it\n"
       ";; on once cj run check passes here, and mind how long the check takes.\n"
       (when (seq merge-friendly) ";; plan-issues lets concurrent changes share the :merge-friendly files.\n")
       "{;; :stop {:recipe check :when :dirty}\n"
       (if (seq merge-friendly)
         (str " :recipes {plan-issues {:merge-friendly " (pr-str merge-friendly) "}}}\n")
         "}\n")))

(defn agents-text
  "The text of AGENTS.md: layout rows from the tracked paths files, the check
  steps, and the conventions the check enforces."
  [{:keys [repo files gates pathspecs base]}]
  (let [top (distinct (map #(first (str/split % #"/")) files))
        dirs (sort (filter (fn [d] (some #(str/starts-with? % (str d "/")) files)) top))
        rows (concat (for [[m note] manifests :when (some #{m} files)] [(str "`" m "`") note])
                     (for [d dirs :when (or (not (str/starts-with? d ".")) (directories d))]
                       [(str "`" d "/`") (get directories d "")])
                     [["`.cj/`" "cj project layer: the check recipe and config"]])]
    (str "# Working on " repo "\n\n"
         "Written by `cj project init` for agents and contributors working here. Keep it\n"
         "current as the project changes.\n\n"
         "## Layout\n\n"
         "| Path | Contents |\n|---|---|\n"
         (str/join (for [[p note] rows] (str "| " p " | " note " |\n")))
         "\n## Checks\n\n"
         "Run `cj run check` before pushing; it must report `:ok? true`. It runs these\n"
         "commands from `.cj/recipes/check.clj`, every one even when an earlier one\n"
         "fails, then checks the conventions below:\n\n"
         (str/join (for [g gates] (str "- `" (command-text g) "`\n")))
         (when (empty? gates) "- none yet; add the project's own commands to the recipe\n")
         "\n## Conventions\n\n"
         "The check enforces these:\n\n"
         "- Commit subjects in `" base "..HEAD` use conventional-commit prefixes (`feat:`,\n"
         "  `fix:`, `docs:`, `test:`, `refactor:`, `chore:`).\n"
         "- Commit messages have no Co-Authored-By, Assisted-By or Generated-By\n"
         "  trailers and no \"Generated with\" lines.\n"
         "- Tracked " (str/join " " (map #(str "`" % "`") pathspecs)) " files have no em dashes.\n")))

;; Plan and apply

(defn- gate-summary [g] (select-keys g [:name :argv :dir :env :source]))

(defn plan
  "What cj project init would do for the Git repository containing dir, an
  absolute directory. Reads only:

    {:root \"/abs/repo\"
     :base {:ref \"origin/main\" :commit \"SHA\"}
     :detected {:toolchains [:cargo] :workflows [\".github/workflows/ci.yml\"]
                :merge-friendly [\"README.md\"]}
     :gates [{:name :fmt :argv [\"cargo\" \"fmt\" ...] :source \".github/workflows/ci.yml\"}]
     :files [{:path \".cj/recipes/check.clj\" :action :create :text \"...\"}
             {:path \"AGENTS.md\" :action :exists}]
     :branch \"cj-project-init\"}

  Detection reads the files of :base's commit, the remote default branch, or
  HEAD when there is none, which is also where the branch starts. :gates come
  from the workflows when they give any (:source the workflow file), else the
  toolchain (:source its file). :detected also has :ignored-workflows, and
  the plan :skipped-steps and :notes, when there are any. A file the base
  commit has is :exists and is not written."
  [dir]
  (let [root (checks/repo-root dir)
        remote (default-branch root)
        base {:ref (or remote "HEAD") :commit (git/resolve-commit root (or remote "HEAD"))}
        tree (base-tree root (:commit base))
        files (vec (:paths tree))
        wf (workflow-gates tree)
        tc (toolchain-gates tree)
        from-workflows? (boolean (seq (:gates wf)))
        gates (first (reduce (fn [[acc seen] g]
                               (let [n (first (remove seen (cons (:name g) (map #(keyword (str (name (:name g)) "-" %))
                                                                                (range 2 1000)))))]
                                 [(conj acc (assoc g :name n)) (conj seen n)]))
                             [[] #{:em-dashes :commits}]
                             (if from-workflows? (:gates wf) (:gates tc))))
        commits-base (or remote "origin/main")
        mf (merge-friendly files)
        pathspecs (em-dash-pathspecs (:toolchains tc))
        repo (.getName (io/file root))
        source (cond from-workflows? (str "from the run: steps of " (str/join ", " (distinct (map :source gates))))
                     (seq gates) (str "from " (str/join ", " (distinct (map :source gates))))
                     :else "with no project commands; add the project's tests as steps")
        texts {check-path #(check-text {:repo repo :gates gates :source source :pathspecs pathspecs :base commits-base})
               config-path #(config-text mf)
               agents-path #(agents-text {:repo repo :files files :gates gates :pathspecs pathspecs :base commits-base})}
        planned (vec (for [p [check-path config-path agents-path]]
                       (if (contains? (:paths tree) p)
                         {:path p :action :exists}
                         {:path p :action :create :text ((texts p))})))
        notes (concat
               (when-not remote
                 ["There is no origin/HEAD, origin/main or origin/master, so the branch starts at HEAD and gh picks the pull request's base."])
               (when-not (origin? root)
                 ["There is no origin remote. cj project init pushes its branch to origin, so only --dry-run works here."])
               (for [{:keys [path action]} planned :when (and (= :create action) (.exists (io/file root path)))]
                 (str path " is in this checkout but not in " (:ref base) ", so the branch adds its own."))
               (when (empty? gates)
                 ["No CI workflow steps or toolchain found, so the check runs only the em dash and commit steps. Add the project's own commands to .cj/recipes/check.clj."]))]
    (cond-> {:root root
             :base base
             :detected (cond-> {:toolchains (:toolchains tc) :workflows (:used wf) :merge-friendly mf}
                         (seq (:ignored wf)) (assoc :ignored-workflows (:ignored wf)))
             :gates (mapv gate-summary gates)
             :files planned
             :branch branch}
      (seq (:skipped wf)) (assoc :skipped-steps (:skipped wf))
      (seq notes) (assoc :notes (vec notes)))))

(defn pr-body
  "The draft pull request's body for the files written and the plan's gates."
  [{:keys [gates]} written]
  (let [what {check-path "the steps `cj run check` runs"
              config-path "lists files plan-issues treats as merge-friendly, with the Stop gate commented out"
              agents-path "the layout, the check command and conventions, for agents and contributors"}]
    (str "Sets up this repository for cj. Written by `cj project init`.\n\n"
         (str/join (for [p written] (str "- `" p "`: " (what p) "\n")))
         "\n## Checks\n\n"
         (str/join (for [g gates] (str "- `" (command-text g) "`\n")))
         "- em dashes in tracked text files\n"
         "- commit subjects and attribution lines\n")))

(defn- keep-tail [s n]
  (let [s (or s "")] (subs s (max 0 (- (count s) n)))))

(defn run-check
  "Run cj run check in dir once (the cj executable turns use, see
  clajent.cli.hooks/cj-command) and return {:argv :exit :ok?}, with the
  report's :failed and :skipped when its output reads as EDN, else the tail
  of its output."
  [dir]
  (let [argv [(hooks/cj-command) "run" "check"]
        r (checks/command dir argv {:tail 16777216})
        report (try (edn/read-string {:default tagged-literal} (:out r)) (catch Exception _ nil))]
    (cond-> {:argv argv :exit (:exit r) :ok? (:ok? r)}
      (map? report) (merge (select-keys report [:failed :skipped]))
      (not (map? report)) (assoc :out (keep-tail (:out r) 2000) :err (keep-tail (:err r) 2000)))))

(def check-note
  (str "The check ran in the new worktree, where the project's dependencies are not installed "
       "(no node_modules or virtualenv) and the repository's existing em dashes and commit subjects "
       "are unchanged. A step that fails there may pass in a checkout with dependencies installed; "
       "run cj run check on the branch there to see."))

(defn- cleanup
  "Commands that remove what a failed apply! made, from prepare!'s :created."
  [root {:keys [path pushed?]}]
  (let [git (str "git -C " (sh-quote root) " ")]
    (cond-> [(str git "worktree remove --force " (sh-quote path)) (str git "branch -D " branch)]
      pushed? (conj (str git "push origin --delete " branch)))))

(defn apply!
  "Write plan's :create files on a new branch from its :base commit in a new
  worktree, commit, push to origin and open a draft pull request against the
  default branch (clajent.worktree/prepare!), then run the check there once
  with (run-check worktree-path), default run-check. Returns

    {:root :branch :worktree :commit :pr {:number :url} :written [path] :check {...}}

  or {:root :written [] :note} when there is nothing to write. :check has a
  :note when the check fails. Throws :missing-remote without an origin remote,
  and :already-exists when the branch exists here or on origin or its worktree
  path does, before anything is made. A failure after the worktree exists
  rethrows with :cleanup, the commands that remove what was made. :gh holds
  clajent.gh/run's :binary and :env."
  ([plan] (apply! plan {}))
  ([{:keys [root base] :as plan} {:keys [gh] run-check-fn :run-check :or {run-check-fn run-check}}]
   (let [create (filterv #(= :create (:action %)) (:files plan))
         path (worktree/default-path root branch)]
     (if (empty? create)
       {:root root :written [] :note "Nothing to write: the files cj project init writes exist already."}
       (do
         (when-not (origin? root)
           (throw (ex-info "cj project init pushes its branch to origin, and this repository has no origin remote"
                           {:kind :missing-remote :remote "origin"
                            :hint "git remote add origin URL, or cj project init --dry-run to see the plan"})))
         (when (worktree/branch-exists? root branch)
           (throw (ex-info (str "Branch " branch " already exists") {:kind :already-exists :branch branch})))
         (when (.exists (io/file path))
           (throw (ex-info (str "Worktree path already exists: " path) {:kind :already-exists :path path})))
         (when-not (str/blank? (git/git root "ls-remote" "--heads" "origin" (str "refs/heads/" branch)))
           (throw (ex-info (str "Branch " branch " already exists on origin")
                           {:kind :already-exists :branch branch :remote "origin"})))
         (let [written (mapv :path create)
               made (try
                      (worktree/prepare! root {:branch branch :base (:commit base) :path path :message title :title title
                                               :body (pr-body plan written) :gh gh
                                               :pr-base (when (not= "HEAD" (:ref base)) (str/replace (:ref base) #"^origin/" ""))
                                               :files (into (array-map) (map (juxt :path :text) create))})
                      (catch clojure.lang.ExceptionInfo e
                        (throw (if-let [created (:created (ex-data e))]
                                 (ex-info (ex-message e) (assoc (ex-data e) :cleanup (cleanup root created)) e)
                                 e))))
               check (run-check-fn (:path made))]
           {:root root :branch branch :worktree (:path made) :commit (:kickoff made) :pr (:pr made)
            :written written :check (cond-> check (false? (:ok? check)) (assoc :note check-note))}))))))

(defn parse-args
  "Options from cj project init's arguments after init: :dry-run? and :dir."
  [args]
  (loop [[a & more] args opts {}]
    (cond
      (nil? a) opts
      (= "--dry-run" a) (recur more (assoc opts :dry-run? true))
      (str/starts-with? a "--dir=") (recur more (assoc opts :dir (subs a (count "--dir="))))
      (= "--dir" a) (if-let [d (first more)] (recur (rest more) (assoc opts :dir d)) (invalid! "--dir needs a value"))
      :else (invalid! (str "Unknown argument " a)))))

(defn command
  "Run cj project ARGS from cwd. Calls (emit! plan) with the plan, then, unless
  --dry-run, applies it with options (see apply!) and returns the result;
  with --dry-run returns nil."
  ([cwd args emit!] (command cwd args emit! {}))
  ([cwd [sub & args] emit! options]
   (when-not (= "init" sub)
     (invalid! (if sub (str "Unknown project command: " sub) "cj project needs a command")))
   (let [{:keys [dry-run? dir]} (parse-args args)
         dir (let [f (io/file (or dir "."))] (.getCanonicalPath (if (.isAbsolute f) f (io/file cwd (str f)))))
         _ (when-not (.isDirectory (io/file dir)) (invalid! (str "Not a directory: " dir)))
         p (plan dir)]
     (emit! (assoc p :dry-run? (boolean dry-run?)))
     (when-not dry-run? (apply! p options)))))

(defn doctor
  "cj doctor's :project for cwd: the repository root and whether cwd has a
  project check recipe as turns and the Stop gate find it, in cwd's own
  .cj/recipes (clajent.cli.turn/check-recipe?), with a :hint when it does
  not. nil outside a Git work tree."
  [cwd]
  (let [r (when (.isDirectory (io/file cwd)) (checks/command cwd ["git" "rev-parse" "--show-toplevel"]))]
    (when (:ok? r)
      (let [root (str/trim (:out r))
            check? (turn/check-recipe? cwd)]
        (cond-> {:root root :check-recipe? check?}
          (not check?)
          (assoc :hint (if (.isFile (io/file root check-path))
                         (str "cj reads .cj from the current directory, so turns and the Stop gate started here "
                              "find no check recipe. Run cj from " root ", which has " check-path ".")
                         (str "No " check-path ", so agent turns and the Stop gate have no project checks. "
                              "Run cj project init (--dry-run to preview) to write one."))))))))
