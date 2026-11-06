(ns clajent.evidence-test
  "Synthetic protocol examples invented for behavioral tests, not live CLI captures."
  (:require [clajent.internal.codex-rollout :as codex-rollout]
            [clajent.internal.evidence :as evidence]
            [clajent.tools-test-support :refer [with-directory]]
            [clojure.data.json :as json]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- collect [provider events]
  (reduce #(evidence/observe provider %1 (evidence/parse-line provider (json/write-str %2)))
          {} events))

(defn- project
  ([provider events] (project provider events {}))
  ([provider events context]
   (evidence/project provider (collect provider events)
                     (merge {:request {:provider provider} :exit-code 0 :stderr ""} context))))

(def claude-init {"type" "system" "subtype" "init" "session_id" "claude-session"})
(def claude-narration {"type" "assistant" "message" {"content" [{"type" "text" "text" "Checking now"}]}})
(def claude-success {"type" "result" "subtype" "success" "is_error" false "result" "The final answer"})
(def codex-init {"type" "thread.started" "thread_id" "codex-session"})
(def codex-narration {"type" "item.completed" "item" {"id" "i1" "type" "agent_message" "text" "Checking now"}})
(def codex-success {"type" "turn.completed"})

(deftest parsing-retains-string-keys-and-rejects-malformed-envelopes
  (is (= {"type" "future.event" "payload" {"arbitrary-key" nil}}
         (evidence/parse-line :codex "{\"type\":\"future.event\",\"payload\":{\"arbitrary-key\":null}}")))
  (doseq [line ["" "oops" "{" "[]" "null" "42" "{}" "{\"type\":null}"
                "{\"type\":\" \"}" "{\"type\":\"x\"} true" "{\"type\":\"x\"} garbage"]]
    (is (= :protocol (try (evidence/parse-line :codex line) nil
                          (catch clojure.lang.ExceptionInfo e (:kind (ex-data e))))) line)))

(deftest final-answer-is-never-concatenated-narration
  (let [claude (project :claude [claude-init claude-narration claude-success])
        codex (project :codex [codex-init codex-narration codex-success]
                       {:last-message "The final answer"})]
    (doseq [result [claude codex]]
      (is (= :completed (:status result)))
      (is (= "The final answer" (:text result)))
      (is (= "Checking now" (get-in result [:native :partial-text])))
      (is (nil? (:usage result)))
      (is (nil? (:cost-usd result))))
    (is (= {:provider :claude :id "claude-session"} (:session claude)))
    (is (= {:provider :codex :id "codex-session"} (:session codex)))))

(deftest partial-evidence-survives-provider-failure
  (let [failure {"type" "result" "subtype" "error_max_turns" "is_error" true
                 "errors" ["Reached maximum turns"]}
        result (project :claude [claude-init claude-narration failure] {:exit-code 1 :stderr "diagnostic"})]
    (is (= :failed (:status result)))
    (is (= :max-turns (get-in result [:error :kind])))
    (is (= "error_max_turns" (get-in result [:error :native-subtype])))
    (is (= "Reached maximum turns" (get-in result [:error :message])))
    (is (= 1 (get-in result [:error :provider-exit-code])))
    (is (= "claude-session" (get-in result [:session :id])))
    (is (= "Checking now" (:text result)))
    (is (= failure (get-in result [:native :terminal])))
    (is (= "diagnostic" (get-in result [:native :stderr])))))

(deftest codex-failure-and-native-error-cannot-complete
  (doseq [[events last-message] [[[codex-init codex-narration {"type" "turn.failed" "error" {"message" "Native failure"}}]
                                  "Partial final"]
                                 [[codex-init {"type" "error" "message" "Native failure"}
                                   {"type" "turn.failed" "error" {"message" "Native failure"}}]
                                  "Partial final"]
                                 [[codex-init codex-narration {"type" "error" "message" "Native failure"} codex-success]
                                  ""]]]
    (let [result (project :codex events {:last-message last-message})]
      (is (= :failed (:status result)))
      (is (= :provider (get-in result [:error :kind])))
      (is (= "Native failure" (get-in result [:error :message])))
      (is (= "codex-session" (get-in result [:session :id])))
      (is (= (if (seq last-message) last-message "Checking now") (:text result))))))

(deftest codex-completed-turn-outranks-earlier-error-events
  ;; Shape of a live Codex CLI 0.165.0 capture where the first response stream
  ;; was dropped and the retry succeeded.
  (let [retries [{"type" "error" "message" "Reconnecting... 1/5 (stream disconnected before completion)"}
                 {"type" "error" "message" "Reconnecting... 2/5 (stream disconnected before completion)"}]
        result (project :codex (concat [codex-init {"type" "turn.started"}] retries [codex-narration codex-success])
                        {:last-message "ok"})]
    (is (= :completed (:status result)))
    (is (nil? (:error result)))
    (is (= "ok" (:text result)))
    (is (= retries (get-in result [:native :error-events])))
    (is (= (last retries) (get-in result [:native :error-event])))))

(deftest codex-error-after-the-completed-turn-still-fails
  (let [late {"type" "error" "message" "failed while shutting down"}
        result (project :codex [codex-init codex-narration codex-success late] {:last-message "ok"})]
    (is (= :failed (:status result)))
    (is (= "failed while shutting down" (get-in result [:error :message])))))

(deftest codex-error-events-are-bounded
  (let [retries (for [i (range 20)]
                  {"type" "error" "message" (str "Reconnecting... " i "/20 " (apply str (repeat 10000 "x")))})
        result (project :codex (concat [codex-init] retries [codex-narration codex-success]) {:last-message "ok"})
        kept (get-in result [:native :error-events])]
    (is (= :completed (:status result)))
    (is (= 16 (count kept)) "the last 16 are kept")
    (is (clojure.string/starts-with? (get (first kept) "message") "Reconnecting... 4/20"))
    (is (every? #(< (count (get % "message")) 10000) kept) "strings are bounded")))

(deftest claude-cap-subtypes-have-their-own-kinds
  (doseq [[subtype kind] [["error_max_turns" :max-turns]
                          ["error_max_budget_usd" :max-budget]
                          ["error_during_execution" :provider]
                          ["success" :provider]]]
    (let [failure {"type" "result" "subtype" subtype "is_error" true
                   "errors" ["Reached a cap"]}
          result (project :claude [claude-init failure])]
      (is (= :failed (:status result)))
      (is (= kind (get-in result [:error :kind])) subtype)
      (is (= subtype (get-in result [:error :native-subtype])))
      (is (= failure (get-in result [:native :terminal]))))))

(defn- codex-api-error [code]
  (json/write-str {"type" "error" "status" 400
                   "error" {"type" "invalid_request_error" "code" code}}))

(deftest codex-invalid-schema-comes-only-from-a-decoded-error-code
  (doseq [[message kind] [[(codex-api-error "invalid_json_schema") :invalid-schema]
                          [(codex-api-error "future_schema_error") :provider]
                          ["invalid_json_schema" :provider]
                          ["{\"error\":{\"code\":7}}" :provider]]
          events [[codex-init {"type" "turn.failed" "error" {"message" message}}]
                  [codex-init {"type" "error" "message" message} codex-success]]]
    (let [result (project :codex events {:last-message nil})]
      (is (= :failed (:status result)))
      (is (= kind (get-in result [:error :kind])) message)
      (is (= message (get-in result [:error :message]))))))

(deftest claude-capacity-comes-only-from-structured-fields
  (let [failure {"type" "result" "subtype" "success" "is_error" true
                 "result" "API Error: 529 overloaded"}
        assistant-error (fn [e] {"type" "assistant" "error" e
                                 "message" {"content" [{"type" "text" "text" "API Error"}]}})]
    (doseq [[events kind] [[[claude-init (assoc failure "api_error_status" 529)] :capacity]
                           [[claude-init (assoc failure "api_error_status" 429)] :capacity]
                           [[claude-init (assoc failure "api_error_status" 500)] :provider]
                           [[claude-init (assistant-error "overloaded") failure] :capacity]
                           [[claude-init (assistant-error "rate_limit") failure] :capacity]
                           [[claude-init (assistant-error "server_error") failure] :provider]
                           [[claude-init (assistant-error "overloaded") claude-narration failure] :provider]
                           [[claude-init failure] :provider]
                           [[claude-init (assoc failure "subtype" "error_max_turns" "api_error_status" 529)] :max-turns]]]
      (let [result (project :claude events {:exit-code 1})]
        (is (= :failed (:status result)))
        (is (= kind (get-in result [:error :kind])) (pr-str (last events)))
        (is (= "API Error: 529 overloaded" (get-in result [:error :message])))))
    (is (= :completed (:status (project :claude [claude-init (assistant-error "overloaded") claude-success])))
        "an error category without a failed result is not a failure")))

(deftest codex-capacity-comes-only-from-a-decoded-error-document
  (doseq [[message kind] [[(json/write-str {"type" "error" "status" 429 "error" {"type" "rate_limited"}}) :capacity]
                          [(json/write-str {"type" "error" "status" 503 "error" {"type" "server_error"}}) :capacity]
                          [(json/write-str {"error" {"code" "server_is_overloaded"}}) :capacity]
                          [(json/write-str {"error" {"code" "rate_limit_exceeded"}}) :capacity]
                          [(json/write-str {"type" "error" "status" 500 "error" {"type" "server_error"}}) :provider]
                          ["Selected model is at capacity. Please try a different model." :provider]
                          ["429 Too Many Requests" :provider]]
          events [[codex-init {"type" "turn.failed" "error" {"message" message}}]
                  [codex-init {"type" "error" "message" message} codex-success]]]
    (let [result (project :codex events {:last-message "Partial final" :exit-code 1})]
      (is (= :failed (:status result)))
      (is (= kind (get-in result [:error :kind])) message)
      (is (= 1 (get-in result [:error :provider-exit-code]))))))

;; 1793304000 is 2026-10-29T20:00:00Z.
(def ^:private resets-at "2026-10-29T20:00:00Z")

(def ^:private claude-limit-info
  {"status" "rejected" "resetsAt" 1793304000 "rateLimitType" "five_hour"
   "overageStatus" "rejected" "overageDisabledReason" "org_level_disabled" "isUsingOverage" false})

(def ^:private claude-limit-text "You've hit your session limit \u00b7 resets 1pm (America/Los_Angeles)")

(defn- claude-limit-message
  "A root assistant message modeled on Claude Code 2.1.314 at a usage limit,
  with info as its rate_limit_info."
  [info]
  {"type" "assistant" "parent_tool_use_id" nil "session_id" "claude-session"
   "message" {"model" "<synthetic>" "content" [{"type" "text" "text" claude-limit-text}]}
   "error" "rate_limit" "is_api_error_message" true "api_error_status" 429
   "api_error" "usage_limit_reached" "api_error_params" {"rate_limit_info" info}})

(def ^:private claude-limit-result
  {"type" "result" "subtype" "success" "is_error" true "api_error_status" 429
   "api_error" "usage_limit_reached" "result" claude-limit-text})

(deftest claude-usage-limit-comes-only-from-structured-fields
  (let [error-of #(:error (project :claude % {:exit-code 1}))
        limit-of #(select-keys (error-of %) [:kind :resets-at :limit-type])
        event (fn [info] {"type" "rate_limit_event" "session_id" "claude-session" "rate_limit_info" info})
        rate-limited {"type" "assistant" "error" "rate_limit" "message" {"content" [{"type" "text" "text" "Rate limited"}]}}
        failure {"type" "result" "subtype" "success" "is_error" true "api_error_status" 429 "result" "API Error"}]
    (testing "the assistant's api_error usage_limit_reached before a failed result, with its rate_limit_info"
      (let [result (project :claude [claude-init (claude-limit-message claude-limit-info) claude-limit-result]
                            {:exit-code 1})]
        (is (= :failed (:status result)))
        (is (= {:kind :usage-limit :resets-at resets-at :limit-type "five_hour" :message claude-limit-text
                :native-subtype "success" :provider-exit-code 1}
               (:error result)))
        (is (= claude-limit-info (get-in result [:native :rate-limit])) "the rate_limit_info that explains it")
        (is (= result (edn/read-string (pr-str result))))))
    (testing "the result's api_error alone, or a rejected rate_limit_event, is enough"
      (is (= {:kind :usage-limit} (limit-of [claude-init rate-limited (assoc failure "api_error" "usage_limit_reached")])))
      (let [info (assoc claude-limit-info "rateLimitType" "seven_day")
            result (project :claude [claude-init (event info) rate-limited failure] {:exit-code 1})]
        (is (= {:kind :usage-limit :resets-at resets-at :limit-type "seven_day"}
               (select-keys (:error result) [:kind :resets-at :limit-type])))
        (is (= info (get-in result [:native :rate-limit])))))
    (testing ":resets-at comes from the assistant's rate_limit_info, else a rejected event's"
      (is (= resets-at (:resets-at (error-of [claude-init (event claude-limit-info)
                                              (claude-limit-message (dissoc claude-limit-info "resetsAt"))
                                              claude-limit-result])))))
    (testing "without a usable reset time there is no :resets-at"
      (doseq [resets [nil "soon" 1793304000.5 -1]]
        (let [info (cond-> (dissoc claude-limit-info "resetsAt") (some? resets) (assoc "resetsAt" resets))
              error (error-of [claude-init (claude-limit-message info) claude-limit-result])]
          (is (= :usage-limit (:kind error)) (pr-str resets))
          (is (not (contains? error :resets-at)) (pr-str resets)))))
    (testing "other events and fields leave the earlier kinds"
      (doseq [[events kind] [[[claude-init (event {"status" "allowed_warning"}) rate-limited failure] :capacity]
                             [[claude-init (event claude-limit-info) (event {"status" "allowed"}) rate-limited failure] :capacity]
                             [[claude-init (assoc (event claude-limit-info) "parent_tool_use_id" "t1") rate-limited failure] :capacity]
                             [[claude-init (assoc (claude-limit-message claude-limit-info) "parent_tool_use_id" "t1")
                               rate-limited failure] :capacity]
                             [[claude-init (claude-limit-message claude-limit-info) claude-narration
                               (dissoc claude-limit-result "api_error")] :capacity]
                             [[claude-init (claude-limit-message claude-limit-info)
                               (assoc claude-limit-result "subtype" "error_max_turns")] :max-turns]
                             [[claude-init (dissoc (assoc failure "result" claude-limit-text) "api_error_status")] :provider]]]
        (is (= kind (:kind (error-of events))) (pr-str (butlast events)))))
    (testing "a rejected rate_limit_event that overage covers lets a later failure keep its own kind"
      (let [server-error {"type" "result" "subtype" "error_during_execution" "is_error" true "result" "API Error: 500"}]
        (doseq [info [(assoc claude-limit-info "isUsingOverage" true)
                      (assoc claude-limit-info "overageStatus" "allowed")
                      (assoc claude-limit-info "overageStatus" "allowed_warning")]]
          (is (= :provider (:kind (error-of [claude-init (event info) server-error]))) (pr-str info))
          (is (= :capacity (:kind (error-of [claude-init (event info) rate-limited failure]))) (pr-str info)))))
    (is (= :completed (:status (project :claude [claude-init (claude-limit-message claude-limit-info) claude-success])))
        "a usage-limit message without a failed result is not a failure")))

(def ^:private codex-limit-text
  (str "You\u2019ve hit your usage limit. Visit https://chatgpt.com/codex/settings/usage to purchase more "
       "credits or try again at Oct 3rd, 2026 11:04 AM."))

(deftest codex-usage-limit-comes-only-from-structured-fields
  (let [turn-error {"message" codex-limit-text "codex_error_info" "usage_limit_exceeded"}
        ;; What codex exec --json reports: the message only.
        stream [codex-init {"type" "error" "message" codex-limit-text}
                {"type" "turn.failed" "error" {"message" codex-limit-text}}]
        error-of (fn [events context] (:error (project :codex events (merge {:last-message nil :exit-code 1} context))))]
    (testing "the turn error from the session rollout's task_complete event"
      (let [result (project :codex stream {:last-message nil :exit-code 1 :turn-error turn-error})]
        (is (= :failed (:status result)))
        (is (= {:kind :usage-limit :message codex-limit-text :provider-exit-code 1} (:error result))
            "Codex gives the reset time only in the message, so there is no :resets-at")
        (is (= turn-error (get-in result [:native :turn-error])))
        (is (= result (edn/read-string (pr-str result))))))
    (testing "without it the message text stays :provider"
      (is (= :provider (:kind (error-of stream {})))))
    (testing "codex_error_info on a stream event classifies too"
      (doseq [events [[codex-init {"type" "turn.failed" "error" turn-error}]
                      [codex-init {"type" "error" "message" codex-limit-text "codex_error_info" "usage_limit_exceeded"}
                       {"type" "turn.failed" "error" {"message" codex-limit-text}}]]]
        (is (= :usage-limit (:kind (error-of events {}))) (pr-str events))))
    (testing "an error event before a turn with no final message, and a nonzero exit after a completed turn, use the rollout's error"
      (is (= :usage-limit (:kind (error-of [codex-init {"type" "error" "message" codex-limit-text} codex-success]
                                           {:turn-error turn-error}))))
      (is (= :usage-limit (:kind (error-of [codex-init codex-success] {:last-message "done" :turn-error turn-error})))))
    (testing "the rollout's usage limit outranks the kind the stream's own errors give"
      (let [capacity (json/write-str {"type" "error" "status" 429 "error" {"type" "rate_limited"}})
            overloaded (json/write-str {"type" "error" "status" 503 "error" {"type" "server_error"}})]
        (doseq [[events context] [[[codex-init {"type" "turn.failed" "error" {"message" capacity}}] {}]
                                  [[codex-init {"type" "error" "message" overloaded}
                                    {"type" "turn.failed" "error" {"message" codex-limit-text}}] {}]
                                  [[codex-init {"type" "error" "message" capacity} codex-success] {}]
                                  [[codex-init {"type" "error" "message" capacity} codex-success] {:last-message "done"}]]]
          (is (= :capacity (:kind (error-of events context))) "without the rollout's record")
          (is (= {:kind :usage-limit :message codex-limit-text}
                 (select-keys (error-of events (assoc context :turn-error turn-error)) [:kind :message]))
              (pr-str events)))))
    (testing "another codex_error_info, or none, stays :provider"
      (doseq [e [(assoc turn-error "codex_error_info" "other") (dissoc turn-error "codex_error_info") "usage_limit_exceeded"]]
        (is (= :provider (:kind (error-of stream {:turn-error e}))) (pr-str e))))
    (testing "a decoded API error document with usage_limit_reached is :usage-limit, with its resets_at"
      (doseq [[message expected] [[(json/write-str {"type" "error" "status" 429
                                                   "error" {"type" "usage_limit_reached" "resets_at" 1793304000}})
                                   {:kind :usage-limit :resets-at resets-at}]
                                  [(json/write-str {"error" {"code" "usage_limit_reached"}}) {:kind :usage-limit}]]]
        (is (= expected (select-keys (error-of [codex-init {"type" "turn.failed" "error" {"message" message}}] {})
                                     [:kind :resets-at])))))
    (is (= :completed (:status (project :codex [codex-init codex-success] {:last-message "done" :turn-error turn-error})))
        "a rollout error does not fail a completed turn")))

(defn- session-dir
  "HOME/sessions/YYYY/MM/DD for the local date of Unix milliseconds ms."
  [home ms]
  (let [d (.toLocalDate (.atZone (java.time.Instant/ofEpochMilli ms) (java.time.ZoneId/systemDefault)))]
    (io/file home "sessions" (format "%04d" (.getYear d)) (format "%02d" (.getMonthValue d))
             (format "%02d" (.getDayOfMonth d)))))

(deftest codex-rollout-turn-error-is-the-last-task-complete-error-of-the-turn
  (with-directory
    (fn [home]
      (let [now (System/currentTimeMillis)
            started (quot now 1000)
            error {"message" codex-limit-text "codex_error_info" "usage_limit_exceeded"}
            done (fn [error started] (cond-> {"type" "task_complete" "started_at" started} error (assoc "error" error)))
            write! (fn [file & payloads]
                     (io/make-parents file)
                     (spit file (str/join (for [p payloads] (str (json/write-str {"type" "event_msg" "payload" p}) "\n")))))
            id "c5bcce9c-3562-4d6f-b665-447d9b410333"
            rollout (io/file (session-dir home now) (str "rollout-2026-10-29T13-00-00-" id ".jsonl"))]
        (testing "found by thread id on the dates the turn ran"
          (write! rollout (done nil (- started 60)) (done error started) {"type" "thread_settings_applied"})
          (is (= error (codex-rollout/turn-error (str home) id (- now 500)))))
        (testing "a version 7 id is found on the date it was created, as a resumed thread's rollout is"
          (let [old "01a0d0c8-0d79-71d3-ae7c-878ff3c72407"]
            (write! (io/file (session-dir home 0x01a0d0c80d79) (str "rollout-2026-09-23T17-19-26-" old ".jsonl"))
                    (done error started))
            (is (= error (codex-rollout/turn-error (str home) old (- now 500))))))
        (testing "nothing for a turn that succeeded, began before start-ms, or has no rollout"
          (write! rollout (done error (- started 60)) (done nil started))
          (is (nil? (codex-rollout/turn-error (str home) id (- now 500))))
          (write! rollout (done error (- started 60)))
          (is (nil? (codex-rollout/turn-error (str home) id (- now 500))))
          (is (nil? (codex-rollout/turn-error (str home) "a1bcdef0-1234-4567-89ab-cdef01234567" now)))
          (.delete rollout)
          (write! (io/file (str rollout ".zst")) (done error started))
          (is (nil? (codex-rollout/turn-error (str home) id (- now 500))) "a compressed rollout is not read"))
        (testing "the message is bounded"
          (write! rollout (done (assoc error "message" (apply str (repeat 5000 "x"))) started))
          (is (= 4096 (count (get (codex-rollout/turn-error (str home) id (- now 500)) "message")))))))))

(deftest codex-failed-turn-keeps-an-earlier-structured-classification
  (let [capacity {"type" "error" "message" (json/write-str {"error" {"code" "rate_limit_exceeded"}})}
        plain {"type" "turn.failed" "error" {"message" "stream ended"}}]
    (testing "a classified error event before a plain turn.failed"
      (is (= :capacity (get-in (project :codex [codex-init capacity plain] {:exit-code 1}) [:error :kind]))))
    (testing "an unclassified error event leaves :provider"
      (is (= :provider (get-in (project :codex [codex-init {"type" "error" "message" "Reconnecting... 1/5"} plain]
                                        {:exit-code 1})
                               [:error :kind]))))))

(deftest nonzero-exit-cannot-complete
  (doseq [[provider events context] [[:claude [claude-success] {}]
                                     [:codex [codex-success] {:last-message "final"}]]]
    (let [result (project provider events (assoc context :exit-code 17))]
      (is (= :failed (:status result)))
      (is (= :provider (get-in result [:error :kind])))
      (is (= 17 (get-in result [:native :exit-code]))))))

(deftest missing-or-malformed-terminal-fails
  (doseq [events [[claude-init claude-narration]
                  [(dissoc claude-success "subtype")]
                  [(dissoc claude-success "is_error")]
                  [(assoc claude-success "is_error" "false")]
                  [(assoc claude-success "result" 42)]
                  [(dissoc claude-success "result")]
                  [claude-success claude-success]]]
    (let [result (project :claude events)]
      (is (= :failed (:status result)))
      (is (= :protocol (get-in result [:error :kind])))))
  (doseq [[events last-message] [[[codex-init codex-narration] "final"]
                                  [[codex-success] nil]
                                  [[codex-success] ""]
                                  [[codex-success] "   "]
                                  [[codex-success codex-success] "final"]]]
    (let [result (project :codex events {:last-message last-message})]
      (is (= :failed (:status result)))
      (is (= :protocol (get-in result [:error :kind]))))))

(deftest claude-continuation-keeps-earlier-results-and-the-last-is-terminal
  (let [first-result (assoc claude-success "result" "Waiting" "result_index" 0
                            "usage" {"input_tokens" 10 "output_tokens" 20} "total_cost_usd" 0.5M)
        notification {"type" "system" "subtype" "task_notification" "session_id" "claude-session"}
        last-result (assoc claude-success "result_index" 1
                           "usage" {"input_tokens" 1 "output_tokens" 2 "cache_read_input_tokens" 3}
                           "total_cost_usd" 0.75M)
        result (project :claude [claude-init first-result notification claude-init last-result])]
    (is (= :completed (:status result)) (pr-str (:error result)))
    (is (= "The final answer" (:text result)))
    (is (= {:input-tokens 11 :output-tokens 22} (:usage result))
        "summed only where every segment reports the count")
    (is (== 0.75M (:cost-usd result)))
    (is (= last-result (get-in result [:native :terminal])))
    (is (= [first-result] (get-in result [:native :intermediate-results])))
    (testing "adjacent results without a continuation remain a protocol error"
      (let [result (project :claude [claude-init first-result last-result])]
        (is (= :protocol (get-in result [:error :kind])))
        (is (= "Multiple terminal events for one invocation" (get-in result [:error :message])))))
    (testing "the last result decides the status"
      (let [failure {"type" "result" "subtype" "error_max_turns" "is_error" true "result" "Out of turns"}
            result (project :claude [first-result notification failure])]
        (is (= :failed (:status result)))
        (is (= "Out of turns" (get-in result [:error :message])))))
    (testing "earlier results must still have valid accounting"
      (let [result (project :claude [(assoc first-result "total_cost_usd" -1) notification last-result])]
        (is (= :protocol (get-in result [:error :kind])))))
    (testing "without a continuation no intermediate results are reported"
      (is (not (contains? (:native (project :claude [claude-init last-result])) :intermediate-results))))
    (testing "a segment without usage makes usage unknown rather than undercounted"
      (is (nil? (:usage (project :claude [claude-init first-result notification (dissoc last-result "usage")])))))
    (testing "structured output comes from the last result"
      (let [result (project :claude [claude-init (assoc first-result "structured_output" {"x" 1}) notification
                                     (assoc last-result "structured_output" {"x" 2})]
                            {:request {:provider :claude :output-schema {"type" "object"}}})]
        (is (= {"x" 2} (:data result)) (pr-str (:error result)))))
    (testing "an intermediate error followed by a successful last result completes"
      (let [failed-first (assoc first-result "subtype" "error_during_execution" "is_error" true)]
        (is (= :completed (:status (project :claude [claude-init failed-first notification last-result]))))))
    (testing "a root event after the final result does not change the outcome"
      (let [result (project :claude [claude-init first-result notification last-result notification])]
        (is (= :completed (:status result)))
        (is (= "The final answer" (:text result)))))))

(deftest unknown-events-remain-observable-without-history
  (let [unknown {"type" "future.event" "payload" {"custom" [1 nil]}}
        accumulated (collect :codex [codex-init unknown codex-success])
        result (evidence/project :codex accumulated
                                 {:request {} :exit-code 0 :last-message "answer"})]
    (is (= :completed (:status result)))
    (is (= {:type :unknown :data {:native-type "future.event"} :native unknown}
           (evidence/event :codex unknown)))
    (is (= 3 (:event-count accumulated)))
    (is (not (contains? accumulated :events)))
    (is (not (contains? (:native result) :events)))))

(deftest observed-session-is-never-invented-or-crossed
  (is (nil? (:session (project :claude [claude-success]
                              {:request {:session {:provider :claude :id "requested-only"}}}))))
  (doseq [events [[codex-init (assoc codex-init "thread_id" "different") codex-success]
                  [{"type" "thread.started"} codex-success]
                  [(assoc codex-init "thread_id" 123) codex-success]]]
    (is (= :protocol (get-in (project :codex events {:last-message "final"}) [:error :kind])))))

(def codex-requested-id "a1bcdef0-1234-4567-89ab-cdef01234567")
(def codex-other-id "b2cdef01-2345-4678-9abc-def012345678")

(deftest codex-fork-preserves-a-distinct-observed-child
  (let [child (.toUpperCase codex-other-id)
        result (project :codex [(assoc codex-init "thread_id" child) codex-success]
                        {:request {:provider-options {:fork-from codex-requested-id}
                                   :output-schema {"type" "null"}} :last-message "null"})]
    (is (= :completed (:status result)))
    (is (= {:provider :codex :id child} (:session result)))
    (is (nil? (:error result)))
    (is (contains? result :data))
    (is (nil? (:data result)))
    (is (= codex-success (get-in result [:native :terminal])))
    (is (not (contains? (:native result) :session-error)))))

(deftest codex-fork-invalid-identity-retains-output-and-failure-precedence
  (doseq [[observed reason] [[nil :missing-session] ["named-child" :invalid-fork-session]
                            [codex-requested-id :fork-source-reused]
                            [(.toUpperCase codex-requested-id) :fork-source-reused]]
          exit-code [0 7]]
    (let [events (cond-> [] observed (conj (assoc codex-init "thread_id" observed))
                           true (conj codex-success))
          result (project :codex events {:request {:provider-options {:fork-from codex-requested-id}}
                                        :last-message "final" :exit-code exit-code})]
      (is (= :failed (:status result)))
      (is (= (if (zero? exit-code) :protocol :provider) (get-in result [:error :kind])))
      (is (= reason (get-in result [:native :session-error :reason])))
      (is (= codex-requested-id (get-in result [:native :session-error :source-session-id])))
      (is (= observed (get-in result [:session :id])))
      (is (= "final" (:text result)))
      (is (= codex-success (get-in result [:native :terminal]))))))

(deftest codex-continuation-matches-observed-uuid-case-insensitively
  (doseq [expected [codex-requested-id (.toUpperCase codex-requested-id)]
          observed [codex-requested-id (.toUpperCase codex-requested-id)]]
    (let [result (project :codex [(assoc codex-init "thread_id" observed) codex-success]
                          {:request {:session {:provider :codex :id expected}}
                           :last-message "final"})]
      (is (= :completed (:status result)))
      (is (nil? (:error result)))
      (is (not (contains? (:native result) :session-error)))
      (is (= {:provider :codex :id observed} (:session result)))
      (is (= "final" (:text result))))))

(deftest codex-continuation-mismatch-preserves-observed-results
  (let [result (project :codex [(assoc codex-init "thread_id" codex-other-id)
                                codex-narration codex-success]
                        {:request {:session {:provider :codex :id codex-requested-id}
                                   :output-schema {"type" "null"}}
                         :last-message "null" :stderr "diagnostic"})
        identity-error (get-in result [:native :session-error])]
    (is (= :failed (:status result)))
    (is (= :protocol (get-in result [:error :kind])))
    (is (= :session-mismatch (get-in result [:error :reason])))
    (is (= codex-requested-id (:expected-session-id identity-error)))
    (is (= codex-other-id (:observed-session-id identity-error)))
    (is (= identity-error (dissoc (:error result) :provider-exit-code)))
    (is (= {:provider :codex :id codex-other-id} (:session result)))
    (is (= codex-success (get-in result [:native :terminal])))
    (is (= "Checking now" (get-in result [:native :partial-text])))
    (is (= "diagnostic" (get-in result [:native :stderr])))
    (is (= "null" (:text result) (get-in result [:native :last-message])))
    (is (contains? result :data))
    (is (nil? (:data result)))))

(deftest codex-continuation-needs-an-observed-thread-start
  (doseq [events [[codex-success]
                  [codex-narration (assoc codex-success "thread_id" codex-requested-id)]]]
    (let [result (project :codex events
                          {:request {:session {:provider :codex :id codex-requested-id}}
                           :last-message "final"})
          identity-error (get-in result [:native :session-error])]
      (is (= :failed (:status result)))
      (is (= :protocol (get-in result [:error :kind])))
      (is (= :missing-session (get-in result [:error :reason])))
      (is (= codex-requested-id (:expected-session-id identity-error)))
      (is (not (contains? identity-error :observed-session-id)))
      (is (nil? (:session result)))
      (is (= "final" (:text result)))
      (is (= (last events) (get-in result [:native :terminal])))))
  (let [result (project :codex [{"type" "thread.started"} codex-success]
                        {:request {:session {:provider :codex :id codex-requested-id}}
                         :last-message "final"})]
    (is (= :protocol (get-in result [:error :kind])))
    (is (= "Invalid native session identifier" (get-in result [:error :message])))
    (is (= :missing-session (get-in result [:native :session-error :reason])))))

(deftest codex-continuation-identity-does-not-replace-existing-failure
  (doseq [[events exit-code expected-kind expected-message]
          [[[codex-success] 9 :provider "Provider exited unsuccessfully"]
           [[{"type" "turn.failed" "error" {"message" "Native failure"}}]
            0 :provider "Native failure"]
           [[{"type" "error" "message" "Standalone native failure"}
             {"type" "turn.failed" "error" {"message" "Standalone native failure"}}]
            0 :provider "Standalone native failure"]
           [[codex-success] nil :transport "Provider exit status is unavailable"]]]
    (let [result (project :codex (into [(assoc codex-init "thread_id" codex-other-id)] events)
                          {:request {:session {:provider :codex :id codex-requested-id}}
                           :exit-code exit-code :last-message "final"})]
      (is (= :failed (:status result)))
      (is (= expected-kind (get-in result [:error :kind])))
      (is (= expected-message (get-in result [:error :message])))
      (is (= :session-mismatch (get-in result [:native :session-error :reason])))
      (is (= codex-requested-id (get-in result [:native :session-error :expected-session-id])))
      (is (= codex-other-id (get-in result [:native :session-error :observed-session-id])))
      (is (= codex-other-id (get-in result [:session :id])))
      (is (= "final" (:text result))))))

(deftest continuation-identity-check-does-not-change-fresh-or-claude-runs
  (doseq [events [[codex-success] [codex-init codex-success]]]
    (let [result (project :codex events {:last-message "final"})]
      (is (= :completed (:status result)))
      (is (nil? (:error result)))
      (is (not (contains? (:native result) :session-error)))))
  (let [result (project :claude [claude-init claude-success]
                        {:request {:session {:provider :claude :id "different-requested-id"}}})]
    (is (= :completed (:status result)))
    (is (= "claude-session" (get-in result [:session :id])))
    (is (not (contains? (:native result) :session-error)))))

(deftest reported-accounting-is-preserved-without-invented-totals
  (let [raw {"input_tokens" 3 "output_tokens" 4 "cached_input_tokens" 2 "future_count" 99}
        result (project :codex [(assoc codex-success "usage" raw)] {:last-message "answer"})]
    (is (= {:input-tokens 3 :output-tokens 4 :cached-input-tokens 2} (:usage result)))
    (is (= raw (get-in result [:native :usage])))
    (is (nil? (:cost-usd result)))
    (is (not (contains? (:usage result) :total-tokens))))
  (let [result (project :claude [(assoc claude-success "total_cost_usd" 0.012
                                      "usage" {"input_tokens" 5 "output_tokens" 6
                                                "cache_creation_input_tokens" 2})])]
    (is (== 0.012M (:cost-usd result)))
    (is (= {:input-tokens 5 :output-tokens 6 :cache-creation-input-tokens 2} (:usage result))))
  (doseq [bad-usage ["wrong" {"input_tokens" -1} {"output_tokens" "5"}]]
    (is (= :protocol (get-in (project :claude [(assoc claude-success "usage" bad-usage)]) [:error :kind])))))

(deftest claude-structured-object-null-and-absence-are-distinct
  (doseq [data [{"revision" "abc" "findings" []} nil]]
    (let [result (project :claude [(assoc claude-success "structured_output" data)]
                          {:request {:provider :claude :output-schema {"type" "object"}}})]
      (is (= :completed (:status result)))
      (is (= :not-performed (:schema-validation result)))
      (is (contains? result :data))
      (is (= data (:data result)))
      (is (= result (edn/read-string (pr-str result))))))
  (let [result (project :claude [claude-success] {:request {:provider :claude :output-schema {"type" "object"}}})]
    (is (= :failed (:status result)))
    (is (= :decode (get-in result [:error :kind])))
    (is (not (contains? result :data)))
    (is (= "The final answer" (:text result))))
  (let [result (project :claude [(assoc (dissoc claude-success "result") "structured_output" nil)])]
    (is (= :completed (:status result)))
    (is (= "" (:text result)))
    (is (contains? result :data))))

(deftest codex-json-decoding-does-not-claim-schema-validation
  (doseq [[candidate data] [["{\"revision\":\"abc\",\"findings\":[]}" {"revision" "abc" "findings" []}]
                            ["null" nil]
                            ["null \n\t" nil]
                            ["false" false]
                            ["[1,2]" [1 2]]]]
    (let [result (project :codex [codex-success]
                          {:request {:output-schema {"type" "object"}} :last-message candidate})]
      (is (= :completed (:status result)))
      (is (= :not-performed (:schema-validation result)))
      (is (= candidate (:text result)))
      (is (contains? result :data))
      (is (= data (:data result)))
      (is (= result (edn/read-string (pr-str result)))))))

(deftest malformed-requested-json-retains-the-invalid-candidate
  (doseq [candidate ["oops" "{\"revision\":" "{} []" "null x" "```json\n{}\n```"]]
    (let [result (project :codex [codex-success]
                          {:request {:output-schema {"type" "object"}} :last-message candidate})]
      (is (= :failed (:status result)))
      (is (= :decode (get-in result [:error :kind])))
      (is (not (contains? result :data)))
      (is (= candidate (:text result)))
      (is (= candidate (get-in result [:native :last-message]))))))

(deftest text-json-without-schema-is-not-implicitly-decoded
  (let [result (project :codex [codex-success] {:last-message "null"})]
    (is (= :completed (:status result)))
    (is (= :not-requested (:schema-validation result)))
    (is (not (contains? result :data)))
    (is (= result (edn/read-string (pr-str result))))))

(deftest progress-evidence-is-bounded
  (let [text (apply str (repeat 10000 "x"))
        native (assoc-in codex-narration ["item" "text"] text)
        accumulated (collect :codex [native])]
    (is (= 8192 (count (:partial-text accumulated))))
    (is (= text (get-in (evidence/event :codex native) [:data :text])))))

(deftest concurrent-evidence-stays-independent
  (let [runs (mapv (fn [i]
                     (future (project :codex [(assoc codex-init "thread_id" (str "thread-" i))
                                             codex-narration codex-success]
                                      {:last-message (str "answer-" i)})))
                   (range 8))]
    (doseq [[i run] (map-indexed vector runs)]
      (is (= (str "thread-" i) (get-in @run [:session :id])))
      (is (= (str "answer-" i) (:text @run))))))

(deftest normalized-events-retain-native-evidence
  (doseq [[provider native expected] [[:claude claude-init :run-state]
                                      [:claude claude-narration :message]
                                      [:claude claude-success :run-state]
                                      [:codex codex-init :run-state]
                                      [:codex codex-narration :message]
                                      [:codex {"type" "item.started" "item" {"type" "command_execution" "id" "cmd1"}} :tool]
                                      [:claude {"type" "assistant" "message" {"content" [{"type" "tool_use" "id" "t1" "name" "Read"}]}} :tool]]]
    (let [event (evidence/event provider native)]
      (is (= expected (:type event)))
      (is (= native (:native event)))
      (is (= event (edn/read-string (pr-str event)))))))

(deftest malformed-control-characters-are-not-json
  (doseq [control [0 1 8 9 10 13 31]
          :let [candidate (str "{\"type\":\"future.event\",\"text\":\"a" (char control) "b\"}")]]
    (is (= :protocol (try (evidence/parse-line :codex candidate) nil
                          (catch clojure.lang.ExceptionInfo e (:kind (ex-data e))))))
    (let [result (project :codex [codex-success]
                          {:request {:output-schema {"type" "object"}} :last-message candidate})]
      (is (= :failed (:status result)))
      (is (= :decode (get-in result [:error :kind])))
      (is (= candidate (get-in result [:native :last-message])))))
  (is (= {"type" "future.event" "text" "a\tb\n"}
         (evidence/parse-line :codex "{\"type\":\"future.event\",\"text\":\"a\\tb\\n\"}"))))

(deftest json-decimals-do-not-overflow-or-lose-precision
  (let [value (evidence/parse-line :codex "{\"type\":\"future.event\",\"large\":1e999,\"exact\":0.123456789012345678901234567890}")]
    (is (= 1E+999M (get value "large")))
    (is (= 0.123456789012345678901234567890M (get value "exact")))
    (is (= value (edn/read-string (pr-str value)))))
  (let [result (project :codex [codex-success]
                        {:request {:output-schema {"type" "number"}} :last-message "1e999"})]
    (is (= :completed (:status result)))
    (is (= 1E+999M (:data result)))
    (is (= result (edn/read-string (pr-str result))))))

(deftest raw-native-error-events-survive-common-projection
  (let [native-error {"type" "error" "message" "Provider rejected the invocation"
                      "details" {"code" "native-code"}}
        result (project :codex [codex-init native-error])]
    (is (= :failed (:status result)))
    (is (= native-error (get-in result [:native :error-event])))
    (is (not (contains? (:native result) :error)))
    (is (= result (edn/read-string (pr-str result))))))

(defn- claude-stream [inner]
  {"type" "stream_event" "session_id" "claude-session"
   "parent_tool_use_id" nil "event" inner})

(defn- claude-child [native]
  (assoc native "parent_tool_use_id" "parent-tool-1" "session_id" "child-session"))

(deftest forwarded-claude-records-cannot-replace-root-evidence
  ;; CLI 2.1.296 help promises forwarded assistant/user records. Child init,
  ;; stream and result records below are defensive synthetic cases, not captures
  ;; or claims that the current CLI emits these additional child record types.
  (let [child-events [(claude-child claude-init)
                      (claude-child claude-narration)
                      (claude-child (claude-stream {"type" "message_start"}))
                      (claude-child (claude-stream {"type" "content_block_delta" "index" 0
                                                   "delta" {"type" "text_delta" "text" "child delta"}}))
                      (claude-child (assoc claude-success "result" "child answer"))
                      (claude-child {"type" "result" "subtype" "error_during_execution"
                                     "is_error" true "result" "child failed"})]
        events (into [claude-init claude-narration] (concat child-events [claude-success]))
        result (project :claude events)]
    (is (= :completed (:status result)))
    (is (= {:provider :claude :id "claude-session"} (:session result)))
    (is (= "The final answer" (:text result)))
    (is (= "Checking now" (get-in result [:native :partial-text])))
    (is (= claude-success (get-in result [:native :terminal])))
    (is (= (count events) (get-in result [:native :event-count])))
    (doseq [native child-events
            :let [normalized (evidence/event :claude native)]]
      (is (= native (:native normalized)))
      (is (= "parent-tool-1" (get-in normalized [:data :parent-tool-use-id])))
      (is (not= :run-state (:type normalized))))
    (is (= result (edn/read-string (pr-str result))))))

(deftest child-evidence-never-stands-in-for-missing-or-failed-root
  (let [child-events [(claude-child claude-init) (claude-child claude-narration)
                      (claude-child claude-success)]
        only-child (project :claude child-events)
        missing-root-terminal (project :claude (into [claude-init claude-narration] child-events))
        failed-root (project :claude
                             (into [claude-init claude-narration]
                                   (concat child-events
                                           [{"type" "result" "subtype" "error_during_execution"
                                             "is_error" true}])))]
    (is (= :failed (:status only-child)))
    (is (nil? (:session only-child)))
    (is (= "" (:text only-child)))
    (is (nil? (get-in only-child [:native :terminal])))
    (is (= :protocol (get-in missing-root-terminal [:error :kind])))
    (is (= "Checking now" (:text missing-root-terminal)))
    (is (= "claude-session" (get-in missing-root-terminal [:session :id])))
    (is (= :provider (get-in failed-root [:error :kind])))
    (is (= "Checking now" (:text failed-root)))
    (is (= "claude-session" (get-in failed-root [:session :id])))))

(deftest root-partial-messages-reset-at-message-boundaries
  (let [begin (claude-stream {"type" "message_start" "message" {"id" "message-2"}})
        delta-a (claude-stream {"type" "content_block_delta" "index" 0
                               "delta" {"type" "text_delta" "text" "New "}})
        delta-b (claude-stream {"type" "content_block_delta" "index" 0
                               "delta" {"type" "text_delta" "text" "answer"}})
        thinking (claude-stream {"type" "content_block_delta" "index" 1
                                "delta" {"type" "thinking_delta" "thinking" "private progress"}})
        tool-input (claude-stream {"type" "content_block_delta" "index" 2
                                  "delta" {"type" "input_json_delta" "partial_json" "{\"path\":"}})
        events [claude-init claude-narration begin delta-a
                (claude-child begin) (claude-child delta-a) thinking tool-input delta-b]
        accumulated (collect :claude events)
        failed (evidence/project :claude accumulated {:request {} :exit-code 0})
        completed (project :claude (conj events claude-success))]
    (is (= "" (:partial-text (collect :claude [claude-init claude-narration begin]))))
    (is (= "New answer" (:partial-text accumulated)))
    (is (= "New answer" (:text failed)))
    (is (= "claude-session" (get-in failed [:session :id])))
    (is (= :failed (:status failed)))
    (is (= :completed (:status completed)))
    (is (= "The final answer" (:text completed)))
    (doseq [native [thinking tool-input]]
      (is (= :unknown (:type (evidence/event :claude native))))
      (is (= native (:native (evidence/event :claude native)))))))

(deftest hook-suggestions-and-unknown-records-remain-visible
  (let [unknowns [{"type" "system" "subtype" "hook_started" "hook_id" "hook-1"}
                  {"type" "system" "subtype" "hook_response" "hook_id" "hook-1" "output" "hook output"}
                  {"type" "prompt_suggestion" "suggestion" "Next step?"}
                  {"type" "future.event" "session_id" "claude-session" "arbitrary" {"key" nil}}]
        result (project :claude (into [claude-init claude-narration claude-success] unknowns))]
    (is (= :completed (:status result)))
    (is (= "The final answer" (:text result)))
    (doseq [native unknowns]
      (is (= :unknown (:type (evidence/event :claude native))))
      (is (= native (:native (evidence/event :claude native)))))
    (is (not (contains? (:native result) :events)))))

(defn- retained [provider n events]
  (-> (reduce #(evidence/observe provider %1 (evidence/parse-line provider (json/write-str %2)))
              (evidence/initial {:retain-events n}) events)
      (#(evidence/project provider % {:request {:provider provider} :exit-code 0 :stderr ""
                                       :last-message "The final answer"}))
      :native))

(def codex-spawn {"type" "item.completed"
                  "item" {"id" "i2" "type" "collab_tool_call" "tool" "spawn_agent"
                          "status" "completed" "prompt" "probe"}})
(def codex-command {"type" "item.completed"
                    "item" {"id" "i3" "type" "command_execution" "command" "ls"
                            "aggregated_output" "a\nb" "exit_code" 0 "status" "completed"}})
(def claude-tool-use {"type" "assistant" "session_id" "claude-session"
                      "message" {"content" [{"type" "tool_use" "id" "t1" "name" "Task"
                                             "input" {"subagent_type" "probe"}}]}})
(def claude-subagent {"type" "assistant" "parent_tool_use_id" "t1"
                   "message" {"content" [{"type" "text" "text" "child work"}]}})
(def claude-tool-result {"type" "user" "session_id" "claude-session"
                         "message" {"content" [{"type" "tool_result" "tool_use_id" "t1"
                                                "content" "done"}]}})

(deftest retained-events-are-absent-unless-requested
  (doseq [[provider events] [[:claude [claude-init claude-tool-use claude-success]]
                             [:codex [codex-init codex-spawn codex-success]]]]
    (let [native (:native (project provider events {:last-message "The final answer"}))]
      (is (not (contains? native :events)))
      (is (not (contains? native :event-retention))))
    (is (= {} (evidence/initial {})))))

(deftest codex-retains-completed-items-and-errors
  (let [error-event {"type" "error" "message" "transient"}
        native (retained :codex 10 [codex-init
                                    {"type" "turn.started"}
                                    {"type" "item.started" "item" {"id" "i2" "type" "collab_tool_call"}}
                                    codex-narration codex-spawn codex-command error-event
                                    codex-success])]
    (is (= [codex-narration codex-spawn codex-command error-event] (:events native)))
    (is (= {:limit 10 :retained 4 :dropped 0 :truncated 0 :string-limit 4096}
           (:event-retention native)))
    (is (= 8 (:event-count native)))
    (is (= native (edn/read-string (pr-str native))))))

(deftest claude-retains-assistant-and-user-records-including-children
  (let [native (retained :claude 10 [claude-init claude-tool-use claude-subagent
                                     claude-tool-result claude-narration claude-success])]
    (is (= [claude-tool-use claude-subagent claude-tool-result claude-narration] (:events native)))
    (is (= 4 (get-in native [:event-retention :retained])))))

(deftest retention-keeps-the-first-events-and-counts-the-rest
  (let [items (for [i (range 5)]
                {"type" "item.completed" "item" {"id" (str "i" i) "type" "reasoning" "text" "r"}})
        native (retained :codex 2 (concat [codex-init] items [codex-success]))]
    (is (= (take 2 items) (:events native)))
    (is (= {:limit 2 :retained 2 :dropped 3 :truncated 0 :string-limit 4096}
           (:event-retention native)))))

(deftest retained-strings-are-bounded-without-splitting-surrogates
  (let [limit evidence/retained-string-limit
        long (apply str (repeat (+ limit 10) "x"))
        ;; A crab is two UTF-16 units; one starting at limit-1 must not be split.
        crab (str (apply str (repeat (dec limit) "y")) "\uD83E\uDD80" "tail")
        native (retained :codex 5 [codex-init
                                   {"type" "item.completed"
                                    "item" {"id" "big" "type" "command_execution"
                                            "aggregated_output" long "command" crab}}
                                   codex-narration codex-success])
        item (get-in native [:events 0 "item"])]
    (is (= limit (count (get item "aggregated_output"))))
    (is (= (dec limit) (count (get item "command"))))
    (is (not (Character/isHighSurrogate (last (get item "command")))))
    (is (= codex-narration (get-in native [:events 1])))
    (is (= 1 (get-in native [:event-retention :truncated])))))

(deftest retention-survives-provider-failure
  (let [native (retained :codex 5 [codex-init codex-spawn
                                   {"type" "turn.failed" "error" {"message" "boom"}}])]
    (is (= [codex-spawn] (:events native)))))

(deftest context-is-the-conversations-size-at-the-end-of-the-turn
  (let [assistant (fn [u] {"type" "assistant" "session_id" "claude-session"
                           "message" {"role" "assistant" "content" [{"type" "text" "text" "x"}] "usage" u}})
        full {"input_tokens" 3 "cache_read_input_tokens" 9000 "cache_creation_input_tokens" 500 "output_tokens" 40}]
    (testing "Claude: the last root assistant message's usage"
      (is (= {:tokens 9543}
             (:context-size (project :claude [claude-init (assistant {"input_tokens" 1 "output_tokens" 1}) (assistant full)
                                         claude-success]))))
      (is (= {:tokens 7} (:context-size (project :claude [claude-init (assistant {"input_tokens" 5 "output_tokens" 2})
                                                     claude-success])))
          "missing cache counts are zero"))
    (testing "unknown without a usable assistant usage"
      (is (nil? (:context-size (project :claude [claude-init claude-success]))))
      (is (nil? (:context-size (project :claude [claude-init (assistant {"output_tokens" 2}) claude-success]))))
      (is (nil? (:context-size (project :claude [claude-init (assistant (assoc full "output_tokens" -1)) claude-success])))))
    (testing "Codex: the rollout's, not the turn's summed usage"
      (is (= {:tokens 12 :window 100}
             (:context-size (project :codex [codex-init codex-success] {:last-message "final" :rollout-context {:tokens 12 :window 100}}))))
      (is (nil? (:context-size (project :codex [codex-init codex-success] {:last-message "final"})))))))

(deftest codex-rollout-context-is-the-last-token-count-of-the-turn
  (with-directory
    (fn [home]
      (let [now (System/currentTimeMillis)
            at (fn [ms] (str (java.time.Instant/ofEpochMilli ms)))
            tc (fn [ms last window] {"timestamp" (at ms) "type" "event_msg"
                                     "payload" {"type" "token_count"
                                                "info" (when last {"total_token_usage" {"input_tokens" 999999 "total_tokens" 999999}
                                                                   "last_token_usage" last
                                                                   "model_context_window" window})}})
            write! (fn [file & records]
                     (io/make-parents file)
                     (spit file (str/join (for [r records] (str (json/write-str r) "\n")))))
            id "c5bcce9c-3562-4d6f-b665-447d9b410333"
            rollout (io/file (session-dir home now) (str "rollout-2026-10-29T13-00-00-" id ".jsonl"))]
        (testing "the last token_count with usage, by total_tokens"
          (write! rollout (tc now {"input_tokens" 100 "output_tokens" 5 "total_tokens" 105} 475000)
                  (tc now {"input_tokens" 200 "output_tokens" 7 "total_tokens" 207} 475000)
                  (tc now nil nil))
          (is (= {:tokens 207 :window 475000} (codex-rollout/context (str home) id (- now 500)))))
        (testing "input plus output without total_tokens, and no window when absent"
          (write! rollout (tc now {"input_tokens" 200 "output_tokens" 7} nil))
          (is (= {:tokens 207} (codex-rollout/context (str home) id (- now 500)))))
        (testing "nothing from before the turn or without a rollout"
          (write! rollout (tc (- now 60000) {"input_tokens" 1 "output_tokens" 1 "total_tokens" 2} 10))
          (is (nil? (codex-rollout/context (str home) id (- now 500))))
          (is (nil? (codex-rollout/context (str home) "a1bcdef0-1234-4567-89ab-cdef01234567" now))))))))
