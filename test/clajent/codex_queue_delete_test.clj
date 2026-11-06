(ns clajent.codex-queue-delete-test
  (:require [clojure.test :refer [deftest is]]
            [clojure.java.io :as io]
            [clojure.data.json :as json]
            [clajent.internal.codex-queue :as queue]
            [clajent.internal.codex-thread :as thread]
            [clajent.internal.codex-turn :as turn]
            [clajent.internal.codex-connection :as connection]
            [clajent.codex-connection-test :as peer]
            [clajent.codex-queue-test :as support]
            [clajent.process-test :as fixture]))

(def uuid "019b1e96-6935-7a02-a61e-325504b0b832")
(defn calls [cwd] (filterv #(= "thread/queue/delete" (get % "method")) (peer/seen cwd)))

(deftest opaque-submission-id-and-typed-wire-boundaries
  (is (= {"threadId" uuid "queuedSubmissionId" " literal λ\n$(id) "}
         (queue/delete-params uuid " literal λ\n$(id) ")))
  (doseq [bad [nil "" " " 1 :id "bad\u0000id"]]
    (is (= :submission-id (:reason (support/cause #(queue/delete-params uuid bad))))))
  (doseq [bad [nil "named" " 019b1e96-6935-7a02-a61e-325504b0b832 "]]
    (is (= :thread-id (:reason (support/cause #(queue/delete-params bad "queue-1")))))))

(deftest deletion-receipt-and-queue-state-do-not-interrupt-an-active-turn
  (peer/with-peer [conn cwd {"turn_cases" [{"mode" "controlled"}]}]
    (let [ref (support/create! conn cwd) op (turn/start! conn ref "active")]
      (is (= :started (:status (deref (:started op) 2000 ::stuck))))
      (let [added @(-> (queue/add! conn ref "caller-id" "queued text") :result)
            listing @(-> (queue/list! conn ref) :result)
            sid (:submission-id added)
            removal (queue/delete! conn ref sid)
            removed (deref (:result removal) 2000 ::stuck)
            again @(-> (queue/delete! conn ref sid) :result)
            after @(-> (queue/list! conn ref) :result)]
        (is (= [sid] (mapv #(get % "id") (:submissions listing))))
        (is (= :written (:status @(:written removal))))
        (is (= :ok (:status @(:reply removal))))
        (is (= :acknowledged (:status removed) (:status again)))
        (is (true? (:deleted? removed)))
        (is (false? (:deleted? again)))
        (is (= sid (:submission-id removed) (:submission-id again)))
        (is (= ref (:thread removed)))
        (is (= {"kept" true} (get-in removed [:native "result" "extra"])))
        (is (= removed @(:result removal)))
        (is (= [] (:submissions after)))
        (is (= (queue/delete-params uuid sid) (get (first (calls cwd)) "params")))
        (is (= ::waiting (deref (:result op) 30 ::waiting)))
        (is (empty? (filter #(= "turn/interrupt" (get % "method")) (peer/seen cwd))))
        (let [hints (loop [out []]
                      (if-let [frame (turn/next-message! op 30)]
                        (recur (cond-> out (= "thread/queue/changed" (:method frame)) (conj frame))) out))]
          (is (= 9 (count hints)))
          (is (= #{uuid "019b1e96-6935-7a02-a61e-325504b0b833"}
                 (set (map #(get-in % [:params "threadId"]) hints))))))
      @(-> (connection/request! conn "fixture/complete" {}) :reply)
      (is (= :completed (:status (deref (:result op) 2000 ::stuck)))))))

(deftest malformed-replies-and-native-errors-leave-a-healthy-connection
  (doseq [case [{"reply" {}} {"reply" {"deleted" nil}} {"reply" {"deleted" 0}}
                {"reply" {"deleted" "false"}} {"reply" []} {"mode" "rpc-error"}]]
    (peer/with-peer [conn cwd {"queue_delete_cases" [case]}]
      (let [ref (support/create! conn cwd)
            r (deref (:result (queue/delete! conn ref "opaque-id")) 2000 ::stuck)]
        (is (= :failed (:status r)))
        (is (not (contains? r :deleted?)))
        (is (= "opaque-id" (:submission-id r)))
        (is (= (if (= "rpc-error" (get case "mode")) :rpc :protocol) (get-in r [:error :kind])))
        (is (some? (:native r)))
        (when (= "rpc-error" (get case "mode"))
          (is (= -32001 (get-in r [:error :rpc-error "code"])))
          (is (= {"kept" true} (get-in r [:error :rpc-error "data"]))))
        (is (= :ready (:phase (connection/snapshot conn))))
        (is (= 0 (get-in (connection/snapshot conn) [:rpc :pending-count])))
        (is (= 1 (count (calls cwd))))))))

(deftest endpoint-opt-in-and-input-guards-reject-before-registration
  (peer/with-peer [conn cwd {}]
    (peer/init! conn cwd)
    (let [ref (:thread @(-> (thread/start! conn {}) :result))
          before (get-in (connection/snapshot conn) [:rpc :next-id])]
      (is (= :experimental-api-required (:reason (support/cause #(queue/delete! conn ref "sid")))))
      (is (= before (get-in (connection/snapshot conn) [:rpc :next-id])))
      (is (empty? (calls cwd)))))
  (peer/with-peer [conn cwd {}]
    (let [ref (support/create! conn cwd) before (get-in (connection/snapshot conn) [:rpc :next-id])]
      (is (= :submission-id (:reason (support/cause #(queue/delete! conn ref nil)))))
      (is (= :wrong-connection
             (:reason (support/cause #(queue/delete! conn (assoc ref :connection-id "foreign") "sid")))))
      (is (= before (get-in (connection/snapshot conn) [:rpc :next-id])))
      (connection/close! conn)
      (is (= :connection-not-ready (:reason (support/cause #(queue/delete! conn ref "sid")))))
      (is (empty? (calls cwd))))))

(deftest waits-do-not-repeat-removal-and-eof-preserves-target
  (peer/with-peer [conn cwd {"queue_delete_cases" [{"mode" "delayed"}]}]
    (let [ref (support/create! conn cwd) removal (queue/delete! conn ref "missing")]
      (fixture/wait-file! cwd "queue-delete-waiting")
      (is (= :written (:status (deref (:written removal) 1000 ::stuck))))
      (dotimes [_ 2] (is (= ::waiting (deref (:result removal) 20 ::waiting))))
      (is (= 1 (count (calls cwd))))
      (spit (io/file cwd "queue-delete-release") "")
      (let [r (deref (:result removal) 2000 ::stuck)]
        (is (= :acknowledged (:status r)))
        (is (false? (:deleted? r))))
      (is (= 1 (count (calls cwd))))))
  (peer/with-peer [conn cwd {"queue_delete_cases" [{"mode" "eof"}]}]
    (let [ref (support/create! conn cwd) r (deref (:result (queue/delete! conn ref "sid")) 2000 ::stuck)]
      (is (= :closed (:status r)))
      (is (= :eof (get-in r [:error :reason])))
      (is (= "sid" (:submission-id r)))
      (is (= ref (:thread r)))
      (is (not (contains? r :deleted?))))))

(deftest close-during-encoding-is-responsive-and-sends-no-removal
  (peer/with-peer [conn cwd {}]
    (let [ref (support/create! conn cwd) entered (promise) release (promise) original json/write-str]
      (with-redefs [json/write-str (fn [value & args]
                                    (when (= "thread/queue/delete" (get value "method"))
                                      (deliver entered true) @release)
                                    (apply original value args))]
        (let [task (future (support/cause #(queue/delete! conn ref "sid")))]
          (try
            (is (= true (deref entered 1000 ::stuck)))
            (is (= true (deref (future (connection/close! conn)) 1000 ::stuck)))
            (deliver release true)
            (is (= :local-close (:reason (deref task 2000 ::stuck))))
            (is (= 0 (get-in (connection/snapshot conn) [:rpc :pending-count])))
            (is (empty? (calls cwd)))
            (finally (deliver release true))))))))

(deftest full-writer-queue-rejects-removal-without-leaked-waiters
  (peer/with-peer [conn cwd {}]
    (let [ref (support/create! conn cwd)]
      @(-> (connection/request! conn "pause-reading" {}) :reply)
      (fixture/wait-file! cwd "paused")
      (let [active (connection/request! conn "echo" (apply str (repeat 1000000 "x")))]
        (peer/wait-state! conn #(= 1 (:attempted-write-count %)))
        (dotimes [n connection/write-capacity] (connection/notify! conn "queued-note" {"n" n}))
        (let [before (connection/snapshot conn)
              error (support/cause #(queue/delete! conn ref "sid"))
              after (connection/snapshot conn)]
          (is (= :capacity (:kind error)))
          (is (= :write-overflow (:reason error)))
          (is (= 64 (:queued-writes after)))
          (is (= 1 (get-in after [:rpc :pending-count])))
          (is (= (inc (get-in before [:rpc :next-id])) (get-in after [:rpc :next-id])))
          (is (= :ready (:phase after)))
          (is (empty? (calls cwd))))
        (connection/close! conn)
        (is (= :closed (:status (deref (:reply active) 1000 ::stuck))))))))
