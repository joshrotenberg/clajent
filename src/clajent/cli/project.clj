(ns clajent.cli.project
  "cj project init: set up a repository for cj in one step.

  It detects the project and plans three files, each only when it does not
  exist:

  - .cj/recipes/check.clj, a check recipe over clajent.checks. Its commands
    come from the run: steps of the GitHub Actions workflows that run on
    pull_request, or on push without a tags filter. Steps that set up or
    publish, use ${{ }} expressions, have an if: or use a shell other than
    bash or sh are left out and listed under :skipped-steps. Without such
    steps they come from the toolchain: Cargo (fmt, clippy -D warnings, build,
    test), bb.edn's test task and deps.edn's :test alias, package.json's lint
    and test scripts, pytest and ruff when pyproject.toml configures them,
    go vet and go test, and when none of those is found a Makefile check or
    test target. Em dash and commit message steps follow.
  - .cj/cj.edn: :stop runs the check at the end of an agent turn that left
    changes, and plan-issues treats the README, CHANGELOG and test lists it
    finds as merge-friendly.
  - AGENTS.md: the layout, the check command and the conventions the check
    enforces. Personal rules belong in the user's house rules.

  plan reads only. apply! writes the planned files on a new branch in a
  worktree (clajent.worktree/prepare!), pushes it, opens a draft pull request
  and runs the new check there once."
  (:require [clajent.checks :as checks]
            [clajent.cli.hooks :as hooks]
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

;; GitHub Actions workflows. Only the parts a check needs are read: the
;; top-level on: block and the scalar keys of each item under a steps: key.

(defn- indent [line] (count (re-find #"^ *" line)))

(defn- blank-or-comment? [line] (boolean (re-matches #"\s*(#.*)?" line)))

(defn- unquote-scalar [s]
  (let [s (str/trim s)]
    (cond
      (re-matches #"\".*\"" s) (str/replace (subs s 1 (dec (count s))) #"\\(.)"
                                            (fn [[_ c]] (case c "n" "\n" "t" "\t" c)))
      (re-matches #"'.*'" s) (str/replace (subs s 1 (dec (count s))) "''" "'")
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

(def ^:private key-line #" *([A-Za-z0-9_-]+|\"[^\"]*\"|'[^']*')\s*:(?:\s+(.*)|\s*)")

(defn- scalars
  "The keys of the mapping whose keys start at column k in lines, each with
  its value read as a scalar."
  [lines k]
  (let [starts (keep-indexed (fn [i l] (when (and (= k (indent l)) (re-matches key-line l)) i)) lines)]
    (into {} (for [[a b] (partition 2 1 (concat starts [(count lines)]))
                   :let [[_ key head] (re-matches key-line (nth lines a))
                         more (take-while #(or (str/blank? %) (> (indent %) k)) (subvec lines (inc a) b))]]
               [(unquote-scalar key) (scalar (or head "") more)]))))

(def ^:private item-line #"( *)-( *)(.*)")

(defn- items
  "The list items starting after line i (a steps: key at column s), as maps
  of their scalar keys."
  [lines i s]
  (let [body (subvec lines (inc i))
        head (first (remove blank-or-comment? body))
        item? #(and (re-matches item-line %) (not (re-matches #" *-\S.*" %)))]
    (when (and head (item? head) (>= (indent head) s))
      (let [d (indent head)
            start? #(and (= d (indent %)) (item? %))
            block (vec (take-while #(or (blank-or-comment? %) (> (indent %) d) (start? %)) body))
            starts (keep-indexed #(when (start? %2) %1) block)]
        (for [[a b] (partition 2 1 (concat starts [(count block)]))
              :let [[_ pre gap rest] (re-matches item-line (block a))
                    nested (subvec block (inc a) b)
                    k (if (str/blank? rest)
                        (or (some->> nested (remove blank-or-comment?) first indent) 0)
                        (+ (count pre) 1 (count gap)))
                    lines (cond->> nested
                            (not (str/blank? rest)) (into [(str (apply str (repeat k \space)) rest)]))]]
          (scalars (vec lines) k))))))

(defn workflow-steps
  "Every item under a steps: key in a GitHub Actions workflow's text, in file
  order, as a map of its scalar keys (\"name\", \"run\", \"if\", \"shell\",
  \"working-directory\", ...)."
  [text]
  (let [lines (vec (str/split-lines text))]
    (vec (for [[i line] (map-indexed vector lines)
               :when (re-matches #" *steps:\s*(#.*)?" line)
               item (items lines i (indent line))]
           item))))

(defn workflow-triggers
  "The text of a workflow's top-level on: key with the lines nested under it,
  or nil."
  [text]
  (let [lines (vec (str/split-lines text))
        i (first (keep-indexed #(when (re-matches #"(?:on|\"on\"|'on')\s*:.*" %2) %1) lines))]
    (when i
      (str/join "\n" (cons (second (re-matches #"[^:]*:(.*)" (lines i)))
                           (take-while #(or (blank-or-comment? %) (pos? (indent %))) (subvec lines (inc i))))))))

(defn checks-changes?
  "Whether a workflow's trigger text runs it on pull_request, or on push
  without a tags filter."
  [triggers]
  (boolean (and triggers
                (or (re-find #"\bpull_request\b" triggers)
                    (and (re-find #"\bpush\b" triggers) (not (re-find #"\btags\s*:" triggers)))))))

(def setup-patterns
  "Commands in a workflow step that install, configure or publish rather than
  check. A step that runs one is left out of the check."
  [#"(?m)^\s*(?:sudo\s+)?(?:apt|apt-get|brew|choco|yum|dnf|apk|snap)\s"
   #"\b(?:npm|pnpm|yarn|bun)\s+(?:ci|install|i|publish)\b" #"(?m)^\s*yarn\s*$"
   #"\bpip3?\s+install\b" #"\bpython3?\s+-m\s+pip\s+install\b" #"\buv\s+(?:sync|pip\s+install)\b"
   #"\bpoetry\s+install\b" #"\brustup\b" #"\bcargo\s+(?:install|binstall|publish)\b"
   #"\bgo\s+(?:install|mod\s+download)\b" #"\$\{?GITHUB_(?:ENV|PATH|OUTPUT|STEP_SUMMARY)\b"
   #"\bcurl\b[^\n|]*\|\s*(?:ba|z)?sh\b" #"\bgit\s+(?:config|push)\b"
   #"\bdocker\s+(?:login|push)\b" #"\bgh\s+release\b" #"\btwine\s+upload\b"])

(defn- shell-name [step]
  (some-> (get step "shell") str/trim not-empty (str/split #"\s+") first))

(defn- skip-reason [step]
  (let [run (get step "run")]
    (cond
      (str/includes? run "${{") :expression
      (contains? step "if") :conditional
      (not (contains? #{nil "bash" "sh"} (shell-name step))) :shell
      (some #(re-find % run) setup-patterns) :setup)))

(defn- simple-argv
  "run split on whitespace when it is one line of words with no shell syntax
  and no leading variable assignment, else nil."
  [run]
  (let [tokens (str/split (str/trim run) #"\s+")]
    (when (and (not (str/includes? (str/trim run) "\n"))
               (every? #(re-matches #"[A-Za-z0-9_./:@%+,=-]+" %) tokens)
               (not (str/includes? (first tokens) "=")))
      tokens)))

(defn- failures-for [text]
  (cond (re-find #"\bcargo\b" text) :cargo
        (re-find #"\b(?:clojure|clj|bb|lein)\b" text) :clojure-test))

(defn- slug [s]
  (let [s (-> (str/lower-case s) (str/replace #"[^a-z0-9]+" "-") (str/replace #"^-+|-+$" ""))]
    (subs s 0 (min 40 (count s)))))

(defn- step-name [step run]
  (let [named (some-> (get step "name") slug not-empty)
        words (->> (str/split (str/trim (first (str/split-lines run))) #"\s+")
                   (remove #(str/starts-with? % "-"))
                   (take 2)
                   (map #(last (str/split % #"/"))))]
    (keyword (or named (not-empty (slug (str/join " " words))) "step"))))

(defn step-gate
  "The gate for a workflow step's run text: a direct argv for a simple
  command, otherwise the script under the step's shell (bash -eo pipefail by
  default, as GitHub runs it)."
  [step file]
  (let [run (str/trim (get step "run"))
        dir (some-> (get step "working-directory") str/trim not-empty)]
    (cond-> {:name (step-name step run)
             :argv (or (simple-argv run)
                       (if (= "sh" (shell-name step)) ["sh" "-ec" run] ["bash" "-eo" "pipefail" "-c" run]))
             :source file}
      dir (assoc :dir dir)
      (failures-for run) (assoc :failures (failures-for run)))))

(defn workflow-gates
  "Gates from the workflows under root/.github/workflows (.yml and .yaml),
  in file and step order, without repeats: {:gates :used :ignored :skipped}.
  :used names the workflows read, :ignored [{:file :reason}] the ones that do
  not run on pull requests or pushes, and :skipped [{:file :step :run
  :reason}] the run: steps left out."
  [root]
  (let [files (->> (some-> (io/file root ".github" "workflows") .listFiles)
                   (filter #(and (.isFile ^java.io.File %) (re-find #"\.ya?ml$" (.getName ^java.io.File %))))
                   (sort-by #(.getName ^java.io.File %)))
        parsed (for [^java.io.File f files
                   :let [rel (str ".github/workflows/" (.getName f))
                         text (slurp f)]]
               (if (checks-changes? (workflow-triggers text))
                 {:file rel :steps (filter #(not (str/blank? (get % "run"))) (workflow-steps text))}
                 {:file rel :ignored :not-run-on-changes}))
        considered (for [{:keys [file steps]} parsed, step steps]
                     (if-let [reason (skip-reason step)]
                       {:skip (cond-> {:file file :run (get step "run") :reason reason}
                                (get step "name") (assoc :step (get step "name")))}
                       {:gate (step-gate step file)}))]
    {:gates (->> (keep :gate considered)
                 (reduce (fn [[acc seen] g]
                           (let [k [(:argv g) (:dir g)]]
                             (if (seen k) [acc seen] [(conj acc g) (conj seen k)])))
                         [[] #{}])
                 first)
     :used (vec (for [r parsed :when (:steps r)] (:file r)))
     :ignored (vec (for [r parsed :when (:ignored r)] {:file (:file r) :reason (:ignored r)}))
     :skipped (vec (keep :skip considered))}))

;; Toolchains

(defn- read-clojure [^java.io.File f]
  (when (.isFile f)
    (try (binding [*read-eval* false] (read-string (slurp f))) (catch Exception _ nil))))

(defn- read-json [^java.io.File f]
  (when (.isFile f)
    (try (json/read-str (slurp f)) (catch Exception _ nil))))

(defn- make-target [root]
  (some (fn [name]
          (let [f (io/file root name)]
            (when (.isFile f)
              (let [text (slurp f)]
                (some #(when (re-find (re-pattern (str "(?m)^" % "\\s*::?(?!=)")) text) %) ["check" "test"])))))
        ["GNUmakefile" "makefile" "Makefile"]))

(defn toolchain-gates
  "Gates from the toolchain files at root: {:toolchains [kw...] :gates [...]}.
  A Makefile target is used only when no other toolchain gives a gate."
  [root]
  (let [f #(io/file root %)
        has? #(.isFile ^java.io.File (f %))
        gate (fn [n argv source & [failures]]
               (cond-> {:name n :argv argv :source source} failures (assoc :failures failures)))
        cargo (when (has? "Cargo.toml")
                [(gate :cargo-fmt ["cargo" "fmt" "--all" "--" "--check"] "Cargo.toml" :cargo)
                 (gate :cargo-clippy ["cargo" "clippy" "--all-targets" "--" "-D" "warnings"] "Cargo.toml" :cargo)
                 (gate :cargo-build ["cargo" "build"] "Cargo.toml" :cargo)
                 (gate :cargo-test ["cargo" "test"] "Cargo.toml" :cargo)])
        bb (when (some-> (read-clojure (f "bb.edn")) :tasks (get 'test))
             [(gate :bb-test ["bb" "test"] "bb.edn" :clojure-test)])
        deps (when-let [alias (some-> (read-clojure (f "deps.edn")) :aliases :test)]
               [(gate :clojure-test ["clojure" (if (and (map? alias) (:exec-fn alias)) "-X:test" "-M:test")]
                      "deps.edn" :clojure-test)])
        scripts (get (read-json (f "package.json")) "scripts")
        pm (cond (has? "pnpm-lock.yaml") "pnpm" (has? "yarn.lock") "yarn"
                 (or (has? "bun.lockb") (has? "bun.lock")) "bun" :else "npm")
        node (vec (for [s ["lint" "test"]
                        :let [v (get scripts s)]
                        :when (and (string? v) (not (str/includes? v "no test specified")))]
                    (gate (keyword (str pm "-" s)) [pm "run" s] "package.json")))
        pyproject (when (has? "pyproject.toml") (slurp (f "pyproject.toml")))
        uv (when (has? "uv.lock") ["uv" "run"])
        python (when pyproject
                 (vec (concat
                       (when (or (re-find #"(?m)^\s*\[tool\.ruff" pyproject) (has? "ruff.toml") (has? ".ruff.toml")
                                 (re-find #"[\"']ruff\b" pyproject))
                         [(gate :ruff (into (vec uv) ["ruff" "check" "."]) "pyproject.toml")])
                       (when (or (re-find #"(?m)^\s*\[tool\.pytest" pyproject) (has? "pytest.ini")
                                 (re-find #"[\"']pytest\b" pyproject))
                         [(gate :pytest (into (vec uv) ["pytest"]) "pyproject.toml")]))))
        go (when (has? "go.mod")
             [(gate :go-vet ["go" "vet" "./..."] "go.mod") (gate :go-test ["go" "test" "./..."] "go.mod")])
        found (filter (comp seq second) [[:cargo cargo] [:clojure (concat bb deps)] [:node node] [:python python] [:go go]])
        target (make-target root)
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

(defn- tracked [root]
  (vec (remove str/blank? (str/split (git/git root "ls-files" "-z") #"\u0000"))))

(defn merge-friendly
  "The files plan-issues may let concurrent changes share: root README,
  CHANGELOG, CHANGES and HISTORY files, Clojure test runners and Rust test
  lists, from the tracked paths files."
  [files]
  (vec (sort (filter #(or (re-matches #"(?i)(?:README|CHANGELOG|CHANGES|HISTORY)(?:\.\w+)?" %)
                          (re-find #"(?:^|/)test[_-]runner\.clj$" %)
                          (re-matches #"tests/(?:main|mod)\.rs" %))
                     files))))

(defn- default-base
  "The remote default branch commit messages are checked against:
  origin/HEAD's target, else origin/main or origin/master when it exists,
  else origin/main."
  [root]
  (let [r (checks/command root ["git" "symbolic-ref" "--quiet" "--short" "refs/remotes/origin/HEAD"])
        exists? #(:ok? (checks/command root ["git" "rev-parse" "--verify" "--quiet" (str % "^{commit}")]))]
    (if (and (:ok? r) (not (str/blank? (:out r))))
      (str/trim (:out r))
      (or (first (filter exists? ["origin/main" "origin/master"])) "origin/main"))))

;; Rendering

(defn- doc-escape [s] (-> s (str/replace "\\" "\\\\") (str/replace "\"" "\\\"")))

(defn- script? [argv] (contains? #{["bash" "-eo" "pipefail" "-c"] ["sh" "-ec"]} (vec (butlast argv))))

(defn command-text
  "A gate's command as one line of text: the argv joined, or a script's first
  line, with ... when it has more, and (in DIR) for a working directory."
  [{:keys [argv dir]}]
  (let [text (if (script? argv)
               (let [[line & more] (str/split-lines (last argv))] (str line (when more " ...")))
               (str/join " " argv))]
    (cond-> text dir (str " (in " dir ")"))))

(defn- em-dash-pathspecs [toolchains]
  (vec (distinct (concat checks/text-files (mapcat text-pathspecs toolchains)))))

(defn- gate-form [{gate-name :name :keys [argv dir failures]}]
  (str "[" gate-name " #(checks/command " (if dir (str "(str root \"/\" " (pr-str dir) ")") "root") " " (pr-str argv)
       (case failures
         :cargo " {:failures checks/cargo-failures}"
         :clojure-test " {:failures checks/clojure-test-failures}"
         "")
       ")]"))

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
  "The text of .cj/cj.edn: the Stop gate on the check recipe, and
  merge-friendly files for plan-issues when there are any."
  [merge-friendly]
  (str ";; cj project config, written by cj project init. It merges over the built-in\n"
       ";; and user cj.edn. :stop runs the check recipe at the end of an agent turn\n"
       ";; that left changes.\n"
       (if (seq merge-friendly)
         (str ";; plan-issues lets concurrent changes share the :merge-friendly files.\n"
              "{:stop {:recipe check :when :dirty}\n"
              " :recipes {plan-issues {:merge-friendly " (pr-str merge-friendly) "}}}\n")
         "{:stop {:recipe check :when :dirty}}\n")))

(defn agents-text
  "The text of AGENTS.md: layout rows from the tracked paths files, the check
  steps, and the conventions the check enforces."
  [{:keys [repo files gates pathspecs base]}]
  (let [default (str/replace base #"^[^/]+/" "")
        top (distinct (map #(first (str/split % #"/")) files))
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
         "steps from `.cj/recipes/check.clj`, every one even when an earlier one fails:\n\n"
         (str/join (for [g gates] (str "- `" (command-text g) "`\n")))
         "- no em dashes in tracked " (str/join " " (map #(str "`" % "`") pathspecs)) " files\n"
         "- commit subjects in `" base "..HEAD` use conventional-commit prefixes, with no\n"
         "  Co-Authored-By, Assisted-By or Generated-By trailers or \"Generated with\" lines\n"
         "\n## Conventions\n\n"
         "- Work on a branch and open a pull request against `" default "`; do not commit to\n"
         "  `" default "` directly.\n"
         "- Commit subjects and pull request titles use conventional-commit prefixes\n"
         "  (`feat:`, `fix:`, `docs:`, `test:`, `refactor:`, `chore:`).\n")))

;; Plan and apply

(defn- gate-summary [g] (select-keys g [:name :argv :dir :source]))

(defn plan
  "What cj project init would do for the Git repository containing dir, an
  absolute directory. Reads only:

    {:root \"/abs/repo\"
     :detected {:toolchains [:cargo] :workflows [\".github/workflows/ci.yml\"]
                :merge-friendly [\"README.md\"] :base \"origin/main\"}
     :gates [{:name :fmt :argv [\"cargo\" \"fmt\" ...] :source \".github/workflows/ci.yml\"}]
     :files [{:path \".cj/recipes/check.clj\" :action :create :text \"...\"}
             {:path \"AGENTS.md\" :action :exists}]
     :branch \"cj-project-init\"}

  :gates come from the workflows when they give any (:source the workflow
  file), else the toolchain (:source its file). :detected also has
  :ignored-workflows, and the plan :skipped-steps and :notes, when there are
  any. A file that exists in the work tree is :exists and is not written."
  [dir]
  (let [root (checks/repo-root dir)
        files (tracked root)
        wf (workflow-gates root)
        tc (toolchain-gates root)
        from-workflows? (boolean (seq (:gates wf)))
        gates (first (reduce (fn [[acc seen] g]
                               (let [n (first (remove seen (cons (:name g) (map #(keyword (str (name (:name g)) "-" %))
                                                                                (range 2 1000)))))]
                                 [(conj acc (assoc g :name n)) (conj seen n)]))
                             [[] #{:em-dashes :commits}]
                             (if from-workflows? (:gates wf) (:gates tc))))
        base (default-base root)
        mf (merge-friendly files)
        pathspecs (em-dash-pathspecs (:toolchains tc))
        repo (.getName (io/file root))
        source (cond from-workflows? (str "from the run: steps of " (str/join ", " (distinct (map :source gates))))
                     (seq gates) (str "from " (str/join ", " (distinct (map :source gates))))
                     :else "with no project commands; add the project's tests as steps")
        texts {check-path #(check-text {:repo repo :gates gates :source source :pathspecs pathspecs :base base})
               config-path #(config-text mf)
               agents-path #(agents-text {:repo repo :files files :gates gates :pathspecs pathspecs :base base})}]
    (cond-> {:root root
             :detected (cond-> {:toolchains (:toolchains tc) :workflows (:used wf) :merge-friendly mf :base base}
                         (seq (:ignored wf)) (assoc :ignored-workflows (:ignored wf)))
             :gates (mapv gate-summary gates)
             :files (vec (for [p [check-path config-path agents-path]]
                           (if (.exists (io/file root p))
                             {:path p :action :exists}
                             {:path p :action :create :text ((texts p))})))
             :branch branch}
      (seq (:skipped wf)) (assoc :skipped-steps (:skipped wf))
      (empty? gates) (assoc :notes ["No CI workflow steps or toolchain found, so the check runs only the em dash and commit steps. Add the project's own commands to .cj/recipes/check.clj."]))))

(defn pr-body
  "The draft pull request's body for the files written and the plan's gates."
  [{:keys [gates]} written]
  (let [what {check-path "the steps `cj run check` runs"
              config-path "runs the check at the end of an agent turn that left changes, and lists files plan-issues treats as merge-friendly"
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

(defn apply!
  "Write plan's :create files on a new branch in a new worktree, commit,
  push and open a draft pull request (clajent.worktree/prepare!), then run
  the check there once with (run-check worktree-path), default run-check.
  The branch starts at the HEAD of the plan's :root; a file that commit
  already has is not written. Returns

    {:root :branch :worktree :commit :pr {:number :url} :written [path] :check {...}}

  or {:root :written [] :note} when there is nothing to write. Throws
  :already-exists when the branch exists here or on origin, or its worktree
  path does. :gh holds clajent.gh/run's :binary and :env."
  ([plan] (apply! plan {}))
  ([{:keys [root] :as plan} {:keys [gh] run-check-fn :run-check :or {run-check-fn run-check}}]
   (let [base (git/resolve-commit root "HEAD")
         in-base? #(:ok? (checks/command root ["git" "cat-file" "-e" (str base ":" %)]))
         create (filterv #(and (= :create (:action %)) (not (in-base? (:path %)))) (:files plan))
         path (worktree/default-path root branch)]
     (if (empty? create)
       {:root root :written [] :note "Nothing to write: the files cj project init writes exist already."}
       (do
         (when (worktree/branch-exists? root branch)
           (throw (ex-info (str "Branch " branch " already exists") {:kind :already-exists :branch branch})))
         (when (.exists (io/file path))
           (throw (ex-info (str "Worktree path already exists: " path) {:kind :already-exists :path path})))
         (when-not (str/blank? (git/git root "ls-remote" "--heads" "origin" (str "refs/heads/" branch)))
           (throw (ex-info (str "Branch " branch " already exists on origin")
                           {:kind :already-exists :branch branch :remote "origin"})))
         (let [written (mapv :path create)
               made (worktree/prepare! root {:branch branch :base base :path path :message title :title title
                                             :body (pr-body plan written) :gh gh
                                             :files (into (array-map) (map (juxt :path :text) create))})]
           {:root root :branch branch :worktree (:path made) :commit (:kickoff made) :pr (:pr made)
            :written written :check (run-check-fn (:path made))}))))))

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
  "cj doctor's :project for cwd: the repository root and whether it has
  .cj/recipes/check.clj, with a :hint naming cj project init when it does
  not. nil outside a Git work tree."
  [cwd]
  (let [r (when (.isDirectory (io/file cwd)) (checks/command cwd ["git" "rev-parse" "--show-toplevel"]))]
    (when (:ok? r)
      (let [root (str/trim (:out r))
            check? (.isFile (io/file root check-path))]
        (cond-> {:root root :check-recipe? check?}
          (not check?)
          (assoc :hint (str "No " check-path ", so agent turns and the Stop gate have no project checks. "
                            "Run cj project init (--dry-run to preview) to write one.")))))))
