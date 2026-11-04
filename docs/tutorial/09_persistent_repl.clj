(ns tutorial.ch09-persistent-repl
  "Chapter 9: a persistent REPL with cj nrepl. Loading this file runs nothing."
  (:require [clajent.cli.api :refer [recipe-doc recipes run-recipe skills]]
            [clajent.git :as git]
            [clajent.run :as run]
            [clajent.task :as task]))

;; # A persistent REPL
;;
;; `cj run` and `cj eval` start a new process for every call, so nothing they
;; create outlives the call. That is right for one-shot work, and it is what an
;; agent should use from a Bash tool, a hook, CI or cron. Some work needs a
;; handle that stays alive between calls: a workflow started with run/start!
;; that you watch or cancel, a gate waiting for an answer, a provider session
;; held open across turns (chapter 6), a running schedule, or a recipe you are
;; still writing. `cj nrepl` keeps one process alive so a REPL client (your
;; editor, or clojure-mcp for an agent) can come back to those handles.
;;
;; From a shell, in the directory to work in (here, the clajent checkout):
;;
;;   bin/cj nrepl          # Babashka, starts at once
;;   bin/cj nrepl --jvm    # the JVM: slower to start, then full Clojure
;;
;; It prints {:port ... :ns cj.user ...} as EDN, listens on 127.0.0.1 only, and
;; writes the port to .nrepl-port, where clients look for it. It runs in the
;; foreground; Ctrl-C stops it and removes .nrepl-port, or puts back one it
;; replaced. `--port N` picks the port; by default it takes a free one.
;;
;; Connect, then switch to cj.user. It has the aliases cj eval has (git, gh,
;; agent, run, task, work, proc, str, io), `cwd` bound to the directory cj nrepl
;; started in, and the recipe functions used below. The ns form of this file
;; requires the same functions, so the forms also work in this file's
;; namespace once you define `cwd` there.

(comment
  (in-ns 'cj.user)
  ;; or, in this file's namespace:
  (def cwd (System/getProperty "user.dir"))
  cwd)

;; ## Recipes from the REPL
;;
;; recipes and skills list what `cj run` and `cj skills` list, for the
;; directory cj nrepl started in. recipe-doc returns `cj doc NAME`'s text, and
;; (skills NAME) returns a skill's SKILL.md.

(comment
  (map :name (recipes))
  ;; => ("address-review" "ask" ... "check" "live" ...): built-ins, and this checkout's .cj/recipes
  (println (recipe-doc "review-pr"))
  (map :name (skills))

  ;; run-recipe runs a recipe the way `cj run` does: the same lookup across
  ;; layers, argument checks, tier and :user-settings rules. Arguments are a
  ;; map, written as `cj run` arguments, and the result comes back as data
  ;; instead of being printed. A bad argument fails before the recipe loads,
  ;; with the same error `cj run` gives.
  (run-recipe "review-pr" {})
  ;; throws "Missing required argument PR" {:kind :invalid-input :argument :pr :hint "cj doc review-pr"}
  (run-recipe "ask" {:question "What does cj nrepl do?" :tier :nonesuch})
  ;; throws "Unknown tier :nonesuch" {:kind :invalid-input :argument :tier ...}

  ;; A sequence is taken as `cj run`'s argument strings.
  (run-recipe "check" ["--skip-jvm" "--require-pod=maybe"]))
  ;; throws "--require-pod must be true or false, got \"maybe\"" ...

;; :spends-usage: a real read-only turn.

(comment
  (run-recipe "ask" {:question "Where is cj nrepl implemented?"}))
  ;; => {:answer ... :sources [...] ...}; a failed turn is returned, not thrown

;; While you write a recipe in .cj/recipes/NAME.clj, run-recipe loads the file
;; again on every call: edit, save, call again. `cj copy NAME` starts from an
;; editable copy of a built-in.

;; ## Holding a workflow across calls
;;
;; A workflow with a gate is the case `cj eval` cannot handle: the workflow
;; thread waits for an answer, and the answer comes from a later evaluation.
;; Each comment block below can be a separate call from your client.

(comment
  (def handle
    (run/start! {:name "tag-release"}
                (fn [ctx]
                  (let [head (task/run! ctx {:key :head}
                                        (fn [_] (get-in (git/status cwd) [:branch :oid])))
                        choice (run/gate! ctx {:message "Tag this commit?" :choices ["tag" "skip"]})]
                    {:head head :choice choice})))))

;; Later: the handle is still there.

(comment
  (:status (run/snapshot handle))          ; => :running, waiting at the gate
  (map :type (:events (run/events handle)))
  ;; => (:run/started :task/started :task/finished :approval/requested)
  (def approval (first (vals (:approvals (run/snapshot handle)))))
  (select-keys approval [:message :choices :status])
  ;; => {:message "Tag this commit?" :choices ["tag" "skip"] :status :pending}
  (run/respond! handle (:id approval) "skip") ; => true
  (:status @handle)                         ; => :completed
  (:value @handle))                         ; => {:head "..." :choice "skip"}

;; run/cancel! stops a workflow you no longer want, as in chapter 5.

;; ## What a persistent REPL does not do
;;
;; It holds state only while the process lives. Stop cj nrepl and every
;; handle, pending gate and session in it is gone. `clajent.durable` journals a
;; run's steps so a later process can resume it; with durable runs, most "come
;; back to it later" work moves back to `cj run`. A long-lived REPL with
;; `clajent.schedule` is effectively a task server, and `--jvm` suits that: it
;; pays the JVM's startup once.
;;
;; On the JVM, built-in recipes may not load: `src/clajent/cli*` and the
;; built-in recipes target Babashka. The library namespaces run on both.

;; ## Safety
;;
;; Evaluation in cj nrepl is unrestricted code execution with your user's
;; permissions. It runs outside the hooks and permission prompts that guard an
;; agent's Bash and edit tools, so an agent with a REPL tool can do anything
;; you can. The server listens on 127.0.0.1 only, but any local process can
;; connect to it. Recipe turns run without your user settings, so they do not
;; load your user MCP servers and a recipe's agent does not reach a clojure-mcp
;; configured there (cj/README.md covers recipe turns and --user-settings). A
;; recipe that gives its turn a REPL must treat that as write access:
;; deny-writes does not see what a REPL evaluation does.
;;
;; That is the end of the tutorial. `cj skills cj` is the guide to the command
;; line, and the reference docs one directory up cover each namespace in full.
