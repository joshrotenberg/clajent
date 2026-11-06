(ns clajent.codex-queue-update-test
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
(defn calls [cwd] (filterv #(= "thread/queue/update" (get % "method")) (peer/seen cwd)))
(defn add! [conn ref message]
  (deref (:result (queue/add! conn ref message (str "original " message))) 2000 ::stuck))

(deftest literal-text-and-exact-submission-id-wire-mapping
  (is (= {"threadId" uuid "queuedSubmissionId" " opaque λ "
          "input" [{"type" "text" "text" "replacement\n$(literal)" "text_elements" []}]}
         (queue/update-params uuid " opaque λ " "replacement\n$(literal)")))
  (doseq [bad [nil "" " " 1 :id "bad\u0000id"]]
    (is (= :submission-id (:reason (support/cause #(queue/update-params uuid bad "text"))))))
  (doseq [bad [nil "" " " [] 1 "bad\u0000text"]]
    (is (= :text (:reason (support/cause #(queue/update-params uuid "sid" bad))))))
  (is (= :thread-id (:reason (support/cause #(queue/update-params "named" "sid" "text"))))))

(deftest replace-one-queued-input-without-steering-or-completing-an-active-turn
  (peer/with-peer [conn cwd {"turn_cases" [{"mode" "controlled"}]}]
    (let [ref (support/create! conn cwd) a (add! conn ref "a") b (add! conn ref "b")
          op (turn/start! conn ref "active")]
      (is (= :started (:status (deref (:started op) 2000 ::stuck))))
      (let [sid (:submission-id b) update (queue/update! conn ref sid "replacement λ\n$(literal)")
            receipt (deref (:result update) 2000 ::stuck)
            page @(-> (queue/list! conn ref) :result)]
        (is (= :written (:status @(:written update))))
        (is (= :ok (:status @(:reply update))))
        (is (= :updated (:status receipt)))
        (is (= sid (:submission-id receipt)))
        (is (= ref (:thread receipt)))
        (is (= "b" (get-in receipt [:submission "clientUserMessageId"])))
        (is (= {"kept" true} (get-in receipt [:submission "extra"])))
        (is (= {"kept" true} (get-in receipt [:native "result" "extra"])))
        (is (= [(:submission-id a) sid] (mapv #(get % "id") (:submissions page))))
        (is (= ["original a" "replacement λ\n$(literal)"]
               (mapv #(get-in % ["input" 0 "text"]) (:submissions page))))
        (is (= (queue/update-params uuid sid "replacement λ\n$(literal)")
               (get (first (calls cwd)) "params")))
        (is (= receipt @(:result update)))
        (is (= ::waiting (deref (:result op) 30 ::waiting)))
        (is (empty? (filter #(#{"turn/steer" "turn/interrupt" "thread/queue/start"} (get % "method"))
                            (peer/seen cwd))))
        (let [hints (loop [out []]
                      (if-let [frame (turn/next-message! op 30)]
                        (recur (cond-> out (= "thread/queue/changed" (:method frame)) (conj frame))) out))]
          (is (= 6 (count hints)))
          (is (= #{uuid "019b1e96-6935-7a02-a61e-325504b0b833"}
                 (set (map #(get-in % [:params "threadId"]) hints))))))
      @(-> (connection/request! conn "fixture/complete" {}) :reply)
      (is (= :completed (:status (deref (:result op) 2000 ::stuck))))))
  (peer/with-peer [conn cwd {"queue_update_cases" [{"submission" {"input" [{"type" "text" "text" "native normalized"}]}}]}]
    (let [ref (support/create! conn cwd) added (add! conn ref "a")
          r @(-> (queue/update! conn ref (:submission-id added) "requested text") :result)]
      (is (= :updated (:status r)))
      (is (= "native normalized" (get-in r [:submission "input" 0 "text"]))))))

(deftest wrong-submission-identity-malformed-fields-and-native-errors
  (doseq [case [{"submission" {"id" "different"}} {"submission" {"id" nil}}
                {"submission" {"clientUserMessageId" nil}} {"submission" {"input" {}}}
                {"reply" {}} {"reply" []} {"mode" "rpc-error"}]]
    (peer/with-peer [conn cwd {"queue_update_cases" [case]}]
      (let [ref (support/create! conn cwd) added (add! conn ref "a")
            r (deref (:result (queue/update! conn ref (:submission-id added) "text")) 2000 ::stuck)]
        (is (= :failed (:status r)))
        (is (= (:submission-id added) (:submission-id r)))
        (is (not (contains? r :submission)))
        (is (some? (:native r)))
        (is (= (if (= "rpc-error" (get case "mode")) :rpc :protocol) (get-in r [:error :kind])))
        (when (= "rpc-error" (get case "mode"))
          (is (= -32001 (get-in r [:error :rpc-error "code"])))
          (is (= {"kept" true} (get-in r [:error :rpc-error "data"]))))
        (is (= :ready (:phase (connection/snapshot conn))))
        (is (= 0 (get-in (connection/snapshot conn) [:rpc :pending-count])))
        (is (= 1 (count (calls cwd))))))))

(deftest opt-in-endpoint-and-payload-guards-reject-before-registration
  (peer/with-peer [conn cwd {}]
    (peer/init! conn cwd)
    (let [ref (:thread @(-> (thread/start! conn {}) :result)) before (get-in (connection/snapshot conn) [:rpc :next-id])]
      (is (= :experimental-api-required (:reason (support/cause #(queue/update! conn ref "sid" "text")))))
      (is (= before (get-in (connection/snapshot conn) [:rpc :next-id])))
      (is (empty? (calls cwd)))))
  (peer/with-peer [conn cwd {}]
    (let [ref (support/create! conn cwd) before (get-in (connection/snapshot conn) [:rpc :next-id])]
      (is (= :wrong-connection (:reason (support/cause #(queue/update! conn (assoc ref :connection-id "foreign") "sid" "text")))))
      (is (= :text (:reason (support/cause #(queue/update! conn ref "sid" nil)))))
      (is (= before (get-in (connection/snapshot conn) [:rpc :next-id])))
      (connection/close! conn)
      (is (= :connection-not-ready (:reason (support/cause #(queue/update! conn ref "sid" "text")))))
      (is (empty? (calls cwd))))))

(deftest waits-and-eof-never-repeat-or-fabricate-update-evidence
  (peer/with-peer [conn cwd {"queue_update_cases" [{"mode" "delayed"}]}]
    (let [ref (support/create! conn cwd) added (add! conn ref "a")
          update (queue/update! conn ref (:submission-id added) "text")]
      (fixture/wait-file! cwd "queue-update-waiting")
      (is (= :written (:status (deref (:written update) 1000 ::stuck))))
      (dotimes [_ 2] (is (= ::waiting (deref (:result update) 20 ::waiting))))
      (is (= 1 (count (calls cwd))))
      (spit (io/file cwd "queue-update-release") "")
      (is (= :updated (:status (deref (:result update) 2000 ::stuck))))
      (is (= 1 (count (calls cwd))))))
  (peer/with-peer [conn cwd {"queue_update_cases" [{"mode" "eof"}]}]
    (let [ref (support/create! conn cwd) added (add! conn ref "a")
          r (deref (:result (queue/update! conn ref (:submission-id added) "text")) 2000 ::stuck)]
      (is (= :closed (:status r)))
      (is (= :eof (get-in r [:error :reason])))
      (is (= ref (:thread r)))
      (is (= (:submission-id added) (:submission-id r)))
      (is (not (contains? r :submission))))))

(deftest encoding-size-rejection-and-close-retire-waiters-without-sending
  (peer/with-peer [conn cwd {}]
    (let [ref (support/create! conn cwd) added (add! conn ref "a")]
      (is (= :write-too-large (:reason (support/cause #(queue/update! conn ref (:submission-id added)
                                               (apply str (repeat 1048576 "x")))))))
      (is (= 0 (get-in (connection/snapshot conn) [:rpc :pending-count])))
      (is (empty? (calls cwd)))
      (is (= :ready (:phase (connection/snapshot conn))))))
  (peer/with-peer [conn cwd {}]
    (let [ref (support/create! conn cwd) added (add! conn ref "a")
          entered (promise) release (promise) original json/write-str]
      (with-redefs [json/write-str (fn [value & args]
                                    (when (= "thread/queue/update" (get value "method"))
                                      (deliver entered true) @release)
                                    (apply original value args))]
        (let [task (future (support/cause #(queue/update! conn ref (:submission-id added) "text")))]
          (try
            (is (= true (deref entered 1000 ::stuck)))
            (is (= true (deref (future (connection/close! conn)) 1000 ::stuck)))
            (deliver release true)
            (is (= :local-close (:reason (deref task 2000 ::stuck))))
            (is (= 0 (get-in (connection/snapshot conn) [:rpc :pending-count])))
            (is (empty? (calls cwd)))
            (finally (deliver release true))))))))

(deftest writer-saturation-rejects-without-update-or-new-rpc-leak
  (peer/with-peer [conn cwd {}]
    (let [ref (support/create! conn cwd) added (add! conn ref "a")]
      @(-> (connection/request! conn "pause-reading" {}) :reply)
      (fixture/wait-file! cwd "paused")
      (let [active (connection/request! conn "echo" (apply str (repeat 1000000 "x")))]
        (peer/wait-state! conn #(= 1 (:attempted-write-count %)))
        (dotimes [n connection/write-capacity] (connection/notify! conn "queued-note" {"n" n}))
        (let [before (connection/snapshot conn) error (support/cause #(queue/update! conn ref (:submission-id added) "text"))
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
