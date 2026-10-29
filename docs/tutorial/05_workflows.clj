(ns tutorial.ch05-workflows
  "Chapter 5: workflows of named tasks. Loading this file runs nothing."
  (:require [clajent.core :as agent]
            [clajent.run :as run]
            [clajent.task :as task]
            [clajent.work :as work]
            [clojure.java.io :as io])
  (:import [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]))

;; # Workflows
;;
;; Real work is several steps: gather context, run a turn or two, check, decide.
;; `clajent.run` owns one workflow: an id, a status, named tasks with their
;; inputs and values, events, saved artifacts, cancellation, and human gates.
;; `clajent.task` gives you the steps. A workflow is ordinary Clojure: tasks are
;; functions, and control flow is `let`, `if` and `map`.

(comment
  (def result
    (run/run! {:name "first-workflow" :input {:n 3}}
              (fn [ctx]
                (let [numbers (task/run! ctx {:key :numbers} (fn [_] (vec (range 3))))
                      squares (task/run! ctx {:key :squares :input numbers}
                                         (fn [_] (mapv #(* % %) numbers)))]
                  (run/emit! ctx :tutorial/progress {:done :squares})
                  {:sum (reduce + squares)}))))

  (:status result)                      ; => :completed
  (:value result)                       ; => {:sum 5}
  ;; :tasks is keyed by task id; each record has its :key, :status, :value and timing.
  (map (juxt :key :value) (vals (:tasks result))))

;; Task values, inputs and the workflow's result are recorded, so they must be
;; plain EDN: no functions, handles or lazy sequences. Returning `(range 3)`
;; instead of `(vec (range 3))` fails the workflow with "Expected plain EDN data".

(comment
  (:error (run/run! {:name "lazy"} (fn [ctx] (task/run! ctx {:key :n} (fn [_] (range 3)))))))

;; ## Fan-out
;;
;; task/map! applies a step to each item, :concurrency at a time, and returns
;; results in input order (not completion order). A step that throws fails the
;; workflow, so catch inside the step when one failure should not stop the rest.

(comment
  (def fanned
    (run/run! {:name "fan-out"}
              (fn [ctx]
                (task/map! ctx {:concurrency 3}
                           (fn [ctx n]
                             (task/run! ctx {:key [:slow n]}
                                        (fn [_] (Thread/sleep 200) (* 10 n))))
                           [1 2 3]))))
  (:value fanned)          ; => [10 20 30], about 200 ms rather than 600
  (count (:tasks fanned)))

;; ## Agent turns as tasks
;;
;; task/agent! runs a turn as a named task. Cancelling the workflow cancels the
;; turn. The provider's result comes back unchanged; a failed turn is data, so
;; the workflow decides what it means. Here two providers answer the same
;; contract concurrently, using the double from chapter 3.

(comment
  (def sandbox (str (Files/createTempDirectory "clajent-tutorial-" (make-array FileAttribute 0))))
  (def double-cli (.getCanonicalPath (io/file "test/fixtures/provider.py")))
  (spit (io/file sandbox "fixture.json") "{\"data\": {\"token\": \"OK\"}}")

  (def token-work {:id :tutorial/token
                   :prompt (fn [_] "Return the object with token exactly OK.")
                   :output {:json-schema {"type" "object" "additionalProperties" false
                                          "required" ["token"]
                                          "properties" {"token" {"type" "string"}}}
                            :check #(when-not (= "OK" (get % "token")) {:got %})}})

  (def pair
    (run/run! {:name "provider-pair"}
              (fn [ctx]
                (task/map! ctx {:concurrency 2}
                           (fn [ctx provider]
                             (let [request (work/prepare token-work {} {:provider provider :cwd sandbox
                                                                        :timeout-ms 60000})
                                   result (task/agent! ctx {:key provider} request {:binary double-cli})]
                               {:provider provider
                                :status (:status result)
                                :verdict (:status (work/check token-work {} result))}))
                           [:claude :codex]))))
  (:value pair))
  ;; => [{:provider :claude :status :completed :verdict :accepted} {:provider :codex ...}]

;; Three different facts come back, and they are kept separate on purpose:
;; whether the workflow completed, whether each provider turn completed, and
;; whether each answer was accepted. A completed workflow can hold a failed turn,
;; and a completed turn can hold a rejected answer.

;; ## Watching, cancelling, and journals
;;
;; start! runs the workflow on its own thread and returns a handle. Events and
;; snapshots can be read while it runs. Give it a :journal-dir and every event is
;; also appended to an EDN journal you can read back later. Artifacts are named
;; EDN values saved in that journal directory.

(comment
  (def journal (str (Files/createTempDirectory "clajent-journal-" (make-array FileAttribute 0))))
  (def handle
    (run/start! {:name "watched" :journal-dir journal}
                (fn [ctx]
                  (dotimes [i 3]
                    (run/check! ctx)            ; stop here if cancelled
                    (task/run! ctx {:key [:step i]} (fn [_] (Thread/sleep 100) i)))
                  (run/artifact! ctx "summary" {:steps 3})
                  :done)))
  (run/await handle 50)        ; => {:status :pending ...}; waiting never cancels
  (run/events handle)          ; a stable page of events so far
  (:status @handle)            ; => :completed
  (:journal @handle))          ; where the journal and artifacts were written

;; ## Gates: asking a person
;;
;; A gate pauses a workflow until someone picks one of the offered choices. The
;; workflow thread waits; you (or a controller) answer from another evaluation.

(comment
  (def gated
    (run/start! {:name "gated"}
                (fn [ctx]
                  (let [choice (run/gate! ctx {:message "Merge the change?" :choices ["merge" "hold"]})]
                    {:decided choice}))))

  ;; The gate appears in the snapshot once the workflow thread reaches it. At the
  ;; REPL you can just re-evaluate; a program waits for it.
  (defn pending-approval [handle]
    (loop [tries 0]
      (or (first (vals (:approvals (run/snapshot handle))))
          (when (< tries 100) (Thread/sleep 20) (recur (inc tries))))))

  (def approval (pending-approval gated))
  (select-keys approval [:id :message :choices :status])  ; => :status :pending
  (run/respond! gated (:id approval) "hold")              ; => true; a second answer returns nil
  (:value @gated))                                        ; => {:decided "hold"}

;; Scheduling (`clajent.schedule`) runs workflows on an interval without overlap,
;; and `clajent.history` (chapter 7) keeps their results. See WORKFLOWS.md.
;;
;; Next: chapter 6 keeps one provider connection open across several turns.
