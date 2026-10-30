(ns tutorial.ch08-recipes-and-hooks
  "Chapter 8: recipes and turn hooks. Loading this file runs nothing."
  (:require [clajent.cli.hook :as hook]
            [clajent.cli.hooks :as hooks]
            [clajent.core :as agent]
            [clajent.proc :as proc]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]))

;; # Recipes and hooks
;;
;; The earlier chapters were functions you call from a REPL. A cj recipe makes
;; one of them a command: `cj run NAME ARGS` from a shell, a hook, CI, or an
;; agent's Bash tool. A recipe is one Clojure file whose ns form documents it and
;; declares its arguments, and whose `-main` takes an options map and returns
;; data. cj parses the arguments, calls `-main`, and prints the result as EDN.
;;
;; This chapter writes a recipe into a temporary project, runs it with this
;; checkout's `bin/cj` (through `clajent.proc`, as in chapter 2), and calls the
;; same code from the REPL. Then it looks at turn hooks, which are functions too.

(comment
  (def project (str (Files/createTempDirectory "clajent-tutorial-" (make-array FileAttribute 0))))
  (def cj (.getCanonicalPath (io/file "bin/cj")))

  ;; A project's recipes live in .cj/recipes/NAME.clj. The ns docstring's first
  ;; line is what `cj run` lists; :cj/args declares the arguments in order.
  ;; -main stays thin: it reads the run directory and calls a function that
  ;; takes it, which is the part you test and call from a REPL.
  (io/make-parents (io/file project ".cj/recipes/word-count.clj"))
  (spit (io/file project ".cj/recipes/word-count.clj")
        (str/join "\n"
                  ["(ns word-count"
                   "  \"Count the words in a file. Reads the file; changes nothing.\""
                   "  {:cj/args [{:name :path :positional true :required true :doc \"File to read\"}"
                   "             {:name :top :type :int :default 3 :doc \"How many of the most common words\"}]"
                   "   :cj/examples [\"cj run word-count notes.txt\" \"cj run word-count notes.txt --top 5\"]}"
                   "  (:require [clojure.java.io :as io] [clojure.string :as str]))"
                   ""
                   "(defn count-words [dir path top]"
                   "  (let [file (io/file dir path)]"
                   "    (when-not (.isFile file)"
                   "      (throw (ex-info (str \"No such file: \" path) {:kind :not-found :path path})))"
                   "    (let [words (re-seq #\"[a-z']+\" (str/lower-case (slurp file)))]"
                   "      {:path path :words (count words)"
                   "       :top (vec (take top (sort-by (comp - val) (frequencies words))))})))"
                   ""
                   "(defn -main [{:keys [path top]}]"
                   "  (count-words (System/getProperty \"user.dir\") path top))"
                   ""]))
  (spit (io/file project "notes.txt") "the cat and the hat and the bat")

  ;; A small helper: run cj in the project and keep what matters.
  (defn cj! [& args]
    (let [r (proc/run! {:argv (into [cj] args) :cwd project :deadline-ms 60000})]
      {:exit (get-in r [:process :exit-code])
       :out (get-in r [:stdout :text])
       :err (get-in r [:stderr :text])}))

  ;; cj run with no name lists every recipe it can see: the project's and the
  ;; built-in ones.
  (map (juxt :name :layer) (edn/read-string (:out (cj! "run"))))

  ;; The output is EDN, so it reads straight back as data.
  (edn/read-string (:out (cj! "run" "word-count" "notes.txt")))
  ;; => {:path "notes.txt" :words 8 :top [["the" 3] ["and" 2] ["cat" 1]]}
  (:top (edn/read-string (:out (cj! "run" "word-count" "notes.txt" "--top" "1"))))
  ;; => [["the" 3]]

  ;; --help (and cj doc word-count) prints the usage built from the metadata.
  (println (:out (cj! "run" "word-count" "--help"))))

;; ## Arguments and failures
;;
;; cj checks the arguments before it loads the recipe, so a bad call fails fast
;; with exit 1 and a :kind :invalid-input naming the argument. A recipe that
;; throws ex-info also exits 1, with its message on stderr. A recipe that ran
;; but failed returns a map with :status :failed (or :ok? false): cj prints the
;; map, then exits 1, so a caller can read what happened.

(comment
  (select-keys (cj! "run" "word-count" "notes.txt" "--top" "many") [:exit :err])
  ;; => {:exit 1 :err "cj: --top must be an integer, got \"many\"\n{:kind :invalid-input ...}"}
  (:exit (cj! "run" "word-count"))                     ; => 1: PATH is required
  (select-keys (cj! "run" "word-count" "missing.txt") [:exit :err]))
  ;; => {:exit 1 :err "cj: No such file: missing.txt\n{:kind :not-found ...}"}

;; ## The same code from the REPL
;;
;; The recipe is ordinary Clojure. Load it and call the function directly, with
;; the directory you choose. This is how you develop a recipe: change the file,
;; load it again, and call it, without starting a process each time.

