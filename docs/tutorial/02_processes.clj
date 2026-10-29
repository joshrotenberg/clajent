(ns tutorial.ch02-processes
  "Chapter 2: owned subprocesses. Loading this file runs nothing."
  (:require [clajent.proc :as proc]))

;; # Subprocesses you own
;;
;; Agents spend a lot of time running other programs: tests, builds, linters.
;; `clajent.proc` runs one direct child with an explicit argv and working
;; directory, no shell, a deadline, and bounded output. You get the result as data
;; whether the program succeeded, failed or ran too long.

(comment
  (def cwd (System/getProperty "user.dir"))

  ;; A request is a map. plan validates it without starting anything.
  (def request {:argv ["git" "log" "--oneline" "-3"]
                :cwd cwd
                :deadline-ms 10000
                :stdout-limit-bytes 65536
                :stderr-limit-bytes 65536})
  (proc/plan request)

  ;; run! starts the child and waits for it.
  (def result (proc/run! request))
  (:status result)                       ; => :completed
  (get-in result [:process :exit-code])  ; => 0
  (get-in result [:stdout :text])
  (get-in result [:stdout :truncated?])) ; => false, unless the limit was hit

;; ## A nonzero exit is data, not an exception
;;
;; A program that exits nonzero comes back with :status :failed and its exit code
;; and output intact; nothing is thrown. A failing test suite is a result to read,
;; not an error to catch.

(comment
  (def failed (proc/run! {:argv ["git" "show" "no-such-revision"] :cwd cwd
                          :deadline-ms 10000}))
  (:status failed)                        ; => :failed
  (get-in failed [:process :exit-code])   ; => 128
  (get-in failed [:stderr :text]))

;; ## Deadlines and cancellation
;;
;; start! returns a handle immediately. You can look at it, wait on it with a
;; bound, or cancel it. Waiting never cancels, and cancelling never waits forever:
;; the child gets a grace period, then is stopped.

(comment
  (def handle (proc/start! {:argv ["sleep" "30"] :cwd cwd :deadline-ms 60000}))
  (proc/snapshot handle)        ; small, printable, live facts
  (proc/await handle 100)       ; => {:status :pending ...} after 100 ms; still running
  (proc/cancel! handle)         ; => true the first time
  (:status @handle)             ; => :cancelled

  ;; A deadline does the same thing on its own.
  (:status (proc/run! {:argv ["sleep" "5"] :cwd cwd :deadline-ms 200})))
  ;; => :timed-out

;; Output beyond the limits is dropped, never held in memory, and the result says
;; so (`:truncated?`), along with whether bytes were lost in decoding
;; (`:decode-loss?`). Check both before trusting what a long-running command
;; printed.
;;
;; Next: chapter 3 runs an agent turn, which is a subprocess with a protocol.
