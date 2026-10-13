(ns clajent.repl
  "A small REPL experiment; requiring this namespace launches nothing.
  Run from the repository: clojure -M:repl or bb repl
  Then evaluate the comment forms below, or call (-main absolute-disposable-cwd)."
  (:require [clajent.core :as core]
            [clajent.work :as work]
            [clojure.pprint :refer [pprint]]
            [clojure.spec.alpha :as s]))

(def review-schema
  {"type" "object"
   "properties" {"revision" {"type" "string"}
                 "findings" {"type" "array" "items" {"type" "string"}}}
   "required" ["revision" "findings"]
   "additionalProperties" false})

(def review-work
  {:id :review/diff
   :input-check
   (fn [input]
     (when-not (and (map? input)
                    (every? #(string? (get input %)) [:revision :diff :focus]))
       {:expected {:revision :string :diff :string :focus :string}}))
   :prompt
   (fn [{:keys [revision diff focus]}]
     (str "Assess only this supplied diff; do not read or edit files, run commands, "
          "or call tools. Return the requested JSON object. Keep findings brief; "
          "use an empty array if you find none. Copy the revision exactly.\n\n"
          "Revision:\n" revision "\n\nFocus:\n" focus "\n\nDiff:\n" diff))
   :output
   {:json-schema review-schema
    :check
    (fn [value]
      (when-not (and (map? value)
                     (= #{"revision" "findings"} (set (keys value)))
                     (string? (get value "revision"))
                     (vector? (get value "findings"))
                     (every? string? (get value "findings")))
        {:expected :revision-string-and-findings-array :value value}))}
   :accept
   (fn [{:keys [input value]}]
     (when-not (= (:revision input) (get value "revision"))
       {:expected-revision (:revision input) :actual-revision (get value "revision")}))})

(def fixed-input
  {:revision "fixture-001"
   :diff (str "--- a/src/discount.clj\n"
              "+++ b/src/discount.clj\n"
              "@@ -1,2 +1,2 @@\n"
              " (defn discounted-price [price percent]\n"
              "-  (* price (- 1 (/ percent 100.0))))\n"
              "+  (* price (- 1 percent)))\n")
   :focus "Check the percentage arithmetic. A percent value of 20 means 20%, not 0.20."})

;; spec.alpha composes as an ordinary nil-pass checker. No spec interpretation
;; or optional schema-library dependency is built into Clajent.
(s/def ::revision string?)
(s/def ::diff string?)
(s/def ::focus string?)
(s/def ::review-input (s/keys :req-un [::revision ::diff ::focus]))
(def spec-input-check (partial s/explain-data ::review-input))
(def review-work-with-spec (assoc review-work :input-check spec-input-check))

(defn prepare-experiment
  "Capture definition/input once and prepare both requests. cwd must be an
  explicit disposable existing directory. This function launches nothing."
  [cwd]
  (let [spec review-work
        input fixed-input
        settings {:claude {:provider :claude :cwd cwd :timeout-ms 120000
                           :provider-options {:tools [] :permission-mode "dontAsk"
                                              :max-turns 3}}
                  :codex {:provider :codex :cwd cwd :timeout-ms 120000
                          :provider-options {:sandbox "read-only" :approval-policy "never"}}}
        requests (update-vals settings #(work/prepare spec input %))]
    {:spec spec :input input :settings settings :requests requests
     :plans (update-vals requests core/plan)}))

(defn start-experiment!
  "Eagerly start both named runs. Handles live in this returned value only."
  [experiment]
  (assoc experiment :runs
         (into {} (mapv (fn [[provider request]] [provider (core/start! request)])
                        (:requests experiment)))))

(defn snapshots [experiment]
  (update-vals (:runs experiment) core/snapshot))

(defn collect
  "Wait at most wait-ms for each handle. ::waiting means still running;
  timed deref never cancels. Call again to collect later."
  [experiment wait-ms]
  (let [results (update-vals (:runs experiment) #(deref % wait-ms ::waiting))
        reports (update-vals results
                             #(if (= ::waiting %)
                                {:work-id (get-in experiment [:spec :id])
                                 :status :not-evaluated :reason :still-running :checks []}
                                (work/check (:spec experiment) (:input experiment) %)))]
    (assoc experiment :results results :reports reports)))

(defn continue!
  "One explicit same-provider continuation using original settings and returned
  native session. This new text task has its own literal prompt and no schema
  or inherited review contract. Returned :session identifies a conversation;
  it is not a live connection."
  [experiment provider]
  (let [result (get-in experiment [:results provider])
        session (:session result)]
    (when-not (and (= :completed (:status result)) (= provider (:provider session)) (:id session))
      (throw (ex-info "Continuation needs a completed result with the selected provider's session"
                      {:provider provider :status (:status result)})))
    (let [request (assoc (get-in experiment [:settings provider])
                         :session session
                         :prompt "In one sentence, restate the percentage arithmetic issue in the supplied diff. Do not use tools or read or edit files.")]
      (pprint (core/plan request))
      (core/run! request))))

(defn -main
  "Run one fresh turn per provider and, when possible, one continuation.
  Example: clojure -M:repl -m clajent.repl /absolute/disposable-directory"
  [& [cwd]]
  (when-not cwd
    (throw (ex-info "Supply an absolute disposable directory; inspect the REPL example before live calls"
                    {:usage "clojure -M:repl -m clajent.repl /absolute/disposable-directory"})))
  (let [prepared (prepare-experiment cwd)
        _ (pprint (select-keys prepared [:requests :plans]))
        started (start-experiment! prepared)
        _ (pprint (snapshots started))
        collected (collect started 130000)
        _ (pprint (select-keys collected [:results :reports]))
        provider (some (fn [provider]
                         (let [result (get-in collected [:results provider])]
                           (when (and (= :completed (:status result)) (:session result)) provider)))
                       [:codex :claude])]
    (when provider
      (pprint {:continuation-provider provider :result (continue! collected provider)}))
    ;; Clojure futures use agent pools; shut those down only in the command-line
    ;; entry point. Interactive REPL sessions keep their pools and state alive.
    (shutdown-agents)))

(comment
  ;; Shell setup, once: mkdir -p /tmp/clajent-demo
  ;; Then: git -C /tmp/clajent-demo init
  ;; Codex's native trust check expects a Git directory; Clajent does not bypass it.
  ;; Start a JVM REPL: clojure -M:repl, or a Babashka REPL: bb repl
  (require '[clajent.repl :as demo])

  ;; These ordinary values preserve the captured definition/input/settings.
  ;; A manager using clojure-mcp can send these in successive clojure_eval calls.
  (def experiment (demo/prepare-experiment "/tmp/clajent-demo"))
  (:requests experiment)
  (:plans experiment)
  (def experiment (demo/start-experiment! experiment))
  (demo/snapshots experiment)                 ; nonblocking
  (def experiment (demo/collect experiment 20)) ; wait only; may show ::waiting
  (demo/snapshots experiment)
  (def experiment (demo/collect experiment 130000))
  (:results experiment)
  (:reports experiment)

  ;; These contracts check shape and revision correspondence, not review quality.
  ;; Pick one successful provider with a returned :session; make only one follow-up.
  (def follow-up (demo/continue! experiment :codex))

  ;; Explicit cancellation is a separate operation from timed waiting.
  ;; (core/cancel! (get-in experiment [:runs :claude]))

  ;; REPL state persists across calls, not across runtime process loss. Events and completion
  ;; do not automatically wake a manager conversation.
  )
