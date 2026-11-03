(ns tutorial.ch06-sessions
  "Chapter 6: one provider connection across several turns. Loading this file runs nothing."
  (:require [clajent.session :as session]
            [clajent.work :as work]
            [clojure.java.io :as io])
  (:import [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]))

;; # Sessions
;;
;; Chapter 3 ran one turn per process: start the CLI, send the prompt, read events
;; until the result, exit. To continue that conversation you pass the previous
;; result's `:session` into the next request, and a new process resumes it.
;;
;; `clajent.session` keeps one process open instead. You open a connection, run
;; turns on it one after another, interrupt a turn without stopping the process,
;; and close it when you are done. Claude runs in duplex stream-json mode; Codex
;; runs `codex app-server`, which creates a thread when it opens.
;;
;; A session handle is a live local resource, like an open file. It is not data:
;; it cannot be saved or sent anywhere, and you must close it. This chapter runs
;; offline against the duplex doubles the tests use.

(comment
  (def sandbox (str (Files/createTempDirectory "clajent-tutorial-" (make-array FileAttribute 0))))
  (def duplex (.getCanonicalPath (io/file "test/fixtures/claude_duplex.py")))

  ;; The double reads fixture.json when it starts and answers turns from
  ;; turn_cases in order: three plain answers, one long turn that only ends when
  ;; interrupted, one more answer, then a turn that asks for two permissions.
  (spit (io/file sandbox "fixture.json")
        (str "{\"managed\": true,"
             " \"turn_cases\": [{\"text\": \"FOUR\"}, {\"text\": \"EIGHT\"}, {\"text\": \"DONE\"},"
             "                 {\"mode\": \"controlled\"}, {\"text\": \"STILL HERE\"},"
             "                 {\"mode\": \"controlled\", \"permissions\": ["
             "                   {\"id\": \"ask-1\", \"input\": {\"file_path\": \"notes.txt\"}},"
             "                   {\"id\": \"ask-2\", \"input\": {\"command\": \"rm -rf build\"}}]}],"
             " \"control_cases\": [{\"complete_after_ack\": true}]}"))

  (def opening {:provider :claude :cwd sandbox :binary duplex})

  ;; plan shows the process open! would start, without starting it.
  (:process (session/plan opening))

  ;; open! takes the request and a cleanup wait: how long close! may spend
  ;; stopping the process later.
  (def opened (session/open! opening 5000))
  (:status opened)                                       ; => :opened
  (def conn (:handle opened))
  (get-in (session/snapshot conn) [:connection :phase])  ; => :ready

  ;; capabilities lists what this client implements for the provider. Claude has
  ;; no native steering or queue, and clajent does not fake them.
  (:unsupported (session/capabilities conn)))

;; ## Turns
;;
;; start-turn! sends one prompt and returns a turn handle. await-turn waits for
;; that turn's result, with a bound; a wait that runs out does not cancel the
;; turn. One turn runs at a time on a connection. Opened with :follow-up-limit,
;; a session queues turns started while one runs and starts them in order.

(comment
  (def first-turn (session/start-turn! conn {:prompt "What is 2 + 2? Reply in capitals."}))
  (def first-result (session/await-turn first-turn 10000))
  (:status first-result)   ; => :completed
  (:answer first-result)   ; => "FOUR"

  ;; The next turn runs in the same process and continues the same conversation.
  (:answer (session/await-turn (session/start-turn! conn {:prompt "Now double it."}) 10000))
  ;; => "EIGHT"

  ;; The session id the provider reported is in the connection snapshot.
  (get-in (session/snapshot conn) [:identity :observed :id]))  ; => "synthetic-session"