(comment
  (load-file (str project "/.cj/recipes/word-count.clj"))
  ((requiring-resolve 'word-count/count-words) project "notes.txt" 2))
  ;; => {:path "notes.txt" :words 8 :top [["the" 3] ["and" 2]]}

;; A recipe that runs an agent turn asks for a model tier (`:cj/tier :default`)
;; instead of naming a provider, so the user's cj.edn decides between Claude and
;; Codex and which models to use. Shared code goes under `.cj/src/project/` (or
;; `~/.config/cj/src/user/` for your own), and `cj promote NAME` moves a recipe
;; up a layer. `cj skills run` covers all of it.

;; ## Turn hooks
;;
;; A recipe that drives a provider turn can attach hooks to that turn alone, so
;; they apply whether or not the cj plugin is installed. A turn handler is a
;; function of a hook event. deny-writes, which review-pr attaches, refuses
;; edit tools and shell commands that look like they write.

(comment
  (hook/deny-writes {:tool-name "Edit" :tool-input {:file_path "src/core.clj"}})
  ;; => {:deny "cj: this turn is read-only; Edit is not allowed."}
  (hook/deny-writes {:tool-name "Bash" :tool-input {:command "git status"}})          ; => nil: allowed
  (hook/deny-writes {:tool-name "Bash" :tool-input {:command "echo hi > notes.txt"}}) ; => {:deny ...}

  ;; The provider runs `cj hook --turn deny-writes` with the event as JSON on
  ;; stdin. hook/run is that whole round trip: JSON in, JSON for the host out.
  (hook/run (str "{\"hook_event_name\": \"PreToolUse\", \"tool_name\": \"Bash\","
                 " \"tool_input\": {\"command\": \"rm -rf build\"}, \"cwd\": \"/tmp\"}")
            ["--turn" "deny-writes"]))
  ;; => "{\"hookSpecificOutput\":{\"hookEventName\":\"PreToolUse\",\"permissionDecision\":\"deny\",...}}"

;; ## Attaching hooks to a turn
;;
;; hooks/attach adds the handlers to a request's provider options. For Claude
;; that is a --settings value with one hook group per handler; plan shows it in
;; the command line. Codex has no confirmed way to take per-run hooks, so attach
;; says :unsupported instead of pretending.

(comment
  (def tmp (str (Files/createTempDirectory "clajent-tutorial-" (make-array FileAttribute 0))))
  (def double-cli (.getCanonicalPath (io/file "test/fixtures/provider.py")))
  (spit (io/file tmp "fixture.json") "{\"text\": \"Looks fine.\"}")

  (def attached (hooks/attach :claude {:tools ["Read" "Grep" "Bash"]} [:deny-writes]
                              {:cj "cj" :log (str tmp "/hooks.log")}))
  (:hooks attached)                                                  ; => :attached
  (get-in attached [:provider-options :settings "hooks" "PreToolUse" 0 "matcher"])
  ;; => "Edit|MultiEdit|NotebookEdit|Write|apply_patch|Bash|shell"
  (:hooks (hooks/attach :codex {} [:deny-writes] {:cj "cj" :log (str tmp "/hooks.log")}))
  ;; => :unsupported

  (def review {:provider :claude :cwd tmp :prompt "Review the change." :timeout-ms 60000})
  (filter #(str/starts-with? % "--") (:argv (agent/plan (assoc review :provider-options (:provider-options attached))
                                                         {:binary double-cli})))
  ;; => ("--print" "--output-format" "--verbose" "--tools" "--settings" "--include-hook-events")

  ;; hooks/run! runs the turn with the handlers attached and returns the result
  ;; next to a hook report: whether hooks attached, and what they denied.
  (let [[result report] (hooks/run! review [:deny-writes] {:binary double-cli} {:log-dir tmp})]
    [(:text result) report]))
  ;; => ["Looks fine." {:hooks :attached :denied {:count 0 :last nil}}]

;; The double never calls a tool, so nothing is denied here. Against the real
;; CLI, a review turn that tries to edit a file gets the deny decision, and the
;; report counts it.

;; ## Worked examples
;;
;; The built-in recipes put these chapters together. Read them with `cj doc
;; NAME` and in `recipes/`:
;;
;; - `review-pr`: a work contract with a strict review schema, one read-only
;;   turn with deny-writes attached, findings returned as data.
;; - `work-issue`: one turn on a new branch, with the project's check recipe as
;;   a Stop gate (`:stop` in `.cj/cj.edn`) so the turn cannot finish while the
;;   checks fail.
;; - `work-issues`: a workflow (chapter 5) that fans work-issue out over git
;;   worktrees and reports which files the issues share.
;; - `address-review`: reads a review packet, a saved review-pr result or
;;   another review's findings in the same shape, and runs one turn to fix the
;;   findings it selects.
;;
;; From a shell in a repository you are working on, `cj run review-pr 42` and
;; `cj run work-issue 17` each run one real turn and spend usage.

;; Next: chapter 9 keeps one process alive with `cj nrepl`, runs recipes from
;; the REPL, and answers a workflow's gate in a later call.
