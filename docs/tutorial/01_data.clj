(ns tutorial.ch01-data
  "Chapter 1: data in, data out. Loading this file runs nothing."
  (:require [clajent.gh :as gh]
            [clajent.git :as git]))

;; # Data in, data out
;;
;; Every clajent function takes explicit inputs and returns plain data. Nothing
;; starts when a namespace is required, and nothing reads the current directory
;; behind your back: a function that touches a repository takes its directory as
;; an argument. That makes every call easy to reproduce, test and run from a
;; different checkout.
;;
;; The REPL's own directory is the usual starting point.

(comment
  (def cwd (System/getProperty "user.dir"))
  cwd)

;; ## Git as data
;;
;; `git/status` parses `git status --porcelain=v2`. Paths come back exactly as Git
;; stores them, even ones with spaces or newlines, because clajent reads the
;; NUL-delimited machine format.

(comment
  (git/status cwd)
  ;; => {:branch {:oid "..." :head "main" ...} :changes [...] :untracked [...]}

  (git/log cwd {:n 3})
  ;; => [{:sha "..." :short "..." :author "..." :subject "..."} ...]

  ;; Line counts against a revision, as data rather than a diff to parse.
  (git/diff-stat cwd "HEAD~1")

  ;; The escape hatch runs any git command and returns stdout. It can change the
  ;; repository, so the readers above are the safer default.
  (git/git cwd "rev-parse" "--abbrev-ref" "HEAD"))

;; ## GitHub as data
;;
;; `clajent.gh` drives the `gh` CLI with your existing login. Every call takes an
;; options map with `:cwd`; that is how gh knows which repository you mean. Add
;; `:repo "owner/name"` to ask about another one.
;;
;; GitHub's JSON keeps its string keys ("number", "title"). clajent's own keys are
;; keywords, so you can always tell provider data from library data.

(comment
  (gh/pr-list {:cwd cwd :state "merged" :limit 3})

  (gh/issue-list {:cwd cwd :limit 3 :fields ["number" "title" "labels"]})

  ;; One issue, by number.
  (get (gh/issue-view 1 {:cwd cwd}) "title")

  ;; Checks come back summarized. :state :none means gh reported no checks,
  ;; which is not the same as a pass.
  (select-keys (gh/pr-checks 1 {:cwd cwd}) [:state :counts]))

;; ## Errors are data too
;;
;; Bad input throws before anything runs, with `:kind` in the ex-data. Calls that
;; ran and failed come back as data you can inspect.

(comment
  (try (git/status "relative/path")
       (catch clojure.lang.ExceptionInfo e (ex-data e)))
  ;; => {:kind :invalid-input :argument :cwd ...}
  )

;; Next: chapter 2 runs ordinary programs the same way.