;; ## Watching a turn
;;
;; turn-snapshot reads a turn's progress without taking anything from it.
;; next-observation! takes the next side event, anything other than the turn's
;; own answer (such as the provider's init message), waiting at most the given
;; milliseconds. With 0 it does not wait.
;;
;; next-root-observation! takes the next frame of the turn's own output: the
;; assistant messages (including any tool_use blocks), streamed partials and the
;; result. Every frame goes to one of the two queues, never both. The root queue
;; keeps the first 256 frames nobody has taken; later ones are counted under
;; :root-queue in turn-snapshot and the turn carries on.

(comment
  (select-keys (session/turn-snapshot first-turn) [:phase :event-count :text-preview :root-queue])
  (:status (session/next-observation! first-turn 0))  ; => :observed

  (defn drain [poll turn]
    (loop [frames []]
      (let [o (poll turn 0)]
        (if (= :observed (:status o)) (recur (conj frames (get-in o [:native :frame]))) frames))))
  (mapv #(get-in % [:native "type"]) (drain session/next-root-observation! first-turn)))
  ;; => ["assistant" "stream_event" "stream_event" "result"]

;; ## Work contracts on a session
;;
;; Chapter 4's contracts work here too: prepare-session renders the turn
;; request, check-session checks the result. A session answer is text, so the
;; output check sees a string.

(comment
  (def literal-reply
    {:id :tutorial/literal
     :prompt (fn [{:keys [expected]}] (str "Reply exactly " expected "."))
     :output {:check (fn [answer] (when-not (string? answer) {:expected :text}))}
     :accept (fn [{:keys [input value]}]
               (when-not (= (:expected input) value)
                 {:expected (:expected input) :actual value}))})

  (def prepared (work/prepare-session literal-reply {:expected "DONE"} {}))
  (:request prepared)                                    ; => {:prompt "Reply exactly DONE."}
  (def done (session/await-turn (session/start-turn! conn (:request prepared)) 10000))
  (:status (work/check-session literal-reply {:expected "DONE"} done)))  ; => :accepted

;; ## Interrupting a turn
;;
;; interrupt! asks the provider to stop the current turn and leaves the process
;; running. It returns a control operation, and await-control says whether the
;; provider acknowledged it. The turn then settles by itself, usually as
;; :failed with whatever partial text there was. Chapter 3's cancel! is
;; different: it stops the whole process.

(comment
  (def long-turn (session/start-turn! conn {:prompt "Work on this for a long time."}))
  (:status (session/await-turn long-turn 300))     ; => :pending; nothing was cancelled
  (def control (session/interrupt! long-turn))
  (:status (session/await-control control 5000))   ; => :acknowledged
  (select-keys (session/await-turn long-turn 5000) [:status :partial-text :error])
  ;; => {:status :failed :partial-text "synthetic interrupted" :error {:kind :provider ...}}

  ;; The connection is still open, so the next turn works.
  (:answer (session/await-turn (session/start-turn! conn {:prompt "Are you there?"}) 10000)))
  ;; => "STILL HERE"

;; ## Answering permission requests
;;
;; Opened with :permission-prompts? true, Claude asks the session before it uses
;; a tool, and waits (the double asks whatever the options). pending-callbacks lists the turn's open requests as data;
;; respond-callback! answers one. Nothing is answered for you: a request stays
;; pending until you reply or the turn ends. The decision is Claude's own shape
;; ({:behavior "allow"} or {:behavior "deny" :message ...}); for Codex it is
;; "accept", "acceptForSession", "decline" or "cancel". The reply is a control
;; operation like interrupt!, and its receipt only says the reply was written.

(comment
  ;; Requests arrive while the turn runs, so look again until they are there.
  (defn wait-for-requests [turn n]
    (loop [tries 200]
      (let [requests (:requests (session/pending-callbacks turn))]
        (if (or (<= n (count requests)) (zero? tries))
          requests
          (do (Thread/sleep 10) (recur (dec tries)))))))

  (def asking (session/start-turn! conn {:prompt "Tidy up the project."}))
  (map (juxt :request-id :tool-name :input) (wait-for-requests asking 2))
  ;; => (["ask-1" "FixtureTool" {"file_path" "notes.txt"}]
  ;;     ["ask-2" "FixtureTool" {"command" "rm -rf build"}])

  (:status (session/await-control (session/respond-callback! asking "ask-1" {:behavior "allow"}) 5000))
  ;; => :written
  (:status (session/await-control
            (session/respond-callback! asking "ask-2" {:behavior "deny" :message "Leave build alone."})
            5000))
  (:requests (session/pending-callbacks asking))   ; => []

  ;; A real provider now runs or skips the tools and finishes. The double waits
  ;; for a file before it ends the turn.
  (spit (io/file sandbox "finish-turn") "")
  (:status (session/await-turn asking 5000)))       ; => :completed

;; ## Closing
;;
;; close! stops the process, waiting at most the cleanup time given to open!.
;; Calling it again is safe. A closed connection refuses new turns.

(comment
  (:status (session/close! conn))   ; => :closed
  (try (session/start-turn! conn {:prompt "Again?"})
       (catch clojure.lang.ExceptionInfo e (:reason (ex-data e)))))  ; => :connection-not-ready

;; In a program, open and close in one place, the way with-open does for files.
;; open! returns a :failed result rather than throwing when the process cannot
;; start, so check :status before using the handle.

(comment
  (defn ask-in-order [opening prompts]
    (let [opened (session/open! opening 5000)]
      (when-not (= :opened (:status opened))
        (throw (ex-info "Session did not open" opened)))
      (let [conn (:handle opened)]
        (try
          (mapv #(:answer (session/await-turn (session/start-turn! conn {:prompt %}) 60000))
                prompts)
          (finally (session/close! conn))))))

  ;; A new process reads fixture.json again, so the answers start over.
  (ask-in-order opening ["What is 2 + 2?" "Now double it."]))  ; => ["FOUR" "EIGHT"]

;; ## Codex
;;
;; Opening a Codex session does more than Claude's: it runs the app-server
;; handshake and creates a thread. Each of those has its own explicit wait,
;; :initialization (which also carries the client info the handshake sends) and
;; :thread-timeout-ms. Without them open! refuses before starting anything.

(comment
  (def codex-sandbox (str (Files/createTempDirectory "clajent-tutorial-" (make-array FileAttribute 0))))
  (def app-server (.getCanonicalPath (io/file "test/fixtures/app_server.py")))
  (spit (io/file codex-sandbox "fixture.json") "{}")

  (def codex-opening
    {:provider :codex :cwd codex-sandbox :binary app-server
     :initialization {:params {"clientInfo" {"name" "clajent-tutorial" "version" "0.1"}}
                      :timeout-ms 5000}
     :thread-timeout-ms 5000})

  (try (session/open! (dissoc codex-opening :initialization) 5000)
       (catch clojure.lang.ExceptionInfo e (select-keys (ex-data e) [:path :reason])))
  ;; => {:path [:initialization] :reason :missing-value}

  (def codex-opened (session/open! codex-opening 5000))
  (get-in codex-opened [:opening-facts :thread :status])  ; => :created
  (def codex-conn (:handle codex-opened))
  (:answer (session/await-turn (session/start-turn! codex-conn {:prompt "What is 2 + 2?"}) 10000))
  (:status (session/close! codex-conn)))

;; ## One-shot turns or a session
;;
;; - One-shot turns (chapter 3) suit workflows and fan-out. Each turn is its own
;;   process, its result is plain data, and resuming by `:session` id works from
;;   any later process, even after a restart.
;; - A session suits a conversation with follow-ups, or a worker that receives
;;   turns over time. Turns skip process startup, and an interrupt stops one turn
;;   without losing the connection. The handle lives in your process, so a
;;   session belongs in a long-running program or a REPL, not in a one-shot
;;   command.

;; ## The real thing
;;
;; The same calls against the installed CLI, without :binary. These spend usage.

(comment
  :spends-usage
  (def real (session/open! {:provider :claude :cwd (System/getProperty "user.dir")
                            :provider-options {:tools [] :permission-mode "dontAsk"}}
                           10000))
  (def real-conn (:handle real))
  (:answer (session/await-turn (session/start-turn! real-conn {:prompt "Pick a number from 1 to 10. Reply with the number only."}) 120000))
  (:answer (session/await-turn (session/start-turn! real-conn {:prompt "Add 5 to it. Reply with the number only."}) 120000))
  (session/close! real-conn)

  ;; With a tool that asks first, answer each request yourself.
  (def asking-real (:handle (session/open! {:provider :claude :cwd (System/getProperty "user.dir")
                                            :provider-options {:tools ["Read"] :permission-prompts? true}}
                                           10000)))
  (def read-turn (session/start-turn! asking-real {:prompt "Read deps.edn and name one dependency."}))
  (session/pending-callbacks read-turn)
  ;; respond-callback! each request, then await-turn.
  (session/close! asking-real))

;; Next: chapter 7 keeps results after the process is gone, and finds earlier
;; sessions to build context from.
