(ns clajent.codex-queue-reorder-test
  (:require [clojure.test :refer [deftest is]]
            [clojure.java.io :as io]
            [clojure.data.json :as json]
            [clajent.internal.codex-queue :as queue]
            [clajent.internal.codex-turn :as turn]
            [clajent.internal.codex-thread :as thread]
            [clajent.internal.codex-connection :as connection]
            [clajent.codex-connection-test :as peer]
            [clajent.codex-queue-test :as support]
            [clajent.process-test :as fixture]))

(def uuid "019b1e96-6935-7a02-a61e-325504b0b832")
(defn calls [cwd] (filterv #(= "thread/queue/reorder" (get % "method")) (peer/seen cwd)))
(defn add! [conn ref message]
  (deref (:result (queue/add! conn ref message (str "input " message))) 2000 ::stuck))

(deftest explicit-ordered-vector-without-deduplication-or-empty-default
  (doseq [ids [[] ["second" "first"] ["same" "same"] [" opaque λ\n$(id) "]]]
    (is (= {"threadId" uuid "queuedSubmissionIds" ids} (queue/reorder-params uuid ids))))
  (doseq [bad [nil "id" '("id") #{"id"} [nil] [1] [:id] [""] [" "] ["bad\u0000id"]]]
    (is (= :submission-ids (:reason (support/cause #(queue/reorder-params uuid bad))))))
  (is (= :thread-id (:reason (support/cause #(queue/reorder-params "named" []))))))

(deftest reordered-listing-is-separate-from-ack-and-active-turn-completion
  (peer/with-peer [conn cwd {"turn_cases" [{"mode" "controlled"}]
                            "queue_reorder_cases" [{"reply" {"extra" {"kept" true}}}]}]
    (let [ref (support/create! conn cwd) a (add! conn ref "a") b (add! conn ref "b") c (add! conn ref "c")
          op (turn/start! conn ref "active") ids (mapv :submission-id [c a b])]
      (is (= :started (:status (deref (:started op) 2000 ::stuck))))
      (let [reorder (queue/reorder! conn ref ids) receipt (deref (:result reorder) 2000 ::stuck)]
        (is (= :written (:status @(:written reorder))))
        (is (= :ok (:status @(:reply reorder))))
        (is (= :acknowledged (:status receipt)))
        (is (= ids (:submission-ids receipt)))
        (is (= ref (:thread receipt)))
        (is (= {"kept" true} (get-in receipt [:native "result" "extra"])))
        (is (not (contains? receipt :submissions)))
        (is (= receipt @(:result reorder)))
        (is (empty? (filter #(= "thread/queue/list" (get % "method")) (peer/seen cwd))))
        (let [page @(-> (queue/list! conn ref) :result)]
          (is (= ids (mapv #(get % "id") (:submissions page))))
          (is (= ["c" "a" "b"] (mapv #(get % "clientUserMessageId") (:submissions page))))
          (is (= ["input c" "input a" "input b"] (mapv #(get-in % ["input" 0 "text"]) (:submissions page)))))
        (is (= (queue/reorder-params uuid ids) (get (first (calls cwd)) "params")))
        (is (= ::waiting (deref (:result op) 30 ::waiting)))
        (is (empty? (filter #(#{"turn/steer" "turn/interrupt" "thread/queue/start"} (get % "method"))
                            (peer/seen cwd))))
        (let [hints (loop [out []]
                      (if-let [frame (turn/next-message! op 30)]
                        (recur (cond-> out (= "thread/queue/changed" (:method frame)) (conj frame))) out))]
          (is (= 7 (count hints)))
          (is (= #{uuid "019b1e96-6935-7a02-a61e-325504b0b833"}
                 (set (map #(get-in % [:params "threadId"]) hints))))))
      @(-> (connection/request! conn "fixture/complete" {}) :reply)
      (is (= :completed (:status (deref (:result op) 2000 ::stuck)))))))

(deftest empty-object-ack-invalid-replies-and-native-order-validation
  (peer/with-peer [conn cwd {}]
    (let [ref (support/create! conn cwd) r @(-> (queue/reorder! conn ref []) :result)]
      (is (= :acknowledged (:status r)))
      (is (= [] (:submission-ids r)))
      (is (= {} (get-in r [:native "result"]))))
    (let [ref {:provider :codex :id uuid :connection-id (:connection-id (connection/snapshot conn))}
          added (add! conn ref "a") sid (:submission-id added)
          ids [sid sid] r @(-> (queue/reorder! conn ref ids) :result)]
      (is (= :failed (:status r)))
      (is (= :rpc (get-in r [:error :kind])))
      (is (= ids (:submission-ids r)))
      (is (= ids (get-in (last (calls cwd)) ["params" "queuedSubmissionIds"])))
      (is (= :ready (:phase (connection/snapshot conn))))))
  (doseq [case [{"reply" nil} {"reply" []} {"reply" "ack"} {"reply" true} {"mode" "rpc-error"}]]
    (peer/with-peer [conn cwd {"queue_reorder_cases" [case]}]
      (let [ref (support/create! conn cwd) r @(-> (queue/reorder! conn ref []) :result)]
        (is (= :failed (:status r)))
        (is (= (if (= "rpc-error" (get case "mode")) :rpc :protocol) (get-in r [:error :kind])))
        (is (= [] (:submission-ids r)))
        (is (some? (:native r)))
        (when (= "rpc-error" (get case "mode"))
          (is (= -32001 (get-in r [:error :rpc-error "code"])))
          (is (= {"kept" true} (get-in r [:error :rpc-error "data"]))))
        (is (= :ready (:phase (connection/snapshot conn))))
        (is (= 0 (get-in (connection/snapshot conn) [:rpc :pending-count])))
        (is (= 1 (count (calls cwd))))))))

(deftest opt-in-endpoint-and-vector-guards-apply-before-registration
  (peer/with-peer [conn cwd {}]
    (peer/init! conn cwd)
    (let [ref (:thread @(-> (thread/start! conn {}) :result)) before (get-in (connection/snapshot conn) [:rpc :next-id])]
      (is (= :experimental-api-required (:reason (support/cause #(queue/reorder! conn ref [])))))
      (is (= before (get-in (connection/snapshot conn) [:rpc :next-id])))
      (is (empty? (calls cwd)))))
  (peer/with-peer [conn cwd {}]
    (let [ref (support/create! conn cwd) before (get-in (connection/snapshot conn) [:rpc :next-id])]
      (is (= :wrong-connection (:reason (support/cause #(queue/reorder! conn (assoc ref :connection-id "foreign") [])))))
      (is (= :submission-ids (:reason (support/cause #(queue/reorder! conn ref '("id"))))))
      (is (= before (get-in (connection/snapshot conn) [:rpc :next-id])))
      (connection/close! conn)
      (is (= :connection-not-ready (:reason (support/cause #(queue/reorder! conn ref [])))))
      (is (empty? (calls cwd))))))

(deftest timed-waits-do-not-repeat-and-eof-retains-requested-order
  (peer/with-peer [conn cwd {"queue_reorder_cases" [{"mode" "delayed"}]}]
    (let [ref (support/create! conn cwd) added (add! conn ref "a") ids [(:submission-id added)]
          reorder (queue/reorder! conn ref ids)]
      (fixture/wait-file! cwd "queue-reorder-waiting")
      (is (= :written (:status (deref (:written reorder) 1000 ::stuck))))
      (dotimes [_ 2] (is (= ::waiting (deref (:result reorder) 20 ::waiting))))
      (is (= 1 (count (calls cwd))))
      (spit (io/file cwd "queue-reorder-release") "")
      (is (= :acknowledged (:status (deref (:result reorder) 2000 ::stuck))))
      (is (= 1 (count (calls cwd))))))
  (peer/with-peer [conn cwd {"queue_reorder_cases" [{"mode" "eof"}]}]
    (let [ref (support/create! conn cwd) added (add! conn ref "a") ids [(:submission-id added)]
          r (deref (:result (queue/reorder! conn ref ids)) 2000 ::stuck)]
      (is (= :closed (:status r)))
      (is (= :eof (get-in r [:error :reason])))
      (is (= ids (:submission-ids r)))
      (is (= ref (:thread r)))
      (is (not (contains? r :submissions))))))

(deftest frame-size-and-closure-during-encoding-retire-waiters-without-sending
  (peer/with-peer [conn cwd {}]
    (let [ref (support/create! conn cwd)]
      (is (= :write-too-large (:reason (support/cause #(queue/reorder! conn ref [(apply str (repeat 1048576 "x"))])))))
      (is (= 0 (get-in (connection/snapshot conn) [:rpc :pending-count])))
      (is (empty? (calls cwd)))
      (is (= :ready (:phase (connection/snapshot conn))))))
  (peer/with-peer [conn cwd {}]
    (let [ref (support/create! conn cwd) entered (promise) release (promise) original json/write-str]
      (with-redefs [json/write-str (fn [value & args]
                                    (when (= "thread/queue/reorder" (get value "method"))
                                      (deliver entered true) @release)
                                    (apply original value args))]
        (let [task (future (support/cause #(queue/reorder! conn ref [])))]
          (try
            (is (= true (deref entered 1000 ::stuck)))
            (is (= true (deref (future (connection/close! conn)) 1000 ::stuck)))
            (deliver release true)
            (is (= :local-close (:reason (deref task 2000 ::stuck))))
            (is (= 0 (get-in (connection/snapshot conn) [:rpc :pending-count])))
            (is (empty? (calls cwd)))
            (finally (deliver release true))))))))

(deftest writer-backpressure-rejects-without-reorder-or-pending-rpc-leak
  (peer/with-peer [conn cwd {}]
    (let [ref (support/create! conn cwd)]
      @(-> (connection/request! conn "pause-reading" {}) :reply)
      (fixture/wait-file! cwd "paused")
      (let [active (connection/request! conn "echo" (apply str (repeat 1000000 "x")))]
        (peer/wait-state! conn #(= 1 (:attempted-write-count %)))
        (dotimes [n connection/write-capacity] (connection/notify! conn "queued-note" {"n" n}))
        (let [before (connection/snapshot conn) error (support/cause #(queue/reorder! conn ref []))
              after (connection/snapshot conn)]
          (is (= :capacity (:kind error)))
          (is (= :write-overflow (:reason error)))
          (is (= 1 (get-in after [:rpc :pending-count])))
          (is (= (inc (get-in before [:rpc :next-id])) (get-in after [:rpc :next-id])))
          (is (= 64 (:queued-writes after)))
          (is (= :ready (:phase after)))
          (is (empty? (calls cwd))))
        (connection/close! conn)
        (is (= :closed (:status (deref (:reply active) 1000 ::stuck))))))))
