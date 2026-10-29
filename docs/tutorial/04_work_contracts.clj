(ns tutorial.ch04-work-contracts
  "Chapter 4: prompts and checks as data. Loading this file runs nothing."
  (:require [clajent.core :as agent]
            [clajent.work :as work]
            [clojure.java.io :as io])
  (:import [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]))

;; # Work contracts
;;
;; A turn that completed is not a turn that worked. A work contract keeps three
;; things together: how to turn input into a prompt, what shape the answer must
;; have, and how to tell whether it is acceptable. Preparing and checking are
;; separate from running, so you can inspect the request before spending anything
;; and re-check a saved result later.
;;
;; A contract is a map:
;;
;;   :id           a keyword naming it
;;   :input-check  (optional) fn of input; nil passes, anything else rejects
;;   :prompt       fn of input returning the prompt text
;;   :output       {:json-schema ... :check fn-of-output}
;;   :accept       (optional) fn of {:input :result :value}; nil passes
;;
;; Checkers return nil to pass, or plain data describing the problem. Throwing is
;; an error, which is reported separately from a rejection.

(comment
  (def sandbox (str (Files/createTempDirectory "clajent-tutorial-" (make-array FileAttribute 0))))
  (def double-cli (.getCanonicalPath (io/file "test/fixtures/provider.py")))

  (def classify-issue
    {:id :tutorial/classify
     :input-check (fn [{:keys [title]}] (when (empty? title) {:missing :title}))
     :prompt (fn [{:keys [title body]}]
               (str "Classify this GitHub issue as bug, feature or question.\n\n"
                    "Title: " title "\n\n" body))
     :output {:json-schema {"type" "object"
                            "additionalProperties" false
                            "required" ["kind" "reason"]
                            "properties" {"kind" {"type" "string" "enum" ["bug" "feature" "question"]}
                                          "reason" {"type" "string"}}}
              :check (fn [value] (when (empty? (get value "reason")) {:missing "reason"}))}
     :accept (fn [{:keys [input value]}]
               ;; A caller-chosen rule: an issue titled "fix:" should not be a question.
               (when (and (re-find #"^fix:" (:title input)) (= "question" (get value "kind")))
                 {:expected-not "question"}))})

  (def issue {:title "fix: crash on empty input" :body "Running with no args throws."})

  ;; prepare renders an ordinary request: no I/O, nothing started.
  (def request (work/prepare classify-issue issue {:provider :claude :cwd sandbox :timeout-ms 60000}))
  (:prompt request)
  (:output-schema request)
  (:metadata request))  ; the work id travels as metadata, never to the provider

;; ## Running and checking
;;
;; Run the prepared request like any other, then check the result against the
;; same contract. The report is separate from the result; the result is never
;; modified.

(comment
  (spit (io/file sandbox "fixture.json") "{\"data\": {\"kind\": \"bug\", \"reason\": \"It throws.\"}}")
  (def result (agent/run! request {:binary double-cli}))
  (work/check classify-issue issue result)
  ;; => {:status :accepted ...}

  ;; An answer with the right shape but an unacceptable value is rejected at the
  ;; acceptance stage, and says which stage and why.
  (spit (io/file sandbox "fixture.json") "{\"data\": {\"kind\": \"question\", \"reason\": \"Unclear.\"}}")
  (work/check classify-issue issue (agent/run! request {:binary double-cli}))

  ;; A failed turn is not evaluated at all: there is nothing to accept.
  (work/check classify-issue issue {:status :failed :error {:kind :provider}})

  ;; Bad input is caught before a request even exists.
  (try (work/prepare classify-issue {:title ""} {:provider :claude :cwd sandbox})
       (catch clojure.lang.ExceptionInfo e (select-keys (ex-data e) [:kind :stage]))))

;; ## Why keep these apart
;;
;; - A contract is data, so the same one can be prepared for Claude and for Codex
;;   and the two results compared under one check.
;; - Checks run without the provider, so they work on saved results (chapter 7)
;;   and in tests.
;; - Acceptance can do real verification, such as running the test suite against
;;   the files a turn changed, without that I/O living inside the prompt.
;;
;; Next: chapter 5 runs many of these as named steps in one workflow.
