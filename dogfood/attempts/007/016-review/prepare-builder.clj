(ns dogfood.prepare-process-review
  "Prepare an explicit supplied-source process review. Loading starts no model."
  (:require [clojure.java.io :as io] [clojure.edn :as edn] [clajent.git :as git]))
(load-file "dogfood/workflows/review_pr.clj")
(defn -main [output-config output-input & [overrides-path]]
  (let [target (.getCanonicalPath (io/file "."))
        config {:issue 7 :pull-request 18 :attempt "007/004-review"
                :verification "dogfood/attempts/007/003-verification"
                :library-root target :library-revision (git/resolve-commit target "HEAD")
                :skill-path "dogfood/skills/clajent/proc.edn"
                :scope (str "Bounded subprocess/direct-child ownership and task/process! only. "
                            "Review concurrency, liveness, first-stop/exit/deadline races, byte-prefix/Unicode "
                            "capture, drain/close/termination facts, error retention, passive validation and "
                            "hook deregistration. Signal failure must not trigger hidden second termination. "
                            "Read documented limits precisely: direct-child ownership, stdin EOF, inherited "
                            "pipes, daemon workers, source-byte limits with lossy rendering, and native calls "
                            "outside hard real-time guarantees. Existing provider transports and Git/GH "
                            "adapters are unchanged; no registry/reattach/process-group/service/recursive "
                            "worker scope. Current task cancellation stores collected result in error "
                            "body-value, not root value. Full fresh742/13809 each and both examples passed "
                            "through task/process!, untruncated capture and completed cleanup. Original001 "
                            "failures remain. Caller applies acceptance and actual current remote gates. "
                            "No hosted checks are configured. Identify concrete bugs, not hypothetical "
                            "guarantees excluded by this documented contract.")
                :paths ["src/clajent/proc.clj" "src/clajent/task.clj" "src/clajent/internal/runner.clj"
                        "src/clajent/internal/process.clj" "src/clajent/internal/tools.clj"
                        "test/clajent/proc_test.clj" "test/fixtures/proc.py" "test/clajent/test_runner.clj"
                        "examples/clajent/process_example.clj" "docs/PROCESSES.md" "AGENTS.md"
                        "docs/DEVELOPMENT.md" "dogfood/skills/clajent/proc.edn" "dogfood/skills/clajent/task.edn"
                        "dogfood/workflows/process_checks.clj" "dogfood/workflows/probe_throwable_message.clj"
                        "dogfood/workflows/review_pr.clj"
                        "dogfood/workflows/bind_pr.clj"]
                :lessons ["dogfood/attempts/007/001-focused/lessons.md" "dogfood/attempts/007/002-focused/lessons.md"
                          "dogfood/attempts/007/003-verification/lessons.md" "dogfood/attempts/006/010-verification/lessons.md"]
                :previous-attempts ["007/001-focused" "007/002-focused" "007/003-verification"]}
        config (merge config (when overrides-path (edn/read-string (slurp overrides-path :encoding "UTF-8"))))]
    (assert (not (.exists (io/file output-config))))
    (dogfood.integrate-pr/save! output-config config)
    (dogfood.review-pr/prepare! output-config output-input)))
