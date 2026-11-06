(ns clajent.codex-queue-test
  (:require [clojure.test :refer [deftest is]]
            [clojure.java.io :as io]
            [clojure.data.json :as json]
            [clajent.internal.codex-queue :as queue]
            [clajent.internal.codex-thread :as thread]
            [clajent.internal.codex-turn :as turn]
            [clajent.internal.codex-connection :as connection]
            [clajent.codex-connection-test :as peer]
            [clajent.process-test :as fixture]))

(defn cause [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo e (ex-data e))))
(defn create! [conn cwd]
  (connection/initialize! conn (assoc peer/client "capabilities" {"experimentalApi" true}) 2000)
  (fixture/wait-ready! cwd)
  (:thread (deref (:result (thread/start! conn {})) 2000 ::stuck)))
(defn submissions [cwd]
  (filterv #(= "thread/queue/add" (get % "method")) (peer/seen cwd)))

(deftest explicit-opt-in-and-typed-text-subset
  (let [uuid "019b1e96-6935-7a02-a61e-325504b0b832"]
    (is (= {"threadId" uuid "clientUserMessageId" "literal-id"
            "input" [{"type" "text" "text" "λ\n$(literal)" "text_elements" []}]}
           (queue/params uuid "literal-id" "λ\n$(literal)")))
    (doseq [[t m text] [[nil "m" "text"] ["bad" "m" "text"] [uuid nil "text"]
                       [uuid " " "text"] [uuid "a\u0000b" "text"] [uuid :id "text"]
                       [uuid "m" nil] [uuid "m" " "] [uuid "m" "a\u0000b"]]]
      (is (= :invalid-input (:kind (cause #(queue/params t m text)))))))
  (doseq [cap ["true" 1 nil]]
    (peer/with-peer [conn cwd {}]
      (is (= :experimental-capability
             (:reason (cause #(connection/initialize! conn
                               (assoc peer/client "capabilities" {"experimentalApi" cap}) 2000)))))
      (is (= :open (:phase (connection/snapshot conn))))
      (is (not (.exists (io/file cwd "seen.jsonl"))))))
  (doseq [caps [nil {"experimentalApi" false} {}]]
    (peer/with-peer [conn cwd {}]
      (connection/initialize! conn (assoc peer/client "capabilities" caps) 2000)
      (fixture/wait-ready! cwd)
      (let [ref (:thread @(-> (thread/start! conn {}) :result))
            before (get-in (connection/snapshot conn) [:rpc :next-id])]
        (is (= :experimental-api-required (:reason (cause #(queue/add! conn ref "m" "text")))))
        (is (= before (get-in (connection/snapshot conn) [:rpc :next-id])))
        (is (empty? (submissions cwd)))))))

(deftest queue-acknowledgment-is-separate-from-a-running-turn
  (peer/with-peer [conn cwd {"turn_cases" [{"mode" "controlled"}]}]
    (let [ref (create! conn cwd) op (turn/start! conn ref "active")]
      (is (= :started (:status (deref (:started op) 2000 ::stuck))))
      (let [q (queue/add! conn ref "caller-message-1" "follow up λ")
            r (deref (:result q) 2000 ::stuck)]
        (is (= :written (:status @(:written q))))
        (is (= :ok (:status @(:reply q))))
        (is (= :queued (:status r)))
        (is (= "queue-1" (:submission-id r)))
        (is (= ref (:thread r)))
        (is (= "caller-message-1" (:client-message-id r)))
        (is (= {"kept" true} (get-in r [:native "result" "queuedSubmission" "extra"])))
        (is (= (queue/params (:id ref) "caller-message-1" "follow up λ")
               (get (first (submissions cwd)) "params")))
        (is (= ::waiting (deref (:result op) 30 ::waiting)))
        (is (= 1 (count (filter #(= "turn/start" (get % "method")) (peer/seen cwd)))))
        (is (= r @(:result q)))
        (is (loop [n 0]
              (if-let [frame (turn/next-message! op 50)]
                (if (= "thread/queue/changed" (:method frame)) true (recur (inc n))) false))))
      @(-> (connection/request! conn "fixture/complete" {}) :reply)
      (is (= :completed (:status (deref (:result op) 2000 ::stuck)))))))

(deftest invalid-replies-and-native-rejection-preserve-the-healthy-connection
  (doseq [case [{"submission" {"id" nil}} {"submission" {"id" " "}}
                {"submission" {"clientUserMessageId" "foreign"}}
                {"submission" {"input" nil}} {"reply" {}} {"mode" "rpc-error"}]]
    (peer/with-peer [conn cwd {"queue_cases" [case]}]
      (let [ref (create! conn cwd) q (queue/add! conn ref "m" "text")
            r (deref (:result q) 2000 ::stuck)]
        (is (= :failed (:status r)))
        (is (not (contains? r :submission-id)))
        (is (= (if (= "rpc-error" (get case "mode")) :rpc :protocol) (get-in r [:error :kind])))
        (is (some? (:native r)))
        (when (= "rpc-error" (get case "mode"))
          (is (= -32001 (get-in r [:error :rpc-error "code"])))
          (is (= {"kept" true} (get-in r [:error :rpc-error "data"]))))
        (is (= :ready (:phase (connection/snapshot conn))))
        (is (= 0 (get-in (connection/snapshot conn) [:rpc :pending-count])))
        (is (= 1 (count (submissions cwd))))))))

(deftest foreign-and-closed-endpoints-reject-without-sending
  (peer/with-peer [conn cwd {}]
    (let [ref (create! conn cwd) before (get-in (connection/snapshot conn) [:rpc :next-id])]
      (doseq [bad [(assoc ref :provider :claude) (assoc ref :connection-id "foreign")]]
        (is (= :wrong-connection (:reason (cause #(queue/add! conn bad "m" "text"))))))
      (is (= before (get-in (connection/snapshot conn) [:rpc :next-id])))
      (connection/close! conn)
      (is (= :connection-not-ready (:reason (cause #(queue/add! conn ref "m" "text")))))
      (is (empty? (submissions cwd))))))

(deftest waiting-does-not-retry-and-eof-retains-the-captured-target
  (peer/with-peer [conn cwd {"queue_cases" [{"mode" "delayed"}]}]
    (let [ref (create! conn cwd) q (queue/add! conn ref "m" "text")]
      (fixture/wait-file! cwd "queue-waiting")
      (is (= :written (:status (deref (:written q) 1000 ::stuck))))
      (dotimes [_ 2] (is (= ::waiting (deref (:result q) 20 ::waiting))))
      (is (= 1 (count (submissions cwd))))
      (spit (io/file cwd "queue-release") "")
      (is (= :queued (:status (deref (:result q) 2000 ::stuck))))
      (is (= 1 (count (submissions cwd))))))
  (peer/with-peer [conn cwd {"queue_cases" [{"mode" "eof"}]}]
    (let [ref (create! conn cwd) q (queue/add! conn ref "m" "text")
          r (deref (:result q) 2000 ::stuck)]
      (is (= :closed (:status r)))
      (is (= :eof (get-in r [:error :reason])))
      (is (= ref (:thread r)))
      (is (= "m" (:client-message-id r)))
      (is (not (contains? r :submission-id))))))

(deftest close-during-encoding-retires-the-waiter-without-sending
  (peer/with-peer [conn cwd {}]
    (let [ref (create! conn cwd) entered (promise) release (promise) original json/write-str]
      (with-redefs [json/write-str (fn [value & args]
                                    (when (= "thread/queue/add" (get value "method"))
                                      (deliver entered true) @release)
                                    (apply original value args))]
        (let [task (future (cause #(queue/add! conn ref "m" "text")))]
          (try
            (is (= true (deref entered 1000 ::stuck)))
            (is (= true (deref (future (connection/close! conn)) 1000 ::stuck)))
            (deliver release true)
            (is (= :local-close (:reason (deref task 2000 ::stuck))))
            (is (= 0 (get-in (connection/snapshot conn) [:rpc :pending-count])))
            (is (empty? (submissions cwd)))
            (finally (deliver release true))))))))

(deftest full-writer-queue-rejects-without-leaking-rpc-or-inventing-delivery
  (peer/with-peer [conn cwd {}]
    (let [ref (create! conn cwd)]
      @(-> (connection/request! conn "pause-reading" {}) :reply)
      (fixture/wait-file! cwd "paused")
      (let [active (connection/request! conn "echo" (apply str (repeat 1000000 "x")))]
        (peer/wait-state! conn #(= 1 (:attempted-write-count %)))
        (dotimes [n connection/write-capacity]
          (connection/notify! conn "queued-note" {"n" n}))
        (let [before (connection/snapshot conn)
              error (cause #(queue/add! conn ref "m" "text"))
              after (connection/snapshot conn)]
          (is (= :write-overflow (:reason error)))
          (is (= :capacity (:kind error)))
          (is (= 64 (:queued-writes after)))
          (is (= 1 (get-in after [:rpc :pending-count])))
          (is (= (inc (get-in before [:rpc :next-id])) (get-in after [:rpc :next-id])))
          (is (= :ready (:phase after)))
          (is (empty? (submissions cwd))))
        (connection/close! conn)
        (is (= :closed (:status (deref (:reply active) 1000 ::stuck))))))))
