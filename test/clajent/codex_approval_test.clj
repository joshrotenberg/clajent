(ns clajent.codex-approval-test
  (:require [clojure.test :refer [deftest is]]
            [clojure.data.json :as json]
            [clajent.codex-connection-test :as peer]
            [clajent.codex-turn-test :as turns]
            [clajent.process-test :as fixture]
            [clajent.internal.codex-connection :as connection]
            [clajent.internal.codex-turn :as turn]
            [clajent.internal.codex-approval :as approval]
            [clajent.internal.owned-stdio :as stdio]))

(defn start! [conn cwd]
  (let [ref (turns/create! conn cwd) op (turn/start! conn ref "fixture turn")]
    (is (= :started (:status (deref (:started op) 2000 ::stuck))))
    op))
(defn wait-approvals! [op n]
  (loop [i 0]
    (when (< (get-in (turn/snapshot op) [:approvals :observed-count]) n)
      (when (> i 400) (throw (ex-info "Approval gate not reached" (turn/snapshot op))))
      (Thread/sleep 5) (recur (inc i)))))
(defn finish! [conn]
  (is (= :ok (:status (deref (:reply (connection/request! conn "fixture/complete" {})) 2000 ::stuck)))))
(defn replies [cwd] (filterv #(not (contains? % "method")) (peer/seen cwd)))

(deftest simple-native-decisions-are-typed-and-no-policy-object-escape
  (doseq [decision ["accept" "acceptForSession" "decline" "cancel"]]
    (is (= {"decision" decision} (approval/params decision))))
  (doseq [decision [:accept "reject" "" nil {} {"acceptWithExecpolicyAmendment" {"execpolicy_amendment" ["python"]}}]]
    (is (= :decision (:reason (turns/cause #(approval/params decision)))))))

(deftest exact-numeric-and-string-ids-stay-distinct-from-client-rpc-and-item-ids
  (peer/with-peer [conn cwd {"turn_cases" [{"mode" "controlled" "approvals" [{"id" 0} {"id" "0"} {"id" 3} {"id" "3" "params" {"kind" "writeStdin"}}]}]}]
    (let [op (start! conn cwd)]
      (wait-approvals! op 4)
      (is (empty? (replies cwd)))
      (let [pending (connection/request! conn "pending" {})]
        (is (= 3 (:id pending)))
        (doseq [[rid decision] [[0 "accept"] ["0" "acceptForSession"] [3 "decline"] ["3" "cancel"]]]
          (let [reply (turn/respond-command-approval! conn op rid decision)]
            (is (= :written (:status (deref (:result reply) 2000 ::stuck))))
            (is (= {"id" rid "result" {"decision" decision}} (:native reply)))
            (is (= "turn-1" (:turn-id reply)))))
        (fixture/wait-file! cwd "approval-response-4")
        (is (= [0 "0" 3 "3"] (mapv #(get % "id") (replies cwd))))
        (is (= ::waiting (deref (:reply pending) 20 ::waiting)))
        (is (= ::waiting (deref (:result op) 20 ::waiting)))
        (is (= 4 (get-in (turn/snapshot op) [:approvals :admitted-count])))
        (is (= :approval-not-pending (:reason (turns/cause #(turn/respond-command-approval! conn op "callback-id" "decline")))))
        (is (= :approval-not-pending (:reason (turns/cause #(turn/respond-command-approval! conn op 0 "decline")))))
        (is (= :request-id (:reason (turns/cause #(turn/respond-command-approval! conn op 3.0 "decline")))))
        (finish! conn)
        (is (= :completed (:status (deref (:result op) 2000 ::stuck))))
        (is (true? (get-in (turn/snapshot op) [:approvals :closed?])))
        (is (= 0 (get-in (turn/snapshot op) [:approvals :pending-count])))))))

(deftest foreign-thread-and-turn-cannot-be-approved-by-this-api
  (peer/with-peer [conn cwd {"turn_cases" [{"mode" "controlled" "approvals" [{"id" "owned"}
      {"id" "foreign-thread" "params" {"threadId" "019b1e96-6935-7a02-a61e-325504b0b833"}}
      {"id" "foreign-turn" "params" {"turnId" "wrong-turn"}}]}]}]
    (let [op (start! conn cwd)]
      (wait-approvals! op 1)
      (doseq [rid ["foreign-thread" "foreign-turn" "unknown"]]
        (is (= :approval-not-pending (:reason (turns/cause #(turn/respond-command-approval! conn op rid "decline"))))))
      (is (= :decision (:reason (turns/cause #(turn/respond-command-approval! conn op "owned" :decline)))))
      (is (= 1 (get-in (turn/snapshot op) [:approvals :pending-count])))
      (peer/with-peer [other other-cwd {}]
        (is (= :wrong-connection (:reason (turns/cause #(turn/respond-command-approval! other op "owned" "decline"))))))
      (is (empty? (replies cwd)))
      (finish! conn)
      (is (= :completed (:status (deref (:result op) 2000 ::stuck))))
      (is (= :turn-not-active (:reason (turns/cause #(turn/respond-command-approval! conn op "owned" "decline")))))
      (let [next-op (turn/start! conn (:thread op) "next")]
        (is (= :started (:status (deref (:started next-op) 2000 ::stuck))))
        (is (= :turn-not-active (:reason (turns/cause #(turn/respond-command-approval! conn op "owned" "decline")))))
        (finish! conn)
        (is (= :completed (:status (deref (:result next-op) 2000 ::stuck))))))))

(deftest duplicate-changed-and-malformed-approval-requests-have-explicit-outcomes
  (peer/with-peer [conn cwd {"turn_cases" [{"mode" "controlled" "approvals" [{"id" "same"} {"id" "same"}]}]}]
    (let [op (start! conn cwd)]
      (wait-approvals! op 1)
      (let [reply (turn/respond-command-approval! conn op "same" "decline")]
        (is (= :written (:status (deref (:result reply) 2000 ::stuck)))))
      (fixture/wait-file! cwd "approval-response-1")
      (is (= :approval-not-pending (:reason (turns/cause #(turn/respond-command-approval! conn op "same" "decline")))))
      (finish! conn)
      (is (= :completed (:status (deref (:result op) 2000 ::stuck))))
      (is (= 1 (get-in (turn/snapshot op) [:approvals :observed-count])))
      (is (= 1 (count (replies cwd))))))
  (doseq [[requests reason] [[[ {"id" "same"} {"id" "same" "params" {"approvalId" "changed"}}] :approval-id-reused]
                            [[{"omit_item" true}] :invalid-command-approval]
                            [[{"params" {"startedAtMs" 1.5}}] :invalid-command-approval]]]
    (peer/with-peer [conn cwd {"turn_cases" [{"mode" "controlled" "approvals" requests}]}]
      (let [op (start! conn cwd) result (deref (:result op) 3000 ::stuck)]
        (is (= :failed (:status result)))
        (is (= reason (get-in result [:error :reason])))
        (is (= :closed (:phase (deref (:done conn) 4000 ::stuck))))
        (is (empty? (replies cwd)))))))

(deftest terminal-and-close-during-response-encoding-expire-without-resurrection
  (doseq [stop [:terminal :close]]
    (peer/with-peer [conn cwd {"turn_cases" [{"mode" "controlled" "approvals" [{"id" "owned"}]}]}]
      (let [op (start! conn cwd) entered (promise) release (promise) original json/write-str]
        (wait-approvals! op 1)
        (with-redefs [json/write-str (fn [value & args]
                                      (when (and (not (contains? value "method")) (contains? value "result"))
                                        (deliver entered true) @release)
                                      (apply original value args))]
          (let [task (future (turns/cause #(turn/respond-command-approval! conn op "owned" "accept")))]
            (try
              (is (= true (deref entered 1000 ::stuck)))
              (is (= 1 (get-in (turn/snapshot op) [:approvals :encoding-count])))
              (is (= :approval-not-pending (:reason (turns/cause #(turn/respond-command-approval! conn op "owned" "decline")))))
              (if (= stop :terminal) (finish! conn)
                  (is (= true (deref (future (connection/close! conn)) 500 ::stuck))))
              (is (= (if (= stop :terminal) :completed :closed) (:status (deref (:result op) 2000 ::stuck))))
              (deliver release true)
              (is (= (if (= stop :terminal) :turn-not-active :local-close) (:reason (deref task 2000 ::stuck))))
              (is (= 0 (get-in (turn/snapshot op) [:approvals :admitted-count])))
              (is (= 0 (get-in (turn/snapshot op) [:approvals :pending-count])))
              (is (empty? (replies cwd)))
              (finally (deliver release true)))))))))

(deftest capacity-is-bounded-while-side-messages-drain-and-eof-is-transport-closure
  (peer/with-peer [conn cwd {"turn_cases" [{"mode" "controlled" "approvals" (vec (repeat 70 {}))}]}]
    (let [op (start! conn cwd) deadline (+ (System/nanoTime) 4000000000)]
      (loop []
        (when-not (realized? (:result op))
          (when (> (System/nanoTime) deadline) (throw (ex-info "Approval limit gate not reached" {})))
          (turn/next-message! op 10) (recur)))
      (is (= :approval-overflow (get-in @(:result op) [:error :reason])))
      (is (= 64 (get-in (turn/snapshot op) [:approvals :observed-count])))
      (is (= :closed (:phase (deref (:done conn) 4000 ::stuck))))
      (is (empty? (replies cwd)))))
  (peer/with-peer [conn cwd {"approval_eof" true "turn_cases" [{"mode" "controlled" "approvals" [{"id" -7}]}]}]
    (let [op (start! conn cwd)]
      (wait-approvals! op 1)
      (let [reply (turn/respond-command-approval! conn op -7 "decline")]
        (is (#{:written :closed} (:status (deref (:result reply) 2000 ::stuck))))
        (is (= :closed (:status (deref (:result op) 2000 ::stuck))))
        (is (= :eof (get-in @(:result op) [:error :reason])))
        (is (= :closed (:phase (deref (:done conn) 4000 ::stuck))))
        (is (true? (get-in (turn/snapshot op) [:approvals :closed?])))))))

(deftest rejected-full-write-queue-restores-the-request-with-zero-admission
  (peer/with-peer [conn cwd {"turn_cases" [{"mode" "controlled" "approvals" [{"id" "owned"}]}]}]
    (let [op (start! conn cwd)]
      (wait-approvals! op 1)
      (connection/request! conn "pause-reading" {})
      (fixture/wait-file! cwd "paused")
      (stdio/send! conn {"method" "echo" "params" (apply str (repeat 1000000 "x"))} nil)
      (peer/wait-state! conn #(= 1 (:attempted-write-count %)))
      (dotimes [_ 64] (connection/notify! conn "queued-note" {}))
      (is (= :write-overflow (:reason (turns/cause #(turn/respond-command-approval! conn op "owned" "accept")))))
      (is (= 1 (get-in (turn/snapshot op) [:approvals :pending-count])))
      (is (= 0 (get-in (turn/snapshot op) [:approvals :admitted-count])))
      (is (empty? (replies cwd)))
      (connection/close! conn)
      (is (= :closed (:status (deref (:result op) 2000 ::stuck)))))))

(defn- emit! [conn frames]
  (is (= :ok (:status (deref (:reply (connection/request! conn "fixture/emit" {"frames" frames})) 2000 ::stuck)))))
(defn- sync! [conn]
  ;; fixture/emit answers before it writes the frames, so an answer clajent sends
  ;; on reading one of them can reach the fixture after the first echo. The
  ;; second echo is written after that answer was queued, so it follows it.
  (dotimes [_ 2]
    (is (= :ok (:status (deref (:reply (connection/request! conn "echo" {})) 2000 ::stuck))))))
(defn- decline-reply [id method]
  {"id" id "error" {"code" -32601 "message" (str "Unsupported Codex server request: " method)}})
(defn- next-frame-with-id [op id]
  (loop [n 0]
    (when (> n 400) (throw (ex-info "Frame not observed" {:id id})))
    (let [frame (turn/next-message! op 10)]
      (if (= id (:id frame)) frame (recur (inc n))))))

(deftest request-after-terminal-is-declined-once-without-an-active-turn
  (peer/with-peer [conn cwd {"turn_cases" [{"mode" "controlled"}]}]
    (let [op (start! conn cwd)]
      (finish! conn)
      (is (= :completed (:status (deref (:result op) 2000 ::stuck))))
      (emit! conn [{"id" "late" "method" "future/request" "params" {}}])
      (sync! conn)
      (is (= [(decline-reply "late" "future/request")] (replies cwd)))
      ;; A duplicate of an answered request is not answered again.
      (emit! conn [{"id" "late" "method" "future/request" "params" {}}])
      (sync! conn)
      (is (= 1 (count (replies cwd)))))))

(deftest duplicate-unsupported-request-is-declined-once
  (peer/with-peer [conn cwd {"turn_cases" [{"mode" "controlled" "approvals" (vec (repeat 2 {"id" "dup" "method" "future/request"}))}]}]
    (let [op (start! conn cwd)]
      (next-frame-with-id op "dup")
      (sync! conn)
      (finish! conn)
      (is (= :completed (:status (deref (:result op) 2000 ::stuck))))
      (is (= [(decline-reply "dup" "future/request")] (replies cwd))))))

(deftest failed-default-decline-is-reported-and-the-turn-continues
  (peer/with-peer [conn cwd {"turn_cases" [{"mode" "controlled" "approvals" [{"id" "x" "method" "future/request"}]}]}]
    (let [original stdio/send!]
      (with-redefs [stdio/send! (fn [c native & args]
                                  (if (contains? native "error")
                                    (throw (ex-info "JSON-line write queue is full"
                                                    {:kind :capacity :transport :codex-app-server :reason :write-overflow}))
                                    (apply original c native args)))]
        (let [op (start! conn cwd) frame (next-frame-with-id op "x")]
          (is (= :write-overflow (get-in frame [:response-error :reason])))
          (is (= 0 (get-in (turn/snapshot op) [:approvals :pending-count])))
          (finish! conn)
          (is (= :completed (:status (deref (:result op) 2000 ::stuck))))
          (is (empty? (replies cwd))))))))

(deftest foreign-thread-unsupported-request-is-not-declined-by-the-turn
  (peer/with-peer [conn cwd {"turn_cases" [{"mode" "controlled" "approvals"
      [{"id" "foreign" "method" "future/request" "params" {"threadId" "019b1e96-6935-7a02-a61e-325504b0b833"}}]}]}]
    (let [op (start! conn cwd) frame (next-frame-with-id op "foreign")]
      (is (nil? (:response frame)))
      (sync! conn)
      (is (empty? (replies cwd)))
      (finish! conn)
      (is (= :completed (:status (deref (:result op) 2000 ::stuck))))
      ;; Settlement leaves it to the connection-level handler, exactly once.
      (sync! conn)
      (is (= [(decline-reply "foreign" "future/request")] (replies cwd))))))

(deftest unsupported-burst-does-not-count-against-the-typed-cap
  (peer/with-peer [conn cwd {"turn_cases" [{"mode" "controlled" "approvals"
      (mapv (fn [n] {"id" n "method" "future/request"}) (range 70))}]}]
    (let [op (start! conn cwd) deadline (+ (System/nanoTime) 4000000000)
          ;; The fixture also echoes each reply back as a side notification: keep draining.
          drain (future (loop [] (when-not (realized? (:result op)) (turn/next-message! op 10) (recur))))]
      (loop []
        (when (< (count (replies cwd)) 70)
          (when (> (System/nanoTime) deadline) (throw (ex-info "Burst not answered" {:replies (count (replies cwd))})))
          (Thread/sleep 5) (recur)))
      (finish! conn)
      (is (= :completed (:status (deref (:result op) 2000 ::stuck))))
      (is (nil? (deref drain 2000 ::stuck)))
      (is (= 70 (count (replies cwd))))
      (is (every? #(= -32601 (get-in % ["error" "code"])) (replies cwd)))
      (is (= 0 (get-in (turn/snapshot op) [:approvals :observed-count]))))))

(deftest ledger-claim-is-a-single-compare-and-set
  (let [conn {:ledger (approval/ledger) :consumer (atom {:owner nil})}
        record! @#'approval/record! claim! @#'approval/claim!
        frame {:type :request :id "a" :method "future/request" :params {}}]
    (is (true? (record! conn frame)))
    (is (false? (record! conn frame)))
    (let [wins (->> (range 8) (mapv (fn [n] (future (claim! conn "a" :default n)))) (mapv deref) (filter true?))]
      (is (= 1 (count wins)))
      (is (= :claimed (get-in @(:ledger conn) [:entries "a" :state])))
      (is (not (claim! conn "a" :manual nil))))))

(deftest ledger-keeps-every-answered-id-so-a-replay-is-never-answered-again
  (let [conn {:ledger (approval/ledger) :consumer (atom {:owner nil})}
        record! @#'approval/record! mark-sent! @#'approval/mark-sent!
        claim! @#'approval/claim!]
    (doseq [n (range 1100)]
      (record! conn {:type :request :id n :method "m" :params {:big n}})
      (mark-sent! conn n))
    (is (= 1100 (count (:entries @(:ledger conn)))))
    (is (= {:state :sent :seq 0 :method "m"} (get-in @(:ledger conn) [:entries 0])))
    (is (false? (record! conn {:type :request :id 0 :method "m" :params {}})))
    (is (not (claim! conn 0 :default nil)))))

(deftest unknown-approval-kinds-cannot-be-answered-by-typed-decision
  (peer/with-peer [conn cwd {"turn_cases" [{"mode" "controlled" "approvals" [{"id" "other-kind" "method" "item/permissions/requestApproval"}]}]}]
    (let [op (start! conn cwd)]
      (next-frame-with-id op "other-kind")
      (is (= :approval-not-pending (:reason (turns/cause #(turn/respond-command-approval! conn op "other-kind" "decline")))))
      (finish! conn)
      (is (= :completed (:status (deref (:result op) 2000 ::stuck))))))
  (peer/with-peer [conn cwd {"turn_cases" [{"mode" "controlled" "approvals" [{"id" "other-kind" "method" "item/permissions/requestApproval"}]}]}]
    (let [op (turn/start! conn (turns/create! conn cwd) "manual" {:server-request-policy :manual})]
      (is (= :started (:status (deref (:started op) 2000 ::stuck))))
      (wait-approvals! op 1)
      (is (= :decision (:reason (turns/cause #(turn/respond-command-approval! conn op "other-kind" "decline")))))
      (is (empty? (replies cwd)))
      (finish! conn)
      (is (= :completed (:status (deref (:result op) 2000 ::stuck))))
      ;; Still unanswered at settlement: declined once by default.
      (sync! conn)
      (is (= [(decline-reply "other-kind" "item/permissions/requestApproval")] (replies cwd))))))

(defn- file-change-rejects! [decision]
  (peer/with-peer [conn cwd {"turn_cases" [{"mode" "controlled" "approvals" [{"id" "file" "method" "item/fileChange/requestApproval"}]}]}]
    (let [op (start! conn cwd)]
      (wait-approvals! op 1)
      (is (= :decision (:reason (turns/cause #(turn/respond-command-approval! conn op "file" decision)))))
      (is (= 1 (get-in (turn/snapshot op) [:approvals :pending-count])))
      (is (empty? (replies cwd)))
      (finish! conn)
      (is (= :completed (:status (deref (:result op) 2000 ::stuck)))))))

(deftest file-change-rejects-accept-for-session (file-change-rejects! "acceptForSession"))
(deftest file-change-rejects-cancel (file-change-rejects! "cancel"))

(defn- wait-replies! [cwd n]
  (let [deadline (+ (System/nanoTime) 4000000000)]
    (loop []
      (when (< (count (replies cwd)) n)
        (when (> (System/nanoTime) deadline) (throw (ex-info "Replies not seen" {:wanted n :seen (count (replies cwd))})))
        (Thread/sleep 5) (recur)))))
(defn- start-manual! [conn cwd]
  (let [op (turn/start! conn (turns/create! conn cwd) "manual" {:server-request-policy :manual})]
    (is (= :started (:status (deref (:started op) 2000 ::stuck))))
    op))

(deftest failed-default-decline-write-is-retried-and-answered-once
  (peer/with-peer [conn cwd {"turn_cases" [{"mode" "controlled" "approvals" [{"id" "x" "method" "future/request"}]}]}]
    (let [original stdio/send! failures (atom 0)]
      (with-redefs [stdio/send! (fn [c native & args]
                                  (if (and (contains? native "error") (< @failures 2))
                                    (do (swap! failures inc)
                                        (throw (ex-info "JSON-line write queue is full"
                                                        {:kind :capacity :transport :codex-app-server :reason :write-overflow})))
                                    (apply original c native args)))]
        (let [op (start! conn cwd) frame (next-frame-with-id op "x")]
          (is (= :write-overflow (get-in frame [:response-error :reason])))
          (wait-replies! cwd 1)
          (finish! conn)
          (is (= :completed (:status (deref (:result op) 2000 ::stuck))))
          (sync! conn)
          (is (= 2 @failures))
          (is (= [(decline-reply "x" "future/request")] (replies cwd))))))))

(deftest idle-decline-is-not-reexposed-and-a-duplicate-after-a-manual-reply-is-not-declined
  (peer/with-peer [conn cwd {"turn_cases" [{"mode" "controlled"}]}]
    (let [ref (turns/create! conn cwd)]
    (emit! conn [{"id" "idle" "method" "future/request" "params" {}}])
    (wait-replies! cwd 1)
    (is (= [(decline-reply "idle" "future/request")] (replies cwd)))
    (let [op (turn/start! conn ref "manual" {:server-request-policy :manual})]
      (is (= :started (:status (deref (:started op) 2000 ::stuck))))
      (emit! conn [{"id" "marker" "method" "future/request" "params" {}}])
      (wait-approvals! op 1)
      ;; The stale frame precedes the marker in the queue: it was seen and not tracked.
      (is (= ["marker"] (mapv first (approval/pending (:approvals op)))))
      (is (= :approval-not-pending (:reason (turns/cause #(turn/respond-callback! conn op "idle" {:result {}})))))
      (let [reply (turn/respond-callback! conn op "marker" {:result {}})]
        (is (= :written (:status (deref (:result reply) 2000 ::stuck)))))
      (wait-replies! cwd 2)
      (emit! conn [{"id" "marker" "method" "future/request" "params" {}}])
      (sync! conn)
      (is (= :approval-not-pending (:reason (turns/cause #(turn/respond-callback! conn op "marker" {:result {}})))))
      (finish! conn)
      (is (= :completed (:status (deref (:result op) 2000 ::stuck))))
      (sync! conn)
      (is (= [(decline-reply "idle" "future/request") {"id" "marker" "result" {}}] (replies cwd)))))))

(deftest requests-queued-right-after-the-terminal-event-are-answered
  (peer/with-peer [conn cwd {"turn_cases" [{"mode" "controlled"}]}]
    (let [op (start! conn cwd)]
      (finish! conn)
      (emit! conn (mapv (fn [n] {"id" (str "q" n) "method" "future/request" "params" {}}) (range 5)))
      (is (= :completed (:status (deref (:result op) 2000 ::stuck))))
      (wait-replies! cwd 5)
      (sync! conn)
      (is (= (mapv #(decline-reply (str "q" %) "future/request") (range 5))
             (sort-by #(get % "id") (replies cwd)))))))

(deftest manual-request-mid-encoding-at-completion-or-interrupt-is-answered-once
  (doseq [status ["completed" "interrupted"]]
    (peer/with-peer [conn cwd {"turn_cases" [{"mode" "controlled" "approvals" [{"id" "raw" "method" "future/request"}]}]}]
      (let [op (start-manual! conn cwd) entered (promise) release (promise) original json/write-str]
        (wait-approvals! op 1)
        (with-redefs [json/write-str (fn [value & args]
                                      (when (and (not (contains? value "method")) (contains? value "result"))
                                        (deliver entered true) @release)
                                      (apply original value args))]
          (let [task (future (turns/cause #(turn/respond-callback! conn op "raw" {:result {}})))]
            (try
              (is (= true (deref entered 1000 ::stuck)))
              (is (= :ok (:status (deref (:reply (connection/request! conn "fixture/complete" {"status" status}))
                                         2000 ::stuck))))
              (is (= (if (= status "completed") :completed :interrupted) (:status (deref (:result op) 2000 ::stuck))))
              (deliver release true)
              (is (= :turn-not-active (:reason (deref task 2000 ::stuck))))
              (wait-replies! cwd 1)
              (sync! conn)
              (is (= [(decline-reply "raw" "future/request")] (replies cwd)))
              (finally (deliver release true)))))))))

(deftest more-than-sixty-four-foreign-thread-requests-are-all-answered
  (peer/with-peer [conn cwd {"quiet_responses" true "turn_cases" [{"mode" "controlled" "approvals"
      (mapv (fn [n] {"id" n "method" "future/request"
                     "params" {"threadId" "019b1e96-6935-7a02-a61e-325504b0b833"}}) (range 70))}]}]
    (let [op (start! conn cwd) stop (promise)
          drain (future (loop []
                          (when-not (realized? stop)
                            (turn/next-message! op 5)
                            (when (realized? (:result op)) (connection/next-message! conn 5 nil))
                            (recur))))]
      (try
        (finish! conn)
        (is (= :completed (:status (deref (:result op) 4000 ::stuck))))
        (wait-replies! cwd 70)
        (Thread/sleep 100)
        (is (= 70 (count (replies cwd))))
        (is (= (set (range 70)) (set (map #(get % "id") (replies cwd)))))
        (is (every? #(= -32601 (get-in % ["error" "code"])) (replies cwd)))
        (finally (deliver stop true) (deref drain 2000 nil))))))

(deftest request-reusing-a-held-id-with-another-method-is-ignored
  (peer/with-peer [conn cwd {"turn_cases" [{"mode" "controlled" "approvals" [{"id" "dup"}]}]}]
    (let [op (start! conn cwd)]
      (wait-approvals! op 1)
      (emit! conn [{"id" "dup" "method" "future/request" "params" {}}])
      (sync! conn)
      (let [violation (loop [n 0]
                        (when (> n 400) (throw (ex-info "Violation not observed" {})))
                        (let [frame (turn/next-message! op 10)]
                          (if (:protocol-violation frame) frame (recur (inc n)))))]
        (is (= :request-id-reused (get-in violation [:protocol-violation :reason])))
        (is (nil? (:response violation))))
      (is (empty? (replies cwd)))
      (is (= ["dup"] (mapv first (approval/pending (:approvals op)))))
      (let [reply (turn/respond-command-approval! conn op "dup" "accept")]
        (is (= :written (:status (deref (:result reply) 2000 ::stuck)))))
      (wait-replies! cwd 1)
      (finish! conn)
      (is (= :completed (:status (deref (:result op) 2000 ::stuck))))
      (sync! conn)
      (is (= [{"id" "dup" "result" {"decision" "accept"}}] (replies cwd))))))

(deftest old-turn-sweep-after-lease-release-leaves-the-new-turns-request
  (peer/with-peer [conn cwd {"turn_cases" [{"mode" "controlled"} {"mode" "controlled"}]}]
    (let [ref (turns/create! conn cwd) original approval/sweep! calls (atom 0)
          paused (promise) go (promise)]
      (with-redefs [approval/sweep! (fn [c t report!]
                                      (when (= 3 (swap! calls inc)) (deliver paused true) @go)
                                      (original c t report!))]
        (let [old (turn/start! conn ref "first" {:server-request-policy :manual})]
          (is (= :started (:status (deref (:started old) 2000 ::stuck))))
          (finish! conn)
          (is (= true (deref paused 2000 ::stuck)))
          (try
            (let [new (turn/start! conn ref "second" {:server-request-policy :manual})]
              (is (= :started (:status (deref (:started new) 2000 ::stuck))))
              (emit! conn [{"id" "new" "method" "future/request" "params" {}}])
              (wait-approvals! new 1)
              (deliver go true)
              (is (= :completed (:status (deref (:result old) 2000 ::stuck))))
              (sync! conn)
              (is (empty? (replies cwd)))
              (is (= ["new"] (mapv first (approval/pending (:approvals new)))))
              (let [reply (turn/respond-callback! conn new "new" {:result {}})]
                (is (= :written (:status (deref (:result reply) 2000 ::stuck)))))
              (finish! conn)
              (is (= :completed (:status (deref (:result new) 2000 ::stuck)))))
            (finally (deliver go true))))))))

(deftest typed-approvals-left-pending-at-settlement-are-declined-and-do-not-accumulate
  (peer/with-peer [conn cwd {"turn_cases" (conj (mapv (fn [n] {"mode" "controlled" "approvals" [{"id" (str "t" n)}]}) (range 3))
                                                {"mode" "controlled" "approvals" [{"id" "u" "method" "future/request"}]})}]
    (with-redefs [approval/received-cap 2]
      (let [ref (turns/create! conn cwd)]
        (dotimes [n 3]
          (let [op (turn/start! conn ref "typed")]
            (is (= :started (:status (deref (:started op) 2000 ::stuck))))
            (wait-approvals! op 1)
            (is (= :ok (:status (deref (:reply (connection/request! conn "fixture/complete" {"status" "interrupted"}))
                                       2000 ::stuck))))
            (is (= :interrupted (:status (deref (:result op) 2000 ::stuck))))
            (wait-replies! cwd (inc n))))
        (is (= (mapv (fn [n] {"id" (str "t" n) "result" {"decision" "decline"}}) (range 3)) (replies cwd)))
        (let [op (turn/start! conn ref "manual" {:server-request-policy :manual})]
          (is (= :started (:status (deref (:started op) 2000 ::stuck))))
          (wait-approvals! op 1)
          (is (= ["u"] (mapv first (approval/pending (:approvals op)))))
          (is (= 3 (count (replies cwd))))
          (finish! conn)
          (is (= :completed (:status (deref (:result op) 2000 ::stuck)))))))))
