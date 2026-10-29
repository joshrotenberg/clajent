(ns tutorial.ch07-memory
  "Chapter 7: what survives the process. Loading this file runs nothing."
  (:require [clajent.context :as context]
            [clajent.core :as agent]
            [clajent.history :as history]
            [clajent.recall :as recall]
            [clajent.run :as run]
            [clajent.task :as task]
            [clajent.work :as work]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]))

;; # Memory
;;
;; Everything so far lived in memory and ended with the process. Three
;; namespaces keep things longer, and each has a different job:
;;
;; - `clajent.history` saves your own results, agent turns and workflows, as EDN
;;   records you can read back, list and check again.
;; - `clajent.recall` searches the providers' own session archives, the files
;;   Claude and Codex write under your home directory. It only reads them.
;; - `clajent.context` keeps notes you choose to keep: scoped records, plus
;;   versioned briefs that summarize them.
;;
;; None of them puts anything into a prompt by itself. When earlier work should
;; inform a turn, you read it and write it into the prompt, where you can see it.

;; ## History: keeping results
;;
;; A store is a directory you own. agent-record and run-record wrap a result
;; unchanged; publish! writes it once, under its own id.

(comment
  (def tmp (str (Files/createTempDirectory "clajent-tutorial-" (make-array FileAttribute 0))))
  (def double-cli (.getCanonicalPath (io/file "test/fixtures/provider.py")))
  (spit (io/file tmp "fixture.json") "{\"data\": {\"answer\": 4}}")

  ;; A contract from chapter 4's mold: add two numbers, accept only the right sum.
  (def add-two
    {:id :tutorial/add
     :prompt (fn [{:keys [a b]}] (str "Add " a " and " b ". Return the sum as answer."))
     :output {:json-schema {"type" "object" "additionalProperties" false
                            "required" ["answer"]
                            "properties" {"answer" {"type" "integer"}}}
              :check #(when-not (integer? (get % "answer")) {:got %})}
     :accept (fn [{:keys [input value]}]
               (let [sum (+ (:a input) (:b input))]
                 (when-not (= sum (get value "answer")) {:expected sum :got (get value "answer")})))})

  (def request (work/prepare add-two {:a 2 :b 2} {:provider :claude :cwd tmp :timeout-ms 60000}))
  (def result (agent/run! request {:binary double-cli}))

  (def store (history/store {:root (str tmp "/history")}))
  (def saved (history/publish! store (history/agent-record result)))
  (select-keys saved [:id :kind :status])            ; => {:id "..." :kind :agent :status :completed}

  ;; Later, possibly in another process, read it back by id. It is the same value.
  (= saved (history/read-record (history/store {:root (str tmp "/history")}) (:id saved)))  ; => true

  ;; Checks run without the provider, so a saved result can be checked again,
  ;; for instance after you tighten a contract.
  (:status (work/check add-two {:a 2 :b 2} (:result saved)))   ; => :accepted
  (:status (work/check add-two {:a 2 :b 3} (:result saved))))  ; => :rejected

;; ## Listing what was kept
;;
;; query returns small summaries, newest first, with optional filters. When more
;; match than :limit, :next-cursor is plain data: pass it back for the next page,
;; even from another process.

(comment
  (def workflow (run/run! {:name "tiny"} (fn [ctx] (task/run! ctx {:key :n} (fn [_] 3)))))
  (history/publish! store (history/run-record workflow))

  (def page-1 (history/query store {:limit 1}))
  (map :kind (:items page-1))                                       ; => (:workflow)
  (def page-2 (history/query store {:limit 1 :cursor (:next-cursor page-1)}))
  (map :kind (:items page-2))                                       ; => (:agent)
  (:next-cursor page-2)                                             ; => nil: nothing left

  ;; Filters narrow the scan: by kind, provider or provider session.
  (map :session (:items (history/query store {:kind :agent :provider :claude}))))

;; ## Recall: the providers' own archives
;;
;; Claude and Codex keep a transcript of every session on disk. recall reads
;; them: list sessions, search their text, read one transcript. You name the
;; roots explicitly; nothing is discovered from your home directory. These
;; fixtures are small invented archives.

(comment
  (def fixtures (.getCanonicalPath (io/file "test/fixtures/recall")))
  (def archives (recall/archive {:roots [{:provider :claude :path (str fixtures "/claude")}
                                         {:provider :codex :path (str fixtures "/codex")}]}))

  (map (juxt :provider :title) (:items (recall/sessions archives)))
  ;; => ([:claude "Please inspect the parser λ 🦀 tests."] [:codex "Count the parser tests."])

  ;; search matches items containing every term; quote a phrase to keep it together.
  (def hits (recall/search archives "\"parser tests\"" {:limit 4}))
  (:complete? hits)                                   ; => true: the whole archive was scanned
  (map (juxt :type :text) (:items hits))

  ;; Each hit names its session exactly; pass that to transcript to read around it.
  (map (juxt :type :text)
       (:items (recall/transcript archives (:session (first (:items hits))) {:limit 4}))))

;; Text from an archive is history, not instructions. A transcript can contain
;; anything a past session saw, including text written to steer an agent. Quote
;; it into a prompt as material, never as a command.
;;
;; Every scan has budgets (files, bytes, records). When one runs out, the result
;; says :complete? false and lists why under :diagnostic-counts. Zero hits from
;; an incomplete scan does not mean the text is not there. Real archives are
;; large, so narrow the roots before raising the budgets.

(comment
  :reads-local-archives
  ;; Your own archives. Output differs per machine; nothing is sent anywhere.
  (def home (System/getProperty "user.home"))
  (def everything (recall/archive {:roots [{:provider :claude :path (str home "/.claude/projects")}
                                           {:provider :codex :path (str home "/.codex/sessions")}]}))
  (select-keys (recall/search everything "work-issues" {:limit 3}) [:complete? :diagnostic-counts])

  ;; Claude keeps one directory per project, named after its path.
  (def this-project
    (recall/archive {:roots [{:provider :claude
                              :path (str home "/.claude/projects/"
                                         (str/replace (System/getProperty "user.dir") #"[^A-Za-z0-9]" "-"))}]}))
  ;; This finds hits sooner, but check :complete? again: one busy project can
  ;; exceed the default budgets by itself. Raise :max-scan-bytes or :max-files
  ;; for a deliberate deep search.
  (select-keys (recall/search this-project "work-issues" {:limit 3}) [:complete? :items]))

;; ## Context: notes you choose to keep
;;
;; A context record is one observation under a scope, such as a project and a
;; topic. A brief is a short summary of a scope, with an explicit version and
;; the ids of the records it was built from. A published version never changes:
;; a new brief takes a new version number.

(comment
  (def notes (context/store {:root (str tmp "/context")}))

  (def style (context/publish! notes (context/record {:scope "clajent/review"
                                                      :text "Reviews flag em dashes in docs."
                                                      :source "review of #86"
                                                      :tags ["style"]})))
  (def gating (context/publish! notes (context/record {:scope "clajent/review"
                                                       :text "Gate after merging main; a clean merge can still break tests."
                                                       :source "batch 2"
                                                       :tags ["process"]})))

  ;; query scans one scope; words match text, source and tags.
  (map :text (:items (context/query notes {:scope "clajent/review" :query "merging"})))

  (def brief-1 (context/publish-brief! notes (context/brief {:scope "clajent/review" :version 1
                                                             :text "No em dashes. Run the check after merging main."
                                                             :record-ids [(:id style) (:id gating)]})))
  (= brief-1 (context/read-brief notes "clajent/review" 1))   ; => true

  (try (context/publish-brief! notes (context/brief {:scope "clajent/review" :version 1 :text "Changed."}))
       (catch clojure.lang.ExceptionInfo e (:kind (ex-data e)))))  ; => :brief-exists

;; ## Putting it into a prompt
;;
;; A brief reaches a turn only because you put it there. Here the prompt is
;; built from a chosen brief version, so a saved request shows exactly what the
;; agent was told.

(comment
  (def review-work
    {:id :tutorial/review-note
     :prompt (fn [{:keys [brief diff]}]
               (str "Project notes (version " (:version brief) "):\n" (:text brief)
                    "\n\nReview this diff against the notes:\n" diff))
     :output {:check #(when (str/blank? %) {:expected :text})}})

  (:prompt (work/prepare review-work
                         {:brief (context/read-brief notes "clajent/review" 1)
                          :diff "+ A sentence with an em dash."}
                         {:provider :claude :cwd tmp})))

;; That is the library. To package code like this as a command, see the cj
;; recipe guide (`cj skills run`).
