(ns clajent.codex-queue-start-test
  (:require [clojure.test :refer [deftest is]]
            [clojure.java.io :as io]
            [clojure.data.json :as json]
            [clajent.internal.codex-queue :as queue]
            [clajent.internal.codex-turn :as turn]
            [clajent.internal.codex-approval :as approval]
            [clajent.internal.codex-thread :as thread]
            [clajent.internal.codex-connection :as connection]
            [clajent.codex-connection-test :as peer]
            [clajent.codex-queue-test :as support]
            [clajent.process-test :as fixture]))

(def uuid "019b1e96-6935-7a02-a61e-325504b0b832")
(defn calls [cwd] (filterv #(= "thread/queue/start" (get % "method")) (peer/seen cwd)))
(defn add! [conn ref message]
  (deref (:result (queue/add! conn ref message (str "input " message))) 2000 ::stuck))
(defn side-approval [op]
  (loop [n 0]
    (when (< n 50)
      (let [frame (turn/next-message! op 30)]
        (if (= "item/commandExecution/requestApproval" (:method frame)) frame (recur (inc n)))))))

(deftest native-selection-omission-null-and-exact-opaque-id
  (is (= {"threadId" uuid} (queue/start-params uuid {})))
  (is (= {"threadId" uuid "queuedSubmissionId" nil}
         (queue/start-params uuid {:submission-id nil})))
  (is (= {"threadId" uuid "queuedSubmissionId" " literal λ\n$(id) "}
         (queue/start-params uuid {:submission-id " literal λ\n$(id) "})))
  (doseq [options [nil [] {:submission-id ""} {:submission-id " "} {:submission-id 1}
                   {:submission-id :id} {:submission-id "bad\u0000id"}
                   {:unexpected true} {"queuedSubmissionId" "raw-key"}]]
    (is (= :invalid-input (:kind (support/cause #(queue/start-params uuid options)))))))

(deftest selected-start-reuses-controls-approval-and-separate-terminal-lifecycle
  (peer/with-peer [conn cwd {"turn_cases" [{"mode" "controlled" "approvals" [{"id" "queued-approval"}]} {}]}]
    (let [ref (support/create! conn cwd) a (add! conn ref "a") b (add! conn ref "b")
          selected (:submission-id b)
          op (turn/start-queued! conn ref {:submission-id selected})]
      (is (= :written (:status (deref (:written op) 2000 ::stuck))))
      (is (= :ok (:status @(:ack op))))
      (is (= :started (:status (deref (:started op) 2000 ::stuck))))
      (is (= "turn-1" (:turn-id @(:started op))))
      (is (= "thread/queue/start" (:start-method op)))
      (is (= (queue/start-params uuid {:submission-id selected}) (:start-params op)))
      (is (= ::waiting (deref (:result op) 20 ::waiting)))
      (is (= :busy (:kind (support/cause #(turn/start! conn ref "overlap")))))
      (is (= :busy (:kind (support/cause #(turn/start-queued! conn ref)))))
      (is (= :busy (:kind (support/cause #(connection/next-message! conn 1)))))
      (let [approval (side-approval op)
            response (turn/respond-command-approval! conn op (:id approval) "decline")]
        (is (= "queued-approval" (:id approval)))
        (is (= :written (:status (deref (:result response) 1000 ::stuck)))))
      (let [remaining @(-> (queue/list! conn ref) :result)]
        (is (= [(:submission-id a)] (mapv #(get % "id") (:submissions remaining)))))
      (is (= :acknowledged (:status (deref (:result (turn/steer! conn op "steer queued turn")) 2000 ::stuck))))
      (is (= :acknowledged (:status (deref (:result (turn/interrupt! conn op)) 2000 ::stuck))))
      (is (= ::waiting (deref (:result op) 20 ::waiting)))
      @(-> (connection/request! conn "fixture/complete" {}) :reply)
      (let [result (deref (:result op) 2000 ::stuck)]
        (is (= :interrupted (:status result)))
        (is (= "thread/queue/start" (:start-method result)))
        (is (= (:start-params op) (:start-params result)))
        (is (= :interrupted (:phase (turn/snapshot op))))
        (is (true? (get-in (turn/snapshot op) [:approvals :closed?]))))
      (let [next-op (turn/start-queued! conn ref)
            result (deref (:result next-op) 2000 ::stuck)]
        (is (= :completed (:status result)))
        (is (= "turn-2" (:turn-id result)))
        (is (= "Final fixture answer" (:text result)))
        (is (= [{"threadId" uuid "queuedSubmissionId" selected} {"threadId" uuid}]
               (mapv #(get % "params") (calls cwd))))
        (is (empty? (filter #(= "turn/start" (get % "method")) (peer/seen cwd)))))
        (is (= :completed (:status (deref (:result (turn/start! conn ref "ordinary sequential turn")) 2000 ::stuck)))))))

(deftest early-terminal-and-explicit-null-selection
  (peer/with-peer [conn cwd {"turn_cases" [{"mode" "terminal-before-ack"}]}]
    (let [ref (support/create! conn cwd) added (add! conn ref "a")
          op (turn/start-queued! conn ref {:submission-id nil})
          result (deref (:result op) 2000 ::stuck)]
      (is (= :queued (:status added)))
      (is (= :started (:status @(:started op))))
      (is (= :completed (:status result)))
      (is (= "Early queued answer" (:text result)))
      (is (= "turn-1" (:turn-id result)))
      (is (= {"threadId" uuid "queuedSubmissionId" nil} (get (first (calls cwd)) "params")))
      (is (= :ready (:phase (connection/snapshot conn))))
      (is (= [] (:submissions @(-> (queue/list! conn ref) :result)))))))

(deftest starting-guard-and-start-rejection-never-fall-back
  (peer/with-peer [conn cwd {}]
    (peer/init! conn cwd)
    (let [ref (:thread @(-> (thread/start! conn {}) :result))
          before (get-in (connection/snapshot conn) [:rpc :next-id])]
      (is (= :experimental-api-required (:reason (support/cause #(turn/start-queued! conn ref)))))
      (is (= before (get-in (connection/snapshot conn) [:rpc :next-id])))
      (is (nil? (:owner @(:consumer conn))))
      (is (empty? (calls cwd)))))
  (peer/with-peer [conn cwd {}]
    (let [ref (support/create! conn cwd) before (get-in (connection/snapshot conn) [:rpc :next-id])]
      (is (= :invalid-input (:kind (support/cause #(turn/start-queued! conn (assoc ref :connection-id "foreign"))))))
      (is (= :invalid-input (:kind (support/cause #(turn/start-queued! conn ref {:submission-id 1})))))
      (is (= before (get-in (connection/snapshot conn) [:rpc :next-id])))
      (connection/close! conn)
      (is (= :connection-not-ready (:reason (support/cause #(turn/start-queued! conn ref)))))
      (is (empty? (calls cwd)))))
  (peer/with-peer [conn cwd {}]
    (let [ref (support/create! conn cwd) op (turn/start-queued! conn ref {:submission-id "missing"})
          result (deref (:result op) 2000 ::stuck)]
      (is (= :failed (:status result)))
      (is (= :rpc (get-in result [:error :kind])))
      (is (= -32002 (get-in result [:error :rpc-error "code"])))
      (is (= "missing" (get-in result [:start-params "queuedSubmissionId"])))
      (is (= :closed (:phase (deref (:done conn) 4000 ::stuck))))
      (is (= 1 (count (calls cwd))))
      (is (empty? (filter #(#{"turn/start" "turn/steer"} (get % "method")) (peer/seen cwd)))))))

(deftest malformed-reply-and-bounded-early-events-preserve-first-error
  (doseq [[case reason] [[{"id" nil} :invalid-turn-id] [{"id" ""} :invalid-turn-id]
                         [{"mode" "preack-flood"} :turn-pre-ack-overflow]]]
    (peer/with-peer [conn cwd {"turn_cases" [case]}]
      (let [ref (support/create! conn cwd) _ (add! conn ref "a")
            op (turn/start-queued! conn ref) r (deref (:result op) 3000 ::stuck)]
        (is (= :failed (:status r)))
        (is (= reason (get-in r [:error :reason])))
        (is (= :closed (:phase (deref (:done conn) 4000 ::stuck))))
        (is (= 1 (count (calls cwd))))
        (is (nil? (:owner @(:consumer conn))))))))

(deftest eof-before-and-after-start-observation
  (doseq [[mode started text] [["preack-eof" :closed ""] ["eof" :started "Part two"]]]
    (peer/with-peer [conn cwd {"turn_cases" [{"mode" mode}]}]
      (let [ref (support/create! conn cwd) _ (add! conn ref "a")
            op (turn/start-queued! conn ref) r (deref (:result op) 3000 ::stuck)]
        (is (= :closed (:status r)))
        (is (= :eof (get-in r [:error :reason])))
        (is (= started (:status @(:started op))))
        (is (= text (:text r)))
        (is (= "thread/queue/start" (:start-method r)))
        (is (nil? (:owner @(:consumer conn))))))))

(deftest close-during-encoding-releases-consumer-and-retires-rpc
  (peer/with-peer [conn cwd {}]
    (let [ref (support/create! conn cwd) _ (add! conn ref "a")
          entered (promise) release (promise) original json/write-str]
      (with-redefs [json/write-str (fn [value & args]
                                    (when (= "thread/queue/start" (get value "method"))
                                      (deliver entered true) @release)
                                    (apply original value args))]
        (let [task (future (support/cause #(turn/start-queued! conn ref)))]
          (try
            (is (= true (deref entered 1000 ::stuck)))
            (is (= true (deref (future (connection/close! conn)) 1000 ::stuck)))
            (deliver release true)
            (is (= :local-close (:reason (deref task 2000 ::stuck))))
            (is (nil? (:owner @(:consumer conn))))
            (is (= 0 (get-in (connection/snapshot conn) [:rpc :pending-count])))
            (is (empty? (calls cwd)))
            (finally (deliver release true))))))))

(deftest preack-lease-and-timed-waits-never-repeat-start
  (peer/with-peer [conn cwd {"turn_cases" [{"mode" "preack-gated"}]}]
    (let [ref (support/create! conn cwd) _ (add! conn ref "a")
          op (turn/start-queued! conn ref)]
      (fixture/wait-file! cwd "before-turn-ack")
      (is (= :starting (:phase (turn/snapshot op))))
      (is (= :written (:status (deref (:written op) 1000 ::stuck))))
      (dotimes [_ 2] (is (= ::waiting (deref (:result op) 20 ::waiting))))
      (is (= ::waiting (deref (:ack op) 20 ::waiting)))
      (is (= :busy (:kind (support/cause #(turn/start-queued! conn ref)))))
      (is (= :busy (:kind (support/cause #(connection/next-message! conn 1)))))
      (is (= :turn-not-active (:reason (support/cause #(turn/interrupt! conn op)))))
      (is (= 1 (count (calls cwd))))
      (spit (io/file cwd "start-release") "")
      (is (= :completed (:status (deref (:result op) 2000 ::stuck))))
      (is (= :started (:status @(:started op))))
      (is (= 1 (count (calls cwd)))))))

(deftest writer-backpressure-releases-the-claimed-turn-lease
  (peer/with-peer [conn cwd {}]
    (let [ref (support/create! conn cwd) _ (add! conn ref "a")]
      @(-> (connection/request! conn "pause-reading" {}) :reply)
      (fixture/wait-file! cwd "paused")
      (let [active (connection/request! conn "echo" (apply str (repeat 1000000 "x")))]
        (peer/wait-state! conn #(= 1 (:attempted-write-count %)))
        (dotimes [n connection/write-capacity] (connection/notify! conn "queued-note" {"n" n}))
        (let [before (connection/snapshot conn)
              error (support/cause #(turn/start-queued! conn ref))
              after (connection/snapshot conn)]
          (is (= :capacity (:kind error)))
          (is (= :write-overflow (:reason error)))
          (is (nil? (:owner @(:consumer conn))))
          (is (= 1 (get-in after [:rpc :pending-count])))
          (is (= (inc (get-in before [:rpc :next-id])) (get-in after [:rpc :next-id])))
          (is (= 64 (:queued-writes after)))
          (is (= :ready (:phase after)))
          (is (empty? (calls cwd))))
        (connection/close! conn)
        (is (= :closed (:status (deref (:reply active) 1000 ::stuck))))))))

(deftest queued-start-honours-the-server-request-policy
  (peer/with-peer [conn cwd {"turn_cases" [{"mode" "controlled" "approvals" [{"id" "raw" "method" "future/request"}]}]}]
    (let [ref (support/create! conn cwd) _ (add! conn ref "a")]
      (is (= :invalid-input (:kind (support/cause #(turn/start-queued! conn ref {:server-request-policy :other})))))
      (let [op (turn/start-queued! conn ref {:server-request-policy :manual})]
        (is (= :started (:status (deref (:started op) 2000 ::stuck))))
        (is (= {"threadId" uuid} (:start-params op)))
        (is (= :manual (:server-request-policy op)))
        (let [deadline (+ (System/nanoTime) 2000000000)]
          (loop [] (when (and (empty? (approval/pending (:approvals op))) (< (System/nanoTime) deadline)) (Thread/sleep 5) (recur))))
        (is (empty? (filter #(not (contains? % "method")) (peer/seen cwd))))
        (connection/close! conn)))))
