(ns tutorial.ch03-agent-turns
  "Chapter 3: one agent turn. Loading this file runs nothing."
  (:require [clajent.core :as agent]
            [clojure.java.io :as io])
  (:import [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]))

;; # One agent turn
;;
;; `clajent.core` runs one turn of `claude` or `codex` and returns what happened
;; as data. It does not talk to model APIs itself: it starts the CLI you already
;; use, with its login, configuration and permissions, passes it a request, and
;; reads its event stream.
;;
;; This chapter runs offline against the provider double the tests use, a small
;; Python program that prints invented events shaped like the real CLIs'. It reads
;; `fixture.json` from its working directory to decide what to answer. Swap the
;; `:binary` option out (and use a real directory) to talk to the real CLI.

(comment
  (def sandbox (str (Files/createTempDirectory "clajent-tutorial-" (make-array FileAttribute 0))))
  (def double-cli (.getCanonicalPath (io/file "test/fixtures/provider.py")))
  (spit (io/file sandbox "fixture.json") "{\"text\": \"4\"}")

  (def request {:provider :claude
                :cwd sandbox
                :prompt "What is 2 + 2? Answer with the number only."
                :timeout-ms 60000})

  ;; plan validates the request and shows the exact command it would run,
  ;; without starting anything or writing a file.
  (:argv (agent/plan request {:binary double-cli}))

  ;; run! starts the turn and waits for the result.
  (def result (agent/run! request {:binary double-cli}))
  (:status result)   ; => :completed
  (:text result)     ; => "4"
  (:session result)  ; => {:provider :claude :id "..."} for a later resume
  (select-keys result [:usage :cost-usd :duration-ms]))

;; ## What :completed means
;;
;; `:completed` means the provider finished the turn. It says nothing about whether
;; the answer is right; checking that is the caller's job (chapter 4). The other
;; statuses are `:failed`, `:cancelled` and `:timed-out`, each with an `:error`
;; map whose `:kind` says why: `:provider`, `:protocol`, `:timeout`, `:max-turns`,
;; `:capacity` and so on, taken only from structured fields, never guessed from
;; prose. Failures still carry whatever text, session and usage there were.

(comment
  (spit (io/file sandbox "fixture.json") "{\"mode\": \"native-failure\", \"error\": \"native failed\"}")
  (def failed (agent/run! request {:binary double-cli}))
  (:status failed)
  (:error failed))

;; ## Watching a turn
;;
;; start! returns a handle at once. Look at it with snapshot, wait with a bound,
;; or cancel it. Waiting does not cancel; cancelling sends the CLI an interrupt,
;; then stops it if it does not exit.

(comment
  (spit (io/file sandbox "fixture.json") "{\"text\": \"later\"}")
  (def turn (agent/start! request {:binary double-cli}))
  (agent/snapshot turn)              ; small, printable progress facts
  (deref turn 5000 ::still-running)  ; waits at most 5 s
  (realized? turn)

  ;; :on-event sees normalized events as they arrive: :run-state, :message,
  ;; :tool and :unknown. Keep callbacks quick.
  (def seen (atom []))
  (agent/run! request {:binary double-cli :on-event #(swap! seen conj (:type %))})
  @seen

  ;; Without a callback, the handle keeps a log of the last 256 events. Read it
  ;; while the turn runs or after; pass :next-cursor back to read only newer ones.
  (mapv :type (:events (agent/events turn))))

;; ## A conversation
;;
;; A turn resumes a session only when its request has `:session`. A conversation
;; does that for you: each turn resumes the session the previous turn reported.

(comment
  (def chat (agent/conversation (dissoc request :prompt) {:binary double-cli}))
  (:session @(agent/turn! chat "Pick a number."))
  (:session @(agent/turn! chat "Double it.")))  ; ran with --resume and the first session

;; ## Structured output
;;
;; Give the request an `:output-schema` (JSON Schema; keyword keys and values such
;; as `{:type :object}` are written as strings) and the result carries the decoded
;; object under `:data`. JSON keys in `:data` stay strings.
;; Codex uses strict structured outputs, which require `"additionalProperties"
;; false` on every object and every property listed in `"required"`.

(comment
  (spit (io/file sandbox "fixture.json") "{\"data\": {\"answer\": 4, \"confident\": true}}")
  (def schema {"type" "object"
               "additionalProperties" false
               "required" ["answer" "confident"]
               "properties" {"answer" {"type" "integer"}
                             "confident" {"type" "boolean"}}})
  (def structured (agent/run! (assoc request :output-schema schema) {:binary double-cli}))
  (:data structured)                 ; => {"answer" 4, "confident" true}
  (:schema-validation structured))   ; providers enforce the schema; clajent does not re-validate

;; ## Provider options
;;
;; Everything provider-specific goes under `:provider-options` and is checked
;; against an allowlist before launch. Claude and Codex have different controls;
;; clajent does not pretend they are the same.

(comment
  (agent/plan (assoc request :provider-options {:tools ["Read" "Grep" "Glob"]
                                                :permission-mode "dontAsk"
                                                :max-turns 5})
              {:binary double-cli})

  (agent/plan {:provider :codex :cwd sandbox :prompt "Explain this repository."
               :provider-options {:sandbox "read-only" :approval-policy "never"}}
              {:binary double-cli})

  ;; An unknown option throws before anything starts.
  (try (agent/plan (assoc request :provider-options {:no-such-option true}))
       (catch clojure.lang.ExceptionInfo e (:kind (ex-data e)))))

;; ## The real thing
;;
;; The same calls against the installed CLI. These spend usage.

(comment
  :spends-usage
  (agent/run! {:provider :claude
               :cwd (System/getProperty "user.dir")
               :prompt "In one sentence, what does this repository do? Do not use tools."
               :provider-options {:tools [] :permission-mode "dontAsk" :max-turns 2}}))

;; Next: chapter 4 attaches checks to a prompt, so "did it work" is data too.
